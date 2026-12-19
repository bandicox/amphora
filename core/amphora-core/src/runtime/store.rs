//! Crash-safe runtime store: content-bound `DownloadTicket`, verified archive
//! extraction, atomic activation, N-1 offline rollback, and startup `recover()`.

use std::collections::HashSet;
use std::fs;
use std::io;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use crate::archive::{
    ArchiveDigest, ArchiveError, CancelToken, ExtractLimits, ExtractObserver, InternalExtractOptions,
    extract_archive_internal, remove_tree_best_effort,
};
use crate::crypto::{TrustedPublicKey, sha256_hex};
use crate::runtime::channel::{
    ChannelRuntimeManifest, active_envelope_path, cached_envelope_path, fsync_dir, is_newer_update,
    load_verified_envelope_file, pending_envelope_path, verify_envelope_bytes, write_atomic_fsync,
};
use crate::runtime::manifest::{
    RUNTIME_MANIFEST_FILE_NAME, RuntimeArtifact, RuntimeManifest, RuntimeTarget, read_runtime_manifest,
    validate_runtime_manifest, verify_runtime_entry_exists,
};

const STORE_LOCK_FILE: &str = ".store.lock";
static STAGE_COUNTER: AtomicU64 = AtomicU64::new(0);

/// Pinned bundled runtime identity compiled into the host app/SDK.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct BundledRuntimeRef {
    pub recipe_id: String,
    pub channel_seq: u32,
    pub artifact: RuntimeArtifact,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RuntimeStoreConfig {
    pub runtimes_dir: String,
    pub channel_dir: String,
    pub target: RuntimeTarget,
    pub protocol: u32,
    pub bundled: BundledRuntimeRef,
    pub trusted_keys: Vec<TrustedPublicKey>,
}

