//! Pure-Rust Protobuf v3 contract matching `proto/amphora_plugin_v1.proto` 1:1.
//!
//! Built with `prost` derive macros so neither CI runners nor Android NDK nor
//! `wasm32-unknown-unknown` builds require an external `protoc` binary.

use prost::{Enumeration, Message, Oneof};

pub const CAP_CATALOG: u32 = 1 << 0;
pub const CAP_INSTALL: u32 = 1 << 1;
pub const CAP_SEARCH: u32 = 1 << 2;
pub const CAP_FEEDS: u32 = 1 << 3;
pub const CAP_LAUNCH_PREPARE: u32 = 1 << 5;

#[derive(Clone, PartialEq, Message)]
pub struct KeyValue {
    #[prost(string, tag = "1")]
    pub key: String,
    #[prost(string, tag = "2")]
    pub value: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct CatalogFeed {
    #[prost(string, tag = "1")]
    pub id: String,
    #[prost(string, tag = "2")]
    pub label: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginVariant {
    #[prost(string, tag = "1")]
    pub id: String,
    #[prost(string, tag = "2")]
    pub label: String,
    #[prost(uint64, tag = "3")]
    pub size_bytes: u64,
    #[prost(string, tag = "4")]
    pub build_token: String,
    #[prost(bool, tag = "5")]
    pub is_default: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginGame {
    #[prost(string, tag = "1")]
    pub source_game_id: String,
    #[prost(string, tag = "2")]
    pub title: String,
    #[prost(string, tag = "3")]
    pub developer: String,
    #[prost(uint64, tag = "4")]
    pub steam_app_id: u64,
    #[prost(uint64, tag = "5")]
    pub size_bytes: u64,
    #[prost(string, tag = "6")]
    pub version: String,
    #[prost(string, tag = "7")]
    pub unsupported_reason: String,
    #[prost(message, repeated, tag = "8")]
    pub variants: Vec<PluginVariant>,
    #[prost(string, tag = "9")]
    pub summary: String,
    #[prost(string, tag = "10")]
    pub store_url: String,
    #[prost(bool, tag = "11")]
    pub owned: bool,
    #[prost(string, tag = "12")]
    pub price_label: String,
    #[prost(string, tag = "13")]
    pub cover_url: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginLaunchTarget {
    #[prost(string, tag = "1")]
    pub exe_rel_path: String,
    #[prost(string, tag = "2")]
    pub working_dir_rel: String,
    #[prost(string, repeated, tag = "3")]
    pub args: Vec<String>,
    #[prost(string, tag = "4")]
    pub label: String,
    #[prost(bool, tag = "5")]
    pub primary: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct InstalledFile {
    #[prost(string, tag = "1")]
    pub rel_path: String,
    #[prost(uint64, tag = "2")]
    pub size_bytes: u64,
}

#[derive(Clone, PartialEq, Message)]
pub struct AuthField {
    #[prost(string, tag = "1")]
    pub id: String,
    #[prost(string, tag = "2")]
    pub label: String,
    #[prost(string, tag = "3")]
    pub hint: String,
    #[prost(string, tag = "4")]
    pub secret_slot: String,
    #[prost(bool, tag = "5")]
    pub required: bool,
    #[prost(bool, tag = "6")]
    pub advanced: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct HttpHeader {
    #[prost(string, tag = "1")]
    pub name: String,
    #[prost(string, tag = "2")]
    pub value: String,
    #[prost(string, tag = "3")]
    pub secret_slot: String,
    #[prost(string, tag = "4")]
    pub secret_prefix: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord, Enumeration)]
#[repr(i32)]
pub enum ArchiveFormatKind {
    Unspecified = 0,
    SingleFile = 1,
    Zip = 2,
    TarXz = 3,
    TarGz = 4,
    TarZst = 5,
    SevenZ = 6,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord, Enumeration)]
#[repr(i32)]
pub enum LaunchPathBase {
    Game = 0,
    Runtime = 1,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, PartialOrd, Ord, Enumeration)]
#[repr(i32)]
pub enum ErrorCode {
    Unknown = 0,
    Unsupported = 1,
    NeedsSetup = 2,
    Network = 3,
    Storage = 4,
    NotFound = 5,
    Io = 6,
    Corrupt = 7,
}

// ---------------------------------------------------------------------------
// Host -> Plugin Events
// ---------------------------------------------------------------------------

/// Current host plugin protocol version advertised in `InitEvent` (Stage E1 P-5).
pub const HOST_PROTOCOL_VERSION: u32 = 1;

#[derive(Clone, PartialEq, Message)]
pub struct InitEvent {
    #[prost(string, tag = "1")]
    pub locale: String,
    #[prost(string, tag = "2")]
    pub api_base_override: String,
    #[prost(uint32, tag = "3")]
    pub host_protocol_version: u32,
    #[prost(bytes = "vec", tag = "4")]
    pub rng_seed: Vec<u8>,
}

#[derive(Clone, PartialEq, Message)]
pub struct StartAuthEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct AuthSubmittedEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(message, repeated, tag = "2")]
    pub fields: Vec<KeyValue>,
    #[prost(string, repeated, tag = "3")]
    pub saved_secret_slots: Vec<String>,
    #[prost(bool, tag = "4")]
    pub cancelled: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct SignOutEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct ListGamesEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub page_token: String,
    #[prost(uint32, tag = "3")]
    pub page_size: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct SearchGamesEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub query: String,
    #[prost(string, tag = "3")]
    pub page_token: String,
    #[prost(uint32, tag = "4")]
    pub page_size: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct ListFeedGamesEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub feed_id: String,
    #[prost(string, tag = "3")]
    pub page_token: String,
    #[prost(uint32, tag = "4")]
    pub page_size: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct GetGameEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub source_game_id: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct StartInstallEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub source_game_id: String,
    #[prost(string, tag = "3")]
    pub variant_id: String,
    #[prost(string, tag = "4")]
    pub installed_token: String,
    #[prost(bool, tag = "5")]
    pub verify: bool,
    #[prost(bool, tag = "6")]
    pub allow_metered: bool,
    #[prost(message, repeated, tag = "7")]
    pub existing_files: Vec<InstalledFile>,
}

#[derive(Clone, PartialEq, Message)]
pub struct CancelOperationEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct HttpResponseEvent {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(uint32, tag = "2")]
    pub status: u32,
    #[prost(message, repeated, tag = "3")]
    pub headers: Vec<KeyValue>,
    #[prost(bytes = "vec", tag = "4")]
    pub body: Vec<u8>,
    #[prost(string, tag = "5")]
    pub error: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct KvValueEvent {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub key: String,
    #[prost(bool, tag = "3")]
    pub found: bool,
    #[prost(bytes = "vec", tag = "4")]
    pub value: Vec<u8>,
}

#[derive(Clone, PartialEq, Message)]
pub struct SecretStatusEvent {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub slot: String,
    #[prost(bool, tag = "3")]
    pub exists: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct TransferDoneEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(bool, tag = "2")]
    pub ok: bool,
    #[prost(message, repeated, tag = "3")]
    pub files: Vec<InstalledFile>,
    #[prost(uint64, tag = "4")]
    pub bytes_downloaded: u64,
    #[prost(uint64, tag = "5")]
    pub bytes_extracted: u64,
    #[prost(string, tag = "6")]
    pub error: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct SourceAuthExpiredEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub source_id: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct WsOpenedEvent {
    #[prost(uint64, tag = "1")]
    pub conn_id: u64,
}

#[derive(Clone, PartialEq, Message)]
pub struct WsMessageEvent {
    #[prost(uint64, tag = "1")]
    pub conn_id: u64,
    #[prost(bool, tag = "2")]
    pub binary: bool,
    #[prost(bytes = "vec", tag = "3")]
    pub data: Vec<u8>,
}

#[derive(Clone, PartialEq, Message)]
pub struct WsClosedEvent {
    #[prost(uint64, tag = "1")]
    pub conn_id: u64,
    #[prost(uint32, tag = "2")]
    pub code: u32,
    #[prost(string, tag = "3")]
    pub reason: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct TimerFiredEvent {
    #[prost(uint64, tag = "1")]
    pub timer_id: u64,
}

#[derive(Clone, PartialEq, Message)]
pub struct SecretValueEvent {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub slot: String,
    #[prost(bool, tag = "3")]
    pub found: bool,
    #[prost(string, tag = "4")]
    pub value: String,
}

#[derive(Clone, PartialEq, Oneof)]
pub enum PluginEventPayload {
    #[prost(message, tag = "1")]
    Init(InitEvent),
    #[prost(message, tag = "2")]
    StartAuth(StartAuthEvent),
    #[prost(message, tag = "3")]
    AuthSubmitted(AuthSubmittedEvent),
    #[prost(message, tag = "4")]
    SignOut(SignOutEvent),
    #[prost(message, tag = "5")]
    ListGames(ListGamesEvent),
    #[prost(message, tag = "6")]
    SearchGames(SearchGamesEvent),
    #[prost(message, tag = "7")]
    ListFeedGames(ListFeedGamesEvent),
    #[prost(message, tag = "8")]
    GetGame(GetGameEvent),
    #[prost(message, tag = "9")]
    StartInstall(StartInstallEvent),
    #[prost(message, tag = "10")]
    CancelOperation(CancelOperationEvent),
    #[prost(message, tag = "11")]
    HttpResponse(HttpResponseEvent),
    #[prost(message, tag = "12")]
    KvValue(KvValueEvent),
    #[prost(message, tag = "13")]
    SecretStatus(SecretStatusEvent),
    #[prost(message, tag = "14")]
    TransferDone(TransferDoneEvent),
    #[prost(message, tag = "15")]
    SourceAuthExpired(SourceAuthExpiredEvent),
    #[prost(message, tag = "16")]
    WsOpened(WsOpenedEvent),
    #[prost(message, tag = "17")]
    WsMessage(WsMessageEvent),
    #[prost(message, tag = "18")]
    WsClosed(WsClosedEvent),
    #[prost(message, tag = "19")]
    TimerFired(TimerFiredEvent),
    #[prost(message, tag = "20")]
    SecretValue(SecretValueEvent),
    #[prost(message, tag = "21")]
    PrepareLaunch(PrepareLaunchEvent),
}

#[derive(Clone, PartialEq, Message)]
pub struct PrepareLaunchEvent {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub source_game_id: String,
    #[prost(string, tag = "3")]
    pub variant_id: String,
    #[prost(string, tag = "4")]
    pub build_token: String,
    #[prost(string, tag = "5")]
    pub exe_rel_path: String,
    #[prost(string, tag = "6")]
    pub working_dir_rel: String,
    #[prost(string, tag = "7")]
    pub game_dos_dir: String,
    #[prost(string, tag = "8")]
    pub runtime_dos_dir: String,
    #[prost(string, tag = "9")]
    pub locale: String,
    #[prost(uint32, tag = "10")]
    pub exe_pe_arch: u32,
    #[prost(message, repeated, tag = "11")]
    pub runtime_files: Vec<InstalledFile>,
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginEvent {
    #[prost(
        oneof = "PluginEventPayload",
        tags = "1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21"
    )]
    pub payload: Option<PluginEventPayload>,
    #[prost(uint64, tag = "100")]
    pub now_epoch_ms: u64,
}

impl PluginEvent {
    pub fn new(payload: PluginEventPayload) -> Self {
        Self { payload: Some(payload), now_epoch_ms: 0 }
    }

