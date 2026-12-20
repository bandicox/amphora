//! Cross-platform control plane shared by the Amphora hosts (D20, 12 §3.8).
//!
//! Everything here is synchronous and holds no global state: hosts call in from
//! their own background threads, and callbacks run on the calling thread.

uniffi::setup_scaffolding!();

mod archive;
mod crypto;
mod fixes;
mod plugin;
mod recipe;
mod runtime;
mod settings;
mod transfer;

pub use archive::{
    ArchiveDigest, ArchiveError, CancelToken, ExtractLimits, ExtractObserver, ExtractPhase, ExtractProgress,
    ExtractSummary, extract_addon_archive, extract_archive,
};
pub use crypto::{TrustedPublicKey, default_trusted_public_keys, verify_ed25519};
pub use fixes::channel::{FixesChannelSession, FixesSnapshot, FixesSyncConfig, FixesSyncStep, load_cached_fixes};
pub use fixes::model::{
    FixExeRewrite, FixIniPatch, FixMatch, FixRegistryAction, GameFix, IniBytesMergeStatus, IniMergeResult,
    RegistryHive, fix_has_actions, fix_matches_game, is_safe_relative_path, is_valid_scoped_ini_path, matching_fixes,
    merge_ini_bytes, merge_ini_text, sanitize_fix_actions, sanitize_fixes_for_target,
};
pub use plugin::runtime::{
    InstalledPluginSummary, PluginAuthFieldInfo, PluginAuthPrompt, PluginCatalogFeed, PluginCatalogPage,
    PluginGameInfo, PluginHttpClient, PluginHttpRequest, PluginHttpResponse, PluginKeyValue, PluginLaunchTargetInfo,
    PluginRuntimeError, PluginSecretVault, PluginSessionConfig, PluginSessionStats, PluginStatusSnapshot,
    PluginTransferWork, PluginVariantInfo, PluginWorkRunner, TranscriptReplayReport, WasmInstallOutcome,
    WasmInstallRequest, WasmLaunchEnvVar, WasmLaunchPlan, WasmLaunchPrepareRequest, WasmPluginRuntime,
    WasmPluginSession, replay_plugin_transcript,
};
pub use plugin::storage::{PluginOpRecord, PluginOpState};
pub use recipe::{
    Component, Recipe, RecipeError, component_from_slug, component_slug, parse_recipe_json,
    parse_recipe_json_for_target, serialize_recipe_json,
};
pub use runtime::channel::{
    ChannelRuntimeManifest, ChannelSyncConfig, ChannelSyncStatus, ChannelSyncStep, HttpGetResponse, HttpGetSpec,
    RuntimeChannelSession, channel_sync_status_code, is_runtime_update_newer,
};
pub use runtime::manifest::{
    AddonArtifact, D3dInfo, FexInfo, FossilizeInfo, KosmicKrispInfo, MediaInfo, MesaInfo, MetalBackendInfo,
    RuntimeArtifact, RuntimeManifest, RuntimeTarget, WglInfo, WineInfo,
};
pub use runtime::store::{
    BundledRuntimeRef, DownloadTicket, InstalledRuntimeInfo, RuntimeSourceKind, RuntimeStore, RuntimeStoreConfig,
    RuntimeStoreError, StartupRecovery, VerifyReport,
};
pub use settings::catalog::{catalog_spec_by_id, default_settings_catalog};
pub use settings::model::{
    ChoiceOption, GameIdentity, GameSettingsLayer, KeyValuePair, ResolutionDimensions, ResolvedSetting,
    ResolvedSettings, SettingAvailability, SettingDoc, SettingErrorCode, SettingGroup, SettingLevel, SettingScope,
    SettingSpec, SettingValidationError, SettingValueKind, SettingsMutationResult, TextValidationRule, ValueSource,
};
pub use settings::resolver::{
    plan_replace_game, plan_set_game, plan_set_global, resolve_catalog_settings, resolve_settings, setting_availability,
};
pub use settings::store::{SettingsFileStore, SettingsReadResult, SettingsStoreError};
pub use settings::validation::{
    effective_steam_app_id, parse_dll_overrides, parse_env_lines, parse_resolution, resolve_resolution,
    split_launch_args, validate_catalog_setting,
};
pub use transfer::archive_job::run_archive_job;
pub use transfer::chunk_job::{TransferSession, run_transfer_job};
pub use transfer::codec::{compute_adler32, decode_piece_bytes};
pub use transfer::model::{
    ArchiveFormat, ArchiveJobSpec, ByteFetcher, ByteRange, DigestAlgorithm, FetchRequest, FileDownloadSpec,
    FileItemSpec, HeaderPair, PieceCheck, PieceContainer, PieceDecrypt, PieceSpec, TransferError, TransferJobSpec,
    TransferLimits, TransferObserver, TransferPhase, TransferProgress, TransferSource, TransferStreamSink,
    TransferSummary,
};
pub use transfer::stream::download_file;
