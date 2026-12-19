//! Multi-worker chunked transfer scheduler (`TransferSession` / `TransferJob`).
//!
//! Strictly follows Fable §4.3 Shape 2 and D20: `core` NEVER spawns internal
//! threads. Hosts spawn 1..N worker threads on their own pools and call
//! `session.run_worker(fetcher, observer)` concurrently, then `session.finish()`.
//!
//! Provides:
//! - Lock-free concurrent positional writes (`write_all_at`) into per-file staging `.part` files
//! - Serialized crash-safe checkpoints that `sync_data()` dirty `.part` files BEFORE advancing
//!   `checkpoint.json` and bind reuse to a SHA-256 manifest fingerprint
//! - Weighted source rotation, failover, and deduplicated `403` credential refresh
//! - Native 5-stage decode pipeline (decrypt → unwrap → decompress → checksum)
//! - Whole-file verification (clearing poisoned state on mismatch) and case-insensitive atomic commit

use std::collections::{HashSet, VecDeque};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::{DirBuilderExt, FileExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::archive::{CancelToken, normalize_rel_path, remove_tree_best_effort};
use crate::crypto::hex_encode;
use crate::transfer::codec::{decode_piece_slice, verify_reader_check};
use crate::transfer::model::{
    ByteFetcher, FetchRequest, FileItemSpec, MAX_UNCOMPRESSED_PIECE_BYTES, MAX_WIRE_PIECE_BYTES, RateLimiter,
    TransferError, TransferJobSpec, TransferObserver, TransferPhase, TransferProgress, TransferSource,
    TransferStreamSink, TransferSummary, build_request_url, check_disk_space, interruptible_sleep,
};
use crate::transfer::stream::{compute_backoff, order_sources};

const CHECKPOINT_FLUSH_INTERVAL: u64 = 24;
const MAX_AUTH_REFRESHES_PER_SOURCE: u32 = 2;
static CHECKPOINT_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, Serialize, Deserialize)]
struct CheckpointDoc {
    op_id: String,
    spec_fingerprint: String,
    file_sizes: Vec<u64>,
    piece_counts: Vec<usize>,
    committed_files: Vec<bool>,
    /// Per-file sorted indices of completed pieces durably flushed to staging `.part`.
    done_pieces: Vec<Vec<usize>>,
}

struct PieceTask {
    file_idx: usize,
    piece_idx: usize,
    attempts: u32,
    preferred_source_idx: usize,
}

struct SchedulerState {
    sources: Vec<TransferSource>,
    source_generations: Vec<u32>,
    auth_refreshes: Vec<u32>,
    next_source_rr: usize,
    queue: VecDeque<PieceTask>,
    committed_files: Vec<bool>,
    done_pieces: Vec<Vec<bool>>,
    dirty_part_files: HashSet<usize>,
    remaining_per_file: Vec<usize>,
    bytes_done: u64,
    bytes_total: u64,
    pieces_done: u64,
    pieces_total: u64,
    pieces_reused: u64,
    pieces_downloaded: u64,
    files_done: u64,
    files_total: u64,
    since_checkpoint: u64,
    fatal_error: Option<TransferError>,
}

/// Multi-worker crash-resumable chunked transfer session.
#[derive(uniffi::Object)]
pub struct TransferSession {
    spec: TransferJobSpec,
    spec_fingerprint: String,
    normalized_paths: Vec<String>,
    dest_dir: PathBuf,
    staging_dir: PathBuf,
    checkpoint_path: PathBuf,
    cancel: Arc<CancelToken>,
    rate_limiter: Option<Arc<RateLimiter>>,
    /// Serializes `403` source-auth refresh across workers to avoid stampedes.
    auth_refresh_lock: Mutex<()>,
    /// Serializes case-insensitive directory creation + final file commit.
    commit_fs_lock: Mutex<()>,
    /// Serializes dirty `.part` `sync_data()` + monotonic checkpoint writes.
    checkpoint_lock: Mutex<()>,
    state: Mutex<SchedulerState>,
}

/// Convenience single-threaded runner for a [`TransferJobSpec`].
#[uniffi::export]
pub fn run_transfer_job(
    spec: TransferJobSpec,
    fetcher: Box<dyn ByteFetcher>,
    observer: Box<dyn TransferObserver>,
    cancel: Arc<CancelToken>,
) -> Result<TransferSummary, TransferError> {
    let session = TransferSession::new(spec, cancel)?;
    session.run_worker(fetcher, observer)?;
    session.finish()
}

