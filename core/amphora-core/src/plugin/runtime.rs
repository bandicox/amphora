//! Host-driven Wasm plugin runtime, session orchestrator, Stage T `ArchiveJob`
//! bridge, and deterministic offline transcript record/replay.

use std::collections::{HashMap, HashSet, VecDeque};
use std::fs;
use std::io::{Cursor, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use amphora_plugin_proto::{
    ArchiveFormatKind, AuthSubmittedEvent, CancelOperationEvent, ErrorCode, GetGameEvent, HOST_PROTOCOL_VERSION,
    InitEvent, InstalledFile, KeyValue, KvValueEvent, LaunchPathBase, ListFeedGamesEvent, ListGamesEvent,
    PluginEffectBatch, PluginEffectPayload, PluginEvent, PluginEventPayload, PluginGame, PluginLaunchTarget,
    PrepareLaunchEvent, PrepareLaunchResultEffect, RunArchiveJobEffect, RunTransferJobEffect, SearchGamesEvent,
    SecretStatusEvent, SecretValueEvent, SignOutEvent, SourceAuthExpiredEvent, StartAuthEvent, StartInstallEvent,
    TransferDoneEvent,
};
use prost::Message;
use serde::{Deserialize, Serialize};

use crate::archive::{CancelToken, create_real_dirs_ci_no_symlinks, normalize_rel_path};
use crate::crypto::{decode_hex, hex_encode, is_valid_sha256_hex};
use crate::plugin::manifest::{
    DEFAULT_PLUGIN_FUEL_PER_CALL, DEFAULT_PLUGIN_MEMORY_BYTES, MAX_PLUGIN_FUEL_PER_CALL, MAX_PLUGIN_MEMORY_BYTES,
    MAX_WASM_MODULE_BYTES, MIN_PLUGIN_MEMORY_BYTES, PluginPackageManifest, is_strict_loopback_host, is_valid_plugin_id,
    parse_url_parts, validate_plugin_url, validate_secret_domain,
};
use crate::plugin::sandbox::{WasmPluginInstance, validate_wasm_module};
use crate::plugin::storage::{PluginOpRecord, PluginOpState, PluginStorage, ScopedKvStore};
use crate::transfer::archive_job::{ArchiveExtractFilter, run_archive_job_with_filter};
use crate::transfer::chunk_job::TransferSession;
use crate::transfer::model::{
    ArchiveFormat, ArchiveJobSpec, ByteFetcher, DigestAlgorithm, FetchRequest, FileItemSpec, HeaderPair, PieceCheck,
    PieceContainer, PieceDecrypt, PieceSpec, TransferError, TransferJobSpec, TransferLimits, TransferObserver,
    TransferProgress, TransferSource, TransferStreamSink, build_request_url,
};

const MAX_EFFECT_STEPS: usize = 1_024;
const MAX_TOTAL_EFFECTS: usize = 4_096;
const MAX_EFFECTS_PER_BATCH: usize = 32;
const MAX_AUTH_REFRESH_STEPS: usize = 16;
const MAX_AUTH_REFRESH_EFFECTS: usize = 32;
const MAX_HTTP_RESPONSE_BYTES: usize = 32 * 1024 * 1024;
const MAX_SECRET_PUT_BYTES: usize = 64 * 1024;
const MAX_SCANNED_FILES: usize = 65_536;
const MAX_TRANSFER_JOB_FILES: usize = 200_000;
const MAX_TRANSFER_JOB_PIECES: usize = 1_000_000;
const MAX_TRANSFER_JOB_SOURCES: usize = 32;
const MAX_TRANSFER_WORKERS: u32 = 24;
const DEFAULT_ARCHIVE_MAX_FILES: u64 = 50_000;
const DEFAULT_ARCHIVE_MAX_EXTRACTED: u64 = 64 * 1024 * 1024 * 1024; // 64 GiB cap
const MIN_ARCHIVE_EXTRACT_HEADROOM: u64 = 256 * 1024 * 1024; // 256 MiB floor when expected_size is small/unknown
const DEFAULT_HTTP_TIMEOUT_MS: u32 = 8_000;
const MAX_HTTP_TIMEOUT_MS: u32 = 60_000;
const MAX_OP_ID_LEN: usize = 128;
const MAX_PACKAGE_BUNDLE_BYTES: usize = 8 * 1024 * 1024;
const MAX_PACKAGE_BUNDLE_ENTRIES: usize = 64;
const MAX_MANIFEST_JSON_BYTES: usize = 128 * 1024;
const MAX_RUNTIME_WRITES: usize = 32;
const MAX_RUNTIME_WRITE_TOTAL_BYTES: usize = 256 * 1024;
const MAX_LAUNCH_ARGS: usize = 128;
const MAX_LAUNCH_ARG_LEN: usize = 4_096;
const MAX_LAUNCH_ENV_ENTRIES: usize = 64;
const MAX_LAUNCH_ENV_VALUE_LEN: usize = 32 * 1024;
const MAX_ALLOWED_FETCH_BYTES: u32 = 8 * 1024 * 1024;

static RUNTIME_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum PluginRuntimeError {
    #[error("invalid plugin manifest: {reason}")]
    InvalidManifest { reason: String },
    #[error("plugin signature invalid: {reason}")]
    SignatureInvalid { reason: String },
    #[error("plugin digest mismatch: expected {expected}, actual {actual}")]
    DigestMismatch { expected: String, actual: String },
    #[error("plugin declares disallowed Wasm import: {name}")]
    ImportsDisallowed { name: String },
    #[error("invalid Wasm module: {reason}")]
    WasmInvalid { reason: String },
    #[error("plugin exceeded fuel budget during {phase}")]
    FuelExhausted { phase: String },
    #[error("plugin trapped: {reason}")]
    Trap { reason: String },
    #[error("plugin permission denied: {reason}")]
    PermissionDenied { reason: String },
    #[error("plugin exceeded {steps} effect steps in one operation")]
    StepLimitExceeded { steps: u32 },
    #[error("plugin not installed: {plugin_id}")]
    PluginNotFound { plugin_id: String },
    #[error("plugin error ({code}): {user_message}")]
    PluginError { code: u32, user_message: String, debug_message: String, retryable: bool },
    #[error("transfer failed: {reason}")]
    TransferFailed { reason: String },
    #[error("operation cancelled")]
    Cancelled,
    #[error("plugin protocol violation: {reason}")]
    ProtocolError { reason: String },
    #[error("I/O error: {reason}")]
    Io { reason: String },
}

impl From<std::io::Error> for PluginRuntimeError {
    fn from(value: std::io::Error) -> Self {
        Self::Io { reason: value.to_string() }
    }
}

/// Opaque per-job worker unit handed to [`PluginWorkRunner::run_parallel`].
/// Keeps [`ScopedPluginByteFetcher`] and [`PluginTransferObserverBridge`] sealed
/// inside `amphora-core` while running worker loops strictly on host-owned threads.
#[derive(uniffi::Object)]
pub struct PluginTransferWork {
    session: Arc<TransferSession>,
    core: Arc<SessionCore>,
    observer: Arc<dyn TransferObserver>,
    first_err: Mutex<Option<TransferError>>,
}

#[uniffi::export]
impl PluginTransferWork {
    /// Executes one transfer worker loop on the calling host thread until the shared
    /// piece queue drains, cancellation triggers, or a fatal error occurs.
    pub fn run_worker(&self) {
        let scoped_fetcher = ScopedPluginByteFetcher {
            inner: self.core.fetcher.as_ref(),
            manifest: &self.core.manifest,
            allow_loopback_test: self.core.allow_loopback_test,
        };
        if let Err(err) = self.session.run_worker_ref(&scoped_fetcher, self.observer.as_ref()) {
            let mut slot = self.first_err.lock().unwrap_or_else(|e| e.into_inner());
            if matches!(err, TransferError::Cancelled) || slot.is_none() {
                *slot = Some(err);
            }
        }
    }
}

/// Host-provided worker-pool runner for multi-worker `RunTransferJob` execution
/// (D20 / Fable §4.3 Shape 2: `amphora-core` never spawns OS threads).
#[uniffi::export(callback_interface)]
pub trait PluginWorkRunner: Send + Sync {
    /// Invokes `work.run_worker()` concurrently on `worker_count` host-owned threads
    /// (e.g., JVM executor threads on Android, GCD/Foundation threads on macOS)
    /// and returns once all workers have exited.
    fn run_parallel(&self, worker_count: u32, work: Arc<PluginTransferWork>);
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginKeyValue {
    pub key: String,
    pub value: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct InstalledPluginSummary {
    pub plugin_id: String,
    pub version: String,
    pub display_name: String,
    pub summary: String,
    pub homepage: String,
    pub publisher_key_id: String,
    pub publisher_public_key_hex: String,
    pub wasm_sha256: String,
    pub wasm_size: u64,
    pub allowed_domains: Vec<String>,
    pub secret_domains: Vec<String>,
    pub secret_slots: Vec<String>,
    pub capabilities: Vec<String>,
    pub max_memory_bytes: u32,
    pub max_fuel_per_call: u64,
    pub min_host_protocol_version: u32,
    pub allow_secret_read: bool,
}

impl From<&PluginPackageManifest> for InstalledPluginSummary {
    fn from(m: &PluginPackageManifest) -> Self {
        Self {
            plugin_id: m.plugin_id.clone(),
            version: m.version.clone(),
            display_name: m.display_name.clone(),
            summary: m.summary.clone(),
            homepage: m.homepage.clone(),
            publisher_key_id: m.publisher_key_id.clone(),
            publisher_public_key_hex: m.publisher_public_key_hex.to_ascii_lowercase(),
            wasm_sha256: m.wasm_sha256.to_ascii_lowercase(),
            wasm_size: m.wasm_size,
            allowed_domains: m.allowed_domains.clone(),
            secret_domains: m.secret_domains.clone(),
            secret_slots: m.secret_slots.clone(),
            capabilities: m.capabilities.clone(),
            max_memory_bytes: m.max_memory_bytes,
            max_fuel_per_call: m.max_fuel_per_call,
            min_host_protocol_version: m.min_host_protocol_version,
            allow_secret_read: m.allow_secret_read,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginCatalogFeed {
    pub id: String,
    pub label: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginStatusSnapshot {
    pub ready: bool,
    pub account_name: Option<String>,
    pub setup_hint: Option<String>,
    pub capabilities: u32,
    pub feeds: Vec<PluginCatalogFeed>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginAuthFieldInfo {
    pub id: String,
    pub label: String,
    pub hint: String,
    pub secret_slot: Option<String>,
    pub required: bool,
    pub advanced: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginAuthPrompt {
    pub op_id: String,
    pub title: String,
    pub subtitle: Option<String>,
    pub help_url: Option<String>,
    pub help_label: Option<String>,
    pub fields: Vec<PluginAuthFieldInfo>,
    pub qr_url: Option<String>,
    pub allow_updates: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginVariantInfo {
    pub id: String,
    pub label: String,
    pub size_bytes: u64,
    pub build_token: String,
    pub is_default: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginGameInfo {
    pub source_game_id: String,
    pub title: String,
    pub developer: Option<String>,
    pub steam_app_id: u64,
    pub size_bytes: u64,
    pub version: Option<String>,
    pub unsupported_reason: Option<String>,
    pub variants: Vec<PluginVariantInfo>,
    pub summary: Option<String>,
    pub store_url: Option<String>,
    pub owned: bool,
    pub price_label: Option<String>,
    pub cover_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginCatalogPage {
    pub games: Vec<PluginGameInfo>,
    pub next_page_token: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginLaunchTargetInfo {
    pub exe_rel_path: String,
    pub working_dir_rel: Option<String>,
    pub args: Vec<String>,
    pub label: String,
    pub primary: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WasmInstallRequest {
    /// Optional host-supplied idempotency key (generated and persisted before start when None).
    pub op_id: Option<String>,
    pub source_game_id: String,
    pub variant_id: String,
    pub game_dir: String,
    pub part_dir: String,
    pub installed_token: Option<String>,
    pub verify: bool,
    pub allow_metered: bool,
    pub limits: TransferLimits,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WasmInstallOutcome {
    pub op_id: String,
    pub source_game_id: String,
    pub variant_id: String,
    pub build_token: String,
    pub size_bytes: u64,
    pub launch_targets: Vec<PluginLaunchTargetInfo>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WasmLaunchPrepareRequest {
    pub op_id: Option<String>,
    pub source_game_id: String,
    pub variant_id: String,
    pub build_token: String,
    pub exe_rel_path: String,
    pub working_dir_rel: Option<String>,
    pub game_dir: String,
    pub game_dos_dir: String,
    pub runtime_dir: String,
    pub runtime_dos_dir: String,
    pub locale: String,
    pub limits: TransferLimits,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WasmLaunchEnvVar {
    pub name: String,
    pub value: String,
    pub redacted: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct WasmLaunchPlan {
    pub executable_path: String,
    pub working_dir: String,
    pub args: Vec<String>,
    pub env: Vec<WasmLaunchEnvVar>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginSessionStats {
    pub calls: u64,
    pub total_fuel_used: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TranscriptReplayReport {
    pub turns: u64,
    pub total_fuel_used: u64,
    pub elapsed_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginHttpRequest {
    pub method: String,
    pub url: String,
    pub headers: Vec<PluginKeyValue>,
    pub body: Vec<u8>,
    pub follow_redirects: bool,
    pub timeout_ms: u32,
    /// Domain allowlist from the signed manifest; host redirect handlers MUST enforce
    /// this on every 30x hop.
    pub allowed_domains: Vec<String>,
    /// Exact domains allowed to receive injected vault secrets; host redirect handlers
    /// MUST strip all `secret_header_names` (plus Authorization/Proxy-Authorization/Cookie)
    /// whenever authority changes or the redirect target is not in `secret_domains`.
    pub secret_domains: Vec<String>,
    /// Exact header names in `headers` that carry host-injected secret values.
    pub secret_header_names: Vec<String>,
    pub allow_loopback_test: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginHttpResponse {
    pub status: u32,
    pub headers: Vec<PluginKeyValue>,
    pub body: Vec<u8>,
    pub error: Option<String>,
}

/// Thin native host HTTP adapter for short control-plane plugin calls.
#[uniffi::export(callback_interface)]
pub trait PluginHttpClient: Send + Sync {
    fn send(
        &self,
        request: PluginHttpRequest,
        cancel: Arc<CancelToken>,
    ) -> Result<PluginHttpResponse, PluginRuntimeError>;
}

/// Native platform secret store (Android Keystore / macOS Keychain), strictly
/// isolated by Rust-computed `scope = "<pluginId>:<publisherPubKeyHex>"`.
#[uniffi::export(callback_interface)]
pub trait PluginSecretVault: Send + Sync {
    fn get_secret(&self, scope: String, slot: String) -> Result<Option<String>, PluginRuntimeError>;
    fn set_secret(&self, scope: String, slot: String, value: String) -> Result<(), PluginRuntimeError>;
    fn delete_secret(&self, scope: String, slot: String) -> Result<(), PluginRuntimeError>;
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct RecordedTurn {
    event_hex: String,
    effect_batch_hex: String,
}

fn default_transcript_memory() -> u32 {
    DEFAULT_PLUGIN_MEMORY_BYTES
}

fn default_transcript_fuel() -> u64 {
    DEFAULT_PLUGIN_FUEL_PER_CALL
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PluginTranscriptFile {
    version: u32,
    plugin_id: String,
    wasm_sha256: String,
    #[serde(default = "default_transcript_memory")]
    max_memory_bytes: u32,
    #[serde(default = "default_transcript_fuel")]
    max_fuel_per_call: u64,
    turns: Vec<RecordedTurn>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PluginSessionConfig {
    pub plugin_id: String,
    pub locale: String,
    pub api_base_override: Option<String>,
    pub record_transcript: bool,
}

/// Persistent manager for installed Wasm plugins and pre-persisted `op_id` records.
#[derive(uniffi::Object)]
pub struct WasmPluginRuntime {
    data_dir: PathBuf,
    allow_loopback_test: bool,
}

#[uniffi::export]
impl WasmPluginRuntime {
    #[uniffi::constructor]
    pub fn new(data_dir: String, allow_loopback_test: bool) -> Arc<Self> {
        Arc::new(Self { data_dir: PathBuf::from(data_dir), allow_loopback_test })
    }

    /// Verifies Ed25519 signature, SHA-256, byte size, `wasmi` structural validity,
    /// and ZERO imports, then atomically installs the plugin package on disk.
    pub fn install_package(
        &self,
        manifest_json: String,
        signature_hex: String,
        wasm_bytes: Vec<u8>,
        trusted_public_keys_hex: Vec<String>,
    ) -> Result<InstalledPluginSummary, PluginRuntimeError> {
        let manifest = PluginPackageManifest::parse_and_verify(
            &manifest_json,
            &signature_hex,
            &wasm_bytes,
            &trusted_public_keys_hex,
        )?;
        validate_wasm_module(&wasm_bytes, manifest.max_memory_bytes)?;
        let storage = PluginStorage::new(&self.data_dir);
        let pkg_dir = storage.package_dir(&manifest.plugin_id)?;
        if pkg_dir.exists() {
            // Pin publisher public key across upgrades so another key cannot silently take over plugin_id.
            let existing = storage.load_package(&manifest.plugin_id)?;
            if !existing.manifest.publisher_public_key_hex.eq_ignore_ascii_case(&manifest.publisher_public_key_hex) {
                return Err(PluginRuntimeError::SignatureInvalid {
                    reason: format!(
                        "publisher key mismatch when upgrading '{}'; remove the existing plugin first",
                        manifest.plugin_id
                    ),
                });
            }
        }
        storage.write_package(&manifest, &manifest_json, &signature_hex, &wasm_bytes)?;
        Ok(InstalledPluginSummary::from(&manifest))
    }

    /// Inspects and cryptographically verifies a single-file `.apkg` ZIP bundle
    /// (`manifest.json`, `manifest.sig`, `plugin.wasm`) without modifying disk, so
    /// hosts can display publisher key, allowed domains, and permissions before installation.
    pub fn inspect_package_bundle(
        &self,
        bundle_zip_bytes: Vec<u8>,
    ) -> Result<InstalledPluginSummary, PluginRuntimeError> {
        let (manifest_json, sig_hex, wasm_bytes) = parse_package_bundle_zip(&bundle_zip_bytes)?;
        let manifest = PluginPackageManifest::parse_and_verify(&manifest_json, &sig_hex, &wasm_bytes, &[])?;
        validate_wasm_module(&wasm_bytes, manifest.max_memory_bytes)?;
        Ok(InstalledPluginSummary::from(&manifest))
    }

    /// Verifies and atomically installs a single-file `.apkg` ZIP bundle.
    pub fn install_package_bundle(
        &self,
        bundle_zip_bytes: Vec<u8>,
        trusted_public_keys_hex: Vec<String>,
    ) -> Result<InstalledPluginSummary, PluginRuntimeError> {
        let (manifest_json, sig_hex, wasm_bytes) = parse_package_bundle_zip(&bundle_zip_bytes)?;
        self.install_package(manifest_json, sig_hex, wasm_bytes, trusted_public_keys_hex)
    }

    pub fn list_installed(&self) -> Result<Vec<InstalledPluginSummary>, PluginRuntimeError> {
        let storage = PluginStorage::new(&self.data_dir);
        Ok(storage.list_packages()?.iter().map(InstalledPluginSummary::from).collect())
    }

    pub fn remove_plugin(
        &self,
        plugin_id: String,
        vault: Box<dyn PluginSecretVault>,
    ) -> Result<(), PluginRuntimeError> {
        if !is_valid_plugin_id(&plugin_id) {
            return Err(PluginRuntimeError::InvalidManifest { reason: format!("invalid pluginId '{plugin_id}'") });
        }
        let storage = PluginStorage::new(&self.data_dir);
        let scope_dir = if let Ok(pkg) = storage.load_package(&plugin_id) {
            let vault_scope = pkg.manifest.vault_scope();
            for slot in &pkg.manifest.secret_slots {
                let _ = vault.delete_secret(vault_scope.clone(), slot.clone());
            }
            Some(pkg.manifest.storage_scope_dir())
        } else {
            None
        };
        storage.remove_package(&plugin_id, scope_dir.as_deref())
    }

    pub fn pending_ops(&self) -> Result<Vec<PluginOpRecord>, PluginRuntimeError> {
        let storage = PluginStorage::new(&self.data_dir);
        Ok(storage
            .read_ops()?
            .into_iter()
            .filter(|r| matches!(r.state, PluginOpState::PendingStart | PluginOpState::RunningTransfer))
            .collect())
    }

    pub fn cancel_pending_op(&self, op_id: String) -> Result<bool, PluginRuntimeError> {
        let storage = PluginStorage::new(&self.data_dir);
        storage.remove_op(&op_id)
    }

    /// Loads and re-verifies an installed Wasm plugin, instantiates an isolated
    /// `wasmi` sandbox, runs `InitEvent`, and returns a live session handle.
    pub fn open_session(
        &self,
        config: PluginSessionConfig,
        http: Box<dyn PluginHttpClient>,
        vault: Box<dyn PluginSecretVault>,
        fetcher: Box<dyn ByteFetcher>,
        work_runner: Box<dyn PluginWorkRunner>,
    ) -> Result<Arc<WasmPluginSession>, PluginRuntimeError> {
        let PluginSessionConfig { plugin_id, locale, api_base_override, record_transcript } = config;
        if !is_valid_plugin_id(&plugin_id) {
            return Err(PluginRuntimeError::InvalidManifest { reason: format!("invalid pluginId '{plugin_id}'") });
        }
        if let Some(ref base) = api_base_override
            && !base.is_empty()
        {
            if !self.allow_loopback_test {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: "api_base_override is only allowed in loopback test mode".to_owned(),
                });
            }
            // Also validate that override points strictly to loopback.
            let dummy = PluginPackageManifest {
                plugin_id: plugin_id.clone(),
                version: "0".to_owned(),
                display_name: "test".to_owned(),
                summary: String::new(),
                homepage: String::new(),
                publisher_key_id: "k".to_owned(),
                publisher_public_key_hex: "0".repeat(64),
                wasm_sha256: "0".repeat(64),
                wasm_size: 1,
                allowed_domains: Vec::new(),
                secret_domains: Vec::new(),
                secret_slots: Vec::new(),
                capabilities: Vec::new(),
                max_memory_bytes: 65536,
                max_fuel_per_call: 1,
                min_host_protocol_version: 0,
                allow_secret_read: false,
            };
            let _ = validate_plugin_url(base, &dummy, true)?;
        }

        let storage = PluginStorage::new(&self.data_dir);
        let pkg = storage.load_package(&plugin_id)?;
        validate_wasm_module(&pkg.wasm_bytes, pkg.manifest.max_memory_bytes)?;
        let instance = WasmPluginInstance::instantiate(
            &pkg.wasm_bytes,
            pkg.manifest.max_memory_bytes,
            pkg.manifest.max_fuel_per_call,
        )?;
        let kv = storage.read_kv(&pkg.manifest.storage_scope_dir())?;
        let status = PluginStatusSnapshot {
            ready: false,
            account_name: None,
            setup_hint: None,
            capabilities: 0,
            feeds: Vec::new(),
        };
        let init_api_base = api_base_override.unwrap_or_default();

        let core = Arc::new(SessionCore {
            data_dir: self.data_dir.clone(),
            manifest: pkg.manifest,
            wasm_bytes: pkg.wasm_bytes,
            init_locale: locale.clone(),
            init_api_base_override: init_api_base.clone(),
            allow_loopback_test: self.allow_loopback_test,
            http: Arc::from(http),
            vault: Arc::from(vault),
            fetcher: Arc::from(fetcher),
            work_runner: Arc::from(work_runner),
            sandbox: Mutex::new(SandboxCell {
                instance,
                kv,
                status,
                recording: record_transcript,
                recorded_turns: Vec::new(),
            }),
            op_lock: Mutex::new(()),
            op_seq: Mutex::new(0),
        });
        let session = Arc::new(WasmPluginSession { core });

        let cancel = Arc::new(CancelToken::new());
        let _op_guard = session.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        let init_ev = make_event(PluginEventPayload::Init(InitEvent {
            locale,
            api_base_override: init_api_base,
            host_protocol_version: HOST_PROTOCOL_VERSION,
            rng_seed: generate_rng_seed(),
        }));
        session.core.drive_until_idle(init_ev, &cancel)?;
        drop(_op_guard);
        Ok(session)
    }
}

struct SandboxCell {
    instance: WasmPluginInstance,
    kv: ScopedKvStore,
    status: PluginStatusSnapshot,
    recording: bool,
    recorded_turns: Vec<RecordedTurn>,
}

struct SessionCore {
    data_dir: PathBuf,
    manifest: PluginPackageManifest,
    wasm_bytes: Vec<u8>,
    init_locale: String,
    init_api_base_override: String,
    allow_loopback_test: bool,
    http: Arc<dyn PluginHttpClient>,
    vault: Arc<dyn PluginSecretVault>,
    fetcher: Arc<dyn ByteFetcher>,
    work_runner: Arc<dyn PluginWorkRunner>,
    sandbox: Mutex<SandboxCell>,
    /// Serializes operations on a single `WasmPluginSession` so multi-turn state machines
    /// and recorded transcripts never interleave across threads while `sandbox` itself
    /// remains unlocked during blocking I/O for non-blocking `status()`/`stats()` reads.
    op_lock: Mutex<()>,
    op_seq: Mutex<u64>,
}

/// Live sandboxed plugin session; locks the Wasm instance ONLY during synchronous
/// `amphora_handle` execution and never across blocking network/download I/O.
#[derive(uniffi::Object)]
pub struct WasmPluginSession {
    core: Arc<SessionCore>,
}

enum OpResult {
    Idle,
    AuthPrompt(PluginAuthPrompt),
    CatalogPage(PluginCatalogPage),
    GameDetail(Option<PluginGameInfo>),
    InstallComplete(WasmInstallOutcome),
    PrepareLaunch(Option<WasmLaunchPlan>),
    OpComplete,
}

#[uniffi::export]
impl WasmPluginSession {
    pub fn manifest_summary(&self) -> InstalledPluginSummary {
        InstalledPluginSummary::from(&self.core.manifest)
    }

    pub fn status(&self) -> PluginStatusSnapshot {
        self.core.sandbox.lock().unwrap_or_else(|e| e.into_inner()).status.clone()
    }

    pub fn stats(&self) -> PluginSessionStats {
        let cell = self.core.sandbox.lock().unwrap_or_else(|e| e.into_inner());
        PluginSessionStats { calls: cell.instance.total_calls(), total_fuel_used: cell.instance.total_fuel_used() }
    }

    pub fn set_recording(&self, enabled: bool) {
        let mut cell = self.core.sandbox.lock().unwrap_or_else(|e| e.into_inner());
        cell.recording = enabled;
        if enabled {
            cell.recorded_turns.clear();
        }
    }

    pub fn export_transcript_json(&self) -> Result<String, PluginRuntimeError> {
        let cell = self.core.sandbox.lock().unwrap_or_else(|e| e.into_inner());
        let file = PluginTranscriptFile {
            version: 1,
            plugin_id: self.core.manifest.plugin_id.clone(),
            wasm_sha256: self.core.manifest.wasm_sha256.to_ascii_lowercase(),
            max_memory_bytes: self.core.manifest.max_memory_bytes,
            max_fuel_per_call: self.core.manifest.max_fuel_per_call,
            turns: cell.recorded_turns.clone(),
        };
        serde_json::to_string_pretty(&file)
            .map_err(|e| PluginRuntimeError::Io { reason: format!("serialize transcript: {e}") })
    }

    pub fn begin_auth(&self, cancel: Arc<CancelToken>) -> Result<PluginAuthPrompt, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let op_id = self.core.next_op_id("auth");
        let ev = make_event(PluginEventPayload::StartAuth(StartAuthEvent { op_id: op_id.clone() }));
        match self.core.drive_operation(&op_id, ev, OpContext::None, &cancel)? {
            OpResult::AuthPrompt(prompt) => Ok(prompt),
            _ => Err(PluginRuntimeError::ProtocolError { reason: "StartAuth did not yield PromptAuth".to_owned() }),
        }
    }

    /// Saves `secret_fields` directly into the host's scoped secret vault (NEVER
    /// passing raw secret strings into Wasm), notifies the plugin of the saved slot
    /// names, and rolls back secret writes if plugin verification fails.
    pub fn submit_auth(
        &self,
        op_id: String,
        fields: Vec<PluginKeyValue>,
        secret_fields: Vec<PluginKeyValue>,
        cancelled: bool,
        cancel: Arc<CancelToken>,
    ) -> Result<PluginStatusSnapshot, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let scope = self.core.manifest.vault_scope();
        let mut previous_secrets: Vec<(String, Option<String>)> = Vec::new();
        let mut saved_slots: Vec<String> = Vec::new();

        if !cancelled {
            for kv in &secret_fields {
                if !self.core.manifest.has_secret_slot(&kv.key) {
                    return Err(PluginRuntimeError::PermissionDenied {
                        reason: format!(
                            "secret slot '{}' is not declared in plugin '{}'",
                            kv.key, self.core.manifest.plugin_id
                        ),
                    });
                }
                let trimmed = kv.value.trim();
                if !trimmed.is_empty() && !is_http_header_value(trimmed) {
                    return Err(PluginRuntimeError::PermissionDenied {
                        reason: format!("secret slot '{}' contains invalid control or non-ASCII characters", kv.key),
                    });
                }
                // Tolerate undecryptable/stale prior keystore entries so users can always re-authenticate.
                let prev = self.core.vault.get_secret(scope.clone(), kv.key.clone()).ok().flatten();
                previous_secrets.push((kv.key.clone(), prev));
                if !trimmed.is_empty() {
                    self.core.vault.set_secret(scope.clone(), kv.key.clone(), trimmed.to_owned())?;
                    saved_slots.push(kv.key.clone());
                }
            }
        }

        let ev = make_event(PluginEventPayload::AuthSubmitted(AuthSubmittedEvent {
            op_id: op_id.clone(),
            fields: fields.into_iter().map(|kv| KeyValue { key: kv.key, value: kv.value }).collect(),
            saved_secret_slots: saved_slots,
            cancelled,
        }));

        let res = self.core.drive_operation(&op_id, ev, OpContext::None, &cancel);
        match res {
            Ok(OpResult::OpComplete | OpResult::Idle) => Ok(self.status()),
            Ok(_) => {
                self.core.rollback_secrets(&scope, &previous_secrets);
                Err(PluginRuntimeError::ProtocolError { reason: "unexpected effect for AuthSubmitted".to_owned() })
            }
            Err(err) => {
                self.core.rollback_secrets(&scope, &previous_secrets);
                Err(err)
            }
        }
    }

    pub fn sign_out(&self, cancel: Arc<CancelToken>) -> Result<PluginStatusSnapshot, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let op_id = self.core.next_op_id("signout");
        let ev = make_event(PluginEventPayload::SignOut(SignOutEvent { op_id: op_id.clone() }));
        let _ = self.core.drive_operation(&op_id, ev, OpContext::None, &cancel)?;
        Ok(self.status())
    }

    pub fn list_games(
        &self,
        page_token: Option<String>,
        page_size: u32,
        cancel: Arc<CancelToken>,
    ) -> Result<PluginCatalogPage, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let op_id = self.core.next_op_id("list");
        let ev = make_event(PluginEventPayload::ListGames(ListGamesEvent {
            op_id: op_id.clone(),
            page_token: page_token.unwrap_or_default(),
            page_size: page_size.clamp(1, 100),
        }));
        match self.core.drive_operation(&op_id, ev, OpContext::None, &cancel)? {
            OpResult::CatalogPage(page) => Ok(page),
            _ => Err(PluginRuntimeError::ProtocolError { reason: "ListGames did not yield CatalogPage".to_owned() }),
        }
    }

    pub fn search_games(
        &self,
        query: String,
        page_token: Option<String>,
        page_size: u32,
        cancel: Arc<CancelToken>,
    ) -> Result<PluginCatalogPage, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let op_id = self.core.next_op_id("search");
        let ev = make_event(PluginEventPayload::SearchGames(SearchGamesEvent {
            op_id: op_id.clone(),
            query,
            page_token: page_token.unwrap_or_default(),
            page_size: page_size.clamp(1, 100),
        }));
        match self.core.drive_operation(&op_id, ev, OpContext::None, &cancel)? {
            OpResult::CatalogPage(page) => Ok(page),
            _ => Err(PluginRuntimeError::ProtocolError { reason: "SearchGames did not yield CatalogPage".to_owned() }),
        }
    }

    pub fn list_feed_games(
        &self,
        feed_id: String,
        page_token: Option<String>,
        page_size: u32,
        cancel: Arc<CancelToken>,
    ) -> Result<PluginCatalogPage, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let op_id = self.core.next_op_id("feed");
        let ev = make_event(PluginEventPayload::ListFeedGames(ListFeedGamesEvent {
            op_id: op_id.clone(),
            feed_id,
            page_token: page_token.unwrap_or_default(),
            page_size: page_size.clamp(1, 100),
        }));
        match self.core.drive_operation(&op_id, ev, OpContext::None, &cancel)? {
            OpResult::CatalogPage(page) => Ok(page),
            _ => {
                Err(PluginRuntimeError::ProtocolError { reason: "ListFeedGames did not yield CatalogPage".to_owned() })
            }
        }
    }

    pub fn get_game(
        &self,
        source_game_id: String,
        cancel: Arc<CancelToken>,
    ) -> Result<Option<PluginGameInfo>, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let op_id = self.core.next_op_id("game");
        let ev = make_event(PluginEventPayload::GetGame(GetGameEvent { op_id: op_id.clone(), source_game_id }));
        match self.core.drive_operation(&op_id, ev, OpContext::None, &cancel)? {
            OpResult::GameDetail(game) => Ok(game),
            _ => Err(PluginRuntimeError::ProtocolError { reason: "GetGame did not yield GameDetail".to_owned() }),
        }
    }

    /// Pre-persists `op_id` into `ops.json` BEFORE invoking the plugin (Fable §3.9),
    /// runs any plugin `RunArchiveJob` natively via Stage T's `run_archive_job_internal`,
    /// validates returned launch targets strictly inside `game_dir`, and removes the
    /// journal entry on terminal completion or failure.
    pub fn install_game(
        &self,
        req: WasmInstallRequest,
        observer: Box<dyn TransferObserver>,
        cancel: Arc<CancelToken>,
    ) -> Result<WasmInstallOutcome, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;
        let explicit_op_id = req.op_id.as_deref().map(str::trim).filter(|s| !s.is_empty());
        let auto_op_id = explicit_op_id.is_none();
        let op_id = match explicit_op_id {
            Some(existing) if existing.len() <= MAX_OP_ID_LEN => existing.to_owned(),
            Some(_) => {
                return Err(PluginRuntimeError::ProtocolError { reason: "op_id exceeds max length".to_owned() });
            }
            None => self.core.next_op_id("install"),
        };

        let game_dir = PathBuf::from(&req.game_dir);
        let part_dir = PathBuf::from(&req.part_dir);
        if let Ok(meta) = fs::symlink_metadata(&game_dir)
            && meta.file_type().is_symlink()
        {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("game_dir '{}' must not be a symlink", req.game_dir),
            });
        }
        fs::create_dir_all(&game_dir)?;
        fs::create_dir_all(&part_dir)?;

        let storage = PluginStorage::new(&self.core.data_dir);
        let mut op_record = PluginOpRecord {
            op_id: op_id.clone(),
            plugin_id: self.core.manifest.plugin_id.clone(),
            source_game_id: req.source_game_id.clone(),
            variant_id: req.variant_id.clone(),
            game_dir: req.game_dir.clone(),
            installed_token: req.installed_token.clone(),
            verify: req.verify,
            allow_metered: req.allow_metered,
            state: PluginOpState::PendingStart,
            updated_at_ms: now_epoch_ms(),
        };
        // Persist op_id BEFORE handing control to Wasm (Fable §3.9).
        storage.upsert_op(op_record.clone())?;

        let existing_files = if req.installed_token.is_some() { scan_installed_files(&game_dir)? } else { Vec::new() };
        let ev = make_event(PluginEventPayload::StartInstall(StartInstallEvent {
            op_id: op_id.clone(),
            source_game_id: req.source_game_id.clone(),
            variant_id: req.variant_id.clone(),
            installed_token: req.installed_token.clone().unwrap_or_default(),
            verify: req.verify,
            allow_metered: req.allow_metered,
            existing_files,
        }));

        let mut created_parts: Vec<PathBuf> = Vec::new();
        let mut created_dirs: Vec<PathBuf> = Vec::new();
        let install_ctx = InstallContext {
            game_dir: game_dir.clone(),
            part_dir,
            limits: req.limits,
            observer: Arc::from(observer),
            storage: &storage,
            op_record: &mut op_record,
            job_seq: 0,
            created_parts: &mut created_parts,
            created_dirs: &mut created_dirs,
            pending_transfer: None,
        };

        let result = self.core.drive_operation(&op_id, ev, OpContext::Install(Box::new(install_ctx)), &cancel);
        let cleanup_ephemeral = || {
            if auto_op_id {
                for part in &created_parts {
                    let _ = fs::remove_file(part);
                }
                for dir in &created_dirs {
                    let _ = fs::remove_dir_all(dir);
                }
            }
        };
        match result {
            Ok(OpResult::InstallComplete(outcome)) => {
                let _ = storage.remove_op(&op_id);
                Ok(outcome)
            }
            Ok(_) => {
                cleanup_ephemeral();
                let _ = storage.remove_op(&op_id);
                Err(PluginRuntimeError::ProtocolError {
                    reason: "StartInstall ended without InstallComplete".to_owned(),
                })
            }
            Err(PluginRuntimeError::Cancelled) => {
                // Preserve resumable .part/state dirs only for caller-supplied op_id.
                cleanup_ephemeral();
                let _ = storage.remove_op(&op_id);
                Err(PluginRuntimeError::Cancelled)
            }
            Err(err) => {
                cleanup_ephemeral();
                let _ = storage.remove_op(&op_id);
                Err(err)
            }
        }
    }

    /// Fetches a read-only asset (such as game cover artwork) strictly within this plugin's
    /// signed `allowed_domains` without attaching any vault secrets.
    pub fn fetch_allowed_url(
        &self,
        url: String,
        max_bytes: u32,
        cancel: Arc<CancelToken>,
    ) -> Result<Vec<u8>, PluginRuntimeError> {
        validate_plugin_url(&url, &self.core.manifest, self.core.allow_loopback_test)?;
        let cap = max_bytes.clamp(1, MAX_ALLOWED_FETCH_BYTES) as usize;
        let host_req = PluginHttpRequest {
            method: "GET".to_owned(),
            url,
            headers: Vec::new(),
            body: Vec::new(),
            follow_redirects: true,
            timeout_ms: DEFAULT_HTTP_TIMEOUT_MS,
            allowed_domains: self.core.manifest.allowed_domains.clone(),
            secret_domains: Vec::new(),
            secret_header_names: Vec::new(),
            allow_loopback_test: self.core.allow_loopback_test,
        };
        let resp = self.core.http.send(host_req, cancel)?;
        if resp.status != 200 || resp.error.is_some() {
            return Err(PluginRuntimeError::TransferFailed {
                reason: format!("HTTP {} {}", resp.status, resp.error.unwrap_or_default()),
            });
        }
        if resp.body.len() > cap {
            return Err(PluginRuntimeError::ProtocolError {
                reason: format!("fetched asset {} exceeds {cap} B limit", resp.body.len()),
            });
        }
        Ok(resp.body)
    }

    /// Invokes the plugin's `PrepareLaunch` hook (when `CAP_LAUNCH_PREPARE` is declared)
    /// to optionally provision runtime helpers into `runtime_dir` and return a validated launch plan.
    pub fn prepare_launch(
        &self,
        req: WasmLaunchPrepareRequest,
        observer: Box<dyn TransferObserver>,
        cancel: Arc<CancelToken>,
    ) -> Result<Option<WasmLaunchPlan>, PluginRuntimeError> {
        let _op_guard = self.core.op_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.core.ensure_healthy_instance(&cancel)?;

        let game_dir = PathBuf::from(&req.game_dir);
        let runtime_dir = PathBuf::from(&req.runtime_dir);
        fs::create_dir_all(&runtime_dir)?;
        if fs::symlink_metadata(&game_dir)?.file_type().is_symlink() {
            return Err(PluginRuntimeError::PermissionDenied { reason: "game_dir must not be a symlink".to_owned() });
        }
        if fs::symlink_metadata(&runtime_dir)?.file_type().is_symlink() {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: "runtime_dir must not be a symlink".to_owned(),
            });
        }

        let clean_exe = normalize_rel_path(req.exe_rel_path.replace('\\', "/").as_bytes(), false).map_err(|e| {
            PluginRuntimeError::ProtocolError { reason: format!("invalid prepare_launch exe_rel_path: {e}") }
        })?;
        let exe_pe_arch =
            resolve_rel_path_ci_no_symlink(&game_dir, &clean_exe).map(|(p, _)| probe_pe_arch(&p)).unwrap_or(0);
        let runtime_files = scan_installed_files(&runtime_dir)?;

        let clean_work = match req.working_dir_rel {
            Some(ref w) if !w.trim().is_empty() => normalize_rel_path(w.trim().replace('\\', "/").as_bytes(), true)
                .map_err(|e| PluginRuntimeError::ProtocolError { reason: format!("invalid working_dir_rel: {e}") })?,
            _ => String::new(),
        };
        let op_id = match req.op_id {
            Some(ref id) if !id.trim().is_empty() => id.trim().to_owned(),
            _ => self.core.next_op_id("prep"),
        };
        let ev = make_event(PluginEventPayload::PrepareLaunch(PrepareLaunchEvent {
            op_id: op_id.clone(),
            source_game_id: req.source_game_id,
            variant_id: req.variant_id,
            build_token: req.build_token,
            exe_rel_path: clean_exe,
            working_dir_rel: clean_work,
            game_dos_dir: req.game_dos_dir,
            runtime_dos_dir: req.runtime_dos_dir,
            locale: req.locale,
            exe_pe_arch,
            runtime_files,
        }));

        let part_dir = runtime_dir.join(".amphora-part");
        let mut created_parts = Vec::new();
        let prep_ctx = PrepareLaunchContext {
            game_dir,
            runtime_dir: runtime_dir.clone(),
            part_dir: part_dir.clone(),
            limits: req.limits,
            observer: Arc::from(observer),
            job_seq: 0,
            created_parts: &mut created_parts,
        };
        let res = self.core.drive_operation(&op_id, ev, OpContext::PrepareLaunch(prep_ctx), &cancel);
        for p in &created_parts {
            let _ = fs::remove_file(p);
        }
        let _ = fs::remove_dir(&part_dir);

        match res? {
            OpResult::PrepareLaunch(plan) => Ok(plan),
            OpResult::Idle | OpResult::OpComplete => Ok(None),
            _ => Err(PluginRuntimeError::ProtocolError {
                reason: "PrepareLaunch ended with unexpected result".to_owned(),
            }),
        }
    }
}

/// Replays a recorded `PluginTranscript` completely offline against a fresh
/// `wasmi` instance (zero network, zero host callbacks) and asserts byte-for-byte
/// identical `PluginEffectBatch` outputs for every turn (Fable §2.3 & §5.4).
///
/// Pass `0` for `max_memory_bytes` or `max_fuel_per_call` to inherit the limits
/// recorded in the transcript file (clamped to Amphora's hard ceilings).
#[uniffi::export]
pub fn replay_plugin_transcript(
    wasm_bytes: Vec<u8>,
    transcript_json: String,
    max_memory_bytes: u32,
    max_fuel_per_call: u64,
) -> Result<TranscriptReplayReport, PluginRuntimeError> {
    let transcript: PluginTranscriptFile = serde_json::from_str(&transcript_json)
        .map_err(|e| PluginRuntimeError::ProtocolError { reason: format!("invalid transcript JSON: {e}") })?;
    let actual_sha = crate::crypto::sha256_hex(&wasm_bytes);
    if !transcript.wasm_sha256.is_empty() && transcript.wasm_sha256.to_ascii_lowercase() != actual_sha {
        return Err(PluginRuntimeError::DigestMismatch { expected: transcript.wasm_sha256, actual: actual_sha });
    }
    let eff_mem = if max_memory_bytes == 0 { transcript.max_memory_bytes } else { max_memory_bytes }
        .clamp(MIN_PLUGIN_MEMORY_BYTES, MAX_PLUGIN_MEMORY_BYTES);
    let eff_fuel = if max_fuel_per_call == 0 { transcript.max_fuel_per_call } else { max_fuel_per_call }
        .clamp(1, MAX_PLUGIN_FUEL_PER_CALL);
    let mut instance = WasmPluginInstance::instantiate(&wasm_bytes, eff_mem, eff_fuel)?;
    let started = Instant::now();
    for (idx, turn) in transcript.turns.iter().enumerate() {
        let ev_bytes = if turn.event_hex.is_empty() {
            Vec::new()
        } else {
            decode_hex(&turn.event_hex).ok_or_else(|| PluginRuntimeError::ProtocolError {
                reason: format!("turn {idx} has malformed event_hex"),
            })?
        };
        let expected_out = if turn.effect_batch_hex.is_empty() {
            Vec::new()
        } else {
            decode_hex(&turn.effect_batch_hex).ok_or_else(|| PluginRuntimeError::ProtocolError {
                reason: format!("turn {idx} has malformed effect_batch_hex"),
            })?
        };
        let (actual_out, _) = instance.handle_raw(&ev_bytes)?;
        if actual_out != expected_out {
            return Err(PluginRuntimeError::ProtocolError {
                reason: format!(
                    "transcript replay diverged at turn {idx}: expected {} bytes, got {} bytes",
                    expected_out.len(),
                    actual_out.len()
                ),
            });
        }
    }
    Ok(TranscriptReplayReport {
        turns: transcript.turns.len() as u64,
        total_fuel_used: instance.total_fuel_used(),
        elapsed_ms: started.elapsed().as_millis() as u64,
    })
}

struct PendingTransferBatch {
    op_id: String,
    sources: Vec<TransferSource>,
    seen_source_ids: HashSet<String>,
    dir_case_by_lower: HashMap<String, String>,
    files: Vec<FileItemSpec>,
    file_idx_by_lower: HashMap<String, usize>,
    total_pieces: usize,
}

struct InstallContext<'a> {
    game_dir: PathBuf,
    part_dir: PathBuf,
    limits: TransferLimits,
    observer: Arc<dyn TransferObserver>,
    storage: &'a PluginStorage,
    op_record: &'a mut PluginOpRecord,
    job_seq: u32,
    created_parts: &'a mut Vec<PathBuf>,
    created_dirs: &'a mut Vec<PathBuf>,
    pending_transfer: Option<PendingTransferBatch>,
}

struct PrepareLaunchContext<'a> {
    game_dir: PathBuf,
    runtime_dir: PathBuf,
    part_dir: PathBuf,
    limits: TransferLimits,
    observer: Arc<dyn TransferObserver>,
    job_seq: u32,
    created_parts: &'a mut Vec<PathBuf>,
}

enum OpContext<'a> {
    None,
    Install(Box<InstallContext<'a>>),
    PrepareLaunch(PrepareLaunchContext<'a>),
}

impl OpContext<'_> {
    fn has_pending_transfer(&self) -> bool {
        matches!(self, Self::Install(ctx) if ctx.pending_transfer.is_some())
    }

    fn pending_transfer_op_id(&self) -> Option<String> {
        match self {
            Self::Install(ctx) => ctx.pending_transfer.as_ref().map(|p| p.op_id.clone()),
            _ => None,
        }
    }
}

impl SessionCore {
    fn next_op_id(&self, prefix: &str) -> String {
        let mut g = self.op_seq.lock().unwrap_or_else(|e| e.into_inner());
        *g += 1;
        format!("{prefix}-{}-{}-{}", now_epoch_ms(), std::process::id(), *g)
    }

    /// Re-instantiates a clean Wasm sandbox if the previous call trapped or exhausted fuel,
    /// so a single guest failure never permanently bricks the live session.
    fn ensure_healthy_instance(self: &Arc<Self>, cancel: &Arc<CancelToken>) -> Result<(), PluginRuntimeError> {
        let needs_reset = self.sandbox.lock().unwrap_or_else(|e| e.into_inner()).instance.is_poisoned();
        if !needs_reset {
            return Ok(());
        }
        let fresh = WasmPluginInstance::instantiate(
            &self.wasm_bytes,
            self.manifest.max_memory_bytes,
            self.manifest.max_fuel_per_call,
        )?;
        {
            let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
            cell.instance = fresh;
            cell.recorded_turns.clear();
        }
        let init_ev = make_event(PluginEventPayload::Init(InitEvent {
            locale: self.init_locale.clone(),
            api_base_override: self.init_api_base_override.clone(),
            host_protocol_version: HOST_PROTOCOL_VERSION,
            rng_seed: generate_rng_seed(),
        }));
        self.drive_until_idle(init_ev, cancel)
    }

    fn rollback_secrets(&self, scope: &str, previous: &[(String, Option<String>)]) {
        for (slot, prev) in previous {
            match prev {
                Some(v) => {
                    let _ = self.vault.set_secret(scope.to_owned(), slot.clone(), v.clone());
                }
                None => {
                    let _ = self.vault.delete_secret(scope.to_owned(), slot.clone());
                }
            }
        }
    }

    fn step_wasm(&self, event: &PluginEvent) -> Result<PluginEffectBatch, PluginRuntimeError> {
        let ev_bytes = event.encode_to_vec();
        let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
        let (out_bytes, _fuel) = cell.instance.handle_raw(&ev_bytes)?;
        if cell.recording {
            cell.recorded_turns
                .push(RecordedTurn { event_hex: hex_encode(&ev_bytes), effect_batch_hex: hex_encode(&out_bytes) });
        }
        PluginEffectBatch::decode(out_bytes.as_slice())
            .map_err(|e| PluginRuntimeError::ProtocolError { reason: format!("bad PluginEffectBatch protobuf: {e}") })
    }

    fn notify_cancel_best_effort(&self, op_id: &str) {
        if op_id.is_empty() {
            return;
        }
        let poisoned = self.sandbox.lock().unwrap_or_else(|e| e.into_inner()).instance.is_poisoned();
        if !poisoned {
            let _ = self.step_wasm(&make_event(PluginEventPayload::CancelOperation(CancelOperationEvent {
                op_id: op_id.to_owned(),
            })));
        }
    }

    fn drive_until_idle(
        self: &Arc<Self>,
        initial: PluginEvent,
        cancel: &Arc<CancelToken>,
    ) -> Result<(), PluginRuntimeError> {
        let _ = self.drive_operation("", initial, OpContext::None, cancel)?;
        Ok(())
    }

    fn drive_operation(
        self: &Arc<Self>,
        expected_op_id: &str,
        initial: PluginEvent,
        mut op_ctx: OpContext<'_>,
        cancel: &Arc<CancelToken>,
    ) -> Result<OpResult, PluginRuntimeError> {
        let mut queue: VecDeque<PluginEvent> = VecDeque::new();
        queue.push_back(initial);
        let mut steps: usize = 0;
        let mut total_effects: usize = 0;

        while let Some(event) = queue.pop_front() {
            if cancel.is_cancelled() {
                self.notify_cancel_best_effort(expected_op_id);
                return Err(PluginRuntimeError::Cancelled);
            }
            steps += 1;
            if steps > MAX_EFFECT_STEPS {
                return Err(PluginRuntimeError::StepLimitExceeded { steps: MAX_EFFECT_STEPS as u32 });
            }

            let batch = self.step_wasm(&event)?;
            if batch.effects.len() > MAX_EFFECTS_PER_BATCH {
                return Err(PluginRuntimeError::StepLimitExceeded { steps: MAX_EFFECTS_PER_BATCH as u32 });
            }

            let mut terminal: Option<Result<OpResult, PluginRuntimeError>> = None;
            let mut ingested_more_batches = false;
            for effect in batch.effects {
                let Some(payload) = effect.payload else {
                    return Err(PluginRuntimeError::ProtocolError {
                        reason: "plugin emitted an empty or unrecognized effect payload".to_owned(),
                    });
                };
                total_effects += 1;
                if total_effects > MAX_TOTAL_EFFECTS {
                    return Err(PluginRuntimeError::StepLimitExceeded { steps: MAX_TOTAL_EFFECTS as u32 });
                }
                if cancel.is_cancelled() {
                    self.notify_cancel_best_effort(expected_op_id);
                    return Err(PluginRuntimeError::Cancelled);
                }
                let is_async = matches!(
                    payload,
                    PluginEffectPayload::KvGet(_)
                        | PluginEffectPayload::SecretCheck(_)
                        | PluginEffectPayload::SecretGet(_)
                        | PluginEffectPayload::HttpRequest(_)
                        | PluginEffectPayload::RunArchiveJob(_)
                        | PluginEffectPayload::RunTransferJob(_)
                        | PluginEffectPayload::WsConnect(_)
                        | PluginEffectPayload::WsSend(_)
                        | PluginEffectPayload::WsClose(_)
                        | PluginEffectPayload::SetTimer(_)
                );
                if terminal.is_some() && is_async {
                    return Err(PluginRuntimeError::ProtocolError {
                        reason: "async effect emitted after terminal effect in same batch".to_owned(),
                    });
                }
                match payload {
                    PluginEffectPayload::SetPluginStatus(st) => {
                        let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                        cell.status = PluginStatusSnapshot {
                            ready: st.ready,
                            account_name: non_empty(st.account_name),
                            setup_hint: non_empty(st.setup_hint),
                            capabilities: st.capabilities,
                            feeds: st
                                .feeds
                                .into_iter()
                                .map(|f| PluginCatalogFeed { id: f.id, label: f.label })
                                .collect(),
                        };
                    }
                    PluginEffectPayload::KvGet(req) => {
                        let found = {
                            let cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                            cell.kv.get(&req.key).map(|b| b.to_vec())
                        };
                        queue.push_back(make_event(PluginEventPayload::KvValue(KvValueEvent {
                            req_id: req.req_id,
                            key: req.key,
                            found: found.is_some(),
                            value: found.unwrap_or_default(),
                        })));
                    }
                    PluginEffectPayload::KvPut(req) => {
                        let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                        cell.kv.put(req.key, req.value)?;
                    }
                    PluginEffectPayload::KvDelete(req) => {
                        let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                        cell.kv.delete(&req.key)?;
                    }
                    PluginEffectPayload::SecretCheck(req) => {
                        if !self.manifest.has_secret_slot(&req.slot) {
                            return Err(PluginRuntimeError::PermissionDenied {
                                reason: format!("undeclared secret slot '{}'", req.slot),
                            });
                        }
                        let exists = self.vault.get_secret(self.manifest.vault_scope(), req.slot.clone())?.is_some();
                        queue.push_back(make_event(PluginEventPayload::SecretStatus(SecretStatusEvent {
                            req_id: req.req_id,
                            slot: req.slot,
                            exists,
                        })));
                    }
                    PluginEffectPayload::SecretDelete(req) => {
                        if !self.manifest.has_secret_slot(&req.slot) {
                            return Err(PluginRuntimeError::PermissionDenied {
                                reason: format!("undeclared secret slot '{}'", req.slot),
                            });
                        }
                        self.vault.delete_secret(self.manifest.vault_scope(), req.slot)?;
                    }
                    PluginEffectPayload::SecretPut(req) => {
                        if !self.manifest.has_secret_slot(&req.slot) {
                            return Err(PluginRuntimeError::PermissionDenied {
                                reason: format!("undeclared secret slot '{}'", req.slot),
                            });
                        }
                        if req.value.is_empty()
                            || req.value.len() > MAX_SECRET_PUT_BYTES
                            || req.value.bytes().any(|b| b == 0)
                        {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: format!("invalid SecretPut payload for slot '{}'", req.slot),
                            });
                        }
                        self.vault.set_secret(self.manifest.vault_scope(), req.slot, req.value)?;
                    }
                    PluginEffectPayload::SecretGet(req) => {
                        if !self.manifest.allow_secret_read {
                            return Err(PluginRuntimeError::PermissionDenied {
                                reason: format!(
                                    "plugin '{}' requested SecretGet without manifest allowSecretRead",
                                    self.manifest.plugin_id
                                ),
                            });
                        }
                        if !self.manifest.has_secret_slot(&req.slot) {
                            return Err(PluginRuntimeError::PermissionDenied {
                                reason: format!("undeclared secret slot '{}'", req.slot),
                            });
                        }
                        let val = self.vault.get_secret(self.manifest.vault_scope(), req.slot.clone())?;
                        queue.push_back(make_event(PluginEventPayload::SecretValue(SecretValueEvent {
                            req_id: req.req_id,
                            slot: req.slot,
                            found: val.is_some(),
                            value: val.unwrap_or_default(),
                        })));
                    }
                    PluginEffectPayload::HttpRequest(req) => {
                        let resp_ev = match self.execute_http_request(req, cancel) {
                            Ok(r) => r,
                            Err(PluginRuntimeError::Cancelled) => {
                                self.notify_cancel_best_effort(expected_op_id);
                                return Err(PluginRuntimeError::Cancelled);
                            }
                            Err(e) => return Err(e),
                        };
                        queue.push_back(make_event(PluginEventPayload::HttpResponse(resp_ev)));
                    }
                    PluginEffectPayload::PromptAuth(prompt) => {
                        if terminal.is_some() {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "multiple terminal effects in one batch".to_owned(),
                            });
                        }
                        check_op_id(expected_op_id, &prompt.op_id)?;
                        validate_prompt_auth(&prompt, &self.manifest, self.allow_loopback_test)?;
                        terminal = Some(Ok(OpResult::AuthPrompt(PluginAuthPrompt {
                            op_id: prompt.op_id,
                            title: prompt.title,
                            subtitle: non_empty(prompt.subtitle),
                            help_url: non_empty(prompt.help_url),
                            help_label: non_empty(prompt.help_label),
                            fields: prompt
                                .fields
                                .into_iter()
                                .map(|f| PluginAuthFieldInfo {
                                    id: f.id,
                                    label: f.label,
                                    hint: f.hint,
                                    secret_slot: non_empty(f.secret_slot),
                                    required: f.required,
                                    advanced: f.advanced,
                                })
                                .collect(),
                            qr_url: non_empty(prompt.qr_url),
                            allow_updates: prompt.allow_updates,
                        })));
                    }
                    PluginEffectPayload::CatalogPageResult(page) => {
                        if terminal.is_some() {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "multiple terminal effects in one batch".to_owned(),
                            });
                        }
                        check_op_id(expected_op_id, &page.op_id)?;
                        terminal = Some(Ok(OpResult::CatalogPage(PluginCatalogPage {
                            games: page.games.into_iter().map(convert_game).collect(),
                            next_page_token: non_empty(page.next_page_token),
                        })));
                    }
                    PluginEffectPayload::GameDetailResult(detail) => {
                        if terminal.is_some() {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "multiple terminal effects in one batch".to_owned(),
                            });
                        }
                        check_op_id(expected_op_id, &detail.op_id)?;
                        terminal = Some(Ok(OpResult::GameDetail(if detail.found {
                            detail.game.map(convert_game)
                        } else {
                            None
                        })));
                    }
                    PluginEffectPayload::RunArchiveJob(job) => {
                        check_op_id(expected_op_id, &job.op_id)?;
                        let done_ev = match &mut op_ctx {
                            OpContext::Install(ctx) => {
                                if job.target_runtime_dir {
                                    return Err(PluginRuntimeError::PermissionDenied {
                                        reason:
                                            "RunArchiveJob target_runtime_dir is only permitted during prepare_launch"
                                                .to_owned(),
                                    });
                                }
                                self.execute_archive_job(&job, ArchiveTarget::Install(ctx), cancel)
                            }
                            OpContext::PrepareLaunch(ctx) => {
                                if !job.target_runtime_dir {
                                    return Err(PluginRuntimeError::PermissionDenied {
                                        reason: "RunArchiveJob during prepare_launch must set target_runtime_dir=true"
                                            .to_owned(),
                                    });
                                }
                                self.execute_archive_job(&job, ArchiveTarget::PrepareLaunch(ctx), cancel)
                            }
                            OpContext::None => {
                                return Err(PluginRuntimeError::ProtocolError {
                                    reason: "RunArchiveJob is only permitted during install_game or prepare_launch"
                                        .to_owned(),
                                });
                            }
                        };
                        let done_ev = match done_ev {
                            Ok(ev) => ev,
                            Err(PluginRuntimeError::Cancelled) => {
                                self.notify_cancel_best_effort(expected_op_id);
                                return Err(PluginRuntimeError::Cancelled);
                            }
                            Err(e) => return Err(e),
                        };
                        queue.push_back(make_event(PluginEventPayload::TransferDone(done_ev)));
                    }
                    PluginEffectPayload::RunTransferJob(job) => {
                        check_op_id(expected_op_id, &job.op_id)?;
                        let OpContext::Install(ctx) = &mut op_ctx else {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "RunTransferJob is only permitted during install_game".to_owned(),
                            });
                        };
                        ingest_transfer_job_batch(
                            &self.manifest,
                            self.allow_loopback_test,
                            &job,
                            &mut ctx.pending_transfer,
                        )?;
                        if job.more_batches {
                            ingested_more_batches = true;
                        } else {
                            ingested_more_batches = false;
                            let pending =
                                ctx.pending_transfer.take().ok_or_else(|| PluginRuntimeError::ProtocolError {
                                    reason: "RunTransferJob finished without accumulated batch".to_owned(),
                                })?;
                            let done_ev = match self.execute_transfer_job(pending, ctx, cancel) {
                                Ok(ev) => ev,
                                Err(PluginRuntimeError::Cancelled) => {
                                    self.notify_cancel_best_effort(expected_op_id);
                                    return Err(PluginRuntimeError::Cancelled);
                                }
                                Err(e) => return Err(e),
                            };
                            queue.push_back(make_event(PluginEventPayload::TransferDone(done_ev)));
                        }
                    }
                    PluginEffectPayload::PrepareLaunchResult(res) => {
                        if terminal.is_some() {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "multiple terminal effects in one batch".to_owned(),
                            });
                        }
                        check_op_id(expected_op_id, &res.op_id)?;
                        let OpContext::PrepareLaunch(ctx) = &op_ctx else {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "PrepareLaunchResult is only permitted during prepare_launch".to_owned(),
                            });
                        };
                        let plan = apply_prepare_launch_result(&ctx.game_dir, &ctx.runtime_dir, &res)?;
                        terminal = Some(Ok(OpResult::PrepareLaunch(plan)));
                    }
                    PluginEffectPayload::WsConnect(_)
                    | PluginEffectPayload::WsSend(_)
                    | PluginEffectPayload::WsClose(_)
                    | PluginEffectPayload::SetTimer(_) => {
                        return Err(PluginRuntimeError::ProtocolError {
                            reason: "WebSocket/Timer effects require the Step 1 async event-delivery driver".to_owned(),
                        });
                    }
                    PluginEffectPayload::UpdateTransferSource(_) => {
                        return Err(PluginRuntimeError::ProtocolError {
                            reason: "unexpected UpdateTransferSource outside SourceAuthExpired".to_owned(),
                        });
                    }
                    PluginEffectPayload::InstallComplete(done) => {
                        if terminal.is_some() {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "multiple terminal effects in one batch".to_owned(),
                            });
                        }
                        check_op_id(expected_op_id, &done.op_id)?;
                        let OpContext::Install(ctx) = &op_ctx else {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "InstallComplete is only permitted during install_game".to_owned(),
                            });
                        };
                        let validated_targets = validate_launch_targets(&ctx.game_dir, &done.launch_targets)?;
                        terminal = Some(Ok(OpResult::InstallComplete(WasmInstallOutcome {
                            op_id: done.op_id,
                            source_game_id: done.source_game_id,
                            variant_id: done.variant_id,
                            build_token: done.build_token,
                            size_bytes: done.size_bytes,
                            launch_targets: validated_targets,
                        })));
                    }
                    PluginEffectPayload::OpComplete(done) => {
                        if terminal.is_some() {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "multiple terminal effects in one batch".to_owned(),
                            });
                        }
                        if !expected_op_id.is_empty() {
                            check_op_id(expected_op_id, &done.op_id)?;
                        }
                        terminal = Some(Ok(OpResult::OpComplete));
                    }
                    PluginEffectPayload::OpFailed(fail) => {
                        if terminal.is_some() {
                            return Err(PluginRuntimeError::ProtocolError {
                                reason: "multiple terminal effects in one batch".to_owned(),
                            });
                        }
                        if !expected_op_id.is_empty() && !fail.op_id.is_empty() {
                            check_op_id(expected_op_id, &fail.op_id)?;
                        }
                        terminal = Some(Err(PluginRuntimeError::PluginError {
                            code: fail.code.max(0) as u32,
                            user_message: fail.user_message,
                            debug_message: fail.debug_message,
                            retryable: fail.retryable,
                        }));
                    }
                }
            }
            if let Some(res) = terminal {
                if res.is_ok() && op_ctx.has_pending_transfer() {
                    return Err(PluginRuntimeError::ProtocolError {
                        reason: "operation terminated with unflushed RunTransferJob more_batches=true".to_owned(),
                    });
                }
                return res;
            }
            if queue.is_empty()
                && ingested_more_batches
                && let Some(pending_op) = op_ctx.pending_transfer_op_id()
            {
                queue.push_back(make_event(PluginEventPayload::TransferDone(TransferDoneEvent {
                    op_id: pending_op,
                    ok: true,
                    files: Vec::new(),
                    bytes_downloaded: 0,
                    bytes_extracted: 0,
                    error: String::new(),
                })));
            }
        }

        if op_ctx.has_pending_transfer() {
            return Err(PluginRuntimeError::ProtocolError {
                reason: "RunTransferJob ended with unflushed more_batches=true".to_owned(),
            });
        }

        Ok(OpResult::Idle)
    }

    fn execute_http_request(
        &self,
        req: amphora_plugin_proto::HttpRequestEffect,
        cancel: &Arc<CancelToken>,
    ) -> Result<amphora_plugin_proto::HttpResponseEvent, PluginRuntimeError> {
        let method = req.method.trim().to_ascii_uppercase();
        if !matches!(method.as_str(), "GET" | "POST" | "PUT" | "DELETE" | "HEAD" | "PATCH") {
            return Err(PluginRuntimeError::PermissionDenied { reason: format!("disallowed HTTP method '{method}'") });
        }
        validate_plugin_url(&req.url, &self.manifest, self.allow_loopback_test)?;

        let mut resolved_headers = Vec::with_capacity(req.headers.len());
        let mut secret_header_names: Vec<String> = Vec::new();
        let mut resolved_secret_values: Vec<String> = Vec::new();
        for h in &req.headers {
            if !is_http_header_name(&h.name)
                || !is_http_header_value(&h.value)
                || !is_http_header_value(&h.secret_prefix)
            {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: format!("malformed HTTP header '{}'", h.name),
                });
            }
            if is_forbidden_plugin_header(&h.name, false) {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: format!("forbidden HTTP request header '{}'", h.name),
                });
            }
            if !h.secret_slot.is_empty() {
                if !self.manifest.has_secret_slot(&h.secret_slot) {
                    return Err(PluginRuntimeError::PermissionDenied {
                        reason: format!("undeclared secret slot '{}'", h.secret_slot),
                    });
                }
                validate_secret_domain(&req.url, &self.manifest, self.allow_loopback_test)?;
                let Some(secret_val) = self.vault.get_secret(self.manifest.vault_scope(), h.secret_slot.clone())?
                else {
                    return Ok(amphora_plugin_proto::HttpResponseEvent {
                        req_id: req.req_id,
                        status: 401,
                        headers: Vec::new(),
                        body: Vec::new(),
                        error: format!("secret slot '{}' is not configured", h.secret_slot),
                    });
                };
                if !is_http_header_value(&secret_val) {
                    return Err(PluginRuntimeError::PermissionDenied {
                        reason: format!("stored secret '{}' contains invalid header characters", h.secret_slot),
                    });
                }
                let combined = format!("{}{}", h.secret_prefix, secret_val);
                secret_header_names.push(h.name.clone());
                if !secret_val.is_empty() {
                    resolved_secret_values.push(secret_val);
                }
                resolved_headers.push(PluginKeyValue { key: h.name.clone(), value: combined });
            } else {
                resolved_headers.push(PluginKeyValue { key: h.name.clone(), value: h.value.clone() });
            }
        }

        let timeout_ms = if req.timeout_ms == 0 {
            DEFAULT_HTTP_TIMEOUT_MS
        } else {
            req.timeout_ms.clamp(1_000, MAX_HTTP_TIMEOUT_MS)
        };
        let host_req = PluginHttpRequest {
            method,
            url: req.url,
            headers: resolved_headers,
            body: req.body,
            follow_redirects: req.follow_redirects,
            timeout_ms,
            allowed_domains: self.manifest.allowed_domains.clone(),
            secret_domains: self.manifest.secret_domains.clone(),
            secret_header_names,
            allow_loopback_test: self.allow_loopback_test,
        };

        let resp = match self.http.send(host_req, Arc::clone(cancel)) {
            Ok(r) => r,
            Err(PluginRuntimeError::Cancelled) => return Err(PluginRuntimeError::Cancelled),
            Err(PluginRuntimeError::PermissionDenied { reason }) => {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: scrub_secrets(&reason, &resolved_secret_values),
                });
            }
            Err(e) => PluginHttpResponse {
                status: 0,
                headers: Vec::new(),
                body: Vec::new(),
                error: Some(scrub_secrets(&e.to_string(), &resolved_secret_values)),
            },
        };

        if resp.body.len() > MAX_HTTP_RESPONSE_BYTES {
            return Err(PluginRuntimeError::ProtocolError {
                reason: format!("HTTP response {} exceeds {MAX_HTTP_RESPONSE_BYTES} B limit", resp.body.len()),
            });
        }
        let scrubbed_error = resp.error.map(|e| scrub_secrets(&e, &resolved_secret_values)).unwrap_or_default();
        Ok(amphora_plugin_proto::HttpResponseEvent {
            req_id: req.req_id,
            status: resp.status,
            headers: resp.headers.into_iter().map(|kv| KeyValue { key: kv.key, value: kv.value }).collect(),
            body: resp.body,
            error: scrubbed_error,
        })
    }

    fn execute_archive_job(
        self: &Arc<Self>,
        job: &RunArchiveJobEffect,
        mut target: ArchiveTarget<'_, '_>,
        cancel: &Arc<CancelToken>,
    ) -> Result<TransferDoneEvent, PluginRuntimeError> {
        validate_plugin_url(&job.url, &self.manifest, self.allow_loopback_test)?;

        let format = match ArchiveFormatKind::try_from(job.format).unwrap_or(ArchiveFormatKind::Unspecified) {
            ArchiveFormatKind::SingleFile => ArchiveFormat::SingleFile,
            ArchiveFormatKind::Zip => ArchiveFormat::Zip,
            ArchiveFormatKind::TarXz => ArchiveFormat::TarXz,
            ArchiveFormatKind::TarGz => ArchiveFormat::TarGz,
            ArchiveFormatKind::TarZst => ArchiveFormat::TarZst,
            ArchiveFormatKind::SevenZ => ArchiveFormat::SevenZ,
            ArchiveFormatKind::Unspecified => {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: "RunArchiveJob specified ArchiveFormatKind::Unspecified".to_owned(),
                });
            }
        };

        let digest = if !job.sha256_hex.trim().is_empty() {
            let hex = job.sha256_hex.trim().to_ascii_lowercase();
            if !is_valid_sha256_hex(&hex) {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: "invalid sha256_hex in RunArchiveJob".to_owned(),
                });
            }
            Some(PieceCheck { algorithm: DigestAlgorithm::Sha256, expected_hex: hex, seed: 0 })
        } else if !job.md5_hex.trim().is_empty() {
            let hex = job.md5_hex.trim().to_ascii_lowercase();
            if hex.len() != 32 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: "invalid md5_hex in RunArchiveJob".to_owned(),
                });
            }
            Some(PieceCheck { algorithm: DigestAlgorithm::Md5, expected_hex: hex, seed: 0 })
        } else {
            None
        };

        let max_download_bytes = if job.max_download_bytes > 0 {
            job.max_download_bytes
        } else if job.expected_size > 0 {
            job.expected_size
        } else {
            4 * 1024 * 1024 * 1024 // 4 GiB default download ceiling when store omits Content-Length
        };

        let base_root = match &target {
            ArchiveTarget::Install(ctx) => ctx.game_dir.clone(),
            ArchiveTarget::PrepareLaunch(ctx) => ctx.runtime_dir.clone(),
        };
        fs::create_dir_all(&base_root)?;
        let canon_base = fs::canonicalize(&base_root)?;
        let (extract_root, clean_subdir) =
            if !job.target_subdir.trim().is_empty() {
                let clean_sub = normalize_rel_path(job.target_subdir.trim().replace('\\', "/").as_bytes(), true)
                    .map_err(|e| PluginRuntimeError::ProtocolError {
                        reason: format!("invalid RunArchiveJob target_subdir '{}': {e}", job.target_subdir),
                    })?;
                if clean_sub.is_empty() {
                    (base_root.clone(), None)
                } else {
                    // Create/verify every path component without traversing any symlink, and verify
                    // canonical containment under `base_root` before archive staging/extraction.
                    let safe_dir = create_real_dirs_ci_no_symlinks(&base_root, &clean_sub)
                        .map_err(|e| PluginRuntimeError::PermissionDenied { reason: e.to_string() })?;
                    let canon_sub = fs::canonicalize(&safe_dir)?;
                    if !canon_sub.starts_with(&canon_base) {
                        return Err(PluginRuntimeError::PermissionDenied {
                            reason: format!("RunArchiveJob target_subdir '{clean_sub}' escapes sandbox root"),
                        });
                    }
                    (safe_dir, Some(clean_sub))
                }
            } else {
                (base_root.clone(), None)
            };

        let (dest_path, single_rel) = if format == ArchiveFormat::SingleFile {
            let clean_name = sanitize_single_filename(&job.target_filename)?;
            let rel = match &clean_subdir {
                Some(sub) => format!("{sub}/{clean_name}"),
                None => clean_name.clone(),
            };
            (extract_root.join(&clean_name), Some(rel))
        } else {
            (extract_root.clone(), None)
        };

        let safe_op_file = sanitize_op_filename(&job.op_id);
        let (part_path, limits, observer) = match &mut target {
            ArchiveTarget::Install(ctx) => {
                let part_name = if ctx.job_seq == 0 {
                    format!("{safe_op_file}.part")
                } else {
                    format!("{safe_op_file}-j{}.part", ctx.job_seq)
                };
                ctx.job_seq = ctx.job_seq.saturating_add(1);
                let part_path = ctx.part_dir.join(part_name);
                ctx.created_parts.push(part_path.clone());
                ctx.op_record.state = PluginOpState::RunningTransfer;
                ctx.op_record.updated_at_ms = now_epoch_ms();
                ctx.storage.upsert_op(ctx.op_record.clone())?;
                (part_path, ctx.limits.clone(), Arc::clone(&ctx.observer))
            }
            ArchiveTarget::PrepareLaunch(ctx) => {
                fs::create_dir_all(&ctx.part_dir)?;
                let part_name = format!("{safe_op_file}-j{}.part", ctx.job_seq);
                ctx.job_seq = ctx.job_seq.saturating_add(1);
                let part_path = ctx.part_dir.join(part_name);
                ctx.created_parts.push(part_path.clone());
                (part_path, ctx.limits.clone(), Arc::clone(&ctx.observer))
            }
        };

        let max_extracted = if format == ArchiveFormat::SingleFile {
            0
        } else {
            job.expected_size.saturating_mul(20).clamp(MIN_ARCHIVE_EXTRACT_HEADROOM, DEFAULT_ARCHIVE_MAX_EXTRACTED)
        };

        let spec = ArchiveJobSpec {
            op_id: job.op_id.clone(),
            sources: vec![TransferSource {
                id: "primary".to_owned(),
                base_url: job.url.clone(),
                url_query: String::new(),
                headers: Vec::new(),
                weight: 10,
            }],
            url_path: String::new(),
            part_path: part_path.to_string_lossy().into_owned(),
            dest_dir: dest_path.to_string_lossy().into_owned(),
            expected_size: job.expected_size,
            max_download_bytes,
            digest,
            format,
            strip_components: job.strip_components,
            max_files: if format == ArchiveFormat::SingleFile { 1 } else { DEFAULT_ARCHIVE_MAX_FILES },
            max_extracted_bytes: max_extracted,
            allow_symlinks: false,
            limits,
        };
        let filter = ArchiveExtractFilter {
            extract_prefix: non_empty(job.extract_prefix.clone()),
            extract_allowlist: job.extract_allowlist.clone(),
        };

        // Bridge observer: forwards progress straight to the host UI (zero Wasm involvement)
        // and wakes Wasm ONLY on HTTP 403 `SourceAuthExpired` to refresh signed CDN URLs.
        let bridge_obs: Arc<dyn TransferObserver> = Arc::new(PluginTransferObserverBridge {
            inner: observer,
            core: Arc::clone(self),
            op_id: job.op_id.clone(),
            cancel: Arc::clone(cancel),
        });

        // Scope ByteFetcher so initial URLs AND every 30x redirect hop enforce manifest.allowed_domains!
        let scoped_fetcher = ScopedPluginByteFetcher {
            inner: self.fetcher.as_ref(),
            manifest: &self.manifest,
            allow_loopback_test: self.allow_loopback_test,
        };
        let run_res = run_archive_job_with_filter(&spec, &filter, &scoped_fetcher, &bridge_obs, cancel);

        match run_res {
            Ok(summary) => {
                let files = if let Some(rel) = single_rel {
                    vec![InstalledFile { rel_path: rel, size_bytes: summary.bytes }]
                } else {
                    scan_installed_files(&base_root)?
                };
                Ok(TransferDoneEvent {
                    op_id: job.op_id.clone(),
                    ok: true,
                    files,
                    bytes_downloaded: summary.bytes,
                    bytes_extracted: summary.bytes,
                    error: String::new(),
                })
            }
            Err(TransferError::Cancelled) => Err(PluginRuntimeError::Cancelled),
            Err(err) => Ok(TransferDoneEvent {
                op_id: job.op_id.clone(),
                ok: false,
                files: Vec::new(),
                bytes_downloaded: 0,
                bytes_extracted: 0,
                error: err.to_string(),
            }),
        }
    }

    fn execute_transfer_job(
        self: &Arc<Self>,
        pending: PendingTransferBatch,
        ctx: &mut InstallContext<'_>,
        cancel: &Arc<CancelToken>,
    ) -> Result<TransferDoneEvent, PluginRuntimeError> {
        if pending.sources.is_empty() {
            return Err(PluginRuntimeError::ProtocolError {
                reason: "RunTransferJob requires at least one source".to_owned(),
            });
        }
        if pending.files.is_empty() {
            return Err(PluginRuntimeError::ProtocolError {
                reason: "RunTransferJob requires at least one file".to_owned(),
            });
        }

        let safe_op = sanitize_op_filename(&pending.op_id);
        let transfer_op_id = if ctx.job_seq == 0 { safe_op.clone() } else { format!("{safe_op}-j{}", ctx.job_seq) };
        ctx.job_seq = ctx.job_seq.saturating_add(1);
        let state_dir = ctx.part_dir.join(format!("xfer-{transfer_op_id}"));
        ctx.created_dirs.push(state_dir.clone());

        ctx.op_record.state = PluginOpState::RunningTransfer;
        ctx.op_record.updated_at_ms = now_epoch_ms();
        ctx.storage.upsert_op(ctx.op_record.clone())?;

        let spec = TransferJobSpec {
            op_id: transfer_op_id,
            dest_dir: ctx.game_dir.to_string_lossy().into_owned(),
            state_dir: state_dir.to_string_lossy().into_owned(),
            sources: pending.sources,
            files: pending.files,
            limits: ctx.limits.clone(),
        };

        let session = match TransferSession::new(spec, Arc::clone(cancel)) {
            Ok(s) => s,
            Err(TransferError::Cancelled) => return Err(PluginRuntimeError::Cancelled),
            Err(err) => {
                return Ok(TransferDoneEvent {
                    op_id: pending.op_id,
                    ok: false,
                    files: Vec::new(),
                    bytes_downloaded: 0,
                    bytes_extracted: 0,
                    error: err.to_string(),
                });
            }
        };

        let bridge_obs: Arc<dyn TransferObserver> = Arc::new(PluginTransferObserverBridge {
            inner: Arc::clone(&ctx.observer),
            core: Arc::clone(self),
            op_id: pending.op_id.clone(),
            cancel: Arc::clone(cancel),
        });

        let work = Arc::new(PluginTransferWork {
            session: Arc::clone(&session),
            core: Arc::clone(self),
            observer: bridge_obs,
            first_err: Mutex::new(None),
        });

        let workers = ctx.limits.max_concurrency.clamp(1, MAX_TRANSFER_WORKERS);
        if workers <= 1 {
            work.run_worker();
        } else {
            self.work_runner.run_parallel(workers, Arc::clone(&work));
        }

        let worker_err = work.first_err.lock().unwrap_or_else(|e| e.into_inner()).take();
        if let Some(err) = worker_err {
            if matches!(err, TransferError::Cancelled) {
                return Err(PluginRuntimeError::Cancelled);
            }
            return Ok(TransferDoneEvent {
                op_id: pending.op_id,
                ok: false,
                files: Vec::new(),
                bytes_downloaded: 0,
                bytes_extracted: 0,
                error: err.to_string(),
            });
        }

        match session.finish_with_stats() {
            Ok(stats) => {
                let _ = fs::remove_dir_all(&state_dir);
                let files = stats
                    .committed_files
                    .into_iter()
                    .map(|(rel_path, size_bytes)| InstalledFile { rel_path, size_bytes })
                    .collect();
                Ok(TransferDoneEvent {
                    op_id: pending.op_id,
                    ok: true,
                    files,
                    bytes_downloaded: stats.bytes_downloaded,
                    bytes_extracted: stats.summary.bytes,
                    error: String::new(),
                })
            }
            Err(TransferError::Cancelled) => Err(PluginRuntimeError::Cancelled),
            Err(err) => Ok(TransferDoneEvent {
                op_id: pending.op_id,
                ok: false,
                files: Vec::new(),
                bytes_downloaded: 0,
                bytes_extracted: 0,
                error: err.to_string(),
            }),
        }
    }

    fn refresh_transfer_source(
        &self,
        op_id: &str,
        source_id: &str,
        cancel: &Arc<CancelToken>,
    ) -> Option<TransferSource> {
        let mut queue = VecDeque::new();
        queue.push_back(make_event(PluginEventPayload::SourceAuthExpired(SourceAuthExpiredEvent {
            op_id: op_id.to_owned(),
            source_id: source_id.to_owned(),
        })));
        let mut total_effects: usize = 0;
        for _ in 0..MAX_AUTH_REFRESH_STEPS {
            if cancel.is_cancelled() {
                return None;
            }
            let ev = queue.pop_front()?;
            let batch = self.step_wasm(&ev).ok()?;
            if batch.effects.len() > MAX_EFFECTS_PER_BATCH {
                return None;
            }
            let mut updated_source: Option<TransferSource> = None;
            for eff in batch.effects {
                let payload = eff.payload?;
                total_effects += 1;
                if total_effects > MAX_AUTH_REFRESH_EFFECTS {
                    return None;
                }
                match payload {
                    PluginEffectPayload::SetPluginStatus(st) => {
                        let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                        cell.status = PluginStatusSnapshot {
                            ready: st.ready,
                            account_name: non_empty(st.account_name),
                            setup_hint: non_empty(st.setup_hint),
                            capabilities: st.capabilities,
                            feeds: st
                                .feeds
                                .into_iter()
                                .map(|f| PluginCatalogFeed { id: f.id, label: f.label })
                                .collect(),
                        };
                    }
                    PluginEffectPayload::KvGet(req) => {
                        if updated_source.is_some() {
                            return None;
                        }
                        let found = {
                            let cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                            cell.kv.get(&req.key).map(|b| b.to_vec())
                        };
                        queue.push_back(make_event(PluginEventPayload::KvValue(KvValueEvent {
                            req_id: req.req_id,
                            key: req.key,
                            found: found.is_some(),
                            value: found.unwrap_or_default(),
                        })));
                    }
                    PluginEffectPayload::KvPut(req) => {
                        let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                        cell.kv.put(req.key, req.value).ok()?;
                    }
                    PluginEffectPayload::KvDelete(req) => {
                        let mut cell = self.sandbox.lock().unwrap_or_else(|e| e.into_inner());
                        cell.kv.delete(&req.key).ok()?;
                    }
                    PluginEffectPayload::SecretCheck(req) => {
                        if updated_source.is_some() || !self.manifest.has_secret_slot(&req.slot) {
                            return None;
                        }
                        let exists =
                            self.vault.get_secret(self.manifest.vault_scope(), req.slot.clone()).ok()?.is_some();
                        queue.push_back(make_event(PluginEventPayload::SecretStatus(SecretStatusEvent {
                            req_id: req.req_id,
                            slot: req.slot,
                            exists,
                        })));
                    }
                    PluginEffectPayload::SecretDelete(req) => {
                        if !self.manifest.has_secret_slot(&req.slot) {
                            return None;
                        }
                        self.vault.delete_secret(self.manifest.vault_scope(), req.slot).ok()?;
                    }
                    PluginEffectPayload::HttpRequest(req) => {
                        if updated_source.is_some() {
                            return None;
                        }
                        let resp = self.execute_http_request(req, cancel).ok()?;
                        queue.push_back(make_event(PluginEventPayload::HttpResponse(resp)));
                    }
                    PluginEffectPayload::UpdateTransferSource(upd) => {
                        if upd.op_id == op_id
                            && validate_plugin_url(&upd.url, &self.manifest, self.allow_loopback_test).is_ok()
                            && build_request_url(&upd.url, "", &upd.url_query).is_ok()
                        {
                            updated_source = Some(TransferSource {
                                id: upd.source_id,
                                base_url: upd.url,
                                url_query: upd.url_query,
                                headers: Vec::new(),
                                weight: 10,
                            });
                        } else {
                            return None;
                        }
                    }
                    _ => {}
                }
            }
            if let Some(src) = updated_source {
                return Some(src);
            }
        }
        None
    }
}

