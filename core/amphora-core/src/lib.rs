//! Cross-platform control plane shared by the Amphora hosts (D20, 12 §3.8).
//!
//! Everything here is synchronous and holds no global state: hosts call in from
//! their own background threads, and callbacks run on the calling thread.

uniffi::setup_scaffolding!();

mod archive;
mod crypto;
mod runtime;

pub use archive::{
    ArchiveDigest, ArchiveError, CancelToken, ExtractLimits, ExtractObserver, ExtractPhase, ExtractProgress,
    ExtractSummary, extract_addon_archive, extract_archive,
};
pub use crypto::{TrustedPublicKey, default_trusted_public_keys, verify_ed25519};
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