/// Content-bound handoff between update discovery, host download/sideload,
/// verified extraction, and atomic channel activation.
///
/// Binds exact artifact digest/size/counts and (for channel updates) the exact
/// verified signed envelope digest so a concurrent channel refresh can never
/// cause mismatched activation.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct DownloadTicket {
    pub target: RuntimeTarget,
    pub protocol: u32,
    pub recipe_id: String,
    pub channel_seq: u32,
    pub artifact: RuntimeArtifact,
    pub is_channel_update: bool,
    pub envelope_sha256: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct InstalledRuntimeInfo {
    pub manifest: RuntimeManifest,
    pub dir: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum RuntimeSourceKind {
    Bundled,
    Channel,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct StartupRecovery {
    pub source: RuntimeSourceKind,
    pub active_channel: Option<ChannelRuntimeManifest>,
    pub installed: Option<InstalledRuntimeInfo>,
    pub can_rollback: bool,
    pub cleaned_entries: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct VerifyReport {
    pub ok: bool,
    pub found_files: u64,
    pub expected_files: u64,
    pub found_bytes: u64,
    pub expected_bytes: u64,
    pub reason: Option<String>,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum RuntimeStoreError {
    #[error("archive is {actual} bytes, the recipe pins {expected}")]
    SizeMismatch { expected: u64, actual: u64 },
    #[error("archive SHA-256 is {actual}, the recipe pins {expected}")]
    DigestMismatch { expected: String, actual: String },
    #[error("{entry}: {reason}")]
    ArchiveRejected { entry: String, reason: String },
    #[error("archive writes more than the recipe says")]
    OverLimit,
    #[error("{detail}")]
    ManifestMismatch { detail: String },
    #[error("no newer verified runtime update is available")]
    NoUpdateAvailable,
    #[error("{detail}")]
    TicketMismatch { detail: String },
    #[error("runtime {name} is not installed")]
    NotInstalled { name: String },
    #[error("already using the bundled runtime")]
    AlreadyBundled,
    #[error("bundled runtime {name} is not installed on disk; cannot roll back offline")]
    BundledNotInstalled { name: String },
    #[error("another runtime store operation is already in progress")]
    Busy,
    #[error("cancelled")]
    Cancelled,
    #[error("{reason}")]
    Io { reason: String },
}

impl From<ArchiveError> for RuntimeStoreError {
    fn from(err: ArchiveError) -> Self {
        match err {
            ArchiveError::SizeMismatch { expected, actual } => Self::SizeMismatch { expected, actual },
            ArchiveError::DigestMismatch { expected, actual } => Self::DigestMismatch { expected, actual },
            ArchiveError::Rejected { entry, reason } => Self::ArchiveRejected { entry, reason },
            ArchiveError::OverLimit => Self::OverLimit,
            ArchiveError::Cancelled => Self::Cancelled,
            ArchiveError::Io { reason } => Self::Io { reason },
        }
    }
}

impl From<io::Error> for RuntimeStoreError {
    fn from(err: io::Error) -> Self {
        Self::Io { reason: err.to_string() }
    }
}

/// Manages installed runtime trees, content-bound install tickets, active
/// channel overrides, N-1 offline rollback, and crash recovery.
#[derive(uniffi::Object)]
pub struct RuntimeStore {
    config: RuntimeStoreConfig,
}

#[uniffi::export]
impl RuntimeStore {
    #[uniffi::constructor]
    pub fn new(config: RuntimeStoreConfig) -> Arc<Self> {
        Arc::new(Self { config })
    }

    /// Startup crash recovery: sweeps interrupted staging/trash/pending files,
    /// re-verifies any persisted active channel override (surviving offline past
    /// `expiresAt`), clears it if the bundled build has caught up, and inspects
    /// the active runtime tree on disk.
    pub fn recover(&self) -> Result<StartupRecovery, RuntimeStoreError> {
        let mut cleaned = 0u32;
        // Acquire advisory lock non-blockingly: if another process is mid-install,
        // skip destructive cleanup so we never sweep its in-flight staging/pending files.
        if let Some(_lock) = self.try_acquire_lock()? {
            cleaned += sweep_runtime_junk(Path::new(&self.config.runtimes_dir));
            cleaned +=
                sweep_channel_junk(Path::new(&self.config.channel_dir), self.config.target, self.config.protocol);
        }

        let active_path =
            active_envelope_path(Path::new(&self.config.channel_dir), self.config.target, self.config.protocol);
        let active_channel = load_verified_envelope_file(
            &active_path,
            self.config.target,
            self.config.protocol,
            &self.config.trusted_keys,
            None, // Already-activated offline runtime must keep working past expiresAt
        )
        .map(|(_, manifest)| manifest);

        if let Some(active) = active_channel {
            let bundled = &self.config.bundled;
            if is_newer_update(
                active.channel_seq,
                &active.id,
                &active.runtime.name,
                bundled.channel_seq,
                &bundled.recipe_id,
                &bundled.artifact.name,
            ) {
                let installed = self.inspect_installed_ref(&active.runtime);
                let bundled_present = self.inspect_installed_ref(&bundled.artifact).is_some();
                return Ok(StartupRecovery {
                    source: RuntimeSourceKind::Channel,
                    active_channel: Some(active),
                    installed,
                    can_rollback: bundled_present,
                    cleaned_entries: cleaned,
                });
            }
            // Bundled app release caught up with or overtook the channel override.
            let _ = fs::remove_file(&active_path);
            fsync_dir(Path::new(&self.config.channel_dir));
            cleaned += 1;
        }

        let installed = self.inspect_installed_ref(&self.config.bundled.artifact);
        Ok(StartupRecovery {
            source: RuntimeSourceKind::Bundled,
            active_channel: None,
            installed,
            can_rollback: false,
            cleaned_entries: cleaned,
        })
    }

    /// Loads the latest verified (and unexpired at `now_ms`) cached remote
    /// channel manifest, or `None` if absent/invalid/expired.
    pub fn load_cached_channel(&self, now_ms: i64) -> Option<ChannelRuntimeManifest> {
        let path = cached_envelope_path(Path::new(&self.config.channel_dir), self.config.target, self.config.protocol);
        load_verified_envelope_file(
            &path,
            self.config.target,
            self.config.protocol,
            &self.config.trusted_keys,
            Some(now_ms),
        )
        .map(|(_, m)| m)
    }

    /// Loads the currently active channel override (verifying signature and
    /// digest; does not reject offline past `expiresAt`), or `None`.
    pub fn load_active_channel(&self) -> Option<ChannelRuntimeManifest> {
        let path = active_envelope_path(Path::new(&self.config.channel_dir), self.config.target, self.config.protocol);
        load_verified_envelope_file(&path, self.config.target, self.config.protocol, &self.config.trusted_keys, None)
            .map(|(_, m)| m)
    }

    /// Cheap check that `artifact` is already installed on disk, with a valid
    /// manifest matching `target` + `artifact` and existing `loader` / `server`.
    pub fn inspect_installed(&self, artifact: RuntimeArtifact) -> Option<InstalledRuntimeInfo> {
        self.inspect_installed_ref(&artifact)
    }

    /// Creates a content-bound install ticket for the bundled runtime (or an
    /// explicit active artifact being reinstalled).
    pub fn ticket_for_artifact(
        &self,
        recipe_id: String,
        channel_seq: u32,
        artifact: RuntimeArtifact,
    ) -> DownloadTicket {
        DownloadTicket {
            target: self.config.target,
            protocol: self.config.protocol,
            recipe_id,
            channel_seq,
            artifact,
            is_channel_update: false,
            envelope_sha256: None,
        }
    }

    /// Snapshots the currently cached verified channel update into a durable
    /// content-bound `DownloadTicket` (persisting `.pending.<sha>.json`), so
    /// subsequent background OTA checks cannot cause a mismatched commit.
    pub fn prepare_channel_update(
        &self,
        current_seq: u32,
        current_id: String,
        current_runtime_name: String,
        now_ms: i64,
    ) -> Result<DownloadTicket, RuntimeStoreError> {
        let channel_dir = Path::new(&self.config.channel_dir);
        let cached_path = cached_envelope_path(channel_dir, self.config.target, self.config.protocol);
        let raw = fs::read(&cached_path).map_err(|_| RuntimeStoreError::NoUpdateAvailable)?;
        let (_, manifest) = match verify_envelope_bytes(
            &raw,
            self.config.target,
            self.config.protocol,
            &self.config.trusted_keys,
            Some(now_ms),
        ) {
            Ok(pair) => pair,
            Err(_) => {
                let _ = fs::remove_file(&cached_path);
                return Err(RuntimeStoreError::NoUpdateAvailable);
            }
        };

        if !is_newer_update(
            manifest.channel_seq,
            &manifest.id,
            &manifest.runtime.name,
            current_seq,
            &current_id,
            &current_runtime_name,
        ) {
            return Err(RuntimeStoreError::NoUpdateAvailable);
        }

        let env_sha = sha256_hex(&raw);
        let pending_path = pending_envelope_path(channel_dir, self.config.target, self.config.protocol, &env_sha);
        write_atomic_fsync(&pending_path, &raw)?;

        Ok(DownloadTicket {
            target: self.config.target,
            protocol: self.config.protocol,
            recipe_id: manifest.id,
            channel_seq: manifest.channel_seq,
            artifact: manifest.runtime,
            is_channel_update: true,
            envelope_sha256: Some(env_sha),
        })
    }

    /// Verifies `archive_path` against `ticket.artifact`, extracts it into a
    /// staging directory, validates `amphora-runtime.json` and exact file/byte
    /// totals, atomically swaps it into `<runtimes_dir>/<name>`, and seals it
    /// read-only. Does not flip `active.json`.
    pub fn install_ticket(
        &self,
        ticket: DownloadTicket,
        archive_path: String,
        observer: Box<dyn ExtractObserver>,
        cancel: Arc<CancelToken>,
    ) -> Result<InstalledRuntimeInfo, RuntimeStoreError> {
        if ticket.target != self.config.target || ticket.protocol != self.config.protocol {
            return Err(RuntimeStoreError::TicketMismatch {
                detail: format!(
                    "ticket ({}/p{}) does not match store ({}/p{})",
                    ticket.target.slug(),
                    ticket.protocol,
                    self.config.target.slug(),
                    self.config.protocol
                ),
            });
        }
        if !is_safe_runtime_dir_name(&ticket.artifact.name) {
            return Err(RuntimeStoreError::TicketMismatch {
                detail: format!("unsafe runtime name '{}'", ticket.artifact.name),
            });
        }

        let runtimes_dir = Path::new(&self.config.runtimes_dir);
        fs::create_dir_all(runtimes_dir)?;
        let _lock = self.require_lock()?;
        let seq = STAGE_COUNTER.fetch_add(1, Ordering::Relaxed);
        let staging = runtimes_dir.join(format!(".staging-{}-{}-{seq}", ticket.artifact.name, std::process::id()));
        let _ = remove_tree_best_effort(&staging);

        let digest = ArchiveDigest { sha256: ticket.artifact.sha256.clone(), size: ticket.artifact.size };
        let limits = ExtractLimits { max_files: ticket.artifact.files, max_bytes: ticket.artifact.bytes };
        let options = InternalExtractOptions {
            allow_symlinks: self.config.target.allow_symlinks(),
            allow_gnu_long_names: false,
            strip_prefix: None,
            exclude_from_count: Some(RUNTIME_MANIFEST_FILE_NAME),
            ..InternalExtractOptions::default()
        };

        let summary = extract_archive_internal(
            Path::new(&archive_path),
            &staging,
            &digest,
            limits,
            options,
            observer.as_ref(),
            &cancel,
        )?;

        let result = (|| -> Result<InstalledRuntimeInfo, RuntimeStoreError> {
            let manifest =
                read_runtime_manifest(&staging).map_err(|detail| RuntimeStoreError::ManifestMismatch { detail })?;
            validate_runtime_manifest(&manifest, self.config.target, &ticket.artifact)
                .map_err(|detail| RuntimeStoreError::ManifestMismatch { detail })?;
            if summary.files != manifest.files || summary.bytes != manifest.bytes {
                return Err(RuntimeStoreError::ManifestMismatch {
                    detail: format!(
                        "archive holds {} files / {} bytes, manifest says {} / {}",
                        summary.files, summary.bytes, manifest.files, manifest.bytes
                    ),
                });
            }
            let allow_sym = self.config.target.allow_symlinks();
            if !verify_runtime_entry_exists(&staging, &manifest.loader, allow_sym)
                || !verify_runtime_entry_exists(&staging, &manifest.server, allow_sym)
            {
                return Err(RuntimeStoreError::ManifestMismatch {
                    detail: "manifest loader or server missing from archive".to_owned(),
                });
            }

            let target_dir = runtimes_dir.join(&ticket.artifact.name);
            let trash_dir = runtimes_dir.join(format!(".trash-{}-{}-{seq}", ticket.artifact.name, std::process::id()));
            let mut moved_old = false;
            if target_dir.exists() {
                set_owner_writable(&target_dir);
                fs::rename(&target_dir, &trash_dir)?;
                moved_old = true;
            }
            if let Err(err) = fs::rename(&staging, &target_dir) {
                if moved_old {
                    let _ = fs::rename(&trash_dir, &target_dir);
                    seal_directories_read_only(&target_dir);
                }
                return Err(err.into());
            }
            fsync_dir(runtimes_dir);
            seal_directories_read_only(&target_dir);
            if moved_old {
                let _ = remove_tree_best_effort(&trash_dir);
            }
            Ok(InstalledRuntimeInfo { manifest, dir: target_dir.to_string_lossy().into_owned() })
        })();

        if result.is_err() {
            let _ = remove_tree_best_effort(&staging);
        }
        result
    }

    /// Atomically promotes a staged `DownloadTicket` to the persisted active
    /// channel override (`<target>-p<protocol>.active.json`) and cleans stale
    /// runtime directories while retaining the N-1 bundled fallback slot.
    pub fn commit_channel_ticket(
        &self,
        ticket: DownloadTicket,
        keep_extra: Vec<String>,
    ) -> Result<ChannelRuntimeManifest, RuntimeStoreError> {
        let _lock = self.require_lock()?;
        if !ticket.is_channel_update {
            return Err(RuntimeStoreError::TicketMismatch { detail: "ticket is not a channel update".to_owned() });
        }
        let Some(env_sha) = ticket.envelope_sha256.as_deref() else {
            return Err(RuntimeStoreError::TicketMismatch {
                detail: "channel ticket missing envelope digest".to_owned(),
            });
        };
        if self.inspect_installed_ref(&ticket.artifact).is_none() {
            return Err(RuntimeStoreError::NotInstalled { name: ticket.artifact.name });
        }

        let channel_dir = Path::new(&self.config.channel_dir);
        let pending_path = pending_envelope_path(channel_dir, self.config.target, self.config.protocol, env_sha);
        let raw = fs::read(&pending_path)
            .map_err(|_| RuntimeStoreError::TicketMismatch { detail: "pending signed envelope missing".to_owned() })?;
        if sha256_hex(&raw) != env_sha.to_ascii_lowercase() {
            let _ = fs::remove_file(&pending_path);
            return Err(RuntimeStoreError::TicketMismatch {
                detail: "pending signed envelope digest mismatch".to_owned(),
            });
        }

        let (_, manifest) =
            verify_envelope_bytes(&raw, self.config.target, self.config.protocol, &self.config.trusted_keys, None)
                .map_err(|reason| RuntimeStoreError::TicketMismatch {
                    detail: format!("pending signed envelope failed verification ({reason})"),
                })?;
        if manifest.runtime != ticket.artifact || manifest.id != ticket.recipe_id {
            return Err(RuntimeStoreError::TicketMismatch {
                detail: "pending envelope does not match ticket artifact".to_owned(),
            });
        }
        // L2: enforce monotonic progression against any currently active channel override.
        if let Some(current_active) = self.load_active_channel()
            && !is_newer_update(
                manifest.channel_seq,
                &manifest.id,
                &manifest.runtime.name,
                current_active.channel_seq,
                &current_active.id,
                &current_active.runtime.name,
            )
        {
            let _ = fs::remove_file(&pending_path);
            return Err(RuntimeStoreError::TicketMismatch {
                detail: format!(
                    "ticket {} (seq {}) is not newer than active {} (seq {})",
                    manifest.id, manifest.channel_seq, current_active.id, current_active.channel_seq
                ),
            });
        }

        let active_path = active_envelope_path(channel_dir, self.config.target, self.config.protocol);
        write_atomic_fsync(&active_path, &raw)?;
        let _ = fs::remove_file(&pending_path);

        let mut keep: Vec<String> = vec![ticket.artifact.name, self.config.bundled.artifact.name.clone()];
        keep.extend(keep_extra);
        let _ = self.clean_stale_locked(keep);
        Ok(manifest)
    }

    /// Removes the pending envelope file for a failed or cancelled channel ticket.
    pub fn discard_ticket(&self, ticket: DownloadTicket) {
        if let Some(env_sha) = ticket.envelope_sha256 {
            let path = pending_envelope_path(
                Path::new(&self.config.channel_dir),
                self.config.target,
                self.config.protocol,
                &env_sha,
            );
            let _ = fs::remove_file(path);
        }
    }

    /// Reverts from a channel override back to the bundled runtime offline.
    /// Pre-checks that the bundled runtime is verified on disk BEFORE touching
    /// `active.json` or reclaiming the channel runtime, so offline users can
    /// never be stranded without a working runtime (H3).
    pub fn rollback_to_bundled(&self) -> Result<InstalledRuntimeInfo, RuntimeStoreError> {
        let _lock = self.require_lock()?;
        let channel_dir = Path::new(&self.config.channel_dir);
        let active_path = active_envelope_path(channel_dir, self.config.target, self.config.protocol);
        if !active_path.is_file() {
            return Err(RuntimeStoreError::AlreadyBundled);
        }
        let Some(restored) = self.inspect_installed_ref(&self.config.bundled.artifact) else {
            return Err(RuntimeStoreError::BundledNotInstalled { name: self.config.bundled.artifact.name.clone() });
        };
        fs::remove_file(&active_path)?;
        fsync_dir(channel_dir);
        let _ = self.clean_stale_locked(vec![self.config.bundled.artifact.name.clone()]);
        Ok(restored)
    }

    /// Clears any active override and deletes all installed runtime trees.
    pub fn clear_active_and_remove_all(&self) -> Result<(), RuntimeStoreError> {
        let _lock = self.require_lock()?;
        let channel_dir = Path::new(&self.config.channel_dir);
        let active_path = active_envelope_path(channel_dir, self.config.target, self.config.protocol);
        if active_path.is_file() {
            let _ = fs::remove_file(&active_path);
            fsync_dir(channel_dir);
        }
        let _ = sweep_channel_junk(channel_dir, self.config.target, self.config.protocol);
        let _ = self.clean_stale_locked(vec![]);
        Ok(())
    }

    /// Deletes every directory/file directly under `runtimes_dir` whose name is
    /// not in `keep_names` (always preserving the advisory `.store.lock` file).
    pub fn clean_stale(&self, keep_names: Vec<String>) -> Result<u32, RuntimeStoreError> {
        let _lock = self.require_lock()?;
        self.clean_stale_locked(keep_names)
    }

    /// Deep verification of an installed runtime tree: walks regular files
    /// without following symlinks and checks manifest + totals excluding
    /// `amphora-runtime.json`.
    pub fn verify_installed(&self, artifact: RuntimeArtifact) -> VerifyReport {
        let Some(installed) = self.inspect_installed_ref(&artifact) else {
            return VerifyReport {
                ok: false,
                found_files: 0,
                expected_files: artifact.files,
                found_bytes: 0,
                expected_bytes: artifact.bytes,
                reason: Some("runtime_not_installed".to_owned()),
            };
        };
        let root = Path::new(&installed.dir);
        let (found_files, found_bytes) = match measure_regular_payload(root) {
            Ok(totals) => totals,
            Err(err) => {
                return VerifyReport {
                    ok: false,
                    found_files: 0,
                    expected_files: installed.manifest.files,
                    found_bytes: 0,
                    expected_bytes: installed.manifest.bytes,
                    reason: Some(format!("io_error: {err}")),
                };
            }
        };
        if found_files != installed.manifest.files {
            return VerifyReport {
                ok: false,
                found_files,
                expected_files: installed.manifest.files,
                found_bytes,
                expected_bytes: installed.manifest.bytes,
                reason: Some("file_count_mismatch".to_owned()),
            };
        }
        if found_bytes != installed.manifest.bytes {
            return VerifyReport {
                ok: false,
                found_files,
                expected_files: installed.manifest.files,
                found_bytes,
                expected_bytes: installed.manifest.bytes,
                reason: Some("size_mismatch".to_owned()),
            };
        }
        VerifyReport {
            ok: true,
            found_files,
            expected_files: installed.manifest.files,
            found_bytes,
            expected_bytes: installed.manifest.bytes,
            reason: None,
        }
    }
}

impl RuntimeStore {
    fn try_acquire_lock(&self) -> Result<Option<fs::File>, RuntimeStoreError> {
        let runtimes_dir = Path::new(&self.config.runtimes_dir);
        fs::create_dir_all(runtimes_dir)?;
        let lock_file = fs::OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .truncate(false)
            .open(runtimes_dir.join(STORE_LOCK_FILE))?;
        match lock_file.try_lock() {
            Ok(()) => Ok(Some(lock_file)),
            Err(fs::TryLockError::WouldBlock) => Ok(None),
            Err(fs::TryLockError::Error(err)) => Err(err.into()),
        }
    }

    fn require_lock(&self) -> Result<fs::File, RuntimeStoreError> {
        self.try_acquire_lock()?.ok_or(RuntimeStoreError::Busy)
    }

    fn clean_stale_locked(&self, keep_names: Vec<String>) -> Result<u32, RuntimeStoreError> {
        let runtimes_dir = Path::new(&self.config.runtimes_dir);
        if !runtimes_dir.is_dir() {
            return Ok(0);
        }
        let keep: HashSet<String> = keep_names.into_iter().collect();
        let mut removed = 0u32;
        for entry in fs::read_dir(runtimes_dir)? {
            let entry = entry?;
            let name = entry.file_name().to_string_lossy().into_owned();
            if name == STORE_LOCK_FILE {
                continue;
            }
            if !keep.contains(&name) && remove_tree_best_effort(&entry.path()).is_ok() {
                removed += 1;
            }
        }
        Ok(removed)
    }

    fn inspect_installed_ref(&self, artifact: &RuntimeArtifact) -> Option<InstalledRuntimeInfo> {
        if !is_safe_runtime_dir_name(&artifact.name) {
            return None;
        }
        let dir = Path::new(&self.config.runtimes_dir).join(&artifact.name);
        if !dir.is_dir() {
            return None;
        }
        let manifest = read_runtime_manifest(&dir).ok()?;
        validate_runtime_manifest(&manifest, self.config.target, artifact).ok()?;
        let allow_sym = self.config.target.allow_symlinks();
        if !verify_runtime_entry_exists(&dir, &manifest.loader, allow_sym)
            || !verify_runtime_entry_exists(&dir, &manifest.server, allow_sym)
        {
            return None;
        }
        Some(InstalledRuntimeInfo { manifest, dir: dir.to_string_lossy().into_owned() })
    }
}

fn is_safe_runtime_dir_name(name: &str) -> bool {
    !name.is_empty()
        && !name.starts_with('.')
        && !name.contains('/')
        && !name.contains('\\')
        && !name.contains('\0')
        && name != ".."
}

fn set_owner_writable(path: &Path) {
    if let Ok(meta) = fs::symlink_metadata(path) {
        let mut perms = meta.permissions();
        perms.set_mode(perms.mode() | 0o700);
        let _ = fs::set_permissions(path, perms);
    }
}

fn seal_directories_read_only(root: &Path) {
    fn visit(dir: &Path) {
        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                if let Ok(ft) = entry.file_type()
                    && ft.is_dir()
                    && !ft.is_symlink()
                {
                    visit(&entry.path());
                }
            }
        }
        if let Ok(meta) = fs::symlink_metadata(dir)
            && meta.is_dir()
            && !meta.file_type().is_symlink()
        {
            let mut perms = meta.permissions();
            perms.set_mode(perms.mode() & !0o222);
            let _ = fs::set_permissions(dir, perms);
        }
    }
    visit(root);
}

fn measure_regular_payload(root: &Path) -> io::Result<(u64, u64)> {
    fn walk(dir: &Path, is_root: bool, files: &mut u64, bytes: &mut u64) -> io::Result<()> {
        for entry in fs::read_dir(dir)? {
            let entry = entry?;
            let meta = fs::symlink_metadata(entry.path())?;
            let ft = meta.file_type();
            if ft.is_symlink() {
                continue;
            }
            if ft.is_dir() {
                walk(&entry.path(), false, files, bytes)?;
            } else if ft.is_file() {
                if is_root && entry.file_name() == RUNTIME_MANIFEST_FILE_NAME {
                    continue;
                }
                *files += 1;
                *bytes += meta.len();
            }
        }
        Ok(())
    }
    let (mut files, mut bytes) = (0u64, 0u64);
    walk(root, true, &mut files, &mut bytes)?;
    Ok((files, bytes))
}

fn sweep_runtime_junk(runtimes_dir: &Path) -> u32 {
    let Ok(entries) = fs::read_dir(runtimes_dir) else {
        return 0;
    };
    let mut cleaned = 0u32;
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if (name.starts_with(".staging-") || name.starts_with(".trash-") || name.starts_with(".tmp-"))
            && remove_tree_best_effort(&entry.path()).is_ok()
        {
            cleaned += 1;
        }
    }
    cleaned
}

fn sweep_channel_junk(channel_dir: &Path, target: RuntimeTarget, protocol: u32) -> u32 {
    let Ok(entries) = fs::read_dir(channel_dir) else {
        return 0;
    };
    let pending_prefix = format!("{}-p{protocol}.pending.", target.slug());
    let mut cleaned = 0u32;
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if (name.ends_with(".tmp") || name.starts_with(&pending_prefix)) && fs::remove_file(entry.path()).is_ok() {
            cleaned += 1;
        }
    }
    cleaned
}