#[uniffi::export]
impl TransferSession {
    #[uniffi::constructor]
    pub fn new(spec: TransferJobSpec, cancel: Arc<CancelToken>) -> Result<Arc<Self>, TransferError> {
        validate_op_id(&spec.op_id)?;
        if spec.sources.is_empty() {
            return Err(TransferError::InvalidSpec { reason: "at least one TransferSource is required".to_owned() });
        }
        if spec.dest_dir.trim().is_empty() || spec.state_dir.trim().is_empty() {
            return Err(TransferError::InvalidSpec { reason: "dest_dir and state_dir must be non-empty".to_owned() });
        }

        let sources = order_sources(&spec.sources);
        for src in &sources {
            if !src.base_url.trim().is_empty() {
                let _ = build_request_url(&src.base_url, "")?;
            }
        }

        // Validate every file path, piece bounds/coverage, ByteRange, and URL across ALL sources upfront.
        let mut normalized_paths = Vec::with_capacity(spec.files.len());
        let mut seen_ci = HashSet::with_capacity(spec.files.len());
        let mut bytes_total = 0u64;
        let mut pieces_total = 0u64;

        for file in &spec.files {
            let rel = normalize_rel_path(file.rel_path.as_bytes(), false).map_err(|e| TransferError::InvalidSpec {
                reason: format!("invalid file rel_path '{}': {e}", file.rel_path),
            })?;
            let ci = rel.to_ascii_lowercase();
            if !seen_ci.insert(ci) {
                return Err(TransferError::InvalidSpec {
                    reason: format!("duplicate file path (case-insensitive): '{rel}'"),
                });
            }
            normalized_paths.push(rel);
            bytes_total = bytes_total.saturating_add(file.size);
            pieces_total = pieces_total.saturating_add(file.pieces.len() as u64);

            if file.size == 0 {
                if !file.pieces.is_empty() {
                    return Err(TransferError::InvalidSpec {
                        reason: format!("0-byte file '{}' must not declare pieces", file.rel_path),
                    });
                }
                continue;
            }
            if file.pieces.is_empty() {
                return Err(TransferError::InvalidSpec {
                    reason: format!("non-empty file '{}' ({} B) must declare pieces", file.rel_path, file.size),
                });
            }

            let mut spans: Vec<(u64, u64)> = Vec::with_capacity(file.pieces.len());
            for piece in &file.pieces {
                for src in &sources {
                    let _ = build_request_url(&src.base_url, &piece.url_path)?;
                }
                if let Some(range) = piece.range
                    && let Some(end) = range.end_inclusive
                    && end < range.start
                {
                    return Err(TransferError::InvalidSpec {
                        reason: format!("invalid ByteRange {}-{end} in '{}'", range.start, file.rel_path),
                    });
                }
                if piece.plain_len == 0 {
                    return Err(TransferError::InvalidSpec {
                        reason: format!("piece plain_len must be > 0 in '{}'", file.rel_path),
                    });
                }
                if piece.plain_len as usize > MAX_UNCOMPRESSED_PIECE_BYTES {
                    return Err(TransferError::OverLimit {
                        reason: format!(
                            "piece plain_len {} exceeds max {MAX_UNCOMPRESSED_PIECE_BYTES}",
                            piece.plain_len
                        ),
                    });
                }
                if piece.wire_len as usize > MAX_WIRE_PIECE_BYTES {
                    return Err(TransferError::OverLimit {
                        reason: format!("piece wire_len {} exceeds max {MAX_WIRE_PIECE_BYTES}", piece.wire_len),
                    });
                }
                let end = piece.file_offset.checked_add(u64::from(piece.plain_len)).ok_or_else(|| {
                    TransferError::InvalidSpec { reason: format!("piece offset overflow in '{}'", file.rel_path) }
                })?;
                if end > file.size {
                    return Err(TransferError::InvalidSpec {
                        reason: format!(
                            "piece [{}..{end}) exceeds declared size {} of '{}'",
                            piece.file_offset, file.size, file.rel_path
                        ),
                    });
                }
                spans.push((piece.file_offset, end));
            }

            // Require non-overlapping pieces that completely cover [0..file.size) so concurrent
            // positional writes cannot race and no uninitialized zero holes remain.
            spans.sort_unstable();
            let mut cursor = 0u64;
            for (start, end) in spans {
                if start < cursor {
                    return Err(TransferError::InvalidSpec {
                        reason: format!("overlapping piece at offset {start} in '{}'", file.rel_path),
                    });
                }
                if start > cursor {
                    return Err(TransferError::InvalidSpec {
                        reason: format!("uncovered byte gap [{cursor}..{start}) in '{}'", file.rel_path),
                    });
                }
                cursor = end;
            }
            if cursor != file.size {
                return Err(TransferError::InvalidSpec {
                    reason: format!("pieces cover {cursor} bytes of {} in '{}'", file.size, file.rel_path),
                });
            }
        }

        let spec_fingerprint = compute_spec_fingerprint(&spec, &normalized_paths);
        let dest_dir = PathBuf::from(&spec.dest_dir);
        let state_dir = PathBuf::from(&spec.state_dir);
        fs::create_dir_all(&dest_dir)?;
        fs::create_dir_all(&state_dir)?;

        let staging_dir = state_dir.join(format!("staging-{}", spec.op_id));
        fs::create_dir_all(&staging_dir)?;
        let checkpoint_path = state_dir.join(format!("{}.checkpoint.json", spec.op_id));

        let loaded_cp = load_matching_checkpoint(&checkpoint_path, &spec, &spec_fingerprint);
        let mut committed_files = vec![false; spec.files.len()];
        let mut done_pieces: Vec<Vec<bool>> = spec.files.iter().map(|f| vec![false; f.pieces.len()]).collect();
        let mut remaining_per_file: Vec<usize> = spec.files.iter().map(|f| f.pieces.len()).collect();
        let mut queue = VecDeque::new();
        let mut bytes_done = 0u64;
        let mut pieces_done = 0u64;
        let mut pieces_reused = 0u64;
        let mut files_done = 0u64;
        let mut bytes_remaining_for_space = 0u64;

        for (file_idx, file) in spec.files.iter().enumerate() {
            let rel = &normalized_paths[file_idx];
            if let Some(cp) = &loaded_cp
                && cp.committed_files.get(file_idx).copied().unwrap_or(false)
                && existing_committed_matches(&dest_dir, rel, file.size)
            {
                committed_files[file_idx] = true;
                done_pieces[file_idx].fill(true);
                remaining_per_file[file_idx] = 0;
                files_done += 1;
                bytes_done = bytes_done.saturating_add(file.size);
                pieces_done = pieces_done.saturating_add(file.pieces.len() as u64);
                pieces_reused = pieces_reused.saturating_add(file.pieces.len() as u64);
                continue;
            }

            let part_path = staging_file_path(&staging_dir, file_idx);
            let staging_ready = fs::metadata(&part_path).map(|m| m.is_file() && m.len() == file.size).unwrap_or(false);
            if staging_ready
                && let Some(cp) = &loaded_cp
                && let Some(saved_done) = cp.done_pieces.get(file_idx)
            {
                for &pidx in saved_done {
                    if pidx < done_pieces[file_idx].len() && !done_pieces[file_idx][pidx] {
                        done_pieces[file_idx][pidx] = true;
                        remaining_per_file[file_idx] = remaining_per_file[file_idx].saturating_sub(1);
                        pieces_done += 1;
                        pieces_reused += 1;
                        bytes_done = bytes_done.saturating_add(u64::from(file.pieces[pidx].plain_len));
                    }
                }
            } else {
                let _ = fs::remove_file(&part_path);
            }

            for (piece_idx, piece) in file.pieces.iter().enumerate() {
                if !done_pieces[file_idx][piece_idx] {
                    bytes_remaining_for_space = bytes_remaining_for_space.saturating_add(u64::from(piece.plain_len));
                    queue.push_back(PieceTask {
                        file_idx,
                        piece_idx,
                        attempts: 0,
                        preferred_source_idx: (file_idx + piece_idx) % sources.len(),
                    });
                }
            }
        }

        check_disk_space(bytes_remaining_for_space, &spec.limits)?;

        for (file_idx, file) in spec.files.iter().enumerate() {
            if committed_files[file_idx] || file.pieces.is_empty() {
                continue;
            }
            let part_path = staging_file_path(&staging_dir, file_idx);
            let f = OpenOptions::new().write(true).create(true).truncate(false).open(&part_path)?;
            if f.metadata()?.len() != file.size {
                f.set_len(file.size)?;
            }
        }

        let source_count = sources.len();
        let rate_limiter = RateLimiter::new(spec.limits.max_bytes_per_sec);
        let files_total = spec.files.len() as u64;

        Ok(Arc::new(Self {
            spec,
            spec_fingerprint,
            normalized_paths,
            dest_dir,
            staging_dir,
            checkpoint_path,
            cancel,
            rate_limiter,
            auth_refresh_lock: Mutex::new(()),
            commit_fs_lock: Mutex::new(()),
            checkpoint_lock: Mutex::new(()),
            state: Mutex::new(SchedulerState {
                sources,
                source_generations: vec![0; source_count],
                auth_refreshes: vec![0; source_count],
                next_source_rr: 0,
                queue,
                committed_files,
                done_pieces,
                dirty_part_files: HashSet::new(),
                remaining_per_file,
                bytes_done,
                bytes_total,
                pieces_done,
                pieces_total,
                pieces_reused,
                pieces_downloaded: 0,
                files_done,
                files_total,
                since_checkpoint: 0,
                fatal_error: None,
            }),
        }))
    }

