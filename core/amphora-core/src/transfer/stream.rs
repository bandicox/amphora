//! Single-file resumable streaming downloader backed by a host [`ByteFetcher`].
//!
//! Replaces duplicated HTTP 206 `Content-Range` parsing, written-byte ceilings,
//! retry/backoff, source failover, and rate limiting across Android (`Downloader.kt`)
//! and macOS (`ResumableDownloader.swift`).

use std::fs;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

use crate::archive::CancelToken;
use crate::transfer::model::{
    ByteFetcher, ByteRange, FetchRequest, FileDownloadSpec, RateLimiter, TransferError, TransferObserver,
    TransferPhase, TransferProgress, TransferSource, TransferStreamSink, build_request_url, check_disk_space,
    interruptible_sleep,
};

const MAX_AUTH_REFRESHES_PER_SOURCE: u32 = 2;
pub(crate) const THROTTLE_MAX_ATTEMPTS: u32 = 24;
pub(crate) const THROTTLE_MAX_WINDOW: Duration = Duration::from_secs(95);
pub(crate) const MAX_RETRY_AFTER_SECS: u32 = 30;

/// Downloads a single file into `spec.part_path` with HTTP Range resume, strict
/// 206 `Content-Range` & written-byte ceiling enforcement, multi-source failover,
/// optional `403` credential refresh, optional rate limiting, and instant cancel.
///
/// Returns the final byte count on disk. Valid `.part` bytes are preserved on
/// cancellation so the next call resumes cleanly.
#[uniffi::export]
pub fn download_file(
    spec: FileDownloadSpec,
    fetcher: Box<dyn ByteFetcher>,
    observer: Box<dyn TransferObserver>,
    cancel: Arc<CancelToken>,
) -> Result<u64, TransferError> {
    let obs: Arc<dyn TransferObserver> = Arc::from(observer);
    download_file_with_arc(&spec, fetcher.as_ref(), &obs, &cancel)
}