#[cfg(test)]
mod tests {
    use std::io::Write;
    use std::path::PathBuf;

    use ed25519_dalek::{Signer, SigningKey};
    use tar::{Builder, EntryType, Header};

    use super::*;
    use crate::archive::{ExtractProgress, ExtractSummary};
    use crate::crypto::{canonical_channel_message, hex_encode, parse_rfc3339_utc_ms};
    use crate::runtime::channel::{
        ChannelMeta, ChannelSyncConfig, ChannelSyncStatus, ChannelSyncStep, HttpGetResponse, RUNTIME_CHANNEL_KIND,
        RuntimeChannelSession,
    };
    use crate::runtime::manifest::WineInfo;

    struct NoopObserver;
    impl ExtractObserver for NoopObserver {
        fn on_progress(&self, _progress: ExtractProgress) {}
    }

    fn test_keypair() -> (SigningKey, TrustedPublicKey) {
        let sk = SigningKey::from_bytes(&[0x42u8; 32]);
        let pk = TrustedPublicKey { key_id: "test-key".to_owned(), public_key: sk.verifying_key().to_bytes().to_vec() };
        (sk, pk)
    }

    fn sign_manifest(
        sk: &SigningKey,
        manifest: &ChannelRuntimeManifest,
        updated_at: &str,
        expires_at: &str,
    ) -> (Vec<u8>, Vec<u8>) {
        let body = serde_json::to_vec(manifest).unwrap();
        let sha = sha256_hex(&body);
        let msg = canonical_channel_message(
            RUNTIME_CHANNEL_KIND,
            manifest.target.slug(),
            &format!("p{}", manifest.protocol),
            &sha,
            body.len() as u64,
            updated_at,
            expires_at,
        );
        let sig = sk.sign(&msg);
        let meta = ChannelMeta {
            target: manifest.target,
            protocol: manifest.protocol,
            id: manifest.id.clone(),
            sha256: sha,
            size: body.len() as u64,
            updated_at: updated_at.to_owned(),
            expires_at: expires_at.to_owned(),
            signature: Some(hex_encode(&sig.to_bytes())),
            key_id: Some("test-key".to_owned()),
        };
        (serde_json::to_vec(&meta).unwrap(), body)
    }