    /// Runs a worker loop on the calling thread until no pending pieces remain,
    /// cancellation is triggered, or a fatal error aborts the session.
    /// Safe to invoke concurrently from multiple host threads.
    pub fn run_worker(
        &self,
        fetcher: Box<dyn ByteFetcher>,
        observer: Box<dyn TransferObserver>,
    ) -> Result<(), TransferError> {
        let max_attempts = self.spec.limits.max_attempts.max(1);

        loop {
            if self.cancel.is_cancelled() {
                self.flush_checkpoint_durable();
                return Err(TransferError::Cancelled);
            }

            let next = {
                let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(err) = &st.fatal_error {
                    return Err(err.clone());
                }
                match st.queue.pop_front() {
                    Some(task) => {
                        let sidx = task.preferred_source_idx % st.sources.len();
                        let src = st.sources[sidx].clone();
                        let sgen = st.source_generations[sidx];
                        Some((task, sidx, src, sgen))
                    }
                    None => None,
                }
            };

            let Some((mut task, sidx, src, sgen)) = next else {
                break;
            };

            let file_spec = &self.spec.files[task.file_idx];
            let piece_spec = &file_spec.pieces[task.piece_idx];
            let url = build_request_url(&src.base_url, &piece_spec.url_path)?;
            let req = FetchRequest {
                url,
                headers: src.headers.clone(),
                range: piece_spec.range,
                allowed_domains: None,
                allow_loopback_test: false,
            };

            let expected_wire = if piece_spec.wire_len > 0 { Some(u64::from(piece_spec.wire_len)) } else { None };
            let sink = TransferStreamSink::for_memory_piece(
                piece_spec.range,
                expected_wire,
                MAX_WIRE_PIECE_BYTES,
                Arc::clone(&self.cancel),
                self.rate_limiter.clone(),
            );
            let fetch_res = fetcher.fetch(req, Arc::clone(&sink), Arc::clone(&self.cancel));
            let piece_outcome = sink.finish_memory_piece(fetch_res).and_then(|raw| {
                decode_piece_slice(
                    &raw,
                    &piece_spec.decrypt,
                    piece_spec.container,
                    piece_spec.plain_len,
                    &piece_spec.checks,
                )
            });

            match piece_outcome {
                Ok(plain) => {
                    if plain.len() != piece_spec.plain_len as usize {
                        let err = TransferError::DecompressFailed {
                            reason: format!("decoded length {} != expected {}", plain.len(), piece_spec.plain_len),
                        };
                        self.record_fatal(err.clone());
                        self.flush_checkpoint_durable();
                        return Err(err);
                    }
                    let part_path = staging_file_path(&self.staging_dir, task.file_idx);
                    if let Err(err) = write_piece_at(&part_path, piece_spec.file_offset, &plain) {
                        self.record_fatal(err.clone());
                        self.flush_checkpoint_durable();
                        return Err(err);
                    }

                    let (progress, should_commit_file, should_flush_cp) = {
                        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                        if !st.done_pieces[task.file_idx][task.piece_idx] {
                            st.done_pieces[task.file_idx][task.piece_idx] = true;
                            st.dirty_part_files.insert(task.file_idx);
                            st.remaining_per_file[task.file_idx] =
                                st.remaining_per_file[task.file_idx].saturating_sub(1);
                            st.pieces_done += 1;
                            st.pieces_downloaded += 1;
                            st.bytes_done = st.bytes_done.saturating_add(plain.len() as u64);
                            st.since_checkpoint += 1;
                        }
                        let ready_to_commit =
                            st.remaining_per_file[task.file_idx] == 0 && !st.committed_files[task.file_idx];
                        let progress = TransferProgress {
                            phase: TransferPhase::Downloading,
                            bytes_done: st.bytes_done,
                            bytes_total: st.bytes_total,
                            pieces_done: st.pieces_done,
                            pieces_total: st.pieces_total,
                            files_done: st.files_done,
                            files_total: st.files_total,
                        };
                        let flush = st.since_checkpoint >= CHECKPOINT_FLUSH_INTERVAL;
                        if flush {
                            st.since_checkpoint = 0;
                        }
                        (progress, ready_to_commit, flush)
                    };

                    if should_flush_cp {
                        self.flush_checkpoint_durable();
                    }
                    observer.on_progress(progress);

                    if should_commit_file && let Err(err) = self.commit_file(task.file_idx, observer.as_ref()) {
                        self.record_fatal(err.clone());
                        return Err(err);
                    }
                }
                Err(TransferError::Cancelled) => {
                    {
                        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                        st.queue.push_front(task);
                    }
                    self.flush_checkpoint_durable();
                    return Err(TransferError::Cancelled);
                }
                Err(err) => {
                    if let TransferError::HttpStatus { status: 403, .. } = &err {
                        let refreshed = self.try_refresh_source(sidx, sgen, observer.as_ref())?;
                        if refreshed {
                            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                            st.queue.push_front(task);
                            continue;
                        }
                    }

                    let retryable = match &err {
                        TransferError::InvalidSpec { .. }
                        | TransferError::InsufficientSpace { .. }
                        | TransferError::Cancelled => false,
                        TransferError::HttpStatus { retryable, .. } => *retryable || self.spec.sources.len() > 1,
                        TransferError::IncompleteTransfer { .. }
                        | TransferError::InvalidContentRange { .. }
                        | TransferError::UnexpectedPartialContent
                        | TransferError::DecryptFailed { .. }
                        | TransferError::DecompressFailed { .. }
                        | TransferError::ChecksumMismatch { .. }
                        | TransferError::Io { .. } => true,
                        TransferError::SizeOverflow { .. } | TransferError::OverLimit { .. } => {
                            self.spec.sources.len() > 1
                        }
                        _ => false,
                    };

                    task.attempts += 1;
                    if retryable && task.attempts < max_attempts {
                        let backoff = compute_backoff(
                            self.spec.limits.base_backoff_ms,
                            self.spec.limits.max_backoff_ms,
                            task.attempts - 1,
                        );
                        if let Err(cancel_err) = interruptible_sleep(backoff, &self.cancel) {
                            self.flush_checkpoint_durable();
                            return Err(cancel_err);
                        }
                        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                        let source_len = st.sources.len();
                        task.preferred_source_idx = (sidx + 1) % source_len;
                        st.next_source_rr = (st.next_source_rr + 1) % source_len;
                        st.queue.push_back(task);
                        continue;
                    }

                    self.record_fatal(err.clone());
                    self.flush_checkpoint_durable();
                    return Err(err);
                }
            }
        }

        self.flush_checkpoint_durable();
        Ok(())
    }