struct ScopedPluginByteFetcher<'a> {
    inner: &'a dyn ByteFetcher,
    manifest: &'a PluginPackageManifest,
    allow_loopback_test: bool,
}

impl ByteFetcher for ScopedPluginByteFetcher<'_> {
    fn fetch(
        &self,
        mut request: FetchRequest,
        sink: Arc<TransferStreamSink>,
        cancel: Arc<CancelToken>,
    ) -> Result<(), TransferError> {
        validate_plugin_url(&request.url, self.manifest, self.allow_loopback_test)
            .map_err(|e| TransferError::InvalidSpec { reason: format!("plugin transfer URL blocked: {e}") })?;
        request.allowed_domains = Some(self.manifest.allowed_domains.clone());
        request.allow_loopback_test = self.allow_loopback_test;
        self.inner.fetch(request, sink, cancel)
    }
}

struct PluginTransferObserverBridge {
    inner: Arc<dyn TransferObserver>,
    core: Arc<SessionCore>,
    op_id: String,
    cancel: Arc<CancelToken>,
}

impl TransferObserver for PluginTransferObserverBridge {
    fn on_progress(&self, progress: TransferProgress) {
        self.inner.on_progress(progress);
    }

    fn on_source_auth_expired(&self, source_id: String) -> Option<TransferSource> {
        self.core.refresh_transfer_source(&self.op_id, &source_id, &self.cancel)
    }
}

