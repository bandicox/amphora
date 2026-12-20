//! Shared UniFFI types, sink abstraction, HTTP Range validation, rate limiter,
//! and interruptible sleep helpers for the transfer subsystem.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Seek, SeekFrom, Write};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::archive::CancelToken;

/// Maximum single decoded chunk size (64 MiB), guarding against malformed OOM frames.
pub const MAX_UNCOMPRESSED_PIECE_BYTES: usize = 64 * 1024 * 1024;
/// Maximum raw wire bytes accepted into an in-memory piece buffer (72 MiB).
pub const MAX_WIRE_PIECE_BYTES: usize = 72 * 1024 * 1024;
const CANCEL_POLL_SLICE: Duration = Duration::from_millis(50);

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum TransferError {
    #[error("invalid transfer spec: {reason}")]
    InvalidSpec { reason: String },
    #[error("HTTP {status}")]
    HttpStatus { status: u16, retryable: bool, auth_expired: bool, retry_after_secs: Option<u32> },
    #[error("invalid HTTP 206 Content-Range: {detail}")]
    InvalidContentRange { detail: String },
    #[error("unexpected HTTP 206 without Range request")]
    UnexpectedPartialContent,
    #[error("download exceeded expected size ({actual} > {expected} bytes)")]
    SizeOverflow { expected: u64, actual: u64 },
    #[error("incomplete transfer ({actual} of {expected} bytes)")]
    IncompleteTransfer { expected: u64, actual: u64 },
    #[error("insufficient disk space (need {needed} B, available {available} B)")]
    InsufficientSpace { needed: u64, available: u64 },
    #[error("decryption failed: {reason}")]
    DecryptFailed { reason: String },
    #[error("decompression failed: {reason}")]
    DecompressFailed { reason: String },
    #[error("{algorithm} checksum mismatch: expected {expected}, got {actual}")]
    ChecksumMismatch { algorithm: String, expected: String, actual: String },
    #[error("{entry}: {reason}")]
    ArchiveRejected { entry: String, reason: String },
    #[error("transfer exceeded limit: {reason}")]
    OverLimit { reason: String },
    #[error("all download sources exhausted: {reason}")]
    SourceExhausted { reason: String },
    #[error("cancelled")]
    Cancelled,
    #[error("{reason}")]
    Io { reason: String },
}

impl From<io::Error> for TransferError {
    fn from(e: io::Error) -> Self {
        Self::Io { reason: e.to_string() }
    }
}