    /// Commits any remaining 0-piece / ready files, verifies completion, removes
    /// staging & checkpoint artifacts, and returns the transfer summary.
    pub fn finish(&self) -> Result<TransferSummary, TransferError> {
        if self.cancel.is_cancelled() {
            self.flush_checkpoint_durable();
            return Err(TransferError::Cancelled);
        }

        let to_commit: Vec<usize> = {
            let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(err) = &st.fatal_error {
                return Err(err.clone());
            }
            if !st.queue.is_empty() || st.pieces_done != st.pieces_total {
                return Err(TransferError::IncompleteTransfer { expected: st.pieces_total, actual: st.pieces_done });
            }
            (0..self.spec.files.len()).filter(|&i| !st.committed_files[i] && st.remaining_per_file[i] == 0).collect()
        };

        for file_idx in to_commit {
            if let Err(err) = self.commit_file_unobserved(file_idx) {
                self.record_fatal(err.clone());
                return Err(err);
            }
        }

        let summary = {
            let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(err) = &st.fatal_error {
                return Err(err.clone());
            }
            if st.files_done != st.files_total {
                return Err(TransferError::IncompleteTransfer { expected: st.files_total, actual: st.files_done });
            }
            TransferSummary {
                files: st.files_done,
                bytes: st.bytes_total,
                pieces_reused: st.pieces_reused,
                pieces_downloaded: st.pieces_downloaded,
            }
        };

        let _ = remove_tree_best_effort(&self.staging_dir);
        let _ = fs::remove_file(&self.checkpoint_path);
        Ok(summary)
    }

