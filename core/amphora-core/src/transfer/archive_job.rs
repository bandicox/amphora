//! Whole-archive resumable download, digest verification, and safe extraction (`ArchiveJob`).
//!
//! Directly shares the S0/S1 tar security engine (`archive::unpack_tar_stream`) for
//! `.tar.xz`, `.tar.gz`, and `.tar.zst`, and enforces identical traversal, symlink,
//! case-insensitive folding, directory-flood, duplicate, and zip-bomb invariants
//! for `.zip` archives.

use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use flate2::read::GzDecoder;
use lzma_rust2::XzReader;
use ruzstd::decoding::StreamingDecoder;

use crate::archive::{
    CancelToken, ExtractLimits, InternalExtractOptions, create_real_dirs_ci_no_symlinks, normalize_rel_path,
    remove_tree_best_effort, unpack_tar_stream,
};
use crate::transfer::codec::verify_reader_check;
use crate::transfer::model::{
    ArchiveFormat, ArchiveJobSpec, ByteFetcher, FileDownloadSpec, TransferError, TransferObserver, TransferPhase,
    TransferProgress, TransferSummary, check_disk_space,
};
use crate::transfer::stream::download_file_with_arc;

const COPY_BUF_LEN: usize = 256 * 1024;
const REPORT_EVERY: u64 = 1 << 20;
const MAX_ZSTD_ARCHIVE_WINDOW: u64 = 128 * 1024 * 1024;
static ARCHIVE_STAGE_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Default)]
pub(crate) struct ArchiveExtractFilter {
    pub extract_prefix: Option<String>,
    pub extract_allowlist: Vec<String>,
}

/// Runs a complete `ArchiveJob`: pre-flight disk check → resumable download →
/// single-FD digest verification → safe extraction into staging → atomic commit.
#[uniffi::export]
pub fn run_archive_job(
    spec: ArchiveJobSpec,
    fetcher: Box<dyn ByteFetcher>,
    observer: Box<dyn TransferObserver>,
    cancel: Arc<CancelToken>,
) -> Result<TransferSummary, TransferError> {
    let obs: Arc<dyn TransferObserver> = Arc::from(observer);
    run_archive_job_internal(&spec, fetcher.as_ref(), &obs, &cancel)
}

pub(crate) fn run_archive_job_internal(
    spec: &ArchiveJobSpec,
    fetcher: &dyn ByteFetcher,
    observer: &Arc<dyn TransferObserver>,
    cancel: &Arc<CancelToken>,
) -> Result<TransferSummary, TransferError> {
    run_archive_job_with_filter(spec, &ArchiveExtractFilter::default(), fetcher, observer, cancel)
}

