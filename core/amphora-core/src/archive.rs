//! Extraction of pinned `.tar.xz` archives (runtimes and add-ons).
//!
//! Every archive is verified against its pinned size and SHA-256 before a single
//! byte is decompressed, so the xz and tar parsers only ever see pinned bytes.
//!
//! Safety invariants:
//! - Plain ustar headers; directories and regular files only by default.
//! - Relative paths only (no leading `/`, no `.`/`..`, no `\`, no NUL, `<= 255` bytes).
//! - Duplicate entries are rejected atomically (`O_CREAT | O_EXCL` / `symlink`).
//! - When `allow_symlinks` is enabled (macOS runtimes only), symlinks are NEVER
//!   created during the tar walk: their targets are lexically validated to stay
//!   strictly within `dest` and deferred until after every directory and regular
//!   file has been written, so no symlink can redirect extraction outside `dest`.
//! - When `allow_gnu_long_names` is enabled (upstream add-ons such as Wine Mono),
//!   only explicit GNU `L` (`GNULongName`) headers are accepted; PAX headers,
//!   hardlinks, devices, and FIFOs remain rejected.

use std::cell::RefCell;
use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, symlink};
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use lzma_rust2::XzReader;
use sha2::{Digest, Sha256};
use tar::{Archive, EntryType};

use crate::crypto::hex_encode;

const BUFFER: usize = 256 * 1024;
const REPORT_EVERY: u64 = 1 << 20;
const MAX_PATH: usize = 255;
const MAX_REL_PATH: usize = 1024;
const MAX_GNU_LONG_NAME: usize = 4096;
const MAX_EXCLUDED_FILE_BYTES: u64 = 1 << 20;

/// What the recipe pins about an archive.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ArchiveDigest {
    /// Lowercase hex SHA-256 of the whole file.
    pub sha256: String,
    pub size: u64,
}

/// Ceilings on what the archive may write: one that keeps going past what the
/// recipe says is not the archive it pins.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ExtractLimits {
    pub max_files: u64,
    pub max_bytes: u64,
}

/// Regular files written (matching counting rules) and their total size.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ExtractSummary {
    pub files: u64,
    pub bytes: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ExtractPhase {
    /// Hashing the archive; `done` counts archive bytes read.
    Verify,
    /// Unpacking; `done` counts compressed archive bytes consumed.
    Extract,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ExtractProgress {
    pub phase: ExtractPhase,
    pub done: u64,
    /// The archive size, for both phases.
    pub total: u64,
}

/// Receives progress on the thread that called an extraction function.
#[uniffi::export(callback_interface)]
pub trait ExtractObserver: Send + Sync {
    fn on_progress(&self, progress: ExtractProgress);
}

/// Cooperative cancellation: any thread may cancel, the extraction notices at
/// its next progress point and removes what it wrote.
#[derive(Debug, Default, uniffi::Object)]
pub struct CancelToken {
    cancelled: AtomicBool,
}

#[uniffi::export]
impl CancelToken {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::default()
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::Relaxed);
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Relaxed)
    }
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum ArchiveError {
    #[error("archive is {actual} bytes, the recipe pins {expected}")]
    SizeMismatch { expected: u64, actual: u64 },
    #[error("archive SHA-256 is {actual}, the recipe pins {expected}")]
    DigestMismatch { expected: String, actual: String },
    /// A malformed archive, or an entry the format does not allow.
    #[error("{entry}: {reason}")]
    Rejected { entry: String, reason: String },
    #[error("archive writes more than the recipe says")]
    OverLimit,
    #[error("cancelled")]
    Cancelled,
    #[error("{reason}")]
    Io { reason: String },
}

impl From<io::Error> for ArchiveError {
    fn from(e: io::Error) -> Self {
        Self::Io { reason: e.to_string() }
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub(crate) struct InternalExtractOptions<'a> {
    pub allow_symlinks: bool,
    pub allow_gnu_long_names: bool,
    pub strip_prefix: Option<&'a str>,
    pub strip_components: u32,
    pub exclude_from_count: Option<&'a str>,
    pub writable_files: bool,
}

/// Verifies `archive` against `digest`, then extracts it into `dest`, which must
/// not exist yet. Files are read-only and keep their execute bit. On any error,
/// including cancellation, `dest` is removed.
#[uniffi::export]
pub fn extract_archive(
    archive: String,
    dest: String,
    digest: ArchiveDigest,
    limits: ExtractLimits,
    observer: Box<dyn ExtractObserver>,
    cancel: Arc<CancelToken>,
) -> Result<ExtractSummary, ArchiveError> {
    extract_archive_internal(
        Path::new(&archive),
        Path::new(&dest),
        &digest,
        limits,
        InternalExtractOptions::default(),
        observer.as_ref(),
        &cancel,
    )
}

/// Verifies and extracts an upstream add-on `.tar.xz` archive (e.g. Wine Mono)
/// into `dest`, stripping a required top-level `strip_prefix` directory and
/// permitting GNU `L` long names while rejecting links, PAX headers, and traversal.
#[uniffi::export]
pub fn extract_addon_archive(
    archive: String,
    dest: String,
    digest: ArchiveDigest,
    limits: ExtractLimits,
    strip_prefix: String,
    observer: Box<dyn ExtractObserver>,
    cancel: Arc<CancelToken>,
) -> Result<ExtractSummary, ArchiveError> {
    extract_archive_internal(
        Path::new(&archive),
        Path::new(&dest),
        &digest,
        limits,
        InternalExtractOptions {
            allow_symlinks: false,
            allow_gnu_long_names: true,
            strip_prefix: Some(strip_prefix.as_str()),
            strip_components: 0,
            exclude_from_count: None,
            writable_files: false,
        },
        observer.as_ref(),
        &cancel,
    )
}

pub(crate) fn extract_archive_internal(
    archive: &Path,
    dest: &Path,
    digest: &ArchiveDigest,
    limits: ExtractLimits,
    options: InternalExtractOptions<'_>,
    observer: &dyn ExtractObserver,
    cancel: &CancelToken,
) -> Result<ExtractSummary, ArchiveError> {
    let progress = Progress { observer, cancel, total: digest.size };
    // Open once and rewind the SAME file descriptor after SHA-256 verification so
    // an external writer swapping the archive path cannot introduce a TOCTOU race.
    let mut file = File::open(archive)?;
    verify_file(&mut file, digest, &progress)?;
    file.seek(SeekFrom::Start(0))?;

    fs::DirBuilder::new().mode(0o700).create(dest)?;
    unpack(file, dest, digest, limits, options, &progress).inspect_err(|_| {
        let _ = remove_tree_best_effort(dest);
    })
}

/// Removes a directory tree even if directories/files inside were sealed read-only.
pub(crate) fn remove_tree_best_effort(root: &Path) -> io::Result<()> {
    let meta = match fs::symlink_metadata(root) {
        Ok(m) => m,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e),
    };
    if meta.file_type().is_symlink() || !meta.is_dir() {
        return fs::remove_file(root);
    }
    restore_dir_writable_recursive(root);
    fs::remove_dir_all(root)
}