    /// Returns a live progress snapshot without blocking active workers.
    pub fn progress(&self) -> TransferProgress {
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        TransferProgress {
            phase: TransferPhase::Downloading,
            bytes_done: st.bytes_done,
            bytes_total: st.bytes_total,
            pieces_done: st.pieces_done,
            pieces_total: st.pieces_total,
            files_done: st.files_done,
            files_total: st.files_total,
        }
    }
}

impl TransferSession {
    fn try_refresh_source(
        &self,
        source_idx: usize,
        seen_generation: u32,
        observer: &dyn TransferObserver,
    ) -> Result<bool, TransferError> {
        let _guard = self.auth_refresh_lock.lock().unwrap_or_else(|e| e.into_inner());
        let source_id = {
            let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if st.source_generations[source_idx] != seen_generation {
                return Ok(true);
            }
            if st.auth_refreshes[source_idx] >= MAX_AUTH_REFRESHES_PER_SOURCE {
                return Ok(false);
            }
            st.sources[source_idx].id.clone()
        };

        if let Some(updated) = observer.on_source_auth_expired(source_id) {
            if !updated.base_url.trim().is_empty() {
                let _ = build_request_url(&updated.base_url, "")?;
            }
            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            st.sources[source_idx] = updated;
            st.source_generations[source_idx] = st.source_generations[source_idx].saturating_add(1);
            st.auth_refreshes[source_idx] += 1;
            return Ok(true);
        }
        Ok(false)
    }