pub(crate) fn run_archive_job_with_filter(
    spec: &ArchiveJobSpec,
    filter: &ArchiveExtractFilter,
    fetcher: &dyn ByteFetcher,
    observer: &Arc<dyn TransferObserver>,
    cancel: &Arc<CancelToken>,
) -> Result<TransferSummary, TransferError> {
    if spec.dest_dir.trim().is_empty() || spec.part_path.trim().is_empty() {
        return Err(TransferError::InvalidSpec { reason: "dest_dir and part_path must be non-empty".to_owned() });
    }
    if spec.format != ArchiveFormat::SingleFile && (spec.max_files == 0 || spec.max_extracted_bytes == 0) {
        return Err(TransferError::InvalidSpec {
            reason: "archive extraction requires max_files > 0 and max_extracted_bytes > 0".to_owned(),
        });
    }

    let part_path = PathBuf::from(&spec.part_path);
    let dest_path = PathBuf::from(&spec.dest_dir);

    let existing_part = fs::metadata(&part_path).map(|m| if m.is_file() { m.len() } else { 0 }).unwrap_or(0);
    let download_need =
        if spec.expected_size > 0 { spec.expected_size.saturating_sub(existing_part) } else { spec.max_download_bytes };
    let extract_need = if spec.format == ArchiveFormat::SingleFile { 0 } else { spec.max_extracted_bytes };
    check_disk_space(download_need.saturating_add(extract_need), &spec.limits)?;

    // 1. Download archive (resumable, multi-source, rate-limited).
    let dl_spec = FileDownloadSpec {
        sources: spec.sources.clone(),
        url_path: spec.url_path.clone(),
        part_path: spec.part_path.clone(),
        expected_size: spec.expected_size,
        max_download_bytes: spec.max_download_bytes,
        limits: spec.limits.clone(),
    };
    let downloaded_bytes = download_file_with_arc(&dl_spec, fetcher, observer, cancel)?;

    if cancel.is_cancelled() {
        return Err(TransferError::Cancelled);
    }

    // 2. Open once and verify digest on the SAME file descriptor (no TOCTOU), honoring CancelToken.
    let mut archive_file = File::open(&part_path)?;
    if let Some(check) = &spec.digest {
        observer.on_progress(TransferProgress {
            phase: TransferPhase::Verifying,
            bytes_done: 0,
            bytes_total: downloaded_bytes,
            pieces_done: 0,
            pieces_total: 1,
            files_done: 0,
            files_total: 1,
        });
        if let Err(err) = verify_reader_check(&mut archive_file, check, cancel) {
            if matches!(err, TransferError::ChecksumMismatch { .. }) {
                let _ = fs::remove_file(&part_path);
            }
            return Err(err);
        }
        archive_file.seek(SeekFrom::Start(0))?;
        observer.on_progress(TransferProgress {
            phase: TransferPhase::Verifying,
            bytes_done: downloaded_bytes,
            bytes_total: downloaded_bytes,
            pieces_done: 1,
            pieces_total: 1,
            files_done: 0,
            files_total: 1,
        });
    }

    // 3. Single-file mode: commit atomically into dest_path.
    if spec.format == ArchiveFormat::SingleFile {
        if let Some(parent) = dest_path.parent()
            && !parent.as_os_str().is_empty()
        {
            fs::create_dir_all(parent)?;
        }
        drop(archive_file);
        commit_single_file(&part_path, &dest_path)?;
        observer.on_progress(TransferProgress {
            phase: TransferPhase::Committing,
            bytes_done: downloaded_bytes,
            bytes_total: downloaded_bytes,
            pieces_done: 1,
            pieces_total: 1,
            files_done: 1,
            files_total: 1,
        });
        return Ok(TransferSummary { files: 1, bytes: downloaded_bytes, pieces_reused: 0, pieces_downloaded: 1 });
    }

    // 4. Extract into a fresh staging directory next to dest_path, then commit.
    let parent = dest_path.parent().ok_or_else(|| TransferError::InvalidSpec {
        reason: format!("dest_dir '{}' has no parent directory", spec.dest_dir),
    })?;
    if !parent.as_os_str().is_empty() {
        fs::create_dir_all(parent)?;
    }
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    let seq = ARCHIVE_STAGE_SEQ.fetch_add(1, Ordering::Relaxed);
    let staging = parent.join(format!(".staging-archive-{}-{stamp}-{seq}", std::process::id()));
    fs::DirBuilder::new().mode(0o700).create(&staging)?;

    observer.on_progress(TransferProgress {
        phase: TransferPhase::Extracting,
        bytes_done: 0,
        bytes_total: downloaded_bytes,
        pieces_done: 0,
        pieces_total: 1,
        files_done: 0,
        files_total: 1,
    });

    let limits = ExtractLimits { max_files: spec.max_files, max_bytes: spec.max_extracted_bytes };
    let tar_opts = InternalExtractOptions {
        allow_symlinks: spec.allow_symlinks,
        allow_gnu_long_names: true,
        strip_prefix: None,
        strip_components: spec.strip_components,
        exclude_from_count: None,
        writable_files: true,
    };

    let mut extracted_progress = 0u64;
    let mut emit_tar_progress = || -> Result<(), crate::archive::ArchiveError> {
        extracted_progress = extracted_progress.saturating_add(REPORT_EVERY);
        observer.on_progress(TransferProgress {
            phase: TransferPhase::Extracting,
            bytes_done: extracted_progress.min(spec.max_extracted_bytes),
            bytes_total: spec.max_extracted_bytes,
            pieces_done: 0,
            pieces_total: 1,
            files_done: 0,
            files_total: 1,
        });
        Ok(())
    };

    let extract_res = match spec.format {
        ArchiveFormat::TarXz => {
            let reader = XzReader::new(BufReader::with_capacity(COPY_BUF_LEN, archive_file), false);
            unpack_tar_stream(reader, &staging, limits, tar_opts, cancel, &mut emit_tar_progress, || Ok(()))
                .map_err(TransferError::from)
        }
        ArchiveFormat::TarGz => {
            let reader = GzDecoder::new(BufReader::with_capacity(COPY_BUF_LEN, archive_file));
            unpack_tar_stream(reader, &staging, limits, tar_opts, cancel, &mut emit_tar_progress, || Ok(()))
                .map_err(TransferError::from)
        }
        ArchiveFormat::TarZst => {
            let reader = StreamingDecoder::new_with_max_window_size(
                BufReader::with_capacity(COPY_BUF_LEN, archive_file),
                MAX_ZSTD_ARCHIVE_WINDOW,
            )
            .map_err(|e| TransferError::DecompressFailed { reason: format!("tar.zst init: {e}") })?;
            unpack_tar_stream(reader, &staging, limits, tar_opts, cancel, &mut emit_tar_progress, || Ok(()))
                .map_err(TransferError::from)
        }
        ArchiveFormat::Zip => {
            extract_zip_safe(archive_file, &staging, limits, spec.strip_components, filter, observer, cancel)
        }
        ArchiveFormat::SevenZ => {
            extract_7z_safe(archive_file, &staging, limits, spec.strip_components, filter, observer, cancel)
        }
        ArchiveFormat::SingleFile => unreachable!(),
    };

    let summary = match extract_res {
        Ok(s) => s,
        Err(err) => {
            let _ = remove_tree_best_effort(&staging);
            return Err(err);
        }
    };

    observer.on_progress(TransferProgress {
        phase: TransferPhase::Committing,
        bytes_done: summary.bytes,
        bytes_total: summary.bytes,
        pieces_done: 1,
        pieces_total: 1,
        files_done: summary.files,
        files_total: summary.files,
    });

    if let Err(err) = commit_dir(&staging, &dest_path) {
        let _ = remove_tree_best_effort(&staging);
        return Err(err);
    }
    let _ = fs::remove_file(&part_path);

    Ok(TransferSummary { files: summary.files, bytes: summary.bytes, pieces_reused: 0, pieces_downloaded: 1 })
}