pub(crate) fn restore_dir_writable_recursive(dir: &Path) {
    use std::os::unix::fs::PermissionsExt;
    if let Ok(meta) = fs::symlink_metadata(dir) {
        if meta.file_type().is_symlink() || !meta.is_dir() {
            return;
        }
        let mut perms = meta.permissions();
        perms.set_mode(perms.mode() | 0o700);
        let _ = fs::set_permissions(dir, perms);
    }
    if let Ok(entries) = fs::read_dir(dir) {
        for entry in entries.flatten() {
            let path = entry.path();
            if let Ok(ft) = entry.file_type()
                && ft.is_dir()
                && !ft.is_symlink()
            {
                restore_dir_writable_recursive(&path);
            }
        }
    }
}

struct Progress<'a> {
    observer: &'a dyn ExtractObserver,
    cancel: &'a CancelToken,
    total: u64,
}

impl Progress<'_> {
    fn check(&self) -> Result<(), ArchiveError> {
        if self.cancel.is_cancelled() { Err(ArchiveError::Cancelled) } else { Ok(()) }
    }

    fn report(&self, phase: ExtractPhase, done: u64) -> Result<(), ArchiveError> {
        self.check()?;
        self.observer.on_progress(ExtractProgress { phase, done, total: self.total });
        Ok(())
    }
}

fn verify_file(file: &mut File, digest: &ArchiveDigest, progress: &Progress) -> Result<(), ArchiveError> {
    let actual = file.metadata()?.len();
    if actual != digest.size {
        return Err(ArchiveError::SizeMismatch { expected: digest.size, actual });
    }
    let mut hasher = Sha256::new();
    let mut buffer = vec![0; BUFFER];
    let (mut read, mut reported) = (0u64, 0u64);
    loop {
        let n = file.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        hasher.update(&buffer[..n]);
        read += n as u64;
        if read - reported >= REPORT_EVERY {
            progress.report(ExtractPhase::Verify, read)?;
            reported = read;
        }
    }
    if read != digest.size {
        return Err(ArchiveError::SizeMismatch { expected: digest.size, actual: read });
    }
    let actual = hex_encode(&hasher.finalize());
    if !actual.eq_ignore_ascii_case(&digest.sha256) {
        return Err(ArchiveError::DigestMismatch { expected: digest.sha256.clone(), actual });
    }
    progress.report(ExtractPhase::Verify, read)
}

fn unpack(
    archive_file: File,
    dest: &Path,
    digest: &ArchiveDigest,
    limits: ExtractLimits,
    options: InternalExtractOptions<'_>,
    progress: &Progress,
) -> Result<ExtractSummary, ArchiveError> {
    let consumed = Counter::default();
    let extract_hasher = RefCell::new(Sha256::new());
    let file = CountingHasher {
        inner: BufReader::with_capacity(BUFFER, archive_file),
        count: &consumed,
        hasher: &extract_hasher,
    };
    let summary = unpack_tar_stream(
        XzReader::new(file, false),
        dest,
        limits,
        options,
        progress.cancel,
        || progress.report(ExtractPhase::Extract, consumed.get()),
        || {
            // Re-check the exact compressed bytes delivered to the decompressor so even an
            // in-place O_TRUNC overwrite on the same inode between verify and unpack fails closed.
            let extracted_bytes = consumed.get();
            if extracted_bytes != digest.size {
                return Err(ArchiveError::SizeMismatch { expected: digest.size, actual: extracted_bytes });
            }
            let extracted_sha = hex_encode(&extract_hasher.borrow_mut().finalize_reset());
            if !extracted_sha.eq_ignore_ascii_case(&digest.sha256) {
                return Err(ArchiveError::DigestMismatch { expected: digest.sha256.clone(), actual: extracted_sha });
            }
            Ok(())
        },
    )?;
    progress.report(ExtractPhase::Extract, consumed.get())?;
    Ok(summary)
}