pub(crate) fn download_file_with_arc(
    spec: &FileDownloadSpec,
    fetcher: &dyn ByteFetcher,
    observer: &Arc<dyn TransferObserver>,
    cancel: &Arc<CancelToken>,
) -> Result<u64, TransferError> {
    if spec.sources.is_empty() {
        return Err(TransferError::InvalidSpec { reason: "at least one TransferSource is required".to_owned() });
    }
    let expected = if spec.expected_size > 0 { Some(spec.expected_size) } else { None };
    let ceiling = match (expected, spec.max_download_bytes) {
        (Some(exp), 0) => exp,
        (Some(exp), max_b) => exp.min(max_b),
        (None, 0) => {
            return Err(TransferError::InvalidSpec {
                reason: "either expected_size or max_download_bytes must be > 0".to_owned(),
            });
        }
        (None, max_b) => max_b,
    };

    let part_path = PathBuf::from(&spec.part_path);
    if let Some(parent) = part_path.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)?;
    }

    let existing_len = part_file_len(&part_path);
    if let Some(exp) = expected {
        if existing_len == exp {
            observer.on_progress(TransferProgress {
                phase: TransferPhase::Downloading,
                bytes_done: exp,
                bytes_total: exp,
                pieces_done: 1,
                pieces_total: 1,
                files_done: 0,
                files_total: 1,
            });
            return Ok(exp);
        }
        let remaining = if existing_len < exp { exp - existing_len } else { exp };
        check_disk_space(remaining, &spec.limits)?;
    } else {
        check_disk_space(ceiling, &spec.limits)?;
    }

    let mut sources = order_sources(&spec.sources);
    for src in &sources {
        let _ = build_request_url(&src.base_url, &spec.url_path, &src.url_query)?;
    }

    let max_attempts = spec.limits.max_attempts.max(1);
    let rate_limiter = RateLimiter::new(spec.limits.max_bytes_per_sec);
    let mut source_idx: usize = 0;
    let mut auth_refreshes = vec![0u32; sources.len()];
    let mut attempt: u32 = 0;
    let mut throttle_attempts: u32 = 0;
    let mut first_throttle_at: Option<Instant> = None;

    loop {
        if cancel.is_cancelled() {
            return Err(TransferError::Cancelled);
        }
        let current_len = part_file_len(&part_path);
        if let Some(exp) = expected {
            if current_len == exp {
                observer.on_progress(TransferProgress {
                    phase: TransferPhase::Downloading,
                    bytes_done: exp,
                    bytes_total: exp,
                    pieces_done: 1,
                    pieces_total: 1,
                    files_done: 0,
                    files_total: 1,
                });
                return Ok(exp);
            }
            if current_len > exp {
                let _ = fs::remove_file(&part_path);
            }
        } else if current_len > ceiling {
            let _ = fs::remove_file(&part_path);
        }

        let offset = part_file_len(&part_path);
        let source = &sources[source_idx];
        let url = build_request_url(&source.base_url, &spec.url_path, &source.url_query)?;
        let req = FetchRequest {
            url,
            headers: source.headers.clone(),
            range: if offset > 0 { Some(ByteRange { start: offset, end_inclusive: None }) } else { None },
            allowed_domains: None,
            allow_loopback_test: false,
        };

        let bytes_total = expected.unwrap_or(0);
        let obs_clone = Arc::clone(observer);
        let sink = TransferStreamSink::for_part_file(
            part_path.clone(),
            offset,
            expected,
            ceiling,
            Arc::clone(cancel),
            rate_limiter.clone(),
            Some(Arc::new(move |done| {
                obs_clone.on_progress(TransferProgress {
                    phase: TransferPhase::Downloading,
                    bytes_done: done,
                    bytes_total,
                    pieces_done: 0,
                    pieces_total: 1,
                    files_done: 0,
                    files_total: 1,
                });
            })),
        );

        let fetch_res = fetcher.fetch(req, Arc::clone(&sink), Arc::clone(cancel));
        match sink.finish_part_file(fetch_res) {
            Ok(written) => {
                observer.on_progress(TransferProgress {
                    phase: TransferPhase::Downloading,
                    bytes_done: written,
                    bytes_total: expected.unwrap_or(written),
                    pieces_done: 1,
                    pieces_total: 1,
                    files_done: 0,
                    files_total: 1,
                });
                return Ok(written);
            }
            Err(TransferError::Cancelled) => return Err(TransferError::Cancelled),
            Err(err) => {
                if let TransferError::HttpStatus { status: 401 | 403, .. } = &err {
                    if auth_refreshes[source_idx] < MAX_AUTH_REFRESHES_PER_SOURCE {
                        let source_id = sources[source_idx].id.clone();
                        if let Some(updated) = observer.on_source_auth_expired(source_id) {
                            let _ = build_request_url(&updated.base_url, &spec.url_path, &updated.url_query)?;
                            sources[source_idx] = updated;
                            auth_refreshes[source_idx] += 1;
                            continue;
                        }
                    }
                    if sources.len() > 1 && attempt + 1 < max_attempts {
                        source_idx = (source_idx + 1) % sources.len();
                        attempt += 1;
                        continue;
                    }
                    return Err(err);
                }

                // Dedicated cold-chunk / rate-limit retry window (429 / 503, Stage E1 T-3).
                if let TransferError::HttpStatus { status: 429 | 503, retry_after_secs, .. } = &err
                    && max_attempts > 1
                {
                    let started = *first_throttle_at.get_or_insert_with(Instant::now);
                    throttle_attempts += 1;
                    if throttle_attempts < THROTTLE_MAX_ATTEMPTS && started.elapsed() < THROTTLE_MAX_WINDOW {
                        if sources.len() > 1 {
                            source_idx = (source_idx + 1) % sources.len();
                        }
                        let backoff = match retry_after_secs {
                            Some(sec) => Duration::from_secs(u64::from((*sec).clamp(1, MAX_RETRY_AFTER_SECS))),
                            None => compute_backoff(
                                spec.limits.base_backoff_ms,
                                spec.limits.max_backoff_ms,
                                throttle_attempts - 1,
                            ),
                        };
                        interruptible_sleep(backoff, cancel)?;
                        continue;
                    }
                    return Err(err);
                }

                let retryable = match &err {
                    TransferError::InvalidSpec { .. }
                    | TransferError::SizeOverflow { .. }
                    | TransferError::InsufficientSpace { .. }
                    | TransferError::OverLimit { .. }
                    | TransferError::Cancelled => false,
                    TransferError::HttpStatus { status, retryable, .. } => {
                        if *status == 416 {
                            let _ = fs::remove_file(&part_path);
                            true
                        } else if *retryable {
                            true
                        } else {
                            sources.len() > 1
                        }
                    }
                    TransferError::InvalidContentRange { .. }
                    | TransferError::UnexpectedPartialContent
                    | TransferError::IncompleteTransfer { .. }
                    | TransferError::Io { .. } => true,
                    _ => false,
                };

                if !retryable {
                    return Err(err);
                }

                attempt += 1;
                if attempt >= max_attempts {
                    return Err(err);
                }
                if sources.len() > 1 {
                    source_idx = (source_idx + 1) % sources.len();
                }
                let backoff = compute_backoff(spec.limits.base_backoff_ms, spec.limits.max_backoff_ms, attempt - 1);
                interruptible_sleep(backoff, cancel)?;
            }
        }
    }
}

pub(crate) fn order_sources(sources: &[TransferSource]) -> Vec<TransferSource> {
    let mut ordered = sources.to_vec();
    ordered.sort_by_key(|a| std::cmp::Reverse(a.weight));
    ordered
}

pub(crate) fn compute_backoff(base_ms: u64, max_ms: u64, retry_idx: u32) -> Duration {
    if base_ms == 0 {
        return Duration::ZERO;
    }
    let shift = retry_idx.min(16);
    let raw = base_ms.saturating_mul(1u64 << shift);
    let capped = if max_ms > 0 { raw.min(max_ms) } else { raw };
    Duration::from_millis(capped)
}

fn part_file_len(path: &PathBuf) -> u64 {
    fs::metadata(path).map(|m| if m.is_file() { m.len() } else { 0 }).unwrap_or(0)
}