fn build_allowlist_set(filter: &ArchiveExtractFilter) -> Result<(Option<String>, HashSet<String>), TransferError> {
    let norm_prefix = match &filter.extract_prefix {
        Some(raw) if !raw.trim().is_empty() => {
            let trimmed = raw.trim().replace('\\', "/");
            let clean = normalize_rel_path(trimmed.trim_matches('/').as_bytes(), true)?;
            if clean.is_empty() { None } else { Some(format!("{clean}/")) }
        }
        _ => None,
    };
    let mut allow_ci = HashSet::with_capacity(filter.extract_allowlist.len());
    for raw in &filter.extract_allowlist {
        let trimmed = raw.trim().replace('\\', "/");
        if trimmed.is_empty() {
            continue;
        }
        let clean = normalize_rel_path(trimmed.as_bytes(), false)?;
        allow_ci.insert(clean.to_ascii_lowercase());
    }
    Ok((norm_prefix, allow_ci))
}

fn filter_archive_entry_path(
    normalized: &str,
    is_dir: bool,
    strip_components: u32,
    norm_prefix: Option<&str>,
    allow_ci: &HashSet<String>,
) -> Result<Option<String>, TransferError> {
    let after_prefix = if let Some(prefix) = norm_prefix {
        if is_dir && normalized.eq_ignore_ascii_case(prefix.trim_end_matches('/')) {
            return Ok(None);
        }
        if normalized.len() <= prefix.len() || !normalized[..prefix.len()].eq_ignore_ascii_case(prefix) {
            return Ok(None);
        }
        normalized[prefix.len()..].to_owned()
    } else {
        normalized.to_owned()
    };

    let path = if strip_components > 0 {
        let parts: Vec<&str> = after_prefix.split('/').collect();
        let strip = strip_components as usize;
        if parts.len() <= strip {
            if is_dir {
                return Ok(None);
            }
            return Err(TransferError::ArchiveRejected {
                entry: after_prefix,
                reason: format!("path has fewer than {strip_components} components to strip"),
            });
        }
        parts[strip..].join("/")
    } else {
        after_prefix
    };

    if !allow_ci.is_empty() {
        if is_dir {
            return Ok(None);
        }
        if !allow_ci.contains(&path.to_ascii_lowercase()) {
            return Ok(None);
        }
    }
    Ok(Some(path))
}