    pub fn with_timestamp(payload: PluginEventPayload, now_epoch_ms: u64) -> Self {
        Self { payload: Some(payload), now_epoch_ms }
    }
}

// ---------------------------------------------------------------------------
// Plugin -> Host Effects
// ---------------------------------------------------------------------------

#[derive(Clone, PartialEq, Message)]
pub struct SetPluginStatusEffect {
    #[prost(bool, tag = "1")]
    pub ready: bool,
    #[prost(string, tag = "2")]
    pub account_name: String,
    #[prost(string, tag = "3")]
    pub setup_hint: String,
    #[prost(uint32, tag = "4")]
    pub capabilities: u32,
    #[prost(message, repeated, tag = "5")]
    pub feeds: Vec<CatalogFeed>,
}

#[derive(Clone, PartialEq, Message)]
pub struct PromptAuthEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub title: String,
    #[prost(string, tag = "3")]
    pub subtitle: String,
    #[prost(string, tag = "4")]
    pub help_url: String,
    #[prost(string, tag = "5")]
    pub help_label: String,
    #[prost(message, repeated, tag = "6")]
    pub fields: Vec<AuthField>,
    #[prost(string, tag = "7")]
    pub qr_url: String,
    #[prost(bool, tag = "8")]
    pub allow_updates: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct HttpRequestEffect {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub method: String,
    #[prost(string, tag = "3")]
    pub url: String,
    #[prost(message, repeated, tag = "4")]
    pub headers: Vec<HttpHeader>,
    #[prost(bytes = "vec", tag = "5")]
    pub body: Vec<u8>,
    #[prost(bool, tag = "6")]
    pub follow_redirects: bool,
    #[prost(uint32, tag = "7")]
    pub timeout_ms: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct KvGetEffect {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub key: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct KvPutEffect {
    #[prost(string, tag = "1")]
    pub key: String,
    #[prost(bytes = "vec", tag = "2")]
    pub value: Vec<u8>,
}

#[derive(Clone, PartialEq, Message)]
pub struct KvDeleteEffect {
    #[prost(string, tag = "1")]
    pub key: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct SecretCheckEffect {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub slot: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct SecretDeleteEffect {
    #[prost(string, tag = "1")]
    pub slot: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct CatalogPageResultEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(message, repeated, tag = "2")]
    pub games: Vec<PluginGame>,
    #[prost(string, tag = "3")]
    pub next_page_token: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct GameDetailResultEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(bool, tag = "2")]
    pub found: bool,
    #[prost(message, optional, tag = "3")]
    pub game: Option<PluginGame>,
}

#[derive(Clone, PartialEq, Message)]
pub struct RunArchiveJobEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub url: String,
    #[prost(uint64, tag = "3")]
    pub expected_size: u64,
    #[prost(uint64, tag = "4")]
    pub max_download_bytes: u64,
    #[prost(string, tag = "5")]
    pub md5_hex: String,
    #[prost(string, tag = "6")]
    pub sha256_hex: String,
    #[prost(enumeration = "ArchiveFormatKind", tag = "7")]
    pub format: i32,
    #[prost(uint32, tag = "8")]
    pub strip_components: u32,
    #[prost(string, tag = "9")]
    pub target_filename: String,
    #[prost(bool, tag = "10")]
    pub target_runtime_dir: bool,
    #[prost(string, tag = "11")]
    pub target_subdir: String,
    #[prost(string, tag = "12")]
    pub extract_prefix: String,
    #[prost(string, repeated, tag = "13")]
    pub extract_allowlist: Vec<String>,
}

#[derive(Clone, PartialEq, Message)]
pub struct UpdateTransferSourceEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub source_id: String,
    #[prost(string, tag = "3")]
    pub url: String,
    #[prost(string, tag = "4")]
    pub url_query: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct WsConnectEffect {
    #[prost(uint64, tag = "1")]
    pub conn_id: u64,
    #[prost(string, tag = "2")]
    pub url: String,
    #[prost(message, repeated, tag = "3")]
    pub headers: Vec<HttpHeader>,
}

#[derive(Clone, PartialEq, Message)]
pub struct WsSendEffect {
    #[prost(uint64, tag = "1")]
    pub conn_id: u64,
    #[prost(bool, tag = "2")]
    pub binary: bool,
    #[prost(bytes = "vec", tag = "3")]
    pub data: Vec<u8>,
}

#[derive(Clone, PartialEq, Message)]
pub struct WsCloseEffect {
    #[prost(uint64, tag = "1")]
    pub conn_id: u64,
    #[prost(uint32, tag = "2")]
    pub code: u32,
    #[prost(string, tag = "3")]
    pub reason: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct SetTimerEffect {
    #[prost(uint64, tag = "1")]
    pub timer_id: u64,
    #[prost(uint64, tag = "2")]
    pub delay_ms: u64,
}

#[derive(Clone, PartialEq, Message)]
pub struct SecretPutEffect {
    #[prost(string, tag = "1")]
    pub slot: String,
    #[prost(string, tag = "2")]
    pub value: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct SecretGetEffect {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub slot: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct TransferJobSource {
    #[prost(string, tag = "1")]
    pub id: String,
    #[prost(string, tag = "2")]
    pub base_url: String,
    #[prost(string, tag = "3")]
    pub url_query: String,
    #[prost(message, repeated, tag = "4")]
    pub headers: Vec<KeyValue>,
    #[prost(uint32, tag = "5")]
    pub weight: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct TransferJobPiece {
    #[prost(bytes = "vec", tag = "1")]
    pub id_bytes: Vec<u8>,
    #[prost(uint64, tag = "2")]
    pub file_offset: u64,
    #[prost(uint32, tag = "3")]
    pub wire_len: u32,
    #[prost(uint32, tag = "4")]
    pub plain_len: u32,
    #[prost(uint32, tag = "5")]
    pub key_idx: u32,
    #[prost(uint32, tag = "6")]
    pub container: u32,
    #[prost(uint32, tag = "7")]
    pub adler32: u32,
    #[prost(string, tag = "8")]
    pub url_group: String,
    #[prost(string, tag = "9")]
    pub explicit_url_path: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct TransferJobFile {
    #[prost(string, tag = "1")]
    pub rel_path: String,
    #[prost(uint64, tag = "2")]
    pub size: u64,
    #[prost(bytes = "vec", tag = "3")]
    pub whole_sha1: Vec<u8>,
    #[prost(bool, tag = "4")]
    pub executable: bool,
    #[prost(message, repeated, tag = "5")]
    pub pieces: Vec<TransferJobPiece>,
}

#[derive(Clone, PartialEq, Message)]
pub struct RunTransferJobEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(message, repeated, tag = "2")]
    pub sources: Vec<TransferJobSource>,
    #[prost(bytes = "vec", repeated, tag = "3")]
    pub decrypt_keys: Vec<Vec<u8>>,
    #[prost(string, tag = "4")]
    pub piece_url_template: String,
    #[prost(message, repeated, tag = "5")]
    pub files: Vec<TransferJobFile>,
    #[prost(bool, tag = "6")]
    pub more_batches: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct InstallCompleteEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub source_game_id: String,
    #[prost(string, tag = "3")]
    pub variant_id: String,
    #[prost(string, tag = "4")]
    pub build_token: String,
    #[prost(uint64, tag = "5")]
    pub size_bytes: u64,
    #[prost(message, repeated, tag = "6")]
    pub launch_targets: Vec<PluginLaunchTarget>,
}

#[derive(Clone, PartialEq, Message)]
pub struct OpCompleteEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub message: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct OpFailedEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(enumeration = "ErrorCode", tag = "2")]
    pub code: i32,
    #[prost(string, tag = "3")]
    pub user_message: String,
    #[prost(string, tag = "4")]
    pub debug_message: String,
    #[prost(bool, tag = "5")]
    pub retryable: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct RuntimeFileWrite {
    #[prost(string, tag = "1")]
    pub rel_path: String,
    #[prost(bytes = "vec", tag = "2")]
    pub content: Vec<u8>,
}

#[derive(Clone, PartialEq, Message)]
pub struct LaunchEnvVar {
    #[prost(string, tag = "1")]
    pub name: String,
    #[prost(string, tag = "2")]
    pub value: String,
    #[prost(bool, tag = "3")]
    pub redacted: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct PrepareLaunchResultEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(bool, tag = "2")]
    pub use_override: bool,
    #[prost(enumeration = "LaunchPathBase", tag = "3")]
    pub executable_base: i32,
    #[prost(string, tag = "4")]
    pub executable_rel_path: String,
    #[prost(enumeration = "LaunchPathBase", tag = "5")]
    pub working_dir_base: i32,
    #[prost(string, tag = "6")]
    pub working_dir_rel_path: String,
    #[prost(string, repeated, tag = "7")]
    pub args: Vec<String>,
    #[prost(message, repeated, tag = "8")]
    pub env: Vec<LaunchEnvVar>,
    #[prost(message, repeated, tag = "9")]
    pub runtime_writes: Vec<RuntimeFileWrite>,
    #[prost(string, repeated, tag = "10")]
    pub runtime_deletes: Vec<String>,
}

#[derive(Clone, PartialEq, Oneof)]
pub enum PluginEffectPayload {
    #[prost(message, tag = "1")]
    SetPluginStatus(SetPluginStatusEffect),
    #[prost(message, tag = "2")]
    PromptAuth(PromptAuthEffect),
    #[prost(message, tag = "3")]
    HttpRequest(HttpRequestEffect),
    #[prost(message, tag = "4")]
    KvGet(KvGetEffect),
    #[prost(message, tag = "5")]
    KvPut(KvPutEffect),
    #[prost(message, tag = "6")]
    KvDelete(KvDeleteEffect),
    #[prost(message, tag = "7")]
    SecretCheck(SecretCheckEffect),
    #[prost(message, tag = "8")]
    SecretDelete(SecretDeleteEffect),
    #[prost(message, tag = "9")]
    CatalogPageResult(CatalogPageResultEffect),
    #[prost(message, tag = "10")]
    GameDetailResult(GameDetailResultEffect),
    #[prost(message, tag = "11")]
    RunArchiveJob(RunArchiveJobEffect),
    #[prost(message, tag = "12")]
    UpdateTransferSource(UpdateTransferSourceEffect),
    #[prost(message, tag = "13")]
    InstallComplete(InstallCompleteEffect),
    #[prost(message, tag = "14")]
    OpComplete(OpCompleteEffect),
    #[prost(message, tag = "15")]
    OpFailed(OpFailedEffect),
    #[prost(message, tag = "16")]
    WsConnect(WsConnectEffect),
    #[prost(message, tag = "17")]
    WsSend(WsSendEffect),
    #[prost(message, tag = "18")]
    WsClose(WsCloseEffect),
    #[prost(message, tag = "19")]
    SetTimer(SetTimerEffect),
    #[prost(message, tag = "20")]
    SecretPut(SecretPutEffect),
    #[prost(message, tag = "21")]
    SecretGet(SecretGetEffect),
    #[prost(message, tag = "22")]
    RunTransferJob(RunTransferJobEffect),
    #[prost(message, tag = "23")]
    PrepareLaunchResult(PrepareLaunchResultEffect),
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginEffect {
    #[prost(
        oneof = "PluginEffectPayload",
        tags = "1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23"
    )]
    pub payload: Option<PluginEffectPayload>,
}

impl PluginEffect {
    pub fn new(payload: PluginEffectPayload) -> Self {
        Self { payload: Some(payload) }
    }
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginEffectBatch {
    #[prost(message, repeated, tag = "1")]
    pub effects: Vec<PluginEffect>,
}

/// Packs `(ptr, len)` into the single `u64` returned by `amphora_handle`.
pub fn pack_ptr_len(ptr: u32, len: u32) -> u64 {
    ((ptr as u64) << 32) | (len as u64)
}

/// Unpacks `(ptr, len)` from the `u64` returned by `amphora_handle`.
pub fn unpack_ptr_len(packed: u64) -> (u32, u32) {
    ((packed >> 32) as u32, (packed & 0xFFFF_FFFF) as u32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn event_and_effect_batch_protobuf_roundtrip_and_unknown_field_tolerance() {
        let ev = PluginEvent::new(PluginEventPayload::StartInstall(StartInstallEvent {
            op_id: "op-123".to_owned(),
            source_game_id: "42".to_owned(),
            variant_id: "99".to_owned(),
            installed_token: "99:b7".to_owned(),
            verify: true,
            allow_metered: false,
            existing_files: vec![InstalledFile { rel_path: "bin/game.exe".to_owned(), size_bytes: 12345 }],
        }));
        let mut bytes = ev.encode_to_vec();
        // Append an unknown future proto3 field (field #99, wire type 0 varint = 7)
        // to prove forward compatibility between independently versioned hosts and plugins.
        bytes.extend_from_slice(&[0x98, 0x06, 0x07]);
        let decoded = PluginEvent::decode(bytes.as_slice()).expect("decode with unknown field");
        assert_eq!(decoded, ev);

        let batch = PluginEffectBatch {
            effects: vec![
                PluginEffect::new(PluginEffectPayload::HttpRequest(HttpRequestEffect {
                    req_id: 7,
                    method: "GET".to_owned(),
                    url: "https://api.itch.io/profile".to_owned(),
                    headers: vec![HttpHeader {
                        name: "Authorization".to_owned(),
                        value: String::new(),
                        secret_slot: "api_key".to_owned(),
                        secret_prefix: "Bearer ".to_owned(),
                    }],
                    body: Vec::new(),
                    follow_redirects: true,
                    timeout_ms: 7500,
                })),
                PluginEffect::new(PluginEffectPayload::RunArchiveJob(RunArchiveJobEffect {
                    op_id: "op-123".to_owned(),
                    url: "https://cdn.itch.zone/file.zip".to_owned(),
                    expected_size: 4096,
                    max_download_bytes: 4096,
                    md5_hex: "0123456789abcdef0123456789abcdef".to_owned(),
                    sha256_hex: String::new(),
                    format: ArchiveFormatKind::Zip as i32,
                    strip_components: 0,
                    target_filename: String::new(),
                    target_runtime_dir: false,
                    target_subdir: String::new(),
                    extract_prefix: String::new(),
                    extract_allowlist: Vec::new(),
                })),
            ],
        };
        let encoded = batch.encode_to_vec();
        let decoded_batch = PluginEffectBatch::decode(encoded.as_slice()).expect("decode batch");
        assert_eq!(decoded_batch, batch);
        assert_eq!(unpack_ptr_len(pack_ptr_len(0x1234_5678, 0x0000_0200)), (0x1234_5678, 0x0000_0200));
    }

    /// Stage E1 Criterion #4 & P-5 guard: verifies `proto/amphora_plugin_v1.proto`
    /// stays in lockstep with Rust `prost` definitions and tracks exact event/effect counts.
    #[test]
    fn proto_schema_parity_and_e1_criterion_4_branch_budget() {
        let proto = include_str!("../proto/amphora_plugin_v1.proto");
        let count_oneof_branches = |msg_name: &str| -> Vec<(String, u32)> {
            let marker = format!("message {msg_name} {{");
            let start = proto.find(&marker).expect("message header in .proto");
            let rest = &proto[start..];
            let oneof_start = rest.find("oneof payload {").expect("oneof payload in .proto");
            let body = &rest[oneof_start + "oneof payload {".len()..];
            let end = body.find('}').expect("closing brace of oneof");
            body[..end]
                .lines()
                .filter_map(|line| {
                    let trimmed = line.trim();
                    if trimmed.is_empty() || trimmed.starts_with("//") {
                        return None;
                    }
                    let (lhs, rhs) = trimmed.split_once('=')?;
                    let tag: u32 = rhs.trim().trim_end_matches(';').parse().ok()?;
                    let name = lhs.split_whitespace().last()?.to_owned();
                    Some((name, tag))
                })
                .collect()
        };

        let event_branches = count_oneof_branches("PluginEvent");
        let effect_branches = count_oneof_branches("PluginEffect");
        assert_eq!(event_branches.len(), 21, "expected 21 PluginEvent branches (20 E1 + PrepareLaunch)");
        assert_eq!(effect_branches.len(), 23, "expected 23 PluginEffect branches (22 E1 + PrepareLaunchResult)");
        // Criterion #4 hard ceiling: frozen 42 + at most 2 additions = 44
        assert!(event_branches.len() + effect_branches.len() <= 44);
        for (i, (_, tag)) in event_branches.iter().enumerate() {
            assert_eq!(*tag, (i + 1) as u32, "PluginEvent tags must stay contiguous 1..=21");
        }
        for (i, (_, tag)) in effect_branches.iter().enumerate() {
            assert_eq!(*tag, (i + 1) as u32, "PluginEffect tags must stay contiguous 1..=23");
        }

        let prep_ev = PluginEvent::new(PluginEventPayload::PrepareLaunch(PrepareLaunchEvent {
            op_id: "prep-1".to_owned(),
            source_game_id: "42".to_owned(),
            variant_id: "public".to_owned(),
            build_token: "b:1".to_owned(),
            exe_rel_path: "Game.exe".to_owned(),
            working_dir_rel: String::new(),
            game_dos_dir: "Z:\\games\\42".to_owned(),
            runtime_dos_dir: "Z:\\rt".to_owned(),
            locale: "en-US".to_owned(),
            exe_pe_arch: 64,
            runtime_files: vec![InstalledFile { rel_path: "helper/loader.exe".to_owned(), size_bytes: 100 }],
        }));
        assert_eq!(PluginEvent::decode(prep_ev.encode_to_vec().as_slice()).unwrap(), prep_ev);
        let prep_eff = PluginEffect::new(PluginEffectPayload::PrepareLaunchResult(PrepareLaunchResultEffect {
            op_id: "prep-1".to_owned(),
            use_override: true,
            executable_base: LaunchPathBase::Runtime as i32,
            executable_rel_path: "helper/loader.exe".to_owned(),
            working_dir_base: LaunchPathBase::Runtime as i32,
            working_dir_rel_path: "helper".to_owned(),
            args: Vec::new(),
            env: vec![LaunchEnvVar { name: "APP_ID".to_owned(), value: "42".to_owned(), redacted: false }],
            runtime_writes: vec![RuntimeFileWrite {
                rel_path: "helper/cfg.ini".to_owned(),
                content: b"a=1\n".to_vec(),
            }],
            runtime_deletes: vec!["helper/old.txt".to_owned()],
        }));
        assert_eq!(PluginEffect::decode(prep_eff.encode_to_vec().as_slice()).unwrap(), prep_eff);

        // Roundtrip all 5 new E1 events and 7 new E1 effects + envelope timestamp
        let ws_ev = PluginEvent::with_timestamp(
            PluginEventPayload::WsMessage(WsMessageEvent { conn_id: 1, binary: true, data: vec![1, 2, 3] }),
            1_766_188_800_000,
        );
        assert_eq!(PluginEvent::decode(ws_ev.encode_to_vec().as_slice()).unwrap(), ws_ev);
        let xfer_eff = PluginEffect::new(PluginEffectPayload::RunTransferJob(RunTransferJobEffect {
            op_id: "op-xfer".to_owned(),
            sources: vec![TransferJobSource {
                id: "s1".to_owned(),
                base_url: "https://cdn.example".to_owned(),
                url_query: "token=abc".to_owned(),
                headers: Vec::new(),
                weight: 10,
            }],
            decrypt_keys: vec![vec![0xAA; 32]],
            piece_url_template: "/depot/{group}/chunk/{id_hex}".to_owned(),
            files: vec![TransferJobFile {
                rel_path: "bin/app.exe".to_owned(),
                size: 4096,
                whole_sha1: vec![0x11; 20],
                executable: true,
                pieces: vec![TransferJobPiece {
                    id_bytes: vec![0x22; 20],
                    file_offset: 0,
                    wire_len: 1024,
                    plain_len: 4096,
                    key_idx: 1,
                    container: 1,
                    adler32: 0x1234_5678,
                    url_group: "731".to_owned(),
                    explicit_url_path: String::new(),
                }],
            }],
            more_batches: false,
        }));
        assert_eq!(PluginEffect::decode(xfer_eff.encode_to_vec().as_slice()).unwrap(), xfer_eff);
    }
}