/// Shared safe tar stream unpacker used by both S0/S1 runtime/addon extraction
/// and Stage T `ArchiveJob` (`TarXz` / `TarGz` / `TarZst`).
pub(crate) fn unpack_tar_stream<R: Read>(
    decompressed: R,
    dest: &Path,
    limits: ExtractLimits,
    options: InternalExtractOptions<'_>,
    cancel: &CancelToken,
    mut on_progress: impl FnMut() -> Result<(), ArchiveError>,
    post_stream_check: impl FnOnce() -> Result<(), ArchiveError>,
) -> Result<ExtractSummary, ArchiveError> {
    let mut tar = Archive::new(decompressed);
    let mut summary = ExtractSummary { files: 0, bytes: 0 };
    let mut aux_entries = 0u64;
    let max_aux_entries = limits.max_files.saturating_mul(4).max(32);
    let mut buffer = vec![0; BUFFER];
    let mut since_report = 0u64;
    let mut pending_long_name: Option<Vec<u8>> = None;
    let mut pending_symlinks: Vec<(String, String, String)> = Vec::new();
    let mut seen_entries_ci: HashSet<String> = HashSet::new();
    let mut seen_dirs_ci: HashSet<String> = HashSet::new();
    let mut symlink_paths_ci: HashSet<String> = HashSet::new();

    // Raw entries: GNU long names and pax headers surface explicitly instead of
    // being silently merged, so we only allow GNU 'L' when explicitly requested.
    for entry in tar.entries()?.raw(true) {
        if cancel.is_cancelled() {
            return Err(ArchiveError::Cancelled);
        }
        let mut entry = entry.map_err(|e| rejected("archive", e))?;
        let header = entry.header();
        if header.as_ustar().is_none() && header.as_gnu().is_none() {
            return Err(rejected("archive", "not a ustar header"));
        }
        let kind = header.entry_type();

        if kind == EntryType::GNULongName {
            if !options.allow_gnu_long_names {
                return Err(rejected("././@LongLink", "unsupported entry type GNULongName"));
            }
            if pending_long_name.is_some() {
                return Err(rejected("././@LongLink", "two GNU long names in a row"));
            }
            let size = header.size().map_err(|e| rejected("././@LongLink", e))?;
            if size == 0 || size > MAX_GNU_LONG_NAME as u64 {
                return Err(rejected("././@LongLink", format!("invalid GNU long name size {size}")));
            }
            let mut raw = vec![0u8; size as usize];
            entry.read_exact(&mut raw).map_err(|e| rejected("././@LongLink", e))?;
            let end = raw.iter().position(|&b| b == 0).unwrap_or(raw.len());
            raw.truncate(end);
            pending_long_name = Some(raw);
            continue;
        }

        let raw_path = match pending_long_name.take() {
            Some(long) => long,
            None => header.path_bytes().into_owned(),
        };
        let normalized = normalize_rel_path(&raw_path, kind == EntryType::Directory)?;
        let stripped_prefix = match options.strip_prefix {
            Some(prefix) => {
                if normalized == prefix && kind == EntryType::Directory {
                    continue;
                }
                match normalized.strip_prefix(prefix).and_then(|rest| rest.strip_prefix('/')) {
                    Some(stripped) if !stripped.is_empty() => stripped.to_owned(),
                    _ => return Err(rejected(&normalized, format!("outside {prefix}/"))),
                }
            }
            None => normalized,
        };
        let path = if options.strip_components > 0 {
            let parts: Vec<&str> = stripped_prefix.split('/').collect();
            let strip = options.strip_components as usize;
            if parts.len() <= strip {
                if kind == EntryType::Directory {
                    continue;
                }
                return Err(rejected(
                    &stripped_prefix,
                    format!("path has fewer than {} components to strip", options.strip_components),
                ));
            }
            parts[strip..].join("/")
        } else {
            stripped_prefix
        };

        let path_ci = path.to_ascii_lowercase();
        match kind {
            EntryType::Directory => {
                aux_entries += 1;
                if aux_entries > max_aux_entries {
                    return Err(ArchiveError::OverLimit);
                }
                if seen_entries_ci.contains(&path_ci) || symlink_paths_ci.contains(&path_ci) {
                    return Err(rejected(&path, "duplicate entry"));
                }
                seen_dirs_ci.insert(path_ci);
                if options.writable_files {
                    create_real_dirs_ci_no_symlinks(dest, &path)?;
                } else {
                    create_real_dirs_no_symlinks(dest, &path)?;
                }
            }
            EntryType::Regular => {
                if seen_dirs_ci.contains(&path_ci) || !seen_entries_ci.insert(path_ci.clone()) {
                    return Err(rejected(&path, "duplicate entry"));
                }
                for ancestor in ancestor_prefixes(&path_ci) {
                    if seen_entries_ci.contains(ancestor) {
                        return Err(rejected(&path, "path collides with existing file"));
                    }
                    seen_dirs_ci.insert(ancestor.to_owned());
                }
                let size = header.size().map_err(|e| rejected(&path, e))?;
                let executable = header.mode().map_err(|e| rejected(&path, e))? & 0o111 != 0;
                let counted = options.exclude_from_count.is_none_or(|ex| ex != path);
                if counted {
                    summary.files += 1;
                    summary.bytes += size;
                    if summary.files > limits.max_files || summary.bytes > limits.max_bytes {
                        return Err(ArchiveError::OverLimit);
                    }
                } else if size > MAX_EXCLUDED_FILE_BYTES {
                    return Err(ArchiveError::OverLimit);
                }
                let target = if options.writable_files {
                    let parent_dir = match path.rsplit_once('/') {
                        Some((parent_rel, leaf)) => (create_real_dirs_ci_no_symlinks(dest, parent_rel)?, leaf),
                        None => (dest.to_path_buf(), path.as_str()),
                    };
                    parent_dir.0.join(parent_dir.1)
                } else {
                    if let Some((parent_rel, _)) = path.rsplit_once('/') {
                        create_real_dirs_no_symlinks(dest, parent_rel)?;
                    }
                    dest.join(&path)
                };
                let mode = if options.writable_files {
                    if executable { 0o700 } else { 0o600 }
                } else if executable {
                    0o500
                } else {
                    0o400
                };
                let mut out =
                    OpenOptions::new().write(true).create_new(true).mode(mode).open(&target).map_err(|e| {
                        match e.kind() {
                            io::ErrorKind::AlreadyExists => rejected(&path, "duplicate entry"),
                            _ => e.into(),
                        }
                    })?;
                loop {
                    if cancel.is_cancelled() {
                        return Err(ArchiveError::Cancelled);
                    }
                    let n = entry.read(&mut buffer).map_err(|e| rejected(&path, e))?;
                    if n == 0 {
                        break;
                    }
                    out.write_all(&buffer[..n])?;
                    since_report += n as u64;
                    if since_report >= REPORT_EVERY {
                        since_report = 0;
                        on_progress()?;
                    }
                }
            }
            EntryType::Symlink if options.allow_symlinks => {
                aux_entries += 1;
                if aux_entries > max_aux_entries {
                    return Err(ArchiveError::OverLimit);
                }
                if !seen_entries_ci.insert(path_ci.clone()) {
                    return Err(rejected(&path, "duplicate entry"));
                }
                let raw_link = header.link_name_bytes().ok_or_else(|| rejected(&path, "symlink missing target"))?;
                let (link_target, resolved_rel) = validate_relative_symlink_target(&path, raw_link.as_ref())?;
                symlink_paths_ci.insert(path_ci);
                pending_symlinks.push((path, link_target, resolved_rel));
            }
            other => return Err(rejected(&path, format!("unsupported entry type {other:?}"))),
        }
    }

    if pending_long_name.is_some() {
        return Err(rejected("././@LongLink", "GNU long name without following entry"));
    }

    // Drain the compressed stream to EOF so trailers / CRC / xz index are verified.
    io::copy(&mut tar.into_inner(), &mut io::sink()).map_err(|e| rejected("archive", e))?;
    post_stream_check()?;

    // Materialize validated symlinks ONLY after every regular file and directory
    // has been unpacked and the stream has verified cleanly.
    for (rel_path, link_target, resolved_rel) in &pending_symlinks {
        if cancel.is_cancelled() {
            return Err(ArchiveError::Cancelled);
        }
        let rel_ci = rel_path.to_ascii_lowercase();
        let resolved_ci = resolved_rel.to_ascii_lowercase();
        for ancestor in ancestor_prefixes(&rel_ci) {
            if symlink_paths_ci.contains(ancestor) {
                return Err(rejected(rel_path, "symlink under symlink directory"));
            }
        }
        if symlink_paths_ci.contains(&resolved_ci)
            || ancestor_prefixes(&resolved_ci).iter().any(|p| symlink_paths_ci.contains(*p))
        {
            return Err(rejected(rel_path, "chained symlink target is not allowed"));
        }
        let prefix = format!("{rel_ci}/");
        if seen_entries_ci.iter().any(|p| p.starts_with(&prefix)) {
            return Err(rejected(rel_path, "symlink collides with directory path"));
        }
        if let Some((parent_rel, _)) = rel_path.rsplit_once('/') {
            create_real_dirs_no_symlinks(dest, parent_rel)?;
        }
        let full = dest.join(rel_path);
        symlink(link_target, &full).map_err(|e| match e.kind() {
            io::ErrorKind::AlreadyExists => rejected(rel_path, "duplicate entry"),
            _ => e.into(),
        })?;
    }

    if !pending_symlinks.is_empty() {
        let canon_dest = fs::canonicalize(dest)?;
        for (rel_path, _, _) in &pending_symlinks {
            let full = dest.join(rel_path);
            let canon_target =
                fs::canonicalize(&full).map_err(|_| rejected(rel_path, "dangling or unresolvable symlink"))?;
            if !canon_target.starts_with(&canon_dest) {
                return Err(rejected(rel_path, "symlink resolves outside archive root"));
            }
        }
    }

    Ok(summary)
}