impl From<crate::archive::ArchiveError> for TransferError {
    fn from(e: crate::archive::ArchiveError) -> Self {
        use crate::archive::ArchiveError;
        match e {
            ArchiveError::SizeMismatch { expected, actual } => Self::IncompleteTransfer { expected, actual },
            ArchiveError::DigestMismatch { expected, actual } => {
                Self::ChecksumMismatch { algorithm: "sha256".to_owned(), expected, actual }
            }
            ArchiveError::Rejected { entry, reason } => Self::ArchiveRejected { entry, reason },
            ArchiveError::OverLimit => {
                Self::OverLimit { reason: "archive exceeds configured file or byte limits".to_owned() }
            }
            ArchiveError::Cancelled => Self::Cancelled,
            ArchiveError::Io { reason } => Self::Io { reason },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HeaderPair {
    pub name: String,
    pub value: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ByteRange {
    pub start: u64,
    /// When `None`, requests an open-ended suffix `bytes=<start>-`.
    pub end_inclusive: Option<u64>,
}

impl ByteRange {
    pub fn to_http_header(self) -> String {
        match self.end_inclusive {
            Some(end) => format!("bytes={}-{end}", self.start),
            None => format!("bytes={}-", self.start),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TransferSource {
    pub id: String,
    pub base_url: String,
    /// Optional query string suffix appended to every request URL (e.g. CDN auth token
    /// `token=abc` or `?token=abc`); empty when unused (Stage E1 T-4).
    pub url_query: String,
    pub headers: Vec<HeaderPair>,
    pub weight: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TransferLimits {
    /// Advisory worker concurrency (used by chunked job helpers; core never spawns threads).
    pub max_concurrency: u32,
    pub max_attempts: u32,
    pub base_backoff_ms: u64,
    pub max_backoff_ms: u64,
    /// Optional throughput ceiling in bytes/sec (0 = unlimited).
    pub max_bytes_per_sec: u64,
    /// Optional headroom required in addition to expected bytes (0 = no extra headroom).
    pub min_free_bytes: u64,
    /// Optional host-reported available storage bytes for pre-flight space checks.
    pub available_bytes: Option<u64>,
}

impl Default for TransferLimits {
    fn default() -> Self {
        Self {
            max_concurrency: 1,
            max_attempts: 5,
            base_backoff_ms: 500,
            max_backoff_ms: 8_000,
            max_bytes_per_sec: 0,
            min_free_bytes: 0,
            available_bytes: None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DigestAlgorithm {
    Sha1,
    Sha256,
    Md5,
    Crc32,
    Adler32,
}

impl DigestAlgorithm {
    pub fn slug(self) -> &'static str {
        match self {
            Self::Sha1 => "sha1",
            Self::Sha256 => "sha256",
            Self::Md5 => "md5",
            Self::Crc32 => "crc32",
            Self::Adler32 => "adler32",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PieceCheck {
    pub algorithm: DigestAlgorithm,
    /// Lowercase hex digest (40 hex for SHA-1, 64 for SHA-256, 32 for MD5, 8 big-endian hex for CRC32/Adler32).
    pub expected_hex: String,
    /// Initial seed for `Adler32` (0 for SteamPipe, 1 for RFC 1950); ignored by other algorithms.
    pub seed: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum PieceDecrypt {
    None,
    /// First 16 bytes decrypted with AES-256-ECB as the IV; remainder decrypted with AES-256-CBC (PKCS#7).
    Aes256EcbIvCbc {
        key: Vec<u8>,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PieceContainer {
    Raw,
    /// Inspects decrypted prefix magic: `VSZa` (VZstd), `VZ` (VZip), `PK\x03\x04` (single-entry ZIP), else raw.
    AutoValve,
    ValveVzip,
    ValveVzstd,
    ZipSingle,
    Zlib,
    Zstd,
    Lzma,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PieceSpec {
    pub url_path: String,
    pub range: Option<ByteRange>,
    pub file_offset: u64,
    /// Expected wire size (0 = unspecified up to `MAX_WIRE_PIECE_BYTES`).
    pub wire_len: u32,
    /// Expected decoded plain size (exact match enforced when > 0, or 0 for empty piece).
    pub plain_len: u32,
    pub decrypt: PieceDecrypt,
    pub container: PieceContainer,
    pub checks: Vec<PieceCheck>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FileItemSpec {
    pub rel_path: String,
    pub size: u64,
    pub whole_check: Option<PieceCheck>,
    pub executable: bool,
    pub pieces: Vec<PieceSpec>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TransferJobSpec {
    pub op_id: String,
    pub dest_dir: String,
    pub state_dir: String,
    pub sources: Vec<TransferSource>,
    pub files: Vec<FileItemSpec>,
    pub limits: TransferLimits,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ArchiveFormat {
    SingleFile,
    Zip,
    TarXz,
    TarGz,
    TarZst,
    SevenZ,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ArchiveJobSpec {
    pub op_id: String,
    pub sources: Vec<TransferSource>,
    pub url_path: String,
    pub part_path: String,
    pub dest_dir: String,
    /// Pinned download byte length (0 when unknown, bounded by `max_download_bytes`).
    pub expected_size: u64,
    /// Absolute ceiling on downloaded bytes even when `expected_size == 0`.
    pub max_download_bytes: u64,
    pub digest: Option<PieceCheck>,
    pub format: ArchiveFormat,
    pub strip_components: u32,
    pub max_files: u64,
    pub max_extracted_bytes: u64,
    pub allow_symlinks: bool,
    pub limits: TransferLimits,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FileDownloadSpec {
    pub sources: Vec<TransferSource>,
    pub url_path: String,
    pub part_path: String,
    /// Exact expected size (0 if unknown, bounded by `max_download_bytes`).
    pub expected_size: u64,
    /// Hard ceiling when `expected_size == 0` (if both are 0, defaults to `expected_size`).
    pub max_download_bytes: u64,
    pub limits: TransferLimits,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TransferPhase {
    Downloading,
    Verifying,
    Extracting,
    Committing,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct TransferProgress {
    pub phase: TransferPhase,
    pub bytes_done: u64,
    pub bytes_total: u64,
    pub pieces_done: u64,
    pub pieces_total: u64,
    pub files_done: u64,
    pub files_total: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct TransferSummary {
    pub files: u64,
    pub bytes: u64,
    pub pieces_reused: u64,
    pub pieces_downloaded: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FetchRequest {
    pub url: String,
    pub headers: Vec<HeaderPair>,
    pub range: Option<ByteRange>,
    /// Optional domain allowlist enforced by host redirect handlers on the initial URL
    /// and every 30x redirect hop (`None` = unrestricted first-party HTTPS; `Some(domains)`
    /// = plugin-scoped allowlist where loopback is allowed only if `allow_loopback_test`).
    pub allowed_domains: Option<Vec<String>>,
    pub allow_loopback_test: bool,
}

/// Host-implemented byte fetcher: opens a single HTTP request, reports status and
/// headers to `sink.on_response`, streams response bytes into `sink.write`, and
/// aborts promptly when `cancel` is triggered.
#[uniffi::export(callback_interface)]
pub trait ByteFetcher: Send + Sync {
    fn fetch(
        &self,
        request: FetchRequest,
        sink: Arc<TransferStreamSink>,
        cancel: Arc<CancelToken>,
    ) -> Result<(), TransferError>;
}

/// Host-implemented observer receiving progress on the calling worker thread and
/// optionally refreshing 403-expired download source credentials.
#[uniffi::export(callback_interface)]
pub trait TransferObserver: Send + Sync {
    fn on_progress(&self, progress: TransferProgress);
    fn on_source_auth_expired(&self, source_id: String) -> Option<TransferSource>;
}

/// Shared monotonic token-bucket rate limiter (bytes/sec) safe across concurrent workers.
pub(crate) struct RateLimiter {
    bytes_per_sec: u64,
    state: Mutex<RateState>,
}

struct RateState {
    tokens: f64,
    last: Instant,
}

impl RateLimiter {
    pub(crate) fn new(bytes_per_sec: u64) -> Option<Arc<Self>> {
        if bytes_per_sec == 0 {
            return None;
        }
        Some(Arc::new(Self {
            bytes_per_sec,
            state: Mutex::new(RateState { tokens: bytes_per_sec as f64, last: Instant::now() }),
        }))
    }

    pub(crate) fn acquire(&self, bytes: usize, cancel: &CancelToken) -> Result<(), TransferError> {
        if bytes == 0 {
            return Ok(());
        }
        let mut remaining = bytes as f64;
        let rate = self.bytes_per_sec as f64;
        // Allow up to 1s burst (min 64 KiB) so normal chunks flow smoothly without stalling.
        let capacity = rate.max(64.0 * 1024.0);
        loop {
            if cancel.is_cancelled() {
                return Err(TransferError::Cancelled);
            }
            let wait = {
                let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                let now = Instant::now();
                let elapsed = now.saturating_duration_since(st.last).as_secs_f64();
                st.last = now;
                st.tokens = (st.tokens + elapsed * rate).min(capacity);
                if st.tokens >= remaining {
                    st.tokens -= remaining;
                    None
                } else {
                    if st.tokens > 0.0 {
                        remaining -= st.tokens;
                        st.tokens = 0.0;
                    }
                    let secs = (remaining / rate).min(0.25);
                    Some(Duration::from_secs_f64(secs.max(0.005)))
                }
            };
            match wait {
                None => return Ok(()),
                Some(dur) => interruptible_sleep(dur, cancel)?,
            }
        }
    }
}

pub(crate) fn interruptible_sleep(duration: Duration, cancel: &CancelToken) -> Result<(), TransferError> {
    if duration.is_zero() {
        return if cancel.is_cancelled() { Err(TransferError::Cancelled) } else { Ok(()) };
    }
    let deadline = Instant::now() + duration;
    loop {
        if cancel.is_cancelled() {
            return Err(TransferError::Cancelled);
        }
        let now = Instant::now();
        if now >= deadline {
            return Ok(());
        }
        let slice = (deadline - now).min(CANCEL_POLL_SLICE);
        std::thread::sleep(slice);
    }
}

/// Validates and joins `source.base_url`, `url_path`, and optional `url_query` suffix.
pub(crate) fn build_request_url(base_url: &str, url_path: &str, url_query: &str) -> Result<String, TransferError> {
    let base = base_url.trim();
    let path = url_path.trim();
    let mut full = if base.is_empty() {
        path.to_owned()
    } else if path.is_empty() {
        base.to_owned()
    } else if path.starts_with("http://") || path.starts_with("https://") {
        return Err(TransferError::InvalidSpec {
            reason: "url_path must be relative when source.base_url is non-empty".to_owned(),
        });
    } else {
        format!("{}/{}", base.trim_end_matches('/'), path.trim_start_matches('/'))
    };
    let query = url_query.trim().trim_start_matches(['?', '&']);
    if !query.is_empty() {
        if query.bytes().any(|b| b <= 0x20 || b == 0x7F || b == b'#') {
            return Err(TransferError::InvalidSpec { reason: format!("invalid url_query suffix: '{url_query}'") });
        }
        let sep = if full.contains('?') { '&' } else { '?' };
        full.push(sep);
        full.push_str(query);
    }
    validate_transfer_url(&full)?;
    Ok(full)
}

pub(crate) fn validate_transfer_url(url: &str) -> Result<(), TransferError> {
    if url.is_empty() || url.bytes().any(|b| b <= 0x20 || b == 0x7F) {
        return Err(TransferError::InvalidSpec { reason: format!("invalid URL: '{url}'") });
    }
    if let Some(rest) = url.strip_prefix("https://") {
        let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
        if authority.is_empty() || authority.contains('@') {
            return Err(TransferError::InvalidSpec { reason: format!("invalid https authority in URL: '{url}'") });
        }
        return Ok(());
    }
    if let Some(rest) = url.strip_prefix("http://") {
        let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
        if authority.contains('@') {
            return Err(TransferError::InvalidSpec { reason: format!("userinfo not allowed in URL: '{url}'") });
        }
        let valid_loopback = ["127.0.0.1", "localhost", "[::1]"].iter().any(|host| {
            if let Some(tail) = authority.strip_prefix(host) {
                tail.is_empty()
                    || tail
                        .strip_prefix(':')
                        .is_some_and(|port| !port.is_empty() && port.bytes().all(|b| b.is_ascii_digit()))
            } else {
                false
            }
        });
        if valid_loopback {
            return Ok(());
        }
    }
    Err(TransferError::InvalidSpec {
        reason: format!("URL must use https:// (or loopback http:// for testing): '{url}'"),
    })
}

/// Strictly validates HTTP 206 `Content-Range: bytes <start>-<end>/<total|*>`.
pub(crate) fn validate_content_range(
    header: Option<&str>,
    requested: ByteRange,
    expected_total: Option<u64>,
) -> Result<(u64, u64), TransferError> {
    let raw = header
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| TransferError::InvalidContentRange { detail: "missing Content-Range on HTTP 206".to_owned() })?;
    let rest =
        raw.strip_prefix("bytes ").ok_or_else(|| TransferError::InvalidContentRange { detail: raw.to_owned() })?;
    let (range_part, total_part) =
        rest.split_once('/').ok_or_else(|| TransferError::InvalidContentRange { detail: raw.to_owned() })?;
    let (start_s, end_s) =
        range_part.split_once('-').ok_or_else(|| TransferError::InvalidContentRange { detail: raw.to_owned() })?;
    let start: u64 = start_s.parse().map_err(|_| TransferError::InvalidContentRange { detail: raw.to_owned() })?;
    let end: u64 = end_s.parse().map_err(|_| TransferError::InvalidContentRange { detail: raw.to_owned() })?;
    if start != requested.start {
        return Err(TransferError::InvalidContentRange {
            detail: format!("range start {start} != requested offset {}", requested.start),
        });
    }
    if end < start {
        return Err(TransferError::InvalidContentRange { detail: format!("range end {end} < start {start}") });
    }
    if let Some(req_end) = requested.end_inclusive
        && end != req_end
    {
        return Err(TransferError::InvalidContentRange {
            detail: format!("range end {end} != requested end {req_end}"),
        });
    }
    if total_part != "*" {
        let total: u64 =
            total_part.parse().map_err(|_| TransferError::InvalidContentRange { detail: raw.to_owned() })?;
        if end >= total {
            return Err(TransferError::InvalidContentRange { detail: format!("range end {end} >= total {total}") });
        }
        if let Some(exp) = expected_total
            && total != exp
        {
            return Err(TransferError::InvalidContentRange {
                detail: format!("range total {total} != expected {exp}"),
            });
        }
        if requested.end_inclusive.is_none()
            && let Some(exp) = expected_total
            && exp > 0
            && end != exp - 1
        {
            return Err(TransferError::InvalidContentRange {
                detail: format!("range end {end} != expected {}", exp - 1),
            });
        }
    } else if let Some(exp) = expected_total
        && end >= exp
    {
        return Err(TransferError::InvalidContentRange { detail: format!("range end {end} >= expected {exp}") });
    }
    Ok((start, end))
}

pub(crate) fn classify_http_status(status: u16, retry_after_secs: Option<u32>) -> TransferError {
    // Both 401 and 403 trigger CDN/token credential refresh (Stage E1 T-4).
    let auth_expired = status == 401 || status == 403;
    // 416 is handled explicitly by single-file resumable download (delete .part + retry from 0),
    // not as a generic retry on fixed-range chunk requests.
    let retryable = matches!(status, 408 | 429 | 500..=599);
    TransferError::HttpStatus { status, retryable, auth_expired, retry_after_secs }
}

pub(crate) fn check_disk_space(needed: u64, limits: &TransferLimits) -> Result<(), TransferError> {
    if let Some(avail) = limits.available_bytes {
        let required = needed.saturating_add(limits.min_free_bytes);
        if avail < required {
            return Err(TransferError::InsufficientSpace { needed: required, available: avail });
        }
    }
    Ok(())
}

type ProgressCallback = Arc<dyn Fn(u64) + Send + Sync>;

/// Destination backend for [`TransferStreamSink`].
pub(crate) enum SinkTarget {
    /// Resumable single-file download into `.part`.
    PartFile {
        path: PathBuf,
        requested_offset: u64,
        expected_size: Option<u64>,
        max_bytes: u64,
        file: Option<File>,
        on_progress: Option<ProgressCallback>,
    },
    /// Bounded in-memory piece download (for chunked `TransferJob`).
    Memory { requested_range: Option<ByteRange>, expected_len: Option<u64>, max_bytes: usize, buf: Vec<u8> },
}

struct SinkInner {
    target: SinkTarget,
    headers_seen: bool,
    written_total: u64,
    received_this_response: u64,
    expected_response_len: Option<u64>,
    delete_part_on_error: bool,
    recorded_error: Option<TransferError>,
}

/// Core-owned streaming sink passed to [`ByteFetcher::fetch`].
///
/// Enforces HTTP 200/206 `Content-Range`, `Content-Length`, written-byte ceilings,
/// optional rate limiting, and cooperative cancellation without requiring any
/// protocol or file logic in the host.
#[derive(uniffi::Object)]
pub struct TransferStreamSink {
    inner: Mutex<SinkInner>,
    cancel: Arc<CancelToken>,
    rate_limiter: Option<Arc<RateLimiter>>,
}

impl TransferStreamSink {
    pub(crate) fn for_part_file(
        path: PathBuf,
        requested_offset: u64,
        expected_size: Option<u64>,
        max_bytes: u64,
        cancel: Arc<CancelToken>,
        rate_limiter: Option<Arc<RateLimiter>>,
        on_progress: Option<ProgressCallback>,
    ) -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(SinkInner {
                target: SinkTarget::PartFile {
                    path,
                    requested_offset,
                    expected_size,
                    max_bytes,
                    file: None,
                    on_progress,
                },
                headers_seen: false,
                written_total: 0,
                received_this_response: 0,
                expected_response_len: None,
                delete_part_on_error: false,
                recorded_error: None,
            }),
            cancel,
            rate_limiter,
        })
    }

    pub(crate) fn for_memory_piece(
        requested_range: Option<ByteRange>,
        expected_len: Option<u64>,
        max_bytes: usize,
        cancel: Arc<CancelToken>,
        rate_limiter: Option<Arc<RateLimiter>>,
    ) -> Arc<Self> {
        let initial_cap = expected_len.map(|n| (n as usize).min(max_bytes).min(2 * 1024 * 1024)).unwrap_or(0);
        Arc::new(Self {
            inner: Mutex::new(SinkInner {
                target: SinkTarget::Memory {
                    requested_range,
                    expected_len,
                    max_bytes,
                    buf: Vec::with_capacity(initial_cap),
                },
                headers_seen: false,
                written_total: 0,
                received_this_response: 0,
                expected_response_len: None,
                delete_part_on_error: false,
                recorded_error: None,
            }),
            cancel,
            rate_limiter,
        })
    }

    /// Finalizes a part-file fetch after `ByteFetcher::fetch` returns, syncing data to
    /// disk, deleting corrupt `.part` files when flagged, and verifying expected size.
    pub(crate) fn finish_part_file(&self, fetch_res: Result<(), TransferError>) -> Result<u64, TransferError> {
        let mut st = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let (path, expected_size, delete_part, recorded, headers_seen, written_total, received_resp, expected_resp) = {
            let delete_part = st.delete_part_on_error;
            let recorded = st.recorded_error.clone();
            let headers_seen = st.headers_seen;
            let written_total = st.written_total;
            let received_resp = st.received_this_response;
            let expected_resp = st.expected_response_len;
            match &mut st.target {
                SinkTarget::PartFile { path, expected_size, file, .. } => {
                    if let Some(mut f) = file.take()
                        && !delete_part
                        && recorded.is_none()
                        && fetch_res.is_ok()
                    {
                        let _ = f.flush();
                        let _ = f.sync_data();
                    }
                    (
                        path.clone(),
                        *expected_size,
                        delete_part,
                        recorded,
                        headers_seen,
                        written_total,
                        received_resp,
                        expected_resp,
                    )
                }
                SinkTarget::Memory { .. } => {
                    return Err(TransferError::Io { reason: "wrong sink target".to_owned() });
                }
            }
        };
        drop(st);

        if delete_part {
            let _ = fs::remove_file(&path);
        }
        if let Some(err) = recorded {
            return Err(err);
        }
        if self.cancel.is_cancelled() {
            return Err(TransferError::Cancelled);
        }
        fetch_res?;
        if !headers_seen {
            return Err(TransferError::Io {
                reason: "ByteFetcher returned Ok without calling sink.on_response".to_owned(),
            });
        }
        if let Some(exp_resp) = expected_resp
            && received_resp != exp_resp
        {
            return Err(TransferError::IncompleteTransfer { expected: exp_resp, actual: received_resp });
        }
        if let Some(exp) = expected_size
            && written_total != exp
        {
            return Err(TransferError::IncompleteTransfer { expected: exp, actual: written_total });
        }
        Ok(written_total)
    }

    /// Finalizes an in-memory piece fetch and returns the buffered bytes.
    pub(crate) fn finish_memory_piece(&self, fetch_res: Result<(), TransferError>) -> Result<Vec<u8>, TransferError> {
        let mut st = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let recorded = st.recorded_error.clone();
        let headers_seen = st.headers_seen;
        let received_resp = st.received_this_response;
        let expected_resp = st.expected_response_len;
        let (expected_len, buf) = match &mut st.target {
            SinkTarget::Memory { expected_len, buf, .. } => (*expected_len, std::mem::take(buf)),
            SinkTarget::PartFile { .. } => {
                return Err(TransferError::Io { reason: "wrong sink target".to_owned() });
            }
        };
        drop(st);

        if let Some(err) = recorded {
            return Err(err);
        }
        if self.cancel.is_cancelled() {
            return Err(TransferError::Cancelled);
        }
        fetch_res?;
        if !headers_seen {
            return Err(TransferError::Io {
                reason: "ByteFetcher returned Ok without calling sink.on_response".to_owned(),
            });
        }
        if let Some(exp_resp) = expected_resp
            && received_resp != exp_resp
        {
            return Err(TransferError::IncompleteTransfer { expected: exp_resp, actual: received_resp });
        }
        if let Some(exp) = expected_len
            && buf.len() as u64 != exp
        {
            return Err(TransferError::IncompleteTransfer { expected: exp, actual: buf.len() as u64 });
        }
        Ok(buf)
    }
}

#[uniffi::export]
impl TransferStreamSink {
    pub fn on_response(
        &self,
        status: u16,
        content_length: Option<u64>,
        content_range: Option<String>,
        retry_after_secs: Option<u32>,
    ) -> Result<(), TransferError> {
        if self.cancel.is_cancelled() {
            return Err(TransferError::Cancelled);
        }
        let mut st = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if st.headers_seen {
            let err = TransferError::Io { reason: "sink.on_response called more than once".to_owned() };
            st.recorded_error = Some(err.clone());
            return Err(err);
        }

        let progress_init: Option<(ProgressCallback, u64)>;

        match &mut st.target {
            SinkTarget::PartFile { path, requested_offset, expected_size, max_bytes, file, on_progress } => {
                let req_off = *requested_offset;
                let exp = *expected_size;
                let ceiling = *max_bytes;
                let (append, resp_len) = match status {
                    206 => {
                        if req_off == 0 {
                            st.delete_part_on_error = true;
                            st.recorded_error = Some(TransferError::UnexpectedPartialContent);
                            return Err(TransferError::UnexpectedPartialContent);
                        }
                        let (cr_start, cr_end) = match validate_content_range(
                            content_range.as_deref(),
                            ByteRange { start: req_off, end_inclusive: None },
                            exp,
                        ) {
                            Ok(v) => v,
                            Err(err) => {
                                st.delete_part_on_error = true;
                                st.recorded_error = Some(err.clone());
                                return Err(err);
                            }
                        };
                        let range_len = cr_end.saturating_sub(cr_start).saturating_add(1);
                        let rem = ceiling.saturating_sub(req_off);
                        if range_len > rem {
                            let err = TransferError::SizeOverflow {
                                expected: ceiling,
                                actual: req_off.saturating_add(range_len),
                            };
                            st.delete_part_on_error = true;
                            st.recorded_error = Some(err.clone());
                            return Err(err);
                        }
                        if let Some(cl) = content_length {
                            if cl != range_len {
                                let err = TransferError::InvalidContentRange {
                                    detail: format!("HTTP 206 Content-Length {cl} != Content-Range span {range_len}"),
                                };
                                st.delete_part_on_error = true;
                                st.recorded_error = Some(err.clone());
                                return Err(err);
                            }
                            if let Some(exp_total) = exp
                                && req_off.saturating_add(cl) != exp_total
                            {
                                let err = TransferError::InvalidContentRange {
                                    detail: format!(
                                        "HTTP 206 Content-Length {cl} + offset {req_off} != expected {exp_total}"
                                    ),
                                };
                                st.delete_part_on_error = true;
                                st.recorded_error = Some(err.clone());
                                return Err(err);
                            }
                        }
                        (true, Some(range_len))
                    }
                    200 => {
                        if let Some(cl) = content_length {
                            if let Some(exp_total) = exp {
                                if cl != exp_total {
                                    let err = if cl > exp_total {
                                        TransferError::SizeOverflow { expected: exp_total, actual: cl }
                                    } else {
                                        TransferError::IncompleteTransfer { expected: exp_total, actual: cl }
                                    };
                                    st.delete_part_on_error = true;
                                    st.recorded_error = Some(err.clone());
                                    return Err(err);
                                }
                            } else if cl > ceiling {
                                let err = TransferError::SizeOverflow { expected: ceiling, actual: cl };
                                st.delete_part_on_error = true;
                                st.recorded_error = Some(err.clone());
                                return Err(err);
                            }
                        }
                        (false, content_length)
                    }
                    416 => {
                        st.delete_part_on_error = true;
                        let err = classify_http_status(status, retry_after_secs);
                        st.recorded_error = Some(err.clone());
                        return Err(err);
                    }
                    _ => {
                        let err = classify_http_status(status, retry_after_secs);
                        st.recorded_error = Some(err.clone());
                        return Err(err);
                    }
                };

                if let Some(parent) = path.parent()
                    && let Err(e) = fs::create_dir_all(parent)
                {
                    let err = TransferError::from(e);
                    st.recorded_error = Some(err.clone());
                    return Err(err);
                }

                let start_offset = if append { req_off } else { 0 };
                let opened = (|| -> io::Result<File> {
                    let mut f = OpenOptions::new().write(true).create(true).truncate(!append).open(path)?;
                    if append {
                        f.set_len(start_offset)?;
                        f.seek(SeekFrom::Start(start_offset))?;
                    }
                    Ok(f)
                })();
                match opened {
                    Ok(f) => {
                        *file = Some(f);
                        // Only emit an initial progress event when resuming an existing partial;
                        // emitting done=0 on fresh downloads resets UI throttle timers right
                        // before the first real chunk arrives.
                        progress_init = if start_offset > 0 {
                            on_progress.as_ref().map(|cb| (Arc::clone(cb), start_offset))
                        } else {
                            None
                        };
                        st.written_total = start_offset;
                        st.expected_response_len = resp_len;
                        st.headers_seen = true;
                    }
                    Err(e) => {
                        let err = TransferError::from(e);
                        st.recorded_error = Some(err.clone());
                        return Err(err);
                    }
                }
            }
            SinkTarget::Memory { requested_range, expected_len, max_bytes, .. } => {
                let req_range = *requested_range;
                let exp = *expected_len;
                let ceiling = *max_bytes as u64;
                let resp_len = match status {
                    206 => {
                        let Some(range) = req_range else {
                            st.recorded_error = Some(TransferError::UnexpectedPartialContent);
                            return Err(TransferError::UnexpectedPartialContent);
                        };
                        let (cr_start, cr_end) = match validate_content_range(content_range.as_deref(), range, None) {
                            Ok(v) => v,
                            Err(err) => {
                                st.recorded_error = Some(err.clone());
                                return Err(err);
                            }
                        };
                        let range_len = cr_end.saturating_sub(cr_start).saturating_add(1);
                        if range_len > ceiling {
                            let err = TransferError::SizeOverflow { expected: ceiling, actual: range_len };
                            st.recorded_error = Some(err.clone());
                            return Err(err);
                        }
                        if let Some(exp_len) = exp
                            && range_len != exp_len
                        {
                            let err = TransferError::InvalidContentRange {
                                detail: format!("HTTP 206 span {range_len} != expected wire_len {exp_len}"),
                            };
                            st.recorded_error = Some(err.clone());
                            return Err(err);
                        }
                        if let Some(cl) = content_length
                            && cl != range_len
                        {
                            let err = TransferError::InvalidContentRange {
                                detail: format!("HTTP 206 Content-Length {cl} != Content-Range span {range_len}"),
                            };
                            st.recorded_error = Some(err.clone());
                            return Err(err);
                        }
                        Some(range_len)
                    }
                    200 => {
                        if req_range.is_some() {
                            let err = TransferError::InvalidContentRange {
                                detail: "server returned HTTP 200 for bounded piece Range request".to_owned(),
                            };
                            st.recorded_error = Some(err.clone());
                            return Err(err);
                        }
                        if let Some(cl) = content_length {
                            if let Some(exp_len) = exp
                                && cl != exp_len
                            {
                                let err = if cl > exp_len {
                                    TransferError::SizeOverflow { expected: exp_len, actual: cl }
                                } else {
                                    TransferError::IncompleteTransfer { expected: exp_len, actual: cl }
                                };
                                st.recorded_error = Some(err.clone());
                                return Err(err);
                            }
                            if cl > ceiling {
                                let err = TransferError::SizeOverflow { expected: ceiling, actual: cl };
                                st.recorded_error = Some(err.clone());
                                return Err(err);
                            }
                        }
                        content_length
                    }
                    _ => {
                        let err = classify_http_status(status, retry_after_secs);
                        st.recorded_error = Some(err.clone());
                        return Err(err);
                    }
                };
                progress_init = None;
                st.expected_response_len = resp_len;
                st.headers_seen = true;
            }
        }

        drop(st);
        if let Some((cb, done)) = progress_init {
            cb(done);
        }
        Ok(())
    }

    pub fn write(&self, chunk: Vec<u8>) -> Result<(), TransferError> {
        if self.cancel.is_cancelled() {
            return Err(TransferError::Cancelled);
        }
        if chunk.is_empty() {
            return Ok(());
        }
        if let Some(limiter) = &self.rate_limiter {
            limiter.acquire(chunk.len(), &self.cancel)?;
        }

        let mut st = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(err) = &st.recorded_error {
            return Err(err.clone());
        }
        if !st.headers_seen {
            let err = TransferError::Io { reason: "sink.write called before sink.on_response".to_owned() };
            st.recorded_error = Some(err.clone());
            return Err(err);
        }

        let chunk_len = chunk.len() as u64;
        let next_total = st.written_total.saturating_add(chunk_len);
        let next_resp = st.received_this_response.saturating_add(chunk_len);
        let expected_resp_len = st.expected_response_len;
        let progress_update: Option<(ProgressCallback, u64)>;

        if let Some(exp_resp) = expected_resp_len
            && next_resp > exp_resp
        {
            let err = TransferError::SizeOverflow { expected: exp_resp, actual: next_resp };
            if matches!(st.target, SinkTarget::PartFile { .. }) {
                st.delete_part_on_error = true;
            }
            st.recorded_error = Some(err.clone());
            return Err(err);
        }

        match &mut st.target {
            SinkTarget::PartFile { expected_size, max_bytes, file, on_progress, .. } => {
                let limit = expected_size.unwrap_or(*max_bytes);
                if next_total > limit {
                    let err = TransferError::SizeOverflow { expected: limit, actual: next_total };
                    st.delete_part_on_error = true;
                    st.recorded_error = Some(err.clone());
                    return Err(err);
                }
                let Some(f) = file.as_mut() else {
                    let err = TransferError::Io { reason: "sink file handle not open".to_owned() };
                    st.recorded_error = Some(err.clone());
                    return Err(err);
                };
                if let Err(e) = f.write_all(&chunk) {
                    let err = TransferError::from(e);
                    st.recorded_error = Some(err.clone());
                    return Err(err);
                }
                progress_update = on_progress.as_ref().map(|cb| (Arc::clone(cb), next_total));
                st.written_total = next_total;
                st.received_this_response = next_resp;
            }
            SinkTarget::Memory { expected_len, max_bytes, buf, .. } => {
                let limit = expected_len.unwrap_or(*max_bytes as u64).min(*max_bytes as u64);
                if next_total > limit {
                    let err = TransferError::SizeOverflow { expected: limit, actual: next_total };
                    st.recorded_error = Some(err.clone());
                    return Err(err);
                }
                buf.extend_from_slice(&chunk);
                st.written_total = next_total;
                st.received_this_response = next_resp;
                progress_update = None;
            }
        }

        drop(st);
        if let Some((cb, done)) = progress_update {
            cb(done);
        }
        Ok(())
    }
}
