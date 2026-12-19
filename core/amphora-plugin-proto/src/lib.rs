//! Pure-Rust Protobuf v3 contract matching `proto/amphora_plugin_v1.proto` 1:1.
//!
//! Built with `prost` derive macros so neither CI runners nor Android NDK nor
//! `wasm32-unknown-unknown` builds require an external `protoc` binary.

use prost::{Enumeration, Message, Oneof};

pub const CAP_CATALOG: u32 = 1 << 0;
pub const CAP_INSTALL: u32 = 1 << 1;
pub const CAP_SEARCH: u32 = 1 << 2;
pub const CAP_FEEDS: u32 = 1 << 3;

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

#[derive(Clone, PartialEq, Message)]
pub struct InitEvent {
    #[prost(string, tag = "1")]
    pub locale: String,
    #[prost(string, tag = "2")]
    pub api_base_override: String,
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
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginEvent {
    #[prost(oneof = "PluginEventPayload", tags = "1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15")]
    pub payload: Option<PluginEventPayload>,
}

impl PluginEvent {
    pub fn new(payload: PluginEventPayload) -> Self {
        Self { payload: Some(payload) }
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
}

#[derive(Clone, PartialEq, Message)]
pub struct UpdateTransferSourceEffect {
    #[prost(string, tag = "1")]
    pub op_id: String,
    #[prost(string, tag = "2")]
    pub source_id: String,
    #[prost(string, tag = "3")]
    pub url: String,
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
}

#[derive(Clone, PartialEq, Message)]
pub struct PluginEffect {
    #[prost(oneof = "PluginEffectPayload", tags = "1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15")]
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
                })),
            ],
        };
        let encoded = batch.encode_to_vec();
        let decoded_batch = PluginEffectBatch::decode(encoded.as_slice()).expect("decode batch");
        assert_eq!(decoded_batch, batch);
        assert_eq!(unpack_ptr_len(pack_ptr_len(0x1234_5678, 0x0000_0200)), (0x1234_5678, 0x0000_0200));
    }
}