fn ingest_transfer_job_batch(
    manifest: &PluginPackageManifest,
    allow_loopback_test: bool,
    job: &RunTransferJobEffect,
    slot: &mut Option<PendingTransferBatch>,
) -> Result<(), PluginRuntimeError> {
    if job.piece_url_template.bytes().any(|b| b <= 0x20 || b == 0x7f || b == b'\\') {
        return Err(PluginRuntimeError::ProtocolError {
            reason: "RunTransferJob piece_url_template contains disallowed characters".to_owned(),
        });
    }
    for (idx, key) in job.decrypt_keys.iter().enumerate() {
        if key.len() != 32 {
            return Err(PluginRuntimeError::ProtocolError {
                reason: format!("RunTransferJob decrypt_keys[{idx}] must be 32 bytes (got {})", key.len()),
            });
        }
    }

    let pending = slot.get_or_insert_with(|| PendingTransferBatch {
        op_id: job.op_id.clone(),
        sources: Vec::new(),
        seen_source_ids: HashSet::new(),
        dir_case_by_lower: HashMap::new(),
        files: Vec::new(),
        file_idx_by_lower: HashMap::new(),
        total_pieces: 0,
    });
    if pending.op_id != job.op_id {
        return Err(PluginRuntimeError::ProtocolError {
            reason: format!("RunTransferJob batch op_id '{}' does not match pending '{}'", job.op_id, pending.op_id),
        });
    }

    for src in &job.sources {
        let id = src.id.trim();
        if id.is_empty() || id.len() > 64 {
            return Err(PluginRuntimeError::ProtocolError {
                reason: "RunTransferJob source id must be 1..=64 chars".to_owned(),
            });
        }
        validate_plugin_url(&src.base_url, manifest, allow_loopback_test)?;
        build_request_url(&src.base_url, "", &src.url_query).map_err(|e| PluginRuntimeError::ProtocolError {
            reason: format!("invalid RunTransferJob source '{}' URL/query: {e}", src.id),
        })?;
        let mut headers = Vec::with_capacity(src.headers.len());
        for h in &src.headers {
            if !is_http_header_name(&h.key) || !is_http_header_value(&h.value) {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: format!("malformed transfer source header '{}'", h.key),
                });
            }
            if is_forbidden_plugin_header(&h.key, true) {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: format!("forbidden transfer source header '{}'", h.key),
                });
            }
            headers.push(HeaderPair { name: h.key.clone(), value: h.value.clone() });
        }
        if pending.seen_source_ids.insert(id.to_owned()) {
            if pending.sources.len() >= MAX_TRANSFER_JOB_SOURCES {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: format!("RunTransferJob exceeds max {MAX_TRANSFER_JOB_SOURCES} sources"),
                });
            }
            pending.sources.push(TransferSource {
                id: id.to_owned(),
                base_url: src.base_url.clone(),
                url_query: src.url_query.clone(),
                headers,
                weight: src.weight.max(1),
            });
        }
    }

    for file in &job.files {
        let raw_rel =
            normalize_rel_path(file.rel_path.as_bytes(), false).map_err(|e| PluginRuntimeError::ProtocolError {
                reason: format!("invalid RunTransferJob file path '{}': {e}", file.rel_path),
            })?;
        let rel = canonicalize_batch_dir_case(&raw_rel, &mut pending.dir_case_by_lower);
        let whole_check = match file.whole_sha1.len() {
            0 => None,
            20 => Some(PieceCheck {
                algorithm: DigestAlgorithm::Sha1,
                expected_hex: hex_encode(&file.whole_sha1),
                seed: 0,
            }),
            n => {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: format!("RunTransferJob whole_sha1 for '{rel}' must be 0 or 20 bytes (got {n})"),
                });
            }
        };

        let mut pieces = Vec::with_capacity(file.pieces.len());
        for p in &file.pieces {
            let id_hex = match p.id_bytes.len() {
                0 => None,
                20 => Some(hex_encode(&p.id_bytes)),
                n => {
                    return Err(PluginRuntimeError::ProtocolError {
                        reason: format!("RunTransferJob piece id_bytes in '{rel}' must be 0 or 20 bytes (got {n})"),
                    });
                }
            };
            let url_path = if !p.explicit_url_path.is_empty() {
                if p.explicit_url_path.bytes().any(|b| b <= 0x20 || b == 0x7f || b == b'\\') {
                    return Err(PluginRuntimeError::ProtocolError {
                        reason: format!("invalid explicit_url_path in '{rel}'"),
                    });
                }
                p.explicit_url_path.clone()
            } else {
                if job.piece_url_template.is_empty() {
                    return Err(PluginRuntimeError::ProtocolError {
                        reason: format!("RunTransferJob piece in '{rel}' missing explicit_url_path and template"),
                    });
                }
                let mut expanded = job.piece_url_template.clone();
                if expanded.contains("{group}") {
                    if p.url_group.is_empty()
                        || p.url_group.len() > 64
                        || p.url_group == "."
                        || p.url_group == ".."
                        || !p.url_group.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
                    {
                        return Err(PluginRuntimeError::ProtocolError {
                            reason: format!("invalid RunTransferJob url_group '{}' in '{rel}'", p.url_group),
                        });
                    }
                    expanded = expanded.replace("{group}", &p.url_group);
                }
                if expanded.contains("{id_hex}") {
                    let Some(ref hex) = id_hex else {
                        return Err(PluginRuntimeError::ProtocolError {
                            reason: format!("RunTransferJob piece in '{rel}' missing 20-byte id_bytes for {{id_hex}}"),
                        });
                    };
                    expanded = expanded.replace("{id_hex}", hex);
                }
                expanded
            };

            let decrypt = if p.key_idx == 0 {
                PieceDecrypt::None
            } else {
                let key = job.decrypt_keys.get((p.key_idx - 1) as usize).ok_or_else(|| {
                    PluginRuntimeError::ProtocolError {
                        reason: format!("RunTransferJob key_idx {} out of range in '{rel}'", p.key_idx),
                    }
                })?;
                PieceDecrypt::Aes256EcbIvCbc { key: key.clone() }
            };

            let container = match p.container {
                0 => PieceContainer::Raw,
                1 => PieceContainer::AutoValve,
                2 => PieceContainer::ValveVzip,
                3 => PieceContainer::ValveVzstd,
                4 => PieceContainer::ZipSingle,
                5 => PieceContainer::Zlib,
                6 => PieceContainer::Zstd,
                7 => PieceContainer::Lzma,
                other => {
                    return Err(PluginRuntimeError::ProtocolError {
                        reason: format!("unknown RunTransferJob container kind {other} in '{rel}'"),
                    });
                }
            };

            let mut checks = Vec::with_capacity(2);
            if p.adler32 != 0 {
                checks.push(PieceCheck {
                    algorithm: DigestAlgorithm::Adler32,
                    expected_hex: format!("{:08x}", p.adler32),
                    seed: 0,
                });
            }
            if let Some(hex) = id_hex {
                checks.push(PieceCheck { algorithm: DigestAlgorithm::Sha1, expected_hex: hex, seed: 0 });
            }

            pieces.push(PieceSpec {
                url_path,
                range: None,
                file_offset: p.file_offset,
                wire_len: p.wire_len,
                plain_len: p.plain_len,
                decrypt,
                container,
                checks,
            });
        }

        let lower = rel.to_ascii_lowercase();
        if let Some(&existing_idx) = pending.file_idx_by_lower.get(&lower) {
            let old_pieces = pending.files[existing_idx].pieces.len();
            let new_total_pieces = pending.total_pieces.saturating_sub(old_pieces).saturating_add(pieces.len());
            if new_total_pieces > MAX_TRANSFER_JOB_PIECES {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: format!("RunTransferJob exceeds max {MAX_TRANSFER_JOB_PIECES} pieces"),
                });
            }
            pending.total_pieces = new_total_pieces;
            let preserved_rel = pending.files[existing_idx].rel_path.clone();
            pending.files[existing_idx] = FileItemSpec {
                rel_path: preserved_rel,
                size: file.size,
                whole_check,
                executable: file.executable,
                pieces,
            };
        } else {
            if pending.files.len() >= MAX_TRANSFER_JOB_FILES {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: format!("RunTransferJob exceeds max {MAX_TRANSFER_JOB_FILES} files"),
                });
            }
            let new_total_pieces = pending.total_pieces.saturating_add(pieces.len());
            if new_total_pieces > MAX_TRANSFER_JOB_PIECES {
                return Err(PluginRuntimeError::ProtocolError {
                    reason: format!("RunTransferJob exceeds max {MAX_TRANSFER_JOB_PIECES} pieces"),
                });
            }
            pending.total_pieces = new_total_pieces;
            let idx = pending.files.len();
            pending.file_idx_by_lower.insert(lower, idx);
            pending.files.push(FileItemSpec {
                rel_path: rel,
                size: file.size,
                whole_check,
                executable: file.executable,
                pieces,
            });
        }
    }

    Ok(())
}