    fn build_runtime_archive(
        dir: &Path,
        target: RuntimeTarget,
        name: &str,
        extra_symlinks: &[(&str, &str)],
    ) -> (PathBuf, RuntimeArtifact) {
        let payload: Vec<(&str, u32, &[u8])> = match target {
            RuntimeTarget::AndroidArm64Bionic => vec![
                ("bin/wineserver", 0o755, b"wineserver"),
                ("lib/wine/aarch64-unix/wine", 0o755, b"wine-loader"),
                ("lib/libfreetype.so", 0o644, b"ft"),
            ],
            RuntimeTarget::MacosArm64Darwin => vec![
                ("bin/wineserver", 0o755, b"wineserver"),
                ("lib/wine/aarch64-unix/wine.app/Contents/MacOS/wine", 0o755, b"mac-wine"),
                ("lib/libvulkan_kosmickrisp.dylib", 0o755, b"kk-dylib"),
            ],
        };
        let files = payload.len() as u64;
        let bytes: u64 = payload.iter().map(|(_, _, b)| b.len() as u64).sum();

        let manifest = RuntimeManifest {
            target,
            name: name.to_owned(),
            abi: target.expected_abi().to_owned(),
            min_sdk: if target == RuntimeTarget::AndroidArm64Bionic { Some(30) } else { None },
            min_os: if target == RuntimeTarget::MacosArm64Darwin { Some("27.0".to_owned()) } else { None },
            wine: WineInfo {
                version: "11.0".to_owned(),
                commit: "dce50f8c3ee4".to_owned(),
                upstream_tag: Some("proton-11".to_owned()),
                tag: None,
                archs: vec!["aarch64".to_owned(), "arm64ec".to_owned()],
            },
            fex: None,
            dxvk: None,
            vkd3d: None,
            mesa: None,
            kosmickrisp: None,
            dxmt: None,
            mullion: None,
            media: None,
            fossilize: None,
            loader: match target {
                RuntimeTarget::AndroidArm64Bionic => "lib/wine/aarch64-unix/wine".to_owned(),
                RuntimeTarget::MacosArm64Darwin => "bin/wine".to_owned(),
            },
            server: "bin/wineserver".to_owned(),
            library_path: vec!["lib".to_owned()],
            files,
            bytes,
        };
        let manifest_bytes = serde_json::to_vec_pretty(&manifest).unwrap();

        let mut tar = Builder::new(Vec::new());
        let append_file = |tar: &mut Builder<Vec<u8>>, path: &str, mode: u32, data: &[u8]| {
            let mut h = Header::new_ustar();
            h.set_entry_type(EntryType::Regular);
            h.set_mode(mode);
            h.set_size(data.len() as u64);
            h.set_path(path).unwrap();
            h.set_cksum();
            tar.append(&h, data).unwrap();
        };
        append_file(&mut tar, RUNTIME_MANIFEST_FILE_NAME, 0o644, &manifest_bytes);
        for (p, m, d) in payload {
            append_file(&mut tar, p, m, d);
        }
        for (link_path, link_target) in extra_symlinks {
            let mut h = Header::new_ustar();
            h.set_entry_type(EntryType::Symlink);
            h.set_mode(0o777);
            h.set_size(0);
            h.set_path(link_path).unwrap();
            h.set_link_name(link_target).unwrap();
            h.set_cksum();
            tar.append(&h, io::empty()).unwrap();
        }
        let tar_bytes = tar.into_inner().unwrap();
        let mut xz = lzma_rust2::XzWriter::new(Vec::new(), lzma_rust2::XzOptions::default()).unwrap();
        xz.write_all(&tar_bytes).unwrap();
        let archive_bytes = xz.finish().unwrap();

        let archive_path = dir.join(format!("{name}.tar.xz"));
        fs::write(&archive_path, &archive_bytes).unwrap();
        let artifact = RuntimeArtifact {
            name: name.to_owned(),
            url: format!("https://github.com/amphora-build/amphora-engine/releases/download/{name}/{name}.tar.xz"),
            sha256: sha256_hex(&archive_bytes),
            size: archive_bytes.len() as u64,
            files,
            bytes,
        };
        (archive_path, artifact)
    }