fn extract_zip_safe(
    file: File,
    dest: &Path,
    limits: ExtractLimits,
    strip_components: u32,
    filter: &ArchiveExtractFilter,
    observer: &Arc<dyn TransferObserver>,
    cancel: &CancelToken,
) -> Result<crate::archive::ExtractSummary, TransferError> {
    let (norm_prefix, allow_ci) = build_allowlist_set(filter)?;
    let mut archive = zip::ZipArchive::new(file).map_err(|e| TransferError::ArchiveRejected {
        entry: "archive".to_owned(),
        reason: format!("invalid zip: {e}"),
    })?;
    let mut files = 0u64;
    let mut bytes = 0u64;
    let mut aux_entries = 0u64;
    let max_aux_entries = limits.max_files.saturating_mul(4).max(32);
    let mut since_report = 0u64;
    let mut seen_files_ci: HashSet<String> = HashSet::new();
    let mut seen_dirs_ci: HashSet<String> = HashSet::new();
    let mut buf = vec![0u8; COPY_BUF_LEN];

    for idx in 0..archive.len() {
        if cancel.is_cancelled() {
            return Err(TransferError::Cancelled);
        }
        let mut entry = archive.by_index(idx).map_err(|e| TransferError::ArchiveRejected {
            entry: format!("entry#{idx}"),
            reason: format!("zip read error: {e}"),
        })?;

        let raw_name = entry.name().map_err(|e| TransferError::ArchiveRejected {
            entry: format!("entry#{idx}"),
            reason: format!("invalid zip entry name: {e}"),
        })?;
        let raw_name_owned = raw_name.into_owned();
        if entry.is_symlink() {
            return Err(TransferError::ArchiveRejected {
                entry: raw_name_owned,
                reason: "symlinks are not allowed in zip archives".to_owned(),
            });
        }
        let is_dir = entry.is_dir();
        let normalized = normalize_rel_path(raw_name_owned.as_bytes(), is_dir)?;
        let Some(path) =
            filter_archive_entry_path(&normalized, is_dir, strip_components, norm_prefix.as_deref(), &allow_ci)?
        else {
            continue;
        };

        let path_ci = path.to_ascii_lowercase();
        if is_dir {
            aux_entries += 1;
            if aux_entries > max_aux_entries {
                return Err(TransferError::OverLimit {
                    reason: format!("zip archive exceeds max directory entries {max_aux_entries}"),
                });
            }
            if seen_files_ci.contains(&path_ci) {
                return Err(TransferError::ArchiveRejected {
                    entry: path,
                    reason: "directory collides with existing file".to_owned(),
                });
            }
            seen_dirs_ci.insert(path_ci);
            create_real_dirs_ci_no_symlinks(dest, &path)?;
            continue;
        }

        if seen_dirs_ci.contains(&path_ci) || !seen_files_ci.insert(path_ci.clone()) {
            return Err(TransferError::ArchiveRejected { entry: path, reason: "duplicate entry".to_owned() });
        }
        // Check ancestor prefixes for file-vs-directory case collisions.
        for (i, ch) in path_ci.char_indices() {
            if ch == '/' {
                let ancestor = &path_ci[..i];
                if seen_files_ci.contains(ancestor) {
                    return Err(TransferError::ArchiveRejected {
                        entry: path,
                        reason: "path collides with existing file".to_owned(),
                    });
                }
                seen_dirs_ci.insert(ancestor.to_owned());
            }
        }

        files += 1;
        if files > limits.max_files {
            return Err(TransferError::OverLimit {
                reason: format!("zip archive exceeds max_files {}", limits.max_files),
            });
        }

        let target_path = match path.rsplit_once('/') {
            Some((parent_rel, leaf)) => create_real_dirs_ci_no_symlinks(dest, parent_rel)?.join(leaf),
            None => dest.join(&path),
        };
        let executable = entry.unix_mode().is_some_and(|m| m & 0o111 != 0);
        let mut out = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(if executable { 0o700 } else { 0o600 })
            .open(&target_path)
            .map_err(|e| match e.kind() {
                io::ErrorKind::AlreadyExists => {
                    TransferError::ArchiveRejected { entry: path.clone(), reason: "duplicate entry".to_owned() }
                }
                _ => TransferError::from(e),
            })?;

        loop {
            if cancel.is_cancelled() {
                return Err(TransferError::Cancelled);
            }
            let n =
                entry.read(&mut buf).map_err(|e| TransferError::DecompressFailed { reason: format!("{path}: {e}") })?;
            if n == 0 {
                break;
            }
            bytes = bytes.saturating_add(n as u64);
            if bytes > limits.max_bytes {
                return Err(TransferError::OverLimit {
                    reason: format!("zip archive exceeds max_extracted_bytes {}", limits.max_bytes),
                });
            }
            out.write_all(&buf[..n])?;
            since_report += n as u64;
            if since_report >= REPORT_EVERY {
                since_report = 0;
                observer.on_progress(TransferProgress {
                    phase: TransferPhase::Extracting,
                    bytes_done: bytes,
                    bytes_total: limits.max_bytes,
                    pieces_done: 0,
                    pieces_total: 1,
                    files_done: files,
                    files_total: limits.max_files,
                });
            }
        }
    }

    Ok(crate::archive::ExtractSummary { files, bytes })
}