fn check_op_id(expected: &str, actual: &str) -> Result<(), PluginRuntimeError> {
    if !expected.is_empty() && actual != expected {
        return Err(PluginRuntimeError::ProtocolError {
            reason: format!("mismatched op_id: expected '{expected}', got '{actual}'"),
        });
    }
    Ok(())
}

fn non_empty(s: String) -> Option<String> {
    if s.is_empty() { None } else { Some(s) }
}

fn convert_game(g: PluginGame) -> PluginGameInfo {
    PluginGameInfo {
        source_game_id: g.source_game_id,
        title: g.title,
        developer: non_empty(g.developer),
        steam_app_id: g.steam_app_id,
        size_bytes: g.size_bytes,
        version: non_empty(g.version),
        unsupported_reason: non_empty(g.unsupported_reason),
        variants: g
            .variants
            .into_iter()
            .map(|v| PluginVariantInfo {
                id: v.id,
                label: v.label,
                size_bytes: v.size_bytes,
                build_token: v.build_token,
                is_default: v.is_default,
            })
            .collect(),
        summary: non_empty(g.summary),
        store_url: non_empty(g.store_url),
        owned: g.owned,
        price_label: non_empty(g.price_label),
        cover_url: non_empty(g.cover_url),
    }
}

fn is_http_header_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 128
        && name.bytes().all(|b| {
            b.is_ascii_alphanumeric()
                || matches!(
                    b,
                    b'!' | b'#'
                        | b'$'
                        | b'%'
                        | b'&'
                        | b'\''
                        | b'*'
                        | b'+'
                        | b'-'
                        | b'.'
                        | b'^'
                        | b'_'
                        | b'`'
                        | b'|'
                        | b'~'
                )
        })
}