    fn sync_channel(
        channel_dir: &Path,
        target: RuntimeTarget,
        key: &TrustedPublicKey,
        meta_bytes: Vec<u8>,
        body_bytes: Vec<u8>,
        now_ms: i64,
    ) -> (ChannelSyncStatus, Option<ChannelRuntimeManifest>) {
        let session = RuntimeChannelSession::new(ChannelSyncConfig {
            base_url: Some("https://cache.amphora.build".to_owned()),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target,
            protocol: 1,
            trusted_keys: vec![key.clone()],
            force: true,
        });
        let step1 = session.begin(now_ms);
        assert!(matches!(step1, ChannelSyncStep::Fetch { .. }));
        let step2 = session.advance(HttpGetResponse { status_code: 200, body: meta_bytes }, now_ms);
        match step2 {
            ChannelSyncStep::Fetch { .. } => {
                match session.advance(HttpGetResponse { status_code: 200, body: body_bytes }, now_ms) {
                    ChannelSyncStep::Done { status, manifest } => (status, manifest),
                    other => panic!("expected Done, got {other:?}"),
                }
            }
            ChannelSyncStep::Done { status, manifest } => (status, manifest),
        }
    }

    #[test]
    fn full_lifecycle_install_ota_race_protection_rollback_and_offline_expiry() {
        let tmp = tempfile::tempdir().unwrap();
        let runtimes_dir = tmp.path().join("runtimes");
        let channel_dir = tmp.path().join("channel");
        let (sk, pk) = test_keypair();
        let t_now = parse_rfc3339_utc_ms("2026-12-19T12:00:00Z").unwrap();

        let (arc29, art29) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-29", &[]);
        let (arc30, art30) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-30", &[]);
        let (_arc31, art31) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-31", &[]);

        let store = RuntimeStore::new(RuntimeStoreConfig {
            runtimes_dir: runtimes_dir.to_string_lossy().into_owned(),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            bundled: BundledRuntimeRef {
                recipe_id: "2026.12-m3.29".to_owned(),
                channel_seq: 29,
                artifact: art29.clone(),
            },
            trusted_keys: vec![pk.clone()],
        });

        // 1. Install bundled runtime and verify
        let bundled_ticket = store.ticket_for_artifact("2026.12-m3.29".to_owned(), 29, art29.clone());
        let installed29 = store
            .install_ticket(
                bundled_ticket,
                arc29.to_string_lossy().into_owned(),
                Box::new(NoopObserver),
                CancelToken::new(),
            )
            .unwrap();
        assert_eq!(installed29.manifest.name, "rt-29");
        assert!(store.verify_installed(art29.clone()).ok);

        // 2. Sync signed v30 channel and prepare content-bound ticket
        let ch30 = ChannelRuntimeManifest {
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            id: "2026.12-m3.30".to_owned(),
            channel_seq: 30,
            updated_at: "2026-12-19T10:00:00Z".to_owned(),
            runtime: art30.clone(),
            components: vec!["wine".to_owned(), "fex".to_owned()],
            mono: None,
            notes: Some("v30".to_owned()),
        };
        let (meta30, body30) = sign_manifest(&sk, &ch30, "2026-12-19T10:00:00Z", "2027-01-18T10:00:00Z");
        let (status, synced) =
            sync_channel(&channel_dir, RuntimeTarget::AndroidArm64Bionic, &pk, meta30, body30, t_now);
        assert_eq!(status, ChannelSyncStatus::Updated);
        assert_eq!(synced.unwrap().id, "2026.12-m3.30");

        let ticket30 = store.prepare_channel_update(29, "2026.12-m3.29".to_owned(), "rt-29".to_owned(), t_now).unwrap();

        // 3. RACE TEST: before v30 commits, background OTA syncs v31 into cached.json!
        let ch31 = ChannelRuntimeManifest {
            id: "2026.12-m3.31".to_owned(),
            channel_seq: 31,
            runtime: art31.clone(),
            ..ch30.clone()
        };
        let (meta31, body31) = sign_manifest(&sk, &ch31, "2026-12-19T11:00:00Z", "2027-01-18T11:00:00Z");
        let (st31, _) = sync_channel(&channel_dir, RuntimeTarget::AndroidArm64Bionic, &pk, meta31, body31, t_now);
        assert_eq!(st31, ChannelSyncStatus::Updated);

        // Install and commit ticket30 -> active MUST be v30 (never v31!) and rt-29 retained as N-1
        store
            .install_ticket(
                ticket30.clone(),
                arc30.to_string_lossy().into_owned(),
                Box::new(NoopObserver),
                CancelToken::new(),
            )
            .unwrap();
        let committed = store.commit_channel_ticket(ticket30, vec![]).unwrap();
        assert_eq!(committed.id, "2026.12-m3.30");
        assert_eq!(committed.runtime.name, "rt-30");
        assert!(runtimes_dir.join("rt-29").is_dir(), "N-1 bundled runtime must be retained");
        assert!(runtimes_dir.join("rt-30").is_dir());

        // 4. OFFLINE EXPIRY TEST: 60 days later, cached v31 is expired (not offered),
        //    but already-committed active v30 STILL boots cleanly on recover()!
        let t_future = parse_rfc3339_utc_ms("2027-02-20T00:00:00Z").unwrap();
        assert!(store.load_cached_channel(t_future).is_none(), "expired cached update must be rejected");
        let rec = store.recover().unwrap();
        assert_eq!(rec.source, RuntimeSourceKind::Channel);
        assert_eq!(rec.active_channel.unwrap().id, "2026.12-m3.30");
        assert_eq!(rec.installed.unwrap().manifest.name, "rt-30");

        // 5. Offline N-1 rollback restores rt-29 immediately and deletes rt-30
        let restored = store.rollback_to_bundled().unwrap();
        assert_eq!(restored.manifest.name, "rt-29");
        assert!(!runtimes_dir.join("rt-30").exists());
    }