    fn commit_file(&self, file_idx: usize, observer: &dyn TransferObserver) -> Result<(), TransferError> {
        self.commit_file_unobserved(file_idx)?;
        let progress = {
            let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            TransferProgress {
                phase: TransferPhase::Committing,
                bytes_done: st.bytes_done,
                bytes_total: st.bytes_total,
                pieces_done: st.pieces_done,
                pieces_total: st.pieces_total,
                files_done: st.files_done,
                files_total: st.files_total,
            }
        };
        observer.on_progress(progress);
        Ok(())
    }

    fn commit_file_unobserved(&self, file_idx: usize) -> Result<(), TransferError> {
        let file_spec = &self.spec.files[file_idx];
        let rel = &self.normalized_paths[file_idx];
        let part_path = staging_file_path(&self.staging_dir, file_idx);

        if file_spec.pieces.is_empty() {
            let f = OpenOptions::new().write(true).create(true).truncate(true).open(&part_path)?;
            f.sync_data()?;
        } else {
            let f = OpenOptions::new().read(true).write(true).open(&part_path)?;
            f.sync_data()?;
        }

        if let Some(check) = &file_spec.whole_check {
            let f = File::open(&part_path)?;
            let check_res = verify_reader_check(f, check, &self.cancel).and_then(|hashed_len| {
                if hashed_len != file_spec.size {
                    Err(TransferError::IncompleteTransfer { expected: file_spec.size, actual: hashed_len })
                } else {
                    Ok(())
                }
            });
            if let Err(err) = check_res {
                if matches!(err, TransferError::ChecksumMismatch { .. } | TransferError::IncompleteTransfer { .. }) {
                    // Purge poisoned staging file & reset its checkpoint entries so the next
                    // session re-downloads cleanly instead of wedging in a permanent mismatch loop.
                    let _ = fs::remove_file(&part_path);
                    self.reset_file_checkpoint(file_idx);
                }
                return Err(err);
            }
        }

        if file_spec.executable {
            let mut perms = fs::metadata(&part_path)?.permissions();
            perms.set_mode(0o700);
            fs::set_permissions(&part_path, perms)?;
        }

        {
            let _fs_guard = self.commit_fs_lock.lock().unwrap_or_else(|e| e.into_inner());
            let target_path = resolve_case_insensitive_target(&self.dest_dir, rel)?;
            if fs::rename(&part_path, &target_path).is_err() {
                let parent = target_path.parent().unwrap_or(&self.dest_dir);
                let seq = CHECKPOINT_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
                let tmp = parent.join(format!(".amphora-commit-{file_idx}-{}-{seq}", std::process::id()));
                let copy_res = (|| -> io::Result<()> {
                    let mut src = File::open(&part_path)?;
                    let mut dst = OpenOptions::new().write(true).create(true).truncate(true).open(&tmp)?;
                    io::copy(&mut src, &mut dst)?;
                    if file_spec.executable {
                        let mut perms = dst.metadata()?.permissions();
                        perms.set_mode(0o700);
                        fs::set_permissions(&tmp, perms)?;
                    }
                    dst.sync_data()?;
                    fs::rename(&tmp, &target_path)?;
                    Ok(())
                })();
                if let Err(e) = copy_res {
                    let _ = fs::remove_file(&tmp);
                    return Err(TransferError::from(e));
                }
                let _ = fs::remove_file(&part_path);
            }
        }

        {
            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if !st.committed_files[file_idx] {
                st.committed_files[file_idx] = true;
                st.dirty_part_files.remove(&file_idx);
                st.files_done += 1;
                st.since_checkpoint = 0;
            }
        }
        self.flush_checkpoint_durable();
        Ok(())
    }