fn is_http_header_value(value: &str) -> bool {
    value.bytes().all(|b| b == b'\t' || (0x20..=0x7e).contains(&b))
}

/// Rejects hop-by-hop, domain-fronting (`Host`), framing, and transfer-accounting headers
/// so plugins cannot bypass `allowedDomains` via CDN `Host:` overrides or break wire-length
/// tracking via `Accept-Encoding` / `Range`.
fn is_forbidden_plugin_header(name: &str, is_transfer: bool) -> bool {
    let lower = name.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "host"
            | "connection"
            | "keep-alive"
            | "transfer-encoding"
            | "te"
            | "trailer"
            | "upgrade"
            | "content-length"
            | "proxy-authorization"
            | "proxy-connection"
            | "proxy-authenticate"
            | "accept-encoding"
    ) || (is_transfer && lower == "range")
}

fn canonicalize_batch_dir_case(rel: &str, dir_case_by_lower: &mut HashMap<String, String>) -> String {
    let segments: Vec<&str> = rel.split('/').collect();
    if segments.len() <= 1 {
        return rel.to_owned();
    }
    let mut out: Vec<String> = Vec::with_capacity(segments.len());
    for &seg in &segments[..segments.len() - 1] {
        out.push(seg.to_owned());
        let lower_key = out.join("/").to_ascii_lowercase();
        if let Some(existing_dir) = dir_case_by_lower.get(&lower_key) {
            out = existing_dir.split('/').map(ToOwned::to_owned).collect();
        } else {
            dir_case_by_lower.insert(lower_key, out.join("/"));
        }
    }
    if let Some(&leaf) = segments.last() {
        out.push(leaf.to_owned());
    }
    out.join("/")
}