    #[test]
    fn macos_runtime_with_relative_symlinks_and_crash_recovery() {
        let tmp = tempfile::tempdir().unwrap();
        let runtimes_dir = tmp.path().join("runtimes");
        let channel_dir = tmp.path().join("channel");
        let (_, pk) = test_keypair();

        let symlinks = [
            ("bin/wine", "../lib/wine/aarch64-unix/wine.app/Contents/MacOS/wine"),
            ("lib/wine/aarch64-unix/libvulkan_kosmickrisp.dylib", "../../libvulkan_kosmickrisp.dylib"),
        ];
        let (arc, art) = build_runtime_archive(tmp.path(), RuntimeTarget::MacosArm64Darwin, "mac-rt-1", &symlinks);

        // Plant simulated crash leftovers before recover()
        fs::create_dir_all(runtimes_dir.join(".staging-aborted")).unwrap();
        fs::write(runtimes_dir.join(".staging-aborted/partial"), b"junk").unwrap();
        fs::create_dir_all(runtimes_dir.join(".trash-old")).unwrap();
        fs::create_dir_all(&channel_dir).unwrap();
        fs::write(channel_dir.join("macos-arm64-darwin-p1.pending.deadbeef.json"), b"partial").unwrap();
        fs::write(channel_dir.join("macos-arm64-darwin-p1.active.json"), b"{corrupt").unwrap();

        let store = RuntimeStore::new(RuntimeStoreConfig {
            runtimes_dir: runtimes_dir.to_string_lossy().into_owned(),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::MacosArm64Darwin,
            protocol: 1,
            bundled: BundledRuntimeRef { recipe_id: "2026.12-mac.1".to_owned(), channel_seq: 1, artifact: art.clone() },
            trusted_keys: vec![pk],
        });

        let rec = store.recover().unwrap();
        assert_eq!(rec.source, RuntimeSourceKind::Bundled);
        assert!(rec.cleaned_entries >= 3);
        assert!(!runtimes_dir.join(".staging-aborted").exists());
        assert!(!runtimes_dir.join(".trash-old").exists());
        assert!(!channel_dir.join("macos-arm64-darwin-p1.active.json").exists());

        let ticket = store.ticket_for_artifact("2026.12-mac.1".to_owned(), 1, art.clone());
        let installed = store
            .install_ticket(ticket, arc.to_string_lossy().into_owned(), Box::new(NoopObserver), CancelToken::new())
            .unwrap();
        assert_eq!(installed.manifest.target, RuntimeTarget::MacosArm64Darwin);
        let dir = Path::new(&installed.dir);
        assert_eq!(fs::read(dir.join("bin/wine")).unwrap(), b"mac-wine");
        assert_eq!(fs::read(dir.join("lib/wine/aarch64-unix/libvulkan_kosmickrisp.dylib")).unwrap(), b"kk-dylib");
        let report = store.verify_installed(art);
        assert!(report.ok, "verify failed: {report:?}");
        assert_eq!(report.found_files, 3);
        let _ = ExtractSummary { files: report.found_files, bytes: report.found_bytes };
    }