    fn reset_file_checkpoint(&self, file_idx: usize) {
        {
            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            let cleared = st.done_pieces[file_idx].iter().filter(|&&d| d).count() as u64;
            st.done_pieces[file_idx].fill(false);
            st.dirty_part_files.remove(&file_idx);
            st.remaining_per_file[file_idx] = st.done_pieces[file_idx].len();
            st.pieces_done = st.pieces_done.saturating_sub(cleared);
            st.since_checkpoint = 0;
        }
        self.flush_checkpoint_durable();
    }

    fn record_fatal(&self, err: TransferError) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if st.fatal_error.is_none() {
            st.fatal_error = Some(err);
        }
    }

    /// Serializes dirty `.part` `sync_data()` BEFORE atomically writing `checkpoint.json`,
    /// guaranteeing crash durability (no zero-holes) and monotonic snapshot ordering.
    fn flush_checkpoint_durable(&self) {
        let _cp_guard = self.checkpoint_lock.lock().unwrap_or_else(|e| e.into_inner());
        let (dirty, doc) = {
            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            let dirty: Vec<usize> = st.dirty_part_files.drain().collect();
            st.since_checkpoint = 0;
            let doc = build_checkpoint_doc(&self.spec, &self.spec_fingerprint, &st);
            (dirty, doc)
        };
        // Flush staging file data to storage BEFORE recording those pieces in checkpoint.json.
        for file_idx in dirty {
            let part = staging_file_path(&self.staging_dir, file_idx);
            if let Ok(f) = OpenOptions::new().write(true).open(&part) {
                let _ = f.sync_data();
            }
        }
        let _ = write_checkpoint_atomic(&self.checkpoint_path, &doc);
    }
}

fn validate_op_id(op_id: &str) -> Result<(), TransferError> {
    if op_id.is_empty()
        || op_id.len() > 128
        || !op_id.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
        || op_id == "."
        || op_id == ".."
    {
        return Err(TransferError::InvalidSpec { reason: format!("invalid op_id '{op_id}'") });
    }
    Ok(())
}

fn staging_file_path(staging_dir: &Path, file_idx: usize) -> PathBuf {
    staging_dir.join(format!("f{file_idx}.part"))
}

fn write_piece_at(part_path: &Path, offset: u64, bytes: &[u8]) -> Result<(), TransferError> {
    let f = OpenOptions::new().write(true).open(part_path)?;
    f.write_all_at(bytes, offset)?;
    Ok(())
}

fn compute_spec_fingerprint(spec: &TransferJobSpec, normalized_paths: &[String]) -> String {
    let mut h = Sha256::new();
    h.update(spec.op_id.as_bytes());
    h.update([0u8]);
    for (file, rel) in spec.files.iter().zip(normalized_paths.iter()) {
        h.update(rel.as_bytes());
        h.update([0u8]);
        h.update(file.size.to_le_bytes());
        h.update([u8::from(file.executable)]);
        if let Some(w) = &file.whole_check {
            h.update(w.algorithm.slug().as_bytes());
            h.update(w.expected_hex.to_ascii_lowercase().as_bytes());
            h.update(w.seed.to_le_bytes());
        }
        h.update((file.pieces.len() as u64).to_le_bytes());
        for p in &file.pieces {
            h.update(p.file_offset.to_le_bytes());
            h.update(p.plain_len.to_le_bytes());
            h.update(p.wire_len.to_le_bytes());
            for c in &p.checks {
                h.update(c.algorithm.slug().as_bytes());
                h.update(c.expected_hex.to_ascii_lowercase().as_bytes());
                h.update(c.seed.to_le_bytes());
            }
        }
    }
    hex_encode(&h.finalize())
}