const SEVEN_Z_MAX_DICT_MEMORY_KB: usize = 256 * 1024; // 256 MiB ceiling against 7z dict OOM bombs

struct CancellableFile<'a> {
    inner: File,
    cancel: &'a CancelToken,
}

impl Read for CancellableFile<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.cancel.is_cancelled() {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
        }
        self.inner.read(buf)
    }
}

impl Seek for CancellableFile<'_> {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        if self.cancel.is_cancelled() {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "cancelled"));
        }
        self.inner.seek(pos)
    }
}

fn extract_7z_safe(
    file: File,
    dest: &Path,
    limits: ExtractLimits,
    strip_components: u32,
    filter: &ArchiveExtractFilter,
    observer: &Arc<dyn TransferObserver>,
    cancel: &CancelToken,
) -> Result<crate::archive::ExtractSummary, TransferError> {
    let (norm_prefix, allow_ci) = build_allowlist_set(filter)?;
    let cancel_file = CancellableFile { inner: file, cancel };
    let mut reader = sevenz_rust2::ArchiveReader::new_with_memory_limit(
        cancel_file,
        sevenz_rust2::Password::empty(),
        SEVEN_Z_MAX_DICT_MEMORY_KB,
    )
    .map_err(|e| {
        if cancel.is_cancelled() {
            TransferError::Cancelled
        } else {
            TransferError::ArchiveRejected { entry: "archive".to_owned(), reason: format!("invalid 7z: {e}") }
        }
    })?;

    let max_archive_entries = limits.max_files.saturating_mul(4).max(1_024);
    let total_entries = reader.archive().files.len() as u64;
    if total_entries > max_archive_entries {
        return Err(TransferError::OverLimit {
            reason: format!("7z archive contains {total_entries} entries, exceeding ceiling {max_archive_entries}"),
        });
    }
    let max_total_unpack_bytes = limits.max_bytes.saturating_mul(4).max(1024 * 1024 * 1024);
    let declared_total_bytes = reader.archive().files.iter().fold(0u64, |acc, f| acc.saturating_add(f.size));
    if declared_total_bytes > max_total_unpack_bytes {
        return Err(TransferError::OverLimit {
            reason: format!(
                "7z archive declares {declared_total_bytes} unpacked bytes, exceeding ceiling {max_total_unpack_bytes}"
            ),
        });
    }

    let mut files = 0u64;
    let mut bytes = 0u64;
    let mut skipped_bytes = 0u64;
    let mut aux_entries = 0u64;
    let max_aux_entries = limits.max_files.saturating_mul(4).max(32);
    let mut since_report = 0u64;
    let mut seen_files_ci: HashSet<String> = HashSet::new();
    let mut seen_dirs_ci: HashSet<String> = HashSet::new();
    let mut buf = vec![0u8; COPY_BUF_LEN];
    let mut abort_err: Option<TransferError> = None;

    let res = reader.for_each_entries_with_decision(|entry, data_reader| {
        if cancel.is_cancelled() {
            abort_err = Some(TransferError::Cancelled);
            return Ok(sevenz_rust2::EntryDecision::Stop);
        }
        if entry.is_anti_item() {
            return Ok(sevenz_rust2::EntryDecision::Continue);
        }
        let unix_mode = entry.windows_attributes >> 16;
        let is_win_reparse = (entry.windows_attributes & 0x0400) != 0;
        let is_unix_symlink = (unix_mode & 0o170000) == 0o120000;
        if is_win_reparse || is_unix_symlink {
            abort_err = Some(TransferError::ArchiveRejected {
                entry: entry.name.clone(),
                reason: "symlinks are not allowed in 7z archives".to_owned(),
            });
            return Ok(sevenz_rust2::EntryDecision::Stop);
        }

        let is_dir = entry.is_directory();
        let raw_norm = entry.name.replace('\\', "/");
        let normalized = match normalize_rel_path(raw_norm.as_bytes(), is_dir) {
            Ok(p) => p,
            Err(e) => {
                abort_err = Some(TransferError::from(e));
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
        };
        let path =
            match filter_archive_entry_path(&normalized, is_dir, strip_components, norm_prefix.as_deref(), &allow_ci) {
                Ok(Some(p)) => p,
                Ok(None) => {
                    skipped_bytes = skipped_bytes.saturating_add(entry.size);
                    if bytes.saturating_add(skipped_bytes) > max_total_unpack_bytes {
                        abort_err = Some(TransferError::OverLimit {
                            reason: format!(
                                "7z solid-block skipped bytes exceed total unpack ceiling {max_total_unpack_bytes}"
                            ),
                        });
                        return Ok(sevenz_rust2::EntryDecision::Stop);
                    }
                    return Ok(sevenz_rust2::EntryDecision::Continue);
                }
                Err(e) => {
                    abort_err = Some(e);
                    return Ok(sevenz_rust2::EntryDecision::Stop);
                }
            };

        let path_ci = path.to_ascii_lowercase();
        if is_dir {
            aux_entries += 1;
            if aux_entries > max_aux_entries {
                abort_err = Some(TransferError::OverLimit {
                    reason: format!("7z archive exceeds max directory entries {max_aux_entries}"),
                });
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
            if seen_files_ci.contains(&path_ci) {
                abort_err = Some(TransferError::ArchiveRejected {
                    entry: path,
                    reason: "directory collides with existing file".to_owned(),
                });
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
            seen_dirs_ci.insert(path_ci);
            if let Err(e) = create_real_dirs_ci_no_symlinks(dest, &path) {
                abort_err = Some(TransferError::from(e));
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
            return Ok(sevenz_rust2::EntryDecision::Continue);
        }

        if seen_dirs_ci.contains(&path_ci) || !seen_files_ci.insert(path_ci.clone()) {
            abort_err = Some(TransferError::ArchiveRejected { entry: path, reason: "duplicate entry".to_owned() });
            return Ok(sevenz_rust2::EntryDecision::Stop);
        }
        for (i, ch) in path_ci.char_indices() {
            if ch == '/' {
                let ancestor = &path_ci[..i];
                if seen_files_ci.contains(ancestor) {
                    abort_err = Some(TransferError::ArchiveRejected {
                        entry: path,
                        reason: "path collides with existing file".to_owned(),
                    });
                    return Ok(sevenz_rust2::EntryDecision::Stop);
                }
                seen_dirs_ci.insert(ancestor.to_owned());
            }
        }

        files += 1;
        if files > limits.max_files {
            abort_err =
                Some(TransferError::OverLimit { reason: format!("7z archive exceeds max_files {}", limits.max_files) });
            return Ok(sevenz_rust2::EntryDecision::Stop);
        }

        let target_path = match path.rsplit_once('/') {
            Some((parent_rel, leaf)) => match create_real_dirs_ci_no_symlinks(dest, parent_rel) {
                Ok(dir) => dir.join(leaf),
                Err(e) => {
                    abort_err = Some(TransferError::from(e));
                    return Ok(sevenz_rust2::EntryDecision::Stop);
                }
            },
            None => dest.join(&path),
        };
        let executable = (unix_mode & 0o111) != 0 || path_ci.ends_with(".exe");
        let mut out = match OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(if executable { 0o700 } else { 0o600 })
            .open(&target_path)
        {
            Ok(f) => f,
            Err(e) => {
                abort_err = Some(match e.kind() {
                    io::ErrorKind::AlreadyExists => {
                        TransferError::ArchiveRejected { entry: path.clone(), reason: "duplicate entry".to_owned() }
                    }
                    _ => TransferError::from(e),
                });
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
        };

        loop {
            if cancel.is_cancelled() {
                abort_err = Some(TransferError::Cancelled);
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
            let n = match data_reader.read(&mut buf) {
                Ok(n) => n,
                Err(e) => {
                    abort_err = Some(TransferError::DecompressFailed { reason: format!("{path}: {e}") });
                    return Ok(sevenz_rust2::EntryDecision::Stop);
                }
            };
            if n == 0 {
                break;
            }
            bytes = bytes.saturating_add(n as u64);
            if bytes > limits.max_bytes {
                abort_err = Some(TransferError::OverLimit {
                    reason: format!("7z archive exceeds max_extracted_bytes {}", limits.max_bytes),
                });
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
            if let Err(e) = out.write_all(&buf[..n]) {
                abort_err = Some(TransferError::from(e));
                return Ok(sevenz_rust2::EntryDecision::Stop);
            }
            since_report += n as u64;
            if since_report >= REPORT_EVERY {
                since_report = 0;
                observer.on_progress(TransferProgress {
                    phase: TransferPhase::Extracting,
                    bytes_done: bytes,
                    bytes_total: limits.max_bytes,
                    pieces_done: 0,
                    pieces_total: 1,
                    files_done: files,
                    files_total: limits.max_files,
                });
            }
        }
        Ok(sevenz_rust2::EntryDecision::Continue)
    });

    if let Some(err) = abort_err {
        return Err(err);
    }
    res.map_err(|e| TransferError::DecompressFailed { reason: format!("7z extract: {e}") })?;
    Ok(crate::archive::ExtractSummary { files, bytes })
}

fn commit_single_file(part: &Path, dest: &Path) -> Result<(), TransferError> {
    if fs::rename(part, dest).is_ok() {
        return Ok(());
    }
    let parent = dest.parent().unwrap_or_else(|| Path::new("."));
    let seq = ARCHIVE_STAGE_SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp = parent.join(format!(
        ".{}.tmp-{}-{seq}",
        dest.file_name().and_then(|s| s.to_str()).unwrap_or("file"),
        std::process::id()
    ));
    let copy_res = (|| -> io::Result<()> {
        let mut src = File::open(part)?;
        let mut dst = OpenOptions::new().write(true).create(true).truncate(true).open(&tmp)?;
        io::copy(&mut src, &mut dst)?;
        dst.sync_data()?;
        fs::rename(&tmp, dest)?;
        Ok(())
    })();
    if let Err(e) = copy_res {
        let _ = fs::remove_file(&tmp);
        return Err(TransferError::from(e));
    }
    let _ = fs::remove_file(part);
    Ok(())
}

/// Commits `staging` into `dest`.
/// - If `dest` does not exist, atomically renames `staging` -> `dest`.
/// - If `dest` is a symlink (including a dangling symlink!), rejects to prevent symlink redirection.
/// - If `dest` is an already-existing directory (empty OR non-empty, e.g. an Android ext4 `chattr +F`
///   casefolded game root across initial installs, updates, and repairs), preserves `dest`'s exact
///   inode by swapping top-level entries inside it with `.prev-archive-*` rollback on failure.
/// - Otherwise (e.g. a stray regular file at `dest`), swaps `dest` -> `.prev-archive-*`, moves
///   `staging` -> `dest`, and deletes the backup.
fn commit_dir(staging: &Path, dest: &Path) -> Result<(), TransferError> {
    let parent = dest.parent().unwrap_or_else(|| Path::new("."));
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    let seq = ARCHIVE_STAGE_SEQ.fetch_add(1, Ordering::Relaxed);
    let backup = parent.join(format!(".prev-archive-{}-{stamp}-{seq}", std::process::id()));

    match fs::symlink_metadata(dest) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            fs::rename(staging, dest)?;
            return Ok(());
        }
        Err(e) => return Err(TransferError::from(e)),
        Ok(meta) => {
            if meta.file_type().is_symlink() {
                return Err(TransferError::ArchiveRejected {
                    entry: dest.to_string_lossy().into_owned(),
                    reason: "destination path is a symlink".to_owned(),
                });
            }
            if meta.is_dir() {
                let existing: Vec<std::ffi::OsString> =
                    fs::read_dir(dest)?.collect::<io::Result<Vec<_>>>()?.into_iter().map(|e| e.file_name()).collect();
                let mut moved_out: Vec<std::ffi::OsString> = Vec::with_capacity(existing.len());
                if !existing.is_empty() {
                    fs::DirBuilder::new().mode(0o700).create(&backup)?;
                    for name in &existing {
                        if let Err(err) = fs::rename(dest.join(name), backup.join(name)) {
                            for prev in moved_out.into_iter().rev() {
                                let _ = fs::rename(backup.join(&prev), dest.join(&prev));
                            }
                            let _ = remove_tree_best_effort(&backup);
                            return Err(TransferError::from(err));
                        }
                        moved_out.push(name.clone());
                    }
                }
                let incoming: Vec<std::ffi::OsString> = fs::read_dir(staging)?
                    .collect::<io::Result<Vec<_>>>()?
                    .into_iter()
                    .map(|e| e.file_name())
                    .collect();
                let mut moved_in: Vec<std::ffi::OsString> = Vec::with_capacity(incoming.len());
                for name in &incoming {
                    if let Err(err) = fs::rename(staging.join(name), dest.join(name)) {
                        for added in moved_in.into_iter().rev() {
                            let _ = fs::rename(dest.join(&added), staging.join(&added));
                        }
                        for prev in moved_out.into_iter().rev() {
                            let _ = fs::rename(backup.join(&prev), dest.join(&prev));
                        }
                        if backup.exists() {
                            let _ = remove_tree_best_effort(&backup);
                        }
                        return Err(TransferError::from(err));
                    }
                    moved_in.push(name.clone());
                }
                let _ = fs::remove_dir(staging);
                if !moved_out.is_empty() {
                    let _ = remove_tree_best_effort(&backup);
                }
                return Ok(());
            }
        }
    }

    fs::rename(dest, &backup)?;
    match fs::rename(staging, dest) {
        Ok(()) => {
            let _ = remove_tree_best_effort(&backup);
            Ok(())
        }
        Err(e) => {
            let _ = fs::rename(&backup, dest);
            Err(TransferError::from(e))
        }
    }
}