    #[test]
    fn channel_rejects_expired_and_cross_target_manifests() {
        let tmp = tempfile::tempdir().unwrap();
        let (sk, pk) = test_keypair();
        let (_, art) = build_runtime_archive(tmp.path(), RuntimeTarget::MacosArm64Darwin, "mac-rt-2", &[]);
        let mac_manifest = ChannelRuntimeManifest {
            target: RuntimeTarget::MacosArm64Darwin,
            protocol: 1,
            id: "2026.12-mac.2".to_owned(),
            channel_seq: 2,
            updated_at: "2026-12-01T00:00:00Z".to_owned(),
            runtime: art,
            components: vec!["wine".to_owned()],
            mono: None,
            notes: None,
        };
        let (meta, body) = sign_manifest(&sk, &mac_manifest, "2026-12-01T00:00:00Z", "2026-12-10T00:00:00Z");

        // 1. Expired at 2026-12-19
        let t_late = parse_rfc3339_utc_ms("2026-12-19T00:00:00Z").unwrap();
        let (status, _) =
            sync_channel(tmp.path(), RuntimeTarget::MacosArm64Darwin, &pk, meta.clone(), body.clone(), t_late);
        assert_eq!(status, ChannelSyncStatus::Rejected { reason: "expired".to_owned() });

        // 2. Cross-target replay (macOS signed manifest fed into Android session)
        let t_ok = parse_rfc3339_utc_ms("2026-12-05T00:00:00Z").unwrap();
        let (status, _) = sync_channel(tmp.path(), RuntimeTarget::AndroidArm64Bionic, &pk, meta, body, t_ok);
        assert_eq!(status, ChannelSyncStatus::Rejected { reason: "target_mismatch".to_owned() });
    }

    #[test]
    fn channel_handles_409_retry_ttl_backoff_and_up_to_date() {
        let tmp = tempfile::tempdir().unwrap();
        let (sk, pk) = test_keypair();
        let (_, art) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-40", &[]);
        let manifest = ChannelRuntimeManifest {
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            id: "2026.12-m3.40".to_owned(),
            channel_seq: 40,
            updated_at: "2026-12-19T10:00:00Z".to_owned(),
            runtime: art,
            components: vec!["wine".to_owned()],
            mono: None,
            notes: None,
        };
        let (meta, body) = sign_manifest(&sk, &manifest, "2026-12-19T10:00:00Z", "2027-01-18T10:00:00Z");
        let t0 = parse_rfc3339_utc_ms("2026-12-19T12:00:00Z").unwrap();

        let mk = |force: bool| {
            RuntimeChannelSession::new(ChannelSyncConfig {
                base_url: Some("https://cache.amphora.build".to_owned()),
                channel_dir: tmp.path().to_string_lossy().into_owned(),
                target: RuntimeTarget::AndroidArm64Bionic,
                protocol: 1,
                trusted_keys: vec![pk.clone()],
                force,
            })
        };

        // 409 on first body fetch triggers one meta re-fetch, then succeeds
        let s = mk(true);
        assert!(matches!(s.begin(t0), ChannelSyncStep::Fetch { .. }));
        assert!(matches!(
            s.advance(HttpGetResponse { status_code: 200, body: meta.clone() }, t0),
            ChannelSyncStep::Fetch { .. }
        ));
        let retry_meta = s.advance(HttpGetResponse { status_code: 409, body: vec![] }, t0);
        assert!(matches!(retry_meta, ChannelSyncStep::Fetch { ref request } if request.url.ends_with(".meta.json")));
        assert!(matches!(
            s.advance(HttpGetResponse { status_code: 200, body: meta.clone() }, t0),
            ChannelSyncStep::Fetch { .. }
        ));
        let done = s.advance(HttpGetResponse { status_code: 200, body: body.clone() }, t0);
        assert!(matches!(done, ChannelSyncStep::Done { status: ChannelSyncStatus::Updated, manifest: Some(_) }));

        // Non-forced check within 6h TTL skips network
        assert!(matches!(
            mk(false).begin(t0 + 60_000),
            ChannelSyncStep::Done { status: ChannelSyncStatus::TtlSkip, manifest: None }
        ));

        // Forced check with unchanged meta returns UpToDate without fetching body
        let s2 = mk(true);
        assert!(matches!(s2.begin(t0 + 60_000), ChannelSyncStep::Fetch { .. }));
        let up_to_date = s2.advance(HttpGetResponse { status_code: 200, body: meta }, t0 + 60_000);
        assert!(matches!(up_to_date, ChannelSyncStep::Done { status: ChannelSyncStatus::UpToDate, manifest: Some(_) }));
    }

    #[test]
    fn failed_reinstall_preserves_existing_runtime_and_bundled_overtakes_active() {
        let tmp = tempfile::tempdir().unwrap();
        let runtimes_dir = tmp.path().join("runtimes");
        let channel_dir = tmp.path().join("channel");
        let (sk, pk) = test_keypair();
        let t_now = parse_rfc3339_utc_ms("2026-12-19T12:00:00Z").unwrap();

        let (arc30, art30) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-30", &[]);
        let (_arc31, art31) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-31", &[]);

        let store30 = RuntimeStore::new(RuntimeStoreConfig {
            runtimes_dir: runtimes_dir.to_string_lossy().into_owned(),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            bundled: BundledRuntimeRef {
                recipe_id: "2026.12-m3.29".to_owned(),
                channel_seq: 29,
                artifact: art30.clone(),
            },
            trusted_keys: vec![pk.clone()],
        });

        let ticket = store30.ticket_for_artifact("2026.12-m3.29".to_owned(), 29, art30.clone());
        store30
            .install_ticket(
                ticket.clone(),
                arc30.to_string_lossy().into_owned(),
                Box::new(NoopObserver),
                CancelToken::new(),
            )
            .unwrap();

        // Attempt reinstall with corrupt archive -> must fail and keep rt-30 intact
        let corrupt = tmp.path().join("corrupt.tar.xz");
        fs::write(&corrupt, b"not xz").unwrap();
        assert!(
            store30
                .install_ticket(
                    ticket,
                    corrupt.to_string_lossy().into_owned(),
                    Box::new(NoopObserver),
                    CancelToken::new()
                )
                .is_err()
        );
        assert!(store30.verify_installed(art30.clone()).ok);

        // Activate channel v30, then simulate APK upgrade where bundled is now v31
        let ch30 = ChannelRuntimeManifest {
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            id: "2026.12-m3.30".to_owned(),
            channel_seq: 30,
            updated_at: "2026-12-19T10:00:00Z".to_owned(),
            runtime: art30.clone(),
            components: vec!["wine".to_owned()],
            mono: None,
            notes: None,
        };
        let (meta30, body30) = sign_manifest(&sk, &ch30, "2026-12-19T10:00:00Z", "2027-01-18T10:00:00Z");
        sync_channel(&channel_dir, RuntimeTarget::AndroidArm64Bionic, &pk, meta30, body30, t_now);
        let ch_ticket =
            store30.prepare_channel_update(29, "2026.12-m3.29".to_owned(), "rt-29".to_owned(), t_now).unwrap();
        store30.commit_channel_ticket(ch_ticket, vec![]).unwrap();

        let store31 = RuntimeStore::new(RuntimeStoreConfig {
            runtimes_dir: runtimes_dir.to_string_lossy().into_owned(),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            bundled: BundledRuntimeRef { recipe_id: "2026.12-m3.31".to_owned(), channel_seq: 31, artifact: art31 },
            trusted_keys: vec![pk],
        });
        let rec = store31.recover().unwrap();
        assert_eq!(rec.source, RuntimeSourceKind::Bundled);
        assert!(!rec.can_rollback);
        assert!(store31.load_active_channel().is_none());

        // Monotonic ordering checks
        assert!(is_newer_update(30, "2026.12-m3.30", "a", 29, "2026.12-m3.29", "b"));
        assert!(!is_newer_update(29, "2026.12-m3.29", "a", 30, "2026.12-m3.30", "b"));
        assert!(is_newer_update(1, "2026.12-mac.1", "a", 0, "dev-bundled", "b"));
        assert!(is_newer_update(0, "2027.01-m3.1", "a", 0, "2026.12-m3.99", "b"));
        assert!(!is_newer_update(0, "garbage", "a", 0, "2026.12-m3.29", "b"));
    }