/// Resolves a normalized relative path inside `root` preserving case on creation
/// while matching existing directories/files case-insensitively. Rejects symlinks.
fn resolve_case_insensitive_target(root: &Path, rel: &str) -> Result<PathBuf, TransferError> {
    let parts: Vec<&str> = rel.split('/').collect();
    let (dirs, file_name) = parts.split_at(parts.len() - 1);
    let mut cur = root.to_path_buf();

    for &seg in dirs {
        let matched = find_case_insensitive_entry(&cur, seg)?;
        let next = match matched {
            Some(existing) => existing,
            None => {
                let created = cur.join(seg);
                fs::DirBuilder::new().mode(0o700).create(&created)?;
                created
            }
        };
        let meta = fs::symlink_metadata(&next)?;
        if meta.file_type().is_symlink() || !meta.is_dir() {
            return Err(TransferError::ArchiveRejected {
                entry: rel.to_owned(),
                reason: "parent path component is a symlink or non-directory".to_owned(),
            });
        }
        cur = next;
    }

    let leaf = file_name[0];
    let target = match find_case_insensitive_entry(&cur, leaf)? {
        Some(existing) => {
            let meta = fs::symlink_metadata(&existing)?;
            if meta.file_type().is_symlink() || meta.is_dir() {
                return Err(TransferError::ArchiveRejected {
                    entry: rel.to_owned(),
                    reason: "target path collides with symlink or directory".to_owned(),
                });
            }
            existing
        }
        None => cur.join(leaf),
    };
    Ok(target)
}

fn find_case_insensitive_entry(dir: &Path, seg: &str) -> Result<Option<PathBuf>, TransferError> {
    let exact = dir.join(seg);
    if fs::symlink_metadata(&exact).is_ok() {
        return Ok(Some(exact));
    }
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        if let Some(name) = entry.file_name().to_str()
            && name.eq_ignore_ascii_case(seg)
        {
            return Ok(Some(entry.path()));
        }
    }
    Ok(None)
}

fn existing_committed_matches(dest_dir: &Path, rel: &str, expected_size: u64) -> bool {
    let mut cur = dest_dir.to_path_buf();
    for seg in rel.split('/') {
        match find_case_insensitive_entry(&cur, seg) {
            Ok(Some(next)) => cur = next,
            _ => return false,
        }
    }
    fs::symlink_metadata(&cur)
        .map(|m| !m.file_type().is_symlink() && m.is_file() && m.len() == expected_size)
        .unwrap_or(false)
}

fn load_matching_checkpoint(path: &Path, spec: &TransferJobSpec, fingerprint: &str) -> Option<CheckpointDoc> {
    let text = fs::read_to_string(path).ok()?;
    let cp: CheckpointDoc = serde_json::from_str(&text).ok()?;
    let expected_sizes: Vec<u64> = spec.files.iter().map(|f| f.size).collect();
    let expected_pieces: Vec<usize> = spec.files.iter().map(|f| f.pieces.len()).collect();
    if cp.op_id != spec.op_id
        || cp.spec_fingerprint != fingerprint
        || cp.file_sizes != expected_sizes
        || cp.piece_counts != expected_pieces
        || cp.committed_files.len() != spec.files.len()
        || cp.done_pieces.len() != spec.files.len()
    {
        return None;
    }
    Some(cp)
}

fn build_checkpoint_doc(spec: &TransferJobSpec, fingerprint: &str, st: &SchedulerState) -> CheckpointDoc {
    let done_pieces = st
        .done_pieces
        .iter()
        .map(|flags| flags.iter().enumerate().filter_map(|(i, &done)| done.then_some(i)).collect())
        .collect();
    CheckpointDoc {
        op_id: spec.op_id.clone(),
        spec_fingerprint: fingerprint.to_owned(),
        file_sizes: spec.files.iter().map(|f| f.size).collect(),
        piece_counts: spec.files.iter().map(|f| f.pieces.len()).collect(),
        committed_files: st.committed_files.clone(),
        done_pieces,
    }
}

fn write_checkpoint_atomic(path: &Path, doc: &CheckpointDoc) -> io::Result<()> {
    let bytes = serde_json::to_vec(doc).map_err(|e| io::Error::other(e.to_string()))?;
    let parent = path.parent().unwrap_or_else(|| Path::new("."));
    let seq = CHECKPOINT_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp = parent.join(format!(
        ".{}.tmp-{}-{seq}",
        path.file_name().and_then(|s| s.to_str()).unwrap_or("cp"),
        std::process::id()
    ));
    let mut f = OpenOptions::new().write(true).create(true).truncate(true).open(&tmp)?;
    f.write_all(&bytes)?;
    f.sync_data()?;
    fs::rename(&tmp, path)
}

#[allow(dead_code)]
fn _assert_file_item_send_sync() {
    fn assert_send<T: Send + Sync>() {}
    assert_send::<TransferSession>();
    assert_send::<FileItemSpec>();
}