/// Creates each component of `rel_dir` under `root` without following any symlink,
/// folding existing directories case-insensitively (for game archives on Android ext4).
pub(crate) fn create_real_dirs_ci_no_symlinks(root: &Path, rel_dir: &str) -> Result<std::path::PathBuf, ArchiveError> {
    let mut cur = root.to_path_buf();
    for part in rel_dir.split('/') {
        let exact = cur.join(part);
        let next = if fs::symlink_metadata(&exact).is_ok() {
            exact
        } else {
            let mut found = None;
            if let Ok(entries) = fs::read_dir(&cur) {
                for entry in entries.flatten() {
                    if let Some(name) = entry.file_name().to_str()
                        && name.eq_ignore_ascii_case(part)
                    {
                        found = Some(entry.path());
                        break;
                    }
                }
            }
            match found {
                Some(existing) => existing,
                None => {
                    fs::DirBuilder::new().mode(0o700).create(&exact)?;
                    exact
                }
            }
        };
        let meta = fs::symlink_metadata(&next)?;
        if meta.file_type().is_symlink() || !meta.is_dir() {
            return Err(rejected(rel_dir, "parent path component is not a real directory"));
        }
        cur = next;
    }
    Ok(cur)
}

/// Creates each component of `rel_dir` under `root` without following any symlink.
pub(crate) fn create_real_dirs_no_symlinks(root: &Path, rel_dir: &str) -> Result<(), ArchiveError> {
    let mut cur = root.to_path_buf();
    for part in rel_dir.split('/') {
        cur.push(part);
        match fs::symlink_metadata(&cur) {
            Ok(meta) => {
                if meta.file_type().is_symlink() || !meta.is_dir() {
                    return Err(rejected(rel_dir, "parent path component is not a real directory"));
                }
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                fs::DirBuilder::new().mode(0o700).create(&cur)?;
            }
            Err(e) => return Err(e.into()),
        }
    }
    Ok(())
}