/// Resolves a normalized relative path inside `root` on case-sensitive filesystems without
/// following symlinks on any path segment, returning `(full_path, actual_on_disk_rel_path)`.
fn resolve_rel_path_ci_no_symlink(root: &Path, rel: &str) -> Option<(PathBuf, String)> {
    let parts: Vec<&str> = rel.split('/').filter(|s| !s.is_empty()).collect();
    if parts.is_empty() {
        return None;
    }
    let mut cur = root.to_path_buf();
    let mut actual_segs: Vec<String> = Vec::with_capacity(parts.len());
    for &seg in &parts {
        let direct = cur.join(seg);
        let (next, actual_name) = if let Ok(meta) = fs::symlink_metadata(&direct) {
            if meta.file_type().is_symlink() {
                return None;
            }
            (direct, seg.to_owned())
        } else {
            let lower = seg.to_ascii_lowercase();
            let mut matched: Option<(PathBuf, String)> = None;
            let mut entries: Vec<_> = fs::read_dir(&cur).ok()?.filter_map(Result::ok).collect();
            entries.sort_by_key(|e| e.file_name());
            for entry in entries {
                let name = entry.file_name();
                let Some(name_str) = name.to_str() else {
                    continue;
                };
                if name_str.to_ascii_lowercase() == lower {
                    let path = entry.path();
                    let meta = fs::symlink_metadata(&path).ok()?;
                    if meta.file_type().is_symlink() {
                        return None;
                    }
                    matched = Some((path, name_str.to_owned()));
                    break;
                }
            }
            matched?
        };
        cur = next;
        actual_segs.push(actual_name);
    }
    Some((cur, actual_segs.join("/")))
}