    #[test]
    fn rollback_refuses_when_bundled_not_on_disk_and_monotonic_downgrade_blocked() {
        let tmp = tempfile::tempdir().unwrap();
        let runtimes_dir = tmp.path().join("runtimes");
        let channel_dir = tmp.path().join("channel");
        let (sk, pk) = test_keypair();
        let t_now = parse_rfc3339_utc_ms("2026-12-19T12:00:00Z").unwrap();

        let (_arc29, art29) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-29", &[]);
        let (arc30, art30) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-30", &[]);
        let (arc31, art31) = build_runtime_archive(tmp.path(), RuntimeTarget::AndroidArm64Bionic, "rt-31", &[]);

        // Fresh install: bundled rt-29 is NEVER installed; user upgrades directly to OTA rt-30.
        let store = RuntimeStore::new(RuntimeStoreConfig {
            runtimes_dir: runtimes_dir.to_string_lossy().into_owned(),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            bundled: BundledRuntimeRef {
                recipe_id: "2026.12-m3.29".to_owned(),
                channel_seq: 29,
                artifact: art29.clone(),
            },
            trusted_keys: vec![pk.clone()],
        });

        let ch30 = ChannelRuntimeManifest {
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            id: "2026.12-m3.30".to_owned(),
            channel_seq: 30,
            updated_at: "2026-12-19T10:00:00Z".to_owned(),
            runtime: art30.clone(),
            components: vec!["wine".to_owned()],
            mono: None,
            notes: None,
        };
        let (meta30, body30) = sign_manifest(&sk, &ch30, "2026-12-19T10:00:00Z", "2027-01-18T10:00:00Z");
        sync_channel(&channel_dir, RuntimeTarget::AndroidArm64Bionic, &pk, meta30.clone(), body30.clone(), t_now);

        let t30 = store.prepare_channel_update(29, "2026.12-m3.29".to_owned(), "rt-29".to_owned(), t_now).unwrap();
        store
            .install_ticket(
                t30.clone(),
                arc30.to_string_lossy().into_owned(),
                Box::new(NoopObserver),
                CancelToken::new(),
            )
            .unwrap();
        store.commit_channel_ticket(t30, vec![]).unwrap();

        // H3: recover() must report can_rollback = false, and rollback_to_bundled must refuse WITHOUT deleting rt-30!
        let rec = store.recover().unwrap();
        assert_eq!(rec.source, RuntimeSourceKind::Channel);
        assert!(!rec.can_rollback);
        assert!(matches!(store.rollback_to_bundled(), Err(RuntimeStoreError::BundledNotInstalled { .. })));
        assert!(store.inspect_installed(art30.clone()).is_some(), "rt-30 must survive refused rollback");
        assert!(store.load_active_channel().is_some(), "active.json must survive refused rollback");

        // Upgrade to rt-31, then verify L1 rejects replaying older rt-30 meta (earlier updatedAt)
        let ch31 = ChannelRuntimeManifest {
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            id: "2026.12-m3.31".to_owned(),
            channel_seq: 31,
            updated_at: "2026-12-19T11:00:00Z".to_owned(),
            runtime: art31.clone(),
            components: vec!["wine".to_owned()],
            mono: None,
            notes: None,
        };
        let (meta31, body31) = sign_manifest(&sk, &ch31, "2026-12-19T11:00:00Z", "2027-01-18T11:00:00Z");
        sync_channel(&channel_dir, RuntimeTarget::AndroidArm64Bionic, &pk, meta31, body31, t_now);
        let t31 = store.prepare_channel_update(30, "2026.12-m3.30".to_owned(), "rt-30".to_owned(), t_now).unwrap();
        store
            .install_ticket(
                t31.clone(),
                arc31.to_string_lossy().into_owned(),
                Box::new(NoopObserver),
                CancelToken::new(),
            )
            .unwrap();
        store.commit_channel_ticket(t31, vec![]).unwrap();

        // Replay older meta30 -> rejected as downgrade (L1)
        let replay = RuntimeChannelSession::new(ChannelSyncConfig {
            base_url: Some("https://cache.example".to_owned()),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            trusted_keys: vec![pk.clone()],
            force: true,
        });
        assert!(matches!(replay.begin(t_now), ChannelSyncStep::Fetch { .. }));
        let replay_res = replay.advance(HttpGetResponse { status_code: 200, body: meta30 }, t_now);
        assert!(matches!(
            replay_res,
            ChannelSyncStep::Done { status: ChannelSyncStatus::Rejected { ref reason }, .. } if reason == "downgrade"
        ));

        // L3: Future-clock-jump `.checked` marker far beyond 6h max backoff must be ignored
        let checked = channel_dir.join("android-arm64-bionic-p1.checked");
        fs::write(&checked, format!("{}", t_now + 365 * 86_400 * 1000)).unwrap();
        let after_jump = RuntimeChannelSession::new(ChannelSyncConfig {
            base_url: Some("https://cache.example".to_owned()),
            channel_dir: channel_dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            protocol: 1,
            trusted_keys: vec![pk],
            force: false,
        });
        assert!(matches!(after_jump.begin(t_now), ChannelSyncStep::Fetch { .. }));

        // M1: intermediate symlink directory escaping root fails verify_runtime_entry_exists
        let outside_dir = tmp.path().join("outside");
        fs::create_dir_all(&outside_dir).unwrap();
        fs::write(outside_dir.join("wine"), b"evil").unwrap();
        let fake_rt = tmp.path().join("fake-rt");
        fs::create_dir_all(&fake_rt).unwrap();
        std::os::unix::fs::symlink(&outside_dir, fake_rt.join("bin")).unwrap();
        assert!(!verify_runtime_entry_exists(&fake_rt, "bin/wine", true));
        assert!(!verify_runtime_entry_exists(&fake_rt, "bin/wine", false));
    }
}