fn ancestor_prefixes(rel_path: &str) -> Vec<&str> {
    let mut out = Vec::new();
    for (idx, ch) in rel_path.char_indices() {
        if ch == '/' {
            out.push(&rel_path[..idx]);
        }
    }
    out
}

/// Validates a relative symlink target so that resolving it lexically from the
/// parent directory of `link_path` stays strictly inside the archive root.
/// Returns `(raw_relative_target, resolved_rel_path_from_root)`.
pub(crate) fn validate_relative_symlink_target(
    link_path: &str,
    raw_target: &[u8],
) -> Result<(String, String), ArchiveError> {
    let display = String::from_utf8_lossy(raw_target);
    let target = std::str::from_utf8(raw_target).map_err(|_| rejected(link_path, "symlink target is not UTF-8"))?;
    if target.is_empty() || target.len() > MAX_PATH {
        return Err(rejected(link_path, format!("invalid symlink target '{display}'")));
    }
    if target.starts_with('/') || target.contains(['\\', '\0']) {
        return Err(rejected(link_path, format!("unsafe symlink target '{display}'")));
    }

    let mut stack: Vec<&str> = match link_path.rsplit_once('/') {
        Some((parent, _)) => parent.split('/').collect(),
        None => Vec::new(),
    };
    for part in target.split('/') {
        match part {
            "" => return Err(rejected(link_path, format!("empty component in symlink target '{display}'"))),
            "." => {}
            ".." => {
                if stack.pop().is_none() {
                    return Err(rejected(link_path, format!("symlink escapes archive root: '{display}'")));
                }
            }
            normal => stack.push(normal),
        }
    }
    if stack.is_empty() {
        return Err(rejected(link_path, format!("symlink resolves to archive root: '{display}'")));
    }
    Ok((target.to_owned(), stack.join("/")))
}

/// A relative path without empty, `.` or `..` components, backslashes or NULs;
/// each component `<= 255` UTF-8 bytes (`NAME_MAX`) and total `<= 1024` bytes.
pub(crate) fn normalize_rel_path(raw: &[u8], directory: bool) -> Result<String, ArchiveError> {
    let display = String::from_utf8_lossy(raw);
    let path = std::str::from_utf8(raw).map_err(|_| rejected(&display, "path is not UTF-8"))?;
    let path = if directory { path.strip_suffix('/').unwrap_or(path) } else { path };
    let reason = if path.is_empty() {
        Some("empty path")
    } else if path.len() > MAX_REL_PATH {
        Some("path too long")
    } else if path.starts_with('/') {
        Some("absolute path")
    } else if path.contains(['\\', '\0']) {
        Some("illegal character")
    } else if path.split('/').any(|part| part.len() > MAX_PATH) {
        Some("path component too long")
    } else if path.split('/').any(|part| matches!(part, "" | "." | "..")) {
        Some("illegal path component")
    } else {
        None
    };
    match reason {
        Some(reason) => Err(rejected(&display, reason)),
        None => Ok(path.to_owned()),
    }
}

fn rejected(entry: &str, reason: impl ToString) -> ArchiveError {
    ArchiveError::Rejected { entry: entry.to_owned(), reason: reason.to_string() }
}

#[derive(Default)]
struct Counter(std::cell::Cell<u64>);

impl Counter {
    fn get(&self) -> u64 {
        self.0.get()
    }
}

/// Counts and hashes compressed bytes as the xz decoder pulls them.
struct CountingHasher<'a, R> {
    inner: R,
    count: &'a Counter,
    hasher: &'a RefCell<Sha256>,
}