fn scrub_secrets(text: &str, secrets: &[String]) -> String {
    let mut out = text.to_owned();
    for s in secrets {
        if !s.is_empty() && out.contains(s.as_str()) {
            out = out.replace(s.as_str(), "[REDACTED]");
        }
    }
    out
}

fn validate_prompt_auth(
    prompt: &amphora_plugin_proto::PromptAuthEffect,
    manifest: &PluginPackageManifest,
    allow_loopback_test: bool,
) -> Result<(), PluginRuntimeError> {
    if !prompt.help_url.trim().is_empty() {
        let parsed = parse_url_parts(&prompt.help_url)?;
        let ok = parsed.scheme == "https"
            || (allow_loopback_test && parsed.scheme == "http" && is_strict_loopback_host(&parsed.host));
        if !ok {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("PromptAuth help_url '{}' must use https://", prompt.help_url),
            });
        }
    }
    if !prompt.qr_url.trim().is_empty() {
        let parsed = parse_url_parts(&prompt.qr_url)?;
        let ok = parsed.scheme == "https"
            || (allow_loopback_test && parsed.scheme == "http" && is_strict_loopback_host(&parsed.host));
        if !ok {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("PromptAuth qr_url '{}' must use https://", prompt.qr_url),
            });
        }
    }
    for f in &prompt.fields {
        if !f.secret_slot.is_empty() {
            if !manifest.has_secret_slot(&f.secret_slot) {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: format!("PromptAuth references undeclared secret slot '{}'", f.secret_slot),
                });
            }
        } else if manifest.has_secret_slot(&f.id) {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!(
                    "PromptAuth field '{}' matches declared secret slot but omitted secret_slot binding",
                    f.id
                ),
            });
        }
    }
    Ok(())
}

fn sanitize_single_filename(raw: &str) -> Result<String, PluginRuntimeError> {
    let base = raw.replace('\\', "/");
    let leaf = base.rsplit('/').next().unwrap_or("").trim();
    if leaf.is_empty()
        || leaf == "."
        || leaf == ".."
        || leaf.starts_with('.')
        || leaf.bytes().any(|b| b < 0x20 || b == 0x7f)
        || leaf.len() > 200
    {
        return Err(PluginRuntimeError::ProtocolError {
            reason: format!("invalid SingleFile target_filename '{raw}'"),
        });
    }
    Ok(leaf.to_owned())
}

fn sanitize_op_filename(op_id: &str) -> String {
    let clean: String = op_id
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.') { c } else { '_' })
        .take(80)
        .collect();
    if clean.is_empty() || clean.starts_with('.') { format!("op-{clean}") } else { clean }
}

/// Walks `game_dir` without following symlinks and returns regular files (prioritizing
/// `.exe` candidates first when capping at `MAX_SCANNED_FILES`).
fn scan_installed_files(root: &Path) -> Result<Vec<InstalledFile>, PluginRuntimeError> {
    if !root.is_dir() {
        return Ok(Vec::new());
    }
    let mut exes = Vec::new();
    let mut others = Vec::new();
    let mut stack = vec![(root.to_path_buf(), String::new())];

    while let Some((dir, rel_prefix)) = stack.pop() {
        let Ok(entries) = fs::read_dir(&dir) else {
            continue;
        };
        let mut children: Vec<_> = entries.filter_map(Result::ok).collect();
        children.sort_by_key(|e| e.file_name());
        for entry in children {
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.starts_with(".amphora-") {
                continue;
            }
            let Ok(meta) = fs::symlink_metadata(entry.path()) else {
                continue;
            };
            if meta.file_type().is_symlink() {
                continue;
            }
            let rel = if rel_prefix.is_empty() { name } else { format!("{rel_prefix}/{name}") };
            if meta.is_dir() {
                stack.push((entry.path(), rel));
            } else if meta.is_file() {
                let item = InstalledFile { rel_path: rel.clone(), size_bytes: meta.len() };
                if rel.to_ascii_lowercase().ends_with(".exe") {
                    exes.push(item);
                } else if others.len() < MAX_SCANNED_FILES {
                    others.push(item);
                }
            }
        }
    }

    exes.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
    let remaining = MAX_SCANNED_FILES.saturating_sub(exes.len());
    others.sort_by(|a, b| a.rel_path.cmp(&b.rel_path));
    others.truncate(remaining);
    exes.extend(others);
    Ok(exes)
}

/// Validates every plugin-reported launch target strictly inside `game_dir`:
/// primary target must exist as a regular file inside canonical `game_dir` (no `..`
/// or symlink escape); malformed secondary targets are dropped safely.
fn validate_launch_targets(
    game_dir: &Path,
    raw: &[PluginLaunchTarget],
) -> Result<Vec<PluginLaunchTargetInfo>, PluginRuntimeError> {
    if raw.is_empty() {
        return Err(PluginRuntimeError::PluginError {
            code: ErrorCode::Corrupt as u32,
            user_message: "Plugin reported no launch target".to_owned(),
            debug_message: "empty launch_targets".to_owned(),
            retryable: false,
        });
    }
    if raw.iter().filter(|t| t.primary).count() > 1 {
        return Err(PluginRuntimeError::ProtocolError {
            reason: "Plugin reported multiple primary launch targets".to_owned(),
        });
    }
    if fs::symlink_metadata(game_dir)?.file_type().is_symlink() {
        return Err(PluginRuntimeError::PermissionDenied { reason: "game_dir must not be a symlink".to_owned() });
    }
    let canon_root = fs::canonicalize(game_dir)?;
    let mut validated = Vec::new();
    let mut has_primary = false;

    for (idx, t) in raw.iter().enumerate() {
        let is_primary = t.primary || (idx == 0 && raw.iter().all(|x| !x.primary));
        let exe_norm = t.exe_rel_path.replace('\\', "/");
        let Ok(clean_exe) = normalize_rel_path(exe_norm.as_bytes(), false) else {
            if is_primary {
                return Err(PluginRuntimeError::PluginError {
                    code: ErrorCode::Corrupt as u32,
                    user_message: format!("Invalid primary launch executable '{}'", t.exe_rel_path),
                    debug_message: "path traversal or malformed rel_path".to_owned(),
                    retryable: false,
                });
            }
            continue;
        };
        if clean_exe.is_empty() {
            if is_primary {
                return Err(PluginRuntimeError::PluginError {
                    code: ErrorCode::Corrupt as u32,
                    user_message: "Empty primary launch executable".to_owned(),
                    debug_message: "empty exe_rel_path".to_owned(),
                    retryable: false,
                });
            }
            continue;
        }

        let Some((candidate, resolved_exe_rel)) = resolve_rel_path_ci_no_symlink(game_dir, &clean_exe) else {
            if is_primary {
                return Err(PluginRuntimeError::PluginError {
                    code: ErrorCode::Corrupt as u32,
                    user_message: format!("Primary launch executable '{clean_exe}' does not exist"),
                    debug_message: "missing file".to_owned(),
                    retryable: false,
                });
            }
            continue;
        };
        let Ok(canon_exe) = fs::canonicalize(&candidate) else {
            if is_primary {
                return Err(PluginRuntimeError::PluginError {
                    code: ErrorCode::Corrupt as u32,
                    user_message: format!("Primary launch executable '{clean_exe}' does not exist"),
                    debug_message: "missing file".to_owned(),
                    retryable: false,
                });
            }
            continue;
        };
        if !canon_exe.starts_with(&canon_root) || !canon_exe.is_file() {
            if is_primary {
                return Err(PluginRuntimeError::PluginError {
                    code: ErrorCode::Corrupt as u32,
                    user_message: format!("Launch executable '{clean_exe}' escapes game directory"),
                    debug_message: "canonical path outside game_dir".to_owned(),
                    retryable: false,
                });
            }
            continue;
        }

        let working_dir_rel = if t.working_dir_rel.trim().is_empty() {
            None
        } else {
            let wd_norm = t.working_dir_rel.replace('\\', "/");
            if let Ok(clean_wd) = normalize_rel_path(wd_norm.as_bytes(), true)
                && !clean_wd.is_empty()
                && let Some((wd_cand, resolved_wd_rel)) = resolve_rel_path_ci_no_symlink(game_dir, &clean_wd)
            {
                match fs::canonicalize(&wd_cand) {
                    Ok(c) if c.starts_with(&canon_root) && c.is_dir() => Some(resolved_wd_rel),
                    _ => None,
                }
            } else {
                None
            }
        };

        if is_primary {
            has_primary = true;
        }
        validated.push(PluginLaunchTargetInfo {
            exe_rel_path: resolved_exe_rel,
            working_dir_rel,
            args: t.args.clone(),
            label: t.label.clone(),
            primary: is_primary,
        });
    }

    if !has_primary || validated.is_empty() {
        return Err(PluginRuntimeError::PluginError {
            code: ErrorCode::Corrupt as u32,
            user_message: "No valid launch target found inside game directory".to_owned(),
            debug_message: "primary target missing".to_owned(),
            retryable: false,
        });
    }
    Ok(validated)
}

fn now_epoch_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

enum ArchiveTarget<'a, 'b> {
    Install(&'a mut InstallContext<'b>),
    PrepareLaunch(&'a mut PrepareLaunchContext<'b>),
}