impl<R: Read> Read for CountingHasher<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        if n > 0 {
            self.count.0.set(self.count.0.get() + n as u64);
            self.hasher.borrow_mut().update(&buf[..n]);
        }
        Ok(n)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;
    use std::path::PathBuf;
    use std::sync::Mutex;
    use tar::{Builder, Header};

    enum Item<'a> {
        Dir(&'a str),
        File(&'a str, u32, &'a [u8]),
        Symlink(&'a str, &'a str),
        GnuLongFile(&'a str, u32, &'a [u8]),
        /// A header written as-is, bypassing tar's own path checks.
        Raw(&'a str, EntryType),
    }

    fn header(path: &str, kind: EntryType, mode: u32, size: u64) -> Header {
        let mut h = Header::new_ustar();
        let name = &mut h.as_old_mut().name;
        name[..path.len()].copy_from_slice(path.as_bytes());
        h.set_entry_type(kind);
        h.set_mode(mode);
        h.set_size(size);
        h.set_cksum();
        h
    }

    fn tar_xz(items: &[Item]) -> Vec<u8> {
        let mut tar = Builder::new(Vec::new());
        for item in items {
            match *item {
                Item::Dir(p) => tar.append(&header(p, EntryType::Directory, 0o755, 0), io::empty()).unwrap(),
                Item::File(p, mode, data) => {
                    tar.append(&header(p, EntryType::Regular, mode, data.len() as u64), data).unwrap()
                }
                Item::Symlink(p, target) => {
                    let mut h = header(p, EntryType::Symlink, 0o777, 0);
                    let ln = &mut h.as_old_mut().linkname;
                    ln[..target.len()].copy_from_slice(target.as_bytes());
                    h.set_cksum();
                    tar.append(&h, io::empty()).unwrap();
                }
                Item::GnuLongFile(p, mode, data) => {
                    let mut long = p.as_bytes().to_vec();
                    long.push(0);
                    tar.append(&header("././@LongLink", EntryType::GNULongName, 0o644, long.len() as u64), &long[..])
                        .unwrap();
                    tar.append(&header("truncated", EntryType::Regular, mode, data.len() as u64), data).unwrap();
                }
                Item::Raw(p, kind) => tar.append(&header(p, kind, 0o644, 0), io::empty()).unwrap(),
            }
        }
        let tar = tar.into_inner().unwrap();
        let mut xz = lzma_rust2::XzWriter::new(Vec::new(), lzma_rust2::XzOptions::default()).unwrap();
        xz.write_all(&tar).unwrap();
        xz.finish().unwrap()
    }

    #[derive(Default)]
    struct Recorder {
        seen: Mutex<Vec<ExtractProgress>>,
        cancel_at_extract: Option<Arc<CancelToken>>,
    }

    impl ExtractObserver for Arc<Recorder> {
        fn on_progress(&self, progress: ExtractProgress) {
            if progress.phase == ExtractPhase::Extract
                && let Some(token) = &self.cancel_at_extract
            {
                token.cancel();
            }
            self.seen.lock().unwrap().push(progress);
        }
    }

    struct Case {
        _dir: tempfile::TempDir,
        archive: PathBuf,
        dest: PathBuf,
        digest: ArchiveDigest,
    }

    fn case(bytes: &[u8]) -> Case {
        let dir = tempfile::tempdir().unwrap();
        let archive = dir.path().join("a.tar.xz");
        fs::write(&archive, bytes).unwrap();
        let digest = ArchiveDigest { sha256: hex_encode(&Sha256::digest(bytes)), size: bytes.len() as u64 };
        let dest = dir.path().join("out");
        Case { _dir: dir, archive, dest, digest }
    }

    const ROOMY: ExtractLimits = ExtractLimits { max_files: 100, max_bytes: 1 << 20 };

    fn run(
        c: &Case,
        digest: ArchiveDigest,
        limits: ExtractLimits,
        recorder: Arc<Recorder>,
        token: Arc<CancelToken>,
    ) -> Result<ExtractSummary, ArchiveError> {
        extract_archive(
            c.archive.to_string_lossy().into_owned(),
            c.dest.to_string_lossy().into_owned(),
            digest,
            limits,
            Box::new(recorder),
            token,
        )
    }

    fn extract(c: &Case) -> Result<ExtractSummary, ArchiveError> {
        run(c, c.digest.clone(), ROOMY, Arc::default(), CancelToken::new())
    }

    fn mode(path: &Path) -> u32 {
        fs::metadata(path).unwrap().permissions().mode() & 0o777
    }

    #[test]
    fn extracts_read_only_tree_keeping_execute_bit() {
        let c = case(&tar_xz(&[
            Item::Dir("bin/"),
            Item::File("bin/wine", 0o755, b"ELF"),
            Item::File("lib/wine/ntdll.dll", 0o644, b"MZ!!"),
        ]));
        let recorder = Arc::new(Recorder::default());
        let summary = run(&c, c.digest.clone(), ROOMY, recorder.clone(), CancelToken::new()).unwrap();

        assert_eq!(summary, ExtractSummary { files: 2, bytes: 7 });
        assert_eq!(fs::read(c.dest.join("lib/wine/ntdll.dll")).unwrap(), b"MZ!!");
        assert_eq!(mode(&c.dest.join("bin/wine")), 0o500);
        assert_eq!(mode(&c.dest.join("lib/wine/ntdll.dll")), 0o400);
        let seen = recorder.seen.lock().unwrap();
        let total = c.digest.size;
        assert_eq!(seen.first(), Some(&ExtractProgress { phase: ExtractPhase::Verify, done: total, total }));
        assert_eq!(seen.last(), Some(&ExtractProgress { phase: ExtractPhase::Extract, done: total, total }));
    }

    #[test]
    fn rejects_wrong_digest_or_size_before_creating_dest() {
        let c = case(&tar_xz(&[Item::File("a", 0o644, b"x")]));
        let wrong_hash = ArchiveDigest { sha256: "0".repeat(64), ..c.digest.clone() };
        assert!(matches!(
            run(&c, wrong_hash, ROOMY, Arc::default(), CancelToken::new()),
            Err(ArchiveError::DigestMismatch { .. })
        ));
        let wrong_size = ArchiveDigest { size: c.digest.size + 1, ..c.digest.clone() };
        assert!(matches!(
            run(&c, wrong_size, ROOMY, Arc::default(), CancelToken::new()),
            Err(ArchiveError::SizeMismatch { .. })
        ));
        assert!(!c.dest.exists());
    }

    #[test]
    fn rejects_unsafe_entries_and_removes_dest() {
        let cases: &[&[Item]] = &[
            &[Item::File("../escape", 0o644, b"x")],
            &[Item::File("/etc/passwd", 0o644, b"x")],
            &[Item::File("a/./b", 0o644, b"x")],
            &[Item::File("a\\b", 0o644, b"x")],
            &[Item::Dir("bin/"), Item::Raw("bin/link", EntryType::Symlink)],
            &[Item::Raw("hard", EntryType::Link)],
            &[Item::Raw("././@LongLink", EntryType::GNULongName)],
            &[Item::Raw("pax", EntryType::XHeader)],
            &[Item::File("dup", 0o644, b"1"), Item::File("dup", 0o644, b"2")],
        ];
        for items in cases {
            let c = case(&tar_xz(items));
            let result = extract(&c);
            assert!(matches!(result, Err(ArchiveError::Rejected { .. })), "{result:?}");
            assert!(!c.dest.exists());
        }
    }

    #[test]
    fn deferred_symlinks_accept_in_root_relative_and_reject_escapes() {
        let c = case(&tar_xz(&[
            Item::File("lib/libvulkan.dylib", 0o755, b"macho"),
            Item::Symlink("lib/wine/aarch64-unix/libvulkan.dylib", "../../libvulkan.dylib"),
        ]));
        let summary = extract_archive_internal(
            &c.archive,
            &c.dest,
            &c.digest,
            ROOMY,
            InternalExtractOptions { allow_symlinks: true, ..Default::default() },
            &Arc::new(Recorder::default()),
            &CancelToken::new(),
        )
        .unwrap();
        // Regular files only; symlink is created safely after files.
        assert_eq!(summary, ExtractSummary { files: 1, bytes: 5 });
        let link = c.dest.join("lib/wine/aarch64-unix/libvulkan.dylib");
        assert_eq!(fs::read_link(&link).unwrap(), PathBuf::from("../../libvulkan.dylib"));
        assert_eq!(fs::read(&link).unwrap(), b"macho");

        // Escaping symlink rejected even with allow_symlinks = true
        let bad = case(&tar_xz(&[Item::Symlink("lib/evil", "../../etc/passwd")]));
        let err = extract_archive_internal(
            &bad.archive,
            &bad.dest,
            &bad.digest,
            ROOMY,
            InternalExtractOptions { allow_symlinks: true, ..Default::default() },
            &Arc::new(Recorder::default()),
            &CancelToken::new(),
        );
        assert!(matches!(err, Err(ArchiveError::Rejected { .. })), "{err:?}");
        assert!(!bad.dest.exists());

        // Symlink colliding with a subsequent file path rejected
        let collide = case(&tar_xz(&[Item::Symlink("sub", "other"), Item::File("sub/pwn", 0o644, b"x")]));
        let err = extract_archive_internal(
            &collide.archive,
            &collide.dest,
            &collide.digest,
            ROOMY,
            InternalExtractOptions { allow_symlinks: true, ..Default::default() },
            &Arc::new(Recorder::default()),
            &CancelToken::new(),
        );
        assert!(matches!(err, Err(ArchiveError::Rejected { .. })), "{err:?}");
        assert!(!collide.dest.exists());
    }

    #[test]
    fn addon_extraction_strips_prefix_and_handles_gnu_long_names() {
        let deep = format!("wine-mono-10.4.1/{}/file.dll", "a".repeat(120));
        let c = case(&tar_xz(&[Item::Dir("wine-mono-10.4.1/"), Item::GnuLongFile(&deep, 0o644, b"MONO")]));
        let summary = extract_addon_archive(
            c.archive.to_string_lossy().into_owned(),
            c.dest.to_string_lossy().into_owned(),
            c.digest.clone(),
            ROOMY,
            "wine-mono-10.4.1".to_owned(),
            Box::new(Arc::new(Recorder::default())),
            CancelToken::new(),
        )
        .unwrap();
        assert_eq!(summary, ExtractSummary { files: 1, bytes: 4 });
        assert_eq!(fs::read(c.dest.join(format!("{}/file.dll", "a".repeat(120)))).unwrap(), b"MONO");

        // Entry outside strip_prefix is rejected
        let outside = case(&tar_xz(&[Item::File("other/x.dll", 0o644, b"x")]));
        let err = extract_addon_archive(
            outside.archive.to_string_lossy().into_owned(),
            outside.dest.to_string_lossy().into_owned(),
            outside.digest.clone(),
            ROOMY,
            "wine-mono-10.4.1".to_owned(),
            Box::new(Arc::new(Recorder::default())),
            CancelToken::new(),
        );
        assert!(matches!(err, Err(ArchiveError::Rejected { .. })));
        assert!(!outside.dest.exists());
    }

    #[test]
    fn stops_at_limits() {
        let c = case(&tar_xz(&[Item::File("a", 0o644, b"12"), Item::File("b", 0o644, b"34")]));
        let one_file = ExtractLimits { max_files: 1, max_bytes: 100 };
        assert!(matches!(
            run(&c, c.digest.clone(), one_file, Arc::default(), CancelToken::new()),
            Err(ArchiveError::OverLimit)
        ));
        let three_bytes = ExtractLimits { max_files: 10, max_bytes: 3 };
        assert!(matches!(
            run(&c, c.digest.clone(), three_bytes, Arc::default(), CancelToken::new()),
            Err(ArchiveError::OverLimit)
        ));
        assert!(!c.dest.exists());
    }

    #[test]
    fn cancellation_removes_partial_output() {
        let c = case(&tar_xz(&[Item::File("a", 0o644, b"x")]));
        let token = CancelToken::new();
        token.cancel();
        assert!(matches!(run(&c, c.digest.clone(), ROOMY, Arc::default(), token), Err(ArchiveError::Cancelled)));
        assert!(!c.dest.exists());

        let token = CancelToken::new();
        let recorder = Arc::new(Recorder { cancel_at_extract: Some(token.clone()), ..Recorder::default() });
        let data = vec![7u8; 3 << 20];
        let c = case(&tar_xz(&[Item::File("big", 0o644, &data), Item::File("next", 0o644, b"x")]));
        let roomy = ExtractLimits { max_files: 10, max_bytes: 8 << 20 };
        assert!(matches!(run(&c, c.digest.clone(), roomy, recorder, token), Err(ArchiveError::Cancelled)));
        assert!(!c.dest.exists());
    }

    #[test]
    fn refuses_existing_dest() {
        let c = case(&tar_xz(&[Item::File("a", 0o644, b"x")]));
        fs::create_dir(&c.dest).unwrap();
        assert!(matches!(extract(&c), Err(ArchiveError::Io { .. })));
        assert!(c.dest.exists());
    }

    #[test]
    fn rejects_chained_symlinks_case_collision_and_aux_flood() {
        let sym_opts = InternalExtractOptions {
            allow_symlinks: true,
            allow_gnu_long_names: false,
            strip_prefix: None,
            exclude_from_count: Some("amphora-runtime.json"),
            ..InternalExtractOptions::default()
        };

        // 1. Chained symlink escape (M1)
        let chained = case(&tar_xz(&[
            Item::Dir("d1/d2/d3/"),
            Item::File("d1/real.txt", 0o644, b"ok"),
            Item::Symlink("d1/d2/d3/up", "../.."),
            Item::Symlink("escape", "d1/d2/d3/up/../../.."),
        ]));
        let err = extract_archive_internal(
            &chained.archive,
            &chained.dest,
            &chained.digest,
            ROOMY,
            sym_opts,
            &Arc::new(Recorder::default()),
            &CancelToken::new(),
        );
        assert!(matches!(err, Err(ArchiveError::Rejected { .. })));
        assert!(!chained.dest.exists());

        // 2. Case-insensitive symlink collision on APFS (M1)
        let ci_escape = case(&tar_xz(&[
            Item::File("real.txt", 0o644, b"ok"),
            Item::Symlink("Z", "real.txt"),
            Item::Symlink("z/planted", "../real.txt"),
        ]));
        let err = extract_archive_internal(
            &ci_escape.archive,
            &ci_escape.dest,
            &ci_escape.digest,
            ROOMY,
            sym_opts,
            &Arc::new(Recorder::default()),
            &CancelToken::new(),
        );
        assert!(matches!(err, Err(ArchiveError::Rejected { .. })));
        assert!(!ci_escape.dest.exists());

        // 3. Oversized excluded manifest rejected by MAX_EXCLUDED_FILE_BYTES (M7)
        let huge_manifest = vec![b' '; (MAX_EXCLUDED_FILE_BYTES as usize) + 64];
        let oversized =
            case(&tar_xz(&[Item::File("amphora-runtime.json", 0o644, &huge_manifest), Item::File("a", 0o644, b"1")]));
        let err = extract_archive_internal(
            &oversized.archive,
            &oversized.dest,
            &oversized.digest,
            ExtractLimits { max_files: 1, max_bytes: 1 },
            sym_opts,
            &Arc::new(Recorder::default()),
            &CancelToken::new(),
        );
        assert!(matches!(err, Err(ArchiveError::OverLimit)));
        assert!(!oversized.dest.exists());

        // 4. Symlink flood rejected by aux limit (M7)
        let mut items = vec![Item::File("a", 0o644, b"1")];
        let names: Vec<String> = (0..64).map(|i| format!("l{i}")).collect();
        for n in &names {
            items.push(Item::Symlink(n, "a"));
        }
        let flood = case(&tar_xz(&items));
        let err = extract_archive_internal(
            &flood.archive,
            &flood.dest,
            &flood.digest,
            ExtractLimits { max_files: 1, max_bytes: 10 },
            sym_opts,
            &Arc::new(Recorder::default()),
            &CancelToken::new(),
        );
        assert!(matches!(err, Err(ArchiveError::OverLimit)));
        assert!(!flood.dest.exists());
    }

    #[test]
    fn single_fd_verify_blocks_path_swap_toctou() {
        struct SwappingObserver {
            archive_path: PathBuf,
            replacement: Vec<u8>,
        }
        impl ExtractObserver for SwappingObserver {
            fn on_progress(&self, progress: ExtractProgress) {
                if progress.phase == ExtractPhase::Verify {
                    // Replace path on disk mid-verify; unlink + create simulates atomic swap.
                    let _ = fs::remove_file(&self.archive_path);
                    let _ = fs::write(&self.archive_path, &self.replacement);
                }
            }
        }
        let good = case(&tar_xz(&[Item::File("bin/wine", 0o755, b"GOOD-VERIFIED")]));
        let evil_bytes = tar_xz(&[Item::File("bin/wine", 0o755, b"EVIL-SWAPPED")]);
        let obs = SwappingObserver { archive_path: good.archive.clone(), replacement: evil_bytes };
        let summary = extract_archive_internal(
            &good.archive,
            &good.dest,
            &good.digest,
            ROOMY,
            InternalExtractOptions::default(),
            &obs,
            &CancelToken::new(),
        )
        .unwrap();
        assert_eq!(summary.files, 1);
        assert_eq!(fs::read(good.dest.join("bin/wine")).unwrap(), b"GOOD-VERIFIED");
    }

    #[test]
    fn streaming_rehash_blocks_in_place_trunc_toctou() {
        struct TruncOverwriteObserver {
            archive_path: PathBuf,
            replacement: Vec<u8>,
        }
        impl ExtractObserver for TruncOverwriteObserver {
            fn on_progress(&self, progress: ExtractProgress) {
                if progress.phase == ExtractPhase::Verify {
                    // In-place O_TRUNC overwrite keeps the same inode, simulating `cp` / `adb push`.
                    let _ = fs::write(&self.archive_path, &self.replacement);
                }
            }
        }
        let good = case(&tar_xz(&[Item::File("bin/wine", 0o755, b"GOOD-VERIFIED-PAYLOAD-0001")]));
        let evil_bytes = tar_xz(&[Item::File("bin/wine", 0o755, b"EVIL-INPLACE-OVERWRITTEN!!")]);
        let obs = TruncOverwriteObserver { archive_path: good.archive.clone(), replacement: evil_bytes };
        let err = extract_archive_internal(
            &good.archive,
            &good.dest,
            &good.digest,
            ROOMY,
            InternalExtractOptions::default(),
            &obs,
            &CancelToken::new(),
        );
        assert!(
            matches!(err, Err(ArchiveError::DigestMismatch { .. } | ArchiveError::SizeMismatch { .. })),
            "expected digest or size mismatch after in-place overwrite, got {err:?}"
        );
        assert!(!good.dest.exists(), "partial extraction dir must be removed on mismatch");
    }
}