/// Parses a single-file `.apkg` ZIP bundle containing `manifest.json`, `manifest.sig`, and `plugin.wasm`.
fn parse_package_bundle_zip(bundle_zip_bytes: &[u8]) -> Result<(String, String, Vec<u8>), PluginRuntimeError> {
    if bundle_zip_bytes.is_empty() || bundle_zip_bytes.len() > MAX_PACKAGE_BUNDLE_BYTES {
        return Err(PluginRuntimeError::InvalidManifest {
            reason: format!(
                "plugin bundle size {} out of bounds (1..={MAX_PACKAGE_BUNDLE_BYTES})",
                bundle_zip_bytes.len()
            ),
        });
    }
    let mut archive = zip::ZipArchive::new(Cursor::new(bundle_zip_bytes))
        .map_err(|e| PluginRuntimeError::InvalidManifest { reason: format!("invalid plugin bundle archive: {e}") })?;
    if archive.len() > MAX_PACKAGE_BUNDLE_ENTRIES {
        return Err(PluginRuntimeError::InvalidManifest {
            reason: format!("plugin bundle contains {} entries (max {MAX_PACKAGE_BUNDLE_ENTRIES})", archive.len()),
        });
    }
    let mut manifest_json: Option<String> = None;
    let mut sig_hex: Option<String> = None;
    let mut wasm_bytes: Option<Vec<u8>> = None;

    for idx in 0..archive.len() {
        let mut entry = archive
            .by_index(idx)
            .map_err(|e| PluginRuntimeError::InvalidManifest { reason: format!("corrupt bundle entry #{idx}: {e}") })?;
        if entry.is_dir() || entry.is_symlink() {
            continue;
        }
        let leaf = entry
            .name()
            .map_err(|e| PluginRuntimeError::InvalidManifest { reason: format!("invalid bundle entry name: {e}") })?
            .trim_start_matches("./")
            .trim_start_matches('/')
            .to_owned();
        let (cap, target_kind) = match leaf.as_str() {
            "manifest.json" => {
                if manifest_json.is_some() {
                    return Err(PluginRuntimeError::InvalidManifest {
                        reason: "plugin bundle contains duplicate manifest.json".to_owned(),
                    });
                }
                (MAX_MANIFEST_JSON_BYTES, 0u8)
            }
            "manifest.sig" => {
                if sig_hex.is_some() {
                    return Err(PluginRuntimeError::InvalidManifest {
                        reason: "plugin bundle contains duplicate manifest.sig".to_owned(),
                    });
                }
                (512usize, 1u8)
            }
            "plugin.wasm" => {
                if wasm_bytes.is_some() {
                    return Err(PluginRuntimeError::InvalidManifest {
                        reason: "plugin bundle contains duplicate plugin.wasm".to_owned(),
                    });
                }
                (MAX_WASM_MODULE_BYTES as usize, 2u8)
            }
            _ => continue,
        };
        let mut buf = Vec::new();
        let mut limited = (&mut entry).take((cap + 1) as u64);
        limited.read_to_end(&mut buf)?;
        if buf.len() > cap {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!("bundle entry '{leaf}' exceeds {cap} B limit"),
            });
        }
        match target_kind {
            0 => {
                manifest_json = Some(String::from_utf8(buf).map_err(|_| PluginRuntimeError::InvalidManifest {
                    reason: "manifest.json is not valid UTF-8".to_owned(),
                })?);
            }
            1 => {
                sig_hex = Some(
                    String::from_utf8(buf)
                        .map_err(|_| PluginRuntimeError::SignatureInvalid {
                            reason: "manifest.sig is not valid UTF-8".to_owned(),
                        })?
                        .trim()
                        .to_owned(),
                );
            }
            2 => wasm_bytes = Some(buf),
            _ => {}
        }
    }

    let manifest_json = manifest_json.ok_or_else(|| PluginRuntimeError::InvalidManifest {
        reason: "plugin bundle is missing manifest.json".to_owned(),
    })?;
    let sig_hex = sig_hex.ok_or_else(|| PluginRuntimeError::SignatureInvalid {
        reason: "plugin bundle is missing manifest.sig".to_owned(),
    })?;
    let wasm_bytes = wasm_bytes
        .ok_or_else(|| PluginRuntimeError::WasmInvalid { reason: "plugin bundle is missing plugin.wasm".to_owned() })?;
    Ok((manifest_json, sig_hex, wasm_bytes))
}

/// Inspects a Windows PE executable header to determine runtime width (`32`, `64`, or `0` if unknown).
/// Recognizes AnyCPU `.NET` IL-only PE32 executables (neither `32BITREQUIRED` nor `32BITPREFERRED`)
/// as 64-bit so 64-bit Wine loaders match the resulting process architecture.
fn probe_pe_arch(path: &Path) -> u32 {
    let Ok(mut f) = fs::File::open(path) else {
        return 0;
    };
    let mut dos = [0u8; 64];
    if f.read_exact(&mut dos).is_err() || &dos[0..2] != b"MZ" {
        return 0;
    }
    let e_lfanew = u32::from_le_bytes([dos[60], dos[61], dos[62], dos[63]]);
    if !(4..=16 * 1024 * 1024).contains(&e_lfanew) {
        return 0;
    }
    if f.seek(SeekFrom::Start(u64::from(e_lfanew))).is_err() {
        return 0;
    }
    let mut pe = [0u8; 24];
    if f.read_exact(&mut pe).is_err() || &pe[0..4] != b"PE\0\0" {
        return 0;
    }
    let machine = u16::from_le_bytes([pe[4], pe[5]]);
    let num_sections = u16::from_le_bytes([pe[6], pe[7]]) as usize;
    let opt_hdr_size = u16::from_le_bytes([pe[20], pe[21]]) as usize;
    match machine {
        0x8664 | 0xaa64 | 0xa641 => 64,
        0x014c => {
            if (216..=4096).contains(&opt_hdr_size) && num_sections <= 128 {
                let mut opt = vec![0u8; opt_hdr_size];
                if f.read_exact(&mut opt).is_ok() && u16::from_le_bytes([opt[0], opt[1]]) == 0x010b {
                    let num_rva = u32::from_le_bytes([opt[92], opt[93], opt[94], opt[95]]);
                    if num_rva > 14 {
                        let clr_rva = u32::from_le_bytes([opt[208], opt[209], opt[210], opt[211]]);
                        let clr_size = u32::from_le_bytes([opt[212], opt[213], opt[214], opt[215]]);
                        if clr_rva != 0 && clr_size >= 72 {
                            let mut secs = vec![0u8; num_sections * 40];
                            if f.read_exact(&mut secs).is_ok() {
                                for sec in secs.as_chunks::<40>().0 {
                                    let v_size = u32::from_le_bytes([sec[8], sec[9], sec[10], sec[11]]);
                                    let v_addr = u32::from_le_bytes([sec[12], sec[13], sec[14], sec[15]]);
                                    let raw_size = u32::from_le_bytes([sec[16], sec[17], sec[18], sec[19]]);
                                    let raw_ptr = u32::from_le_bytes([sec[20], sec[21], sec[22], sec[23]]);
                                    let span = v_size.max(raw_size);
                                    if clr_rva >= v_addr && clr_rva.saturating_sub(v_addr) < span {
                                        let off = u64::from(raw_ptr) + u64::from(clr_rva - v_addr);
                                        let mut cor20 = [0u8; 20];
                                        if f.seek(SeekFrom::Start(off)).is_ok() && f.read_exact(&mut cor20).is_ok() {
                                            let flags =
                                                u32::from_le_bytes([cor20[16], cor20[17], cor20[18], cor20[19]]);
                                            let il_only = (flags & 0x0000_0001) != 0;
                                            let req_32 = (flags & 0x0000_0002) != 0;
                                            let pref_32 = (flags & 0x0002_0000) != 0;
                                            if il_only && !req_32 && !pref_32 {
                                                return 64;
                                            }
                                        }
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
            }
            32
        }
        _ => 0,
    }
}

fn is_valid_launch_env_name(name: &str) -> bool {
    let bytes = name.as_bytes();
    !bytes.is_empty()
        && bytes.len() <= 128
        && (bytes[0].is_ascii_alphabetic() || bytes[0] == b'_')
        && bytes.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'_')
}

/// Blocks engine/loader/OS reserved environment keys from plugin launch overrides.
fn is_protected_launch_env_key(name: &str) -> bool {
    let upper = name.to_ascii_uppercase();
    matches!(
        upper.as_str(),
        "PATH"
            | "HOME"
            | "USER"
            | "TMPDIR"
            | "TEMP"
            | "TMP"
            | "DISPLAY"
            | "WAYLAND_DISPLAY"
            | "SHELL"
            | "PWD"
            | "CURL_CA_BUNDLE"
            | "DXVK_SHADER_CACHE_PATH"
            | "DXVK_STATE_CACHE_PATH"
            | "DXVK_LOG_PATH"
            | "DXVK_CONFIG_FILE"
    ) || upper.starts_with("LD_")
        || upper.starts_with("DYLD_")
        || upper.starts_with("VK_")
        || upper.starts_with("WINE")
        || upper.starts_with("GST_")
        || upper.starts_with("WRAPPER_")
        || upper.starts_with("ANDROID_")
        || upper.starts_with("FEX_")
        || upper.starts_with("BOX64_")
        || upper.starts_with("XDG_")
        || upper.starts_with("MESA_")
        || upper.starts_with("TU_")
        || upper.starts_with("GALLIUM_")
        || upper.starts_with("LIBGL_")
        || upper.starts_with("EGL_")
        || upper.starts_with("FOSSILIZE_")
        || upper.starts_with("VKD3D_")
        || upper.starts_with("MTL_")
        || upper.starts_with("DXMT_")
        || upper.starts_with("MVK_")
        || upper.starts_with("SSL_CERT_")
        || upper.starts_with("AMPHORA_")
}

fn apply_prepare_launch_result(
    game_dir: &Path,
    runtime_dir: &Path,
    res: &PrepareLaunchResultEffect,
) -> Result<Option<WasmLaunchPlan>, PluginRuntimeError> {
    if res.runtime_writes.len() > MAX_RUNTIME_WRITES || res.runtime_deletes.len() > MAX_RUNTIME_WRITES {
        return Err(PluginRuntimeError::ProtocolError {
            reason: format!("PrepareLaunchResult exceeds max {MAX_RUNTIME_WRITES} runtime file ops"),
        });
    }
    let total_write_bytes: usize = res.runtime_writes.iter().map(|w| w.content.len()).sum();
    if total_write_bytes > MAX_RUNTIME_WRITE_TOTAL_BYTES {
        return Err(PluginRuntimeError::ProtocolError {
            reason: format!(
                "PrepareLaunchResult runtime_writes {total_write_bytes} exceeds {MAX_RUNTIME_WRITE_TOTAL_BYTES} B"
            ),
        });
    }

    let canon_runtime = fs::canonicalize(runtime_dir)?;
    for w in &res.runtime_writes {
        let clean = normalize_rel_path(w.rel_path.replace('\\', "/").as_bytes(), false).map_err(|e| {
            PluginRuntimeError::ProtocolError { reason: format!("invalid runtime_write path '{}': {e}", w.rel_path) }
        })?;
        let target = match clean.rsplit_once('/') {
            Some((parent_rel, leaf)) => {
                let parent_dir = create_real_dirs_ci_no_symlinks(runtime_dir, parent_rel)
                    .map_err(|e| PluginRuntimeError::PermissionDenied { reason: e.to_string() })?;
                parent_dir.join(leaf)
            }
            None => runtime_dir.join(&clean),
        };
        if let Ok(meta) = fs::symlink_metadata(&target)
            && (meta.file_type().is_symlink() || meta.is_dir())
        {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("runtime_write '{}' collides with symlink or directory", clean),
            });
        }
        let parent = target.parent().unwrap_or(runtime_dir);
        let canon_parent = fs::canonicalize(parent)?;
        if !canon_parent.starts_with(&canon_runtime) {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("runtime_write '{}' escapes runtime_dir", clean),
            });
        }
        let seq = RUNTIME_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let tmp = parent.join(format!(".amphora-rt-{}-{}-{seq}.tmp", std::process::id(), now_epoch_ms()));
        fs::write(&tmp, &w.content)?;
        if let Err(e) = fs::rename(&tmp, &target) {
            let _ = fs::remove_file(&tmp);
            return Err(PluginRuntimeError::from(e));
        }
    }

    for del in &res.runtime_deletes {
        let clean = normalize_rel_path(del.replace('\\', "/").as_bytes(), false).map_err(|e| {
            PluginRuntimeError::ProtocolError { reason: format!("invalid runtime_delete path '{del}': {e}") }
        })?;
        if let Some((path, _)) = resolve_rel_path_ci_no_symlink(runtime_dir, &clean)
            && let Ok(canon) = fs::canonicalize(&path)
            && canon.starts_with(&canon_runtime)
            && canon.is_file()
        {
            let _ = fs::remove_file(&canon);
        }
    }

    if !res.use_override {
        return Ok(None);
    }

    if res.args.len() > MAX_LAUNCH_ARGS {
        return Err(PluginRuntimeError::ProtocolError {
            reason: format!("PrepareLaunchResult exceeds max {MAX_LAUNCH_ARGS} args"),
        });
    }
    for a in &res.args {
        if a.len() > MAX_LAUNCH_ARG_LEN || a.contains('\0') {
            return Err(PluginRuntimeError::ProtocolError { reason: "invalid PrepareLaunchResult arg".to_owned() });
        }
    }

    let canon_game = fs::canonicalize(game_dir)?;
    let resolve_base = |base_i32: i32| -> Result<(&Path, &Path), PluginRuntimeError> {
        match LaunchPathBase::try_from(base_i32) {
            Ok(LaunchPathBase::Game) => Ok((game_dir, canon_game.as_path())),
            Ok(LaunchPathBase::Runtime) => Ok((runtime_dir, canon_runtime.as_path())),
            Err(_) => Err(PluginRuntimeError::ProtocolError { reason: format!("unknown LaunchPathBase {base_i32}") }),
        }
    };

    let (exe_base, exe_canon_root) = resolve_base(res.executable_base)?;
    let clean_exe = normalize_rel_path(res.executable_rel_path.replace('\\', "/").as_bytes(), false)
        .map_err(|e| PluginRuntimeError::ProtocolError { reason: format!("invalid executable_rel_path: {e}") })?;
    let Some((exe_cand, _)) = resolve_rel_path_ci_no_symlink(exe_base, &clean_exe) else {
        return Err(PluginRuntimeError::PluginError {
            code: ErrorCode::Corrupt as u32,
            user_message: format!("Prepared launch executable '{clean_exe}' does not exist"),
            debug_message: "missing prepared executable".to_owned(),
            retryable: false,
        });
    };
    let canon_exe = fs::canonicalize(&exe_cand)?;
    if !canon_exe.starts_with(exe_canon_root) || !canon_exe.is_file() {
        return Err(PluginRuntimeError::PermissionDenied {
            reason: format!("prepared executable '{clean_exe}' escapes allowed root"),
        });
    }

    let (wd_base, wd_canon_root) = resolve_base(res.working_dir_base)?;
    let canon_wd = if res.working_dir_rel_path.trim().is_empty() {
        wd_canon_root.to_path_buf()
    } else {
        let clean_wd = normalize_rel_path(res.working_dir_rel_path.replace('\\', "/").as_bytes(), true)
            .map_err(|e| PluginRuntimeError::ProtocolError { reason: format!("invalid working_dir_rel_path: {e}") })?;
        if clean_wd.is_empty() {
            wd_canon_root.to_path_buf()
        } else {
            let Some((wd_cand, _)) = resolve_rel_path_ci_no_symlink(wd_base, &clean_wd) else {
                return Err(PluginRuntimeError::PluginError {
                    code: ErrorCode::Corrupt as u32,
                    user_message: format!("Prepared working directory '{clean_wd}' does not exist"),
                    debug_message: "missing prepared working dir".to_owned(),
                    retryable: false,
                });
            };
            let c = fs::canonicalize(&wd_cand)?;
            if !c.starts_with(wd_canon_root) || !c.is_dir() {
                return Err(PluginRuntimeError::PermissionDenied {
                    reason: format!("prepared working directory '{clean_wd}' escapes allowed root"),
                });
            }
            c
        }
    };

    let mut env = Vec::new();
    let mut seen_env = HashSet::new();
    for entry in &res.env {
        let name = entry.name.trim();
        if !is_valid_launch_env_name(name)
            || is_protected_launch_env_key(name)
            || entry.value.contains('\0')
            || entry.value.len() > MAX_LAUNCH_ENV_VALUE_LEN
        {
            continue;
        }
        if seen_env.insert(name.to_owned()) {
            if env.len() >= MAX_LAUNCH_ENV_ENTRIES {
                break;
            }
            env.push(WasmLaunchEnvVar { name: name.to_owned(), value: entry.value.clone(), redacted: entry.redacted });
        }
    }

    Ok(Some(WasmLaunchPlan {
        executable_path: canon_exe.to_string_lossy().into_owned(),
        working_dir: canon_wd.to_string_lossy().into_owned(),
        args: res.args.clone(),
        env,
    }))
}

fn make_event(payload: PluginEventPayload) -> PluginEvent {
    PluginEvent::with_timestamp(payload, now_epoch_ms().max(0) as u64)
}

fn generate_rng_seed() -> Vec<u8> {
    let mut seed = [0u8; 32];
    #[cfg(unix)]
    {
        use std::io::Read;
        if let Ok(mut f) = fs::File::open("/dev/urandom")
            && f.read_exact(&mut seed).is_ok()
        {
            return seed.to_vec();
        }
    }
    use std::collections::hash_map::RandomState;
    use std::hash::{BuildHasher, Hasher};

    use sha2::{Digest, Sha256};
    let mut hasher = Sha256::new();
    hasher.update(now_epoch_ms().to_le_bytes());
    hasher.update(std::process::id().to_le_bytes());
    for i in 0..4u64 {
        let mut h = RandomState::new().build_hasher();
        h.write_u64(i);
        hasher.update(h.finish().to_le_bytes());
    }
    hasher.finalize().to_vec()
}
