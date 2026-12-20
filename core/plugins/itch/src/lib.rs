//! Sandboxed `itch.io` game-source plugin targeting `wasm32-unknown-unknown`.
//!
//! Single-function, zero-import pure state machine (`PluginEvent` -> `PluginEffectBatch`).
//! Never sees raw user API keys: requests use `secret_slot = "api_key"` so the
//! Amphora host injects `Authorization: Bearer <secret>` strictly on `api.itch.io`.

mod exe_picker;
mod models;

use std::collections::{HashMap, VecDeque};
use std::sync::Mutex;

use amphora_plugin_proto::{
    ArchiveFormatKind, AuthField, CAP_CATALOG, CAP_FEEDS, CAP_INSTALL, CAP_SEARCH, CatalogFeed,
    CatalogPageResultEffect, ErrorCode, GameDetailResultEffect, HttpHeader, HttpRequestEffect, HttpResponseEvent,
    InstallCompleteEffect, InstalledFile, KvDeleteEffect, KvGetEffect, KvPutEffect, KvValueEvent, OpCompleteEffect,
    OpFailedEffect, PluginEffect, PluginEffectBatch, PluginEffectPayload, PluginEvent, PluginEventPayload,
    PromptAuthEffect, RunArchiveJobEffect, SecretCheckEffect, SecretDeleteEffect, SecretStatusEvent,
    SetPluginStatusEffect, TransferDoneEvent, UpdateTransferSourceEffect,
};
use prost::Message;
use serde_json::Value;

use crate::exe_picker::pick_launch_targets;
use crate::models::{
    ItchGame, ItchUpload, check_api_errors, parse_browse_html, parse_game, parse_uploads, url_encode_query,
};

const DEFAULT_API_BASE: &str = "https://api.itch.io";
const API_KEYS_HELP_URL: &str = "https://itch.io/user/settings/api-keys";
const SECRET_SLOT_API_KEY: &str = "api_key";
const KV_ACCOUNT_NAME: &str = "account_name";
const KV_KNOWN_GAMES: &str = "known_games";
const USER_AGENT: &str = "AmphoraItchWasm/0.1";
const SYNC_TIMEOUT_MS: u32 = 7_500;
const MAX_OWNED_PAGES: u32 = 25;
const MAX_COLLECTIONS: usize = 10;
const MAX_SEARCH_PAGES: u32 = 20;
const MAX_BROWSE_PAGES: u32 = 50;
const DEFAULT_ITCH_PAGE_SIZE: usize = 50;
const MAX_KNOWN_GAMES: usize = 512;

struct BrowseChannel {
    id: &'static str,
    label: &'static str,
    browse_path: &'static str,
    fallback_query: &'static str,
    free_only: bool,
}

const BROWSE_CHANNELS: &[BrowseChannel] = &[
    BrowseChannel {
        id: "free",
        label: "Free Windows",
        browse_path: "/games/free/platform-windows",
        fallback_query: "free",
        free_only: true,
    },
    BrowseChannel {
        id: "top_rated",
        label: "Top Rated",
        browse_path: "/games/top-rated/platform-windows",
        fallback_query: "demo",
        free_only: false,
    },
    BrowseChannel {
        id: "newest",
        label: "Newest",
        browse_path: "/games/newest/platform-windows",
        fallback_query: "indie",
        free_only: false,
    },
    BrowseChannel {
        id: "action",
        label: "Action",
        browse_path: "/games/genre-action/platform-windows",
        fallback_query: "action",
        free_only: false,
    },
    BrowseChannel {
        id: "rpg",
        label: "RPG",
        browse_path: "/games/genre-rpg/platform-windows",
        fallback_query: "rpg",
        free_only: false,
    },
    BrowseChannel {
        id: "pixel",
        label: "Pixel Art",
        browse_path: "/games/platform-windows/tag-pixel-art",
        fallback_query: "pixel",
        free_only: false,
    },
];

static STATE: Mutex<Option<ItchPluginState>> = Mutex::new(None);

#[cfg(target_arch = "wasm32")]
#[unsafe(no_mangle)]
pub extern "C" fn amphora_alloc(len: u32) -> u32 {
    let mut buf = Vec::<u8>::with_capacity(len as usize);
    let ptr = buf.as_mut_ptr();
    std::mem::forget(buf);
    ptr as u32
}

#[cfg(target_arch = "wasm32")]
#[unsafe(no_mangle)]
pub extern "C" fn amphora_dealloc(ptr: u32, len: u32) {
    if ptr == 0 || len == 0 {
        return;
    }
    // SAFETY: host frees buffers previously returned by `amphora_alloc` or `amphora_handle`
    // with exact matching byte capacity.
    unsafe {
        let _ = Vec::from_raw_parts(ptr as *mut u8, 0, len as usize);
    }
}

#[cfg(target_arch = "wasm32")]
#[unsafe(no_mangle)]
pub extern "C" fn amphora_handle(ptr: u32, len: u32) -> u64 {
    let input = if ptr == 0 || len == 0 {
        &[][..]
    } else {
        // SAFETY: host wrote `len` bytes into buffer allocated via `amphora_alloc`.
        unsafe { std::slice::from_raw_parts(ptr as *const u8, len as usize) }
    };
    let out = handle_event_bytes(input);
    let mut boxed = out.into_boxed_slice();
    let out_len = boxed.len() as u32;
    let out_ptr = boxed.as_mut_ptr() as u32;
    std::mem::forget(boxed);
    amphora_plugin_proto::pack_ptr_len(out_ptr, out_len)
}

/// Core pure protobuf entrypoint (also directly callable from native unit tests).
pub fn handle_event_bytes(input: &[u8]) -> Vec<u8> {
    let event = match PluginEvent::decode(input) {
        Ok(ev) => ev,
        Err(e) => {
            return PluginEffectBatch {
                effects: vec![op_failed("", ErrorCode::Corrupt, "Malformed event protobuf", &e.to_string(), false)],
            }
            .encode_to_vec();
        }
    };
    let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
    let state = guard.get_or_insert_with(ItchPluginState::default);
    let batch = state.handle(event);
    batch.encode_to_vec()
}

#[derive(Default)]
struct ItchPluginState {
    locale: String,
    api_base: String,
    has_api_key: bool,
    account_name: String,
    init_pending: u8,
    next_req_id: u64,
    owned_keys_loaded: bool,
    cached_library: Option<Vec<ItchGame>>,
    known_by_id: HashMap<u64, ItchGame>,
    pending_http: HashMap<u64, PendingHttp>,
    pending_kv: HashMap<u64, PendingKv>,
    pending_secret: HashMap<u64, PendingSecret>,
    active_installs: HashMap<String, ActiveInstall>,
}

enum LazyOwnedTarget {
    GetGame {
        game_id: u64,
    },
    StartInstall {
        game_id: u64,
        upload_id: u64,
        installed_token: String,
        verify: bool,
        existing_files: Vec<InstalledFile>,
    },
}

enum PendingKv {
    InitAccountName,
    InitKnownGames,
}

enum PendingSecret {
    InitApiKey,
}

struct LibraryFetchState {
    op_id: String,
    page_token: String,
    page_size: u32,
    owned_page: u32,
    by_id: HashMap<u64, ItchGame>,
    order: Vec<u64>,
    remaining_collections: VecDeque<u64>,
}

struct ActiveInstall {
    op_id: String,
    game: ItchGame,
    upload: ItchUpload,
    installed_token: String,
    verify: bool,
    existing_files: Vec<InstalledFile>,
}

enum PendingHttp {
    AuthProfile {
        op_id: String,
        is_fallback_creds: bool,
    },
    ListOwnedKeys(LibraryFetchState),
    ListCollections(LibraryFetchState),
    ListCollectionGames(LibraryFetchState),
    ListCreatorGames(LibraryFetchState),
    SearchGames {
        op_id: String,
        page: u32,
        page_size: u32,
        free_only: bool,
        windows_only: bool,
    },
    BrowseFeed {
        op_id: String,
        channel_idx: usize,
        page: u32,
        offset: usize,
        page_size: u32,
    },
    LazyOwnedKeys {
        op_id: String,
        owned_page: u32,
        collected: Vec<ItchGame>,
        target: LazyOwnedTarget,
    },
    GetGameInfo {
        op_id: String,
    },
    GetGameUploads {
        op_id: String,
        game: ItchGame,
    },
    InstallFetchGame {
        op_id: String,
        upload_id: u64,
        installed_token: String,
        verify: bool,
        existing_files: Vec<InstalledFile>,
    },
    InstallFetchUploads {
        op_id: String,
        game: ItchGame,
        upload_id: u64,
        installed_token: String,
        verify: bool,
        existing_files: Vec<InstalledFile>,
    },
    InstallResolveDownload {
        op_id: String,
        refresh_source_id: Option<String>,
    },
}

impl ItchPluginState {
    fn base_url(&self) -> &str {
        if self.api_base.is_empty() { DEFAULT_API_BASE } else { &self.api_base }
    }

    fn is_prod_api(&self) -> bool {
        self.base_url().contains("api.itch.io")
    }

    fn alloc_req_id(&mut self) -> u64 {
        self.next_req_id = self.next_req_id.saturating_add(1);
        self.next_req_id
    }

    fn status_effect(&self) -> PluginEffect {
        let ready = self.has_api_key;
        PluginEffect::new(PluginEffectPayload::SetPluginStatus(SetPluginStatusEffect {
            ready,
            account_name: if ready { self.account_name.clone() } else { String::new() },
            setup_hint: if ready { String::new() } else { "Sign in with your itch.io API key".to_owned() },
            capabilities: CAP_CATALOG | CAP_INSTALL | CAP_SEARCH | CAP_FEEDS,
            feeds: BROWSE_CHANNELS
                .iter()
                .map(|c| CatalogFeed { id: c.id.to_owned(), label: c.label.to_owned() })
                .collect(),
        }))
    }

    fn auth_api_get(&mut self, path: &str, follow_redirects: bool, pending: PendingHttp) -> PluginEffect {
        let req_id = self.alloc_req_id();
        let url = format!("{}{path}", self.base_url().trim_end_matches('/'));
        self.pending_http.insert(req_id, pending);
        PluginEffect::new(PluginEffectPayload::HttpRequest(HttpRequestEffect {
            req_id,
            method: "GET".to_owned(),
            url,
            headers: vec![
                HttpHeader {
                    name: "Authorization".to_owned(),
                    value: String::new(),
                    secret_slot: SECRET_SLOT_API_KEY.to_owned(),
                    secret_prefix: "Bearer ".to_owned(),
                },
                HttpHeader {
                    name: "Accept".to_owned(),
                    value: "application/json".to_owned(),
                    secret_slot: String::new(),
                    secret_prefix: String::new(),
                },
                HttpHeader {
                    name: "User-Agent".to_owned(),
                    value: USER_AGENT.to_owned(),
                    secret_slot: String::new(),
                    secret_prefix: String::new(),
                },
            ],
            body: Vec::new(),
            follow_redirects,
            timeout_ms: SYNC_TIMEOUT_MS,
        }))
    }

    fn public_get(&mut self, url: String, pending: PendingHttp) -> PluginEffect {
        let req_id = self.alloc_req_id();
        self.pending_http.insert(req_id, pending);
        PluginEffect::new(PluginEffectPayload::HttpRequest(HttpRequestEffect {
            req_id,
            method: "GET".to_owned(),
            url,
            headers: vec![
                HttpHeader {
                    name: "Accept".to_owned(),
                    value: "application/json".to_owned(),
                    secret_slot: String::new(),
                    secret_prefix: String::new(),
                },
                HttpHeader {
                    name: "User-Agent".to_owned(),
                    value: USER_AGENT.to_owned(),
                    secret_slot: String::new(),
                    secret_prefix: String::new(),
                },
            ],
            body: Vec::new(),
            follow_redirects: true,
            timeout_ms: SYNC_TIMEOUT_MS,
        }))
    }

    fn handle(&mut self, event: PluginEvent) -> PluginEffectBatch {
        let Some(payload) = event.payload else {
            return PluginEffectBatch { effects: Vec::new() };
        };
        let mut effects = Vec::new();
        match payload {
            PluginEventPayload::Init(ev) => {
                self.locale = ev.locale;
                self.api_base = ev.api_base_override.trim_end_matches('/').to_owned();
                self.init_pending = 3;
                let r1 = self.alloc_req_id();
                self.pending_kv.insert(r1, PendingKv::InitAccountName);
                effects.push(PluginEffect::new(PluginEffectPayload::KvGet(KvGetEffect {
                    req_id: r1,
                    key: KV_ACCOUNT_NAME.to_owned(),
                })));
                let r2 = self.alloc_req_id();
                self.pending_kv.insert(r2, PendingKv::InitKnownGames);
                effects.push(PluginEffect::new(PluginEffectPayload::KvGet(KvGetEffect {
                    req_id: r2,
                    key: KV_KNOWN_GAMES.to_owned(),
                })));
                let r3 = self.alloc_req_id();
                self.pending_secret.insert(r3, PendingSecret::InitApiKey);
                effects.push(PluginEffect::new(PluginEffectPayload::SecretCheck(SecretCheckEffect {
                    req_id: r3,
                    slot: SECRET_SLOT_API_KEY.to_owned(),
                })));
            }
            PluginEventPayload::KvValue(ev) => self.on_kv_value(ev, &mut effects),
            PluginEventPayload::SecretStatus(ev) => self.on_secret_status(ev, &mut effects),
            PluginEventPayload::StartAuth(ev) => {
                effects.push(PluginEffect::new(PluginEffectPayload::PromptAuth(PromptAuthEffect {
                    op_id: ev.op_id,
                    title: "Sign in to itch.io".to_owned(),
                    subtitle: "Your API key is stored in Amphora's encrypted vault and never exposed to plugin code."
                        .to_owned(),
                    help_url: API_KEYS_HELP_URL.to_owned(),
                    help_label: "Get an itch.io API key".to_owned(),
                    fields: vec![AuthField {
                        id: SECRET_SLOT_API_KEY.to_owned(),
                        label: "API Key".to_owned(),
                        hint: "Paste your itch.io API key".to_owned(),
                        secret_slot: SECRET_SLOT_API_KEY.to_owned(),
                        required: true,
                        advanced: false,
                    }],
                    qr_url: String::new(),
                    allow_updates: false,
                })));
            }
            PluginEventPayload::AuthSubmitted(ev) => {
                if ev.cancelled {
                    effects.push(op_complete(&ev.op_id, "cancelled"));
                } else if !ev.saved_secret_slots.iter().any(|s| s == SECRET_SLOT_API_KEY) {
                    effects.push(op_failed(
                        &ev.op_id,
                        ErrorCode::NeedsSetup,
                        "API key is required",
                        "missing slot",
                        true,
                    ));
                } else {
                    effects.push(self.auth_api_get(
                        "/profile",
                        true,
                        PendingHttp::AuthProfile { op_id: ev.op_id, is_fallback_creds: false },
                    ));
                }
            }
            PluginEventPayload::SignOut(ev) => {
                self.has_api_key = false;
                self.account_name.clear();
                self.owned_keys_loaded = false;
                self.cached_library = None;
                self.known_by_id.clear();
                effects.push(PluginEffect::new(PluginEffectPayload::SecretDelete(SecretDeleteEffect {
                    slot: SECRET_SLOT_API_KEY.to_owned(),
                })));
                effects.push(PluginEffect::new(PluginEffectPayload::KvDelete(KvDeleteEffect {
                    key: KV_ACCOUNT_NAME.to_owned(),
                })));
                effects.push(PluginEffect::new(PluginEffectPayload::KvDelete(KvDeleteEffect {
                    key: KV_KNOWN_GAMES.to_owned(),
                })));
                effects.push(self.status_effect());
                effects.push(op_complete(&ev.op_id, "signed_out"));
            }
            PluginEventPayload::ListGames(ev) => {
                self.start_list_games(ev.op_id, ev.page_token, ev.page_size, &mut effects);
            }
            PluginEventPayload::SearchGames(ev) => {
                let clean = ev.query.trim().to_owned();
                if clean.is_empty() {
                    self.start_list_games(ev.op_id, ev.page_token, ev.page_size, &mut effects);
                } else if !self.has_api_key {
                    effects.push(op_failed(
                        &ev.op_id,
                        ErrorCode::NeedsSetup,
                        "Sign in to itch.io first",
                        "not configured",
                        true,
                    ));
                } else {
                    let page = ev.page_token.parse::<u32>().unwrap_or(1).max(1);
                    let path = format!("/search/games?query={}&page={page}", url_encode_query(&clean));
                    effects.push(self.auth_api_get(
                        &path,
                        true,
                        PendingHttp::SearchGames {
                            op_id: ev.op_id,
                            page,
                            page_size: ev.page_size,
                            free_only: false,
                            windows_only: false,
                        },
                    ));
                }
            }
            PluginEventPayload::ListFeedGames(ev) => {
                let Some(channel_idx) = BROWSE_CHANNELS.iter().position(|c| c.id == ev.feed_id) else {
                    effects.push(op_failed(&ev.op_id, ErrorCode::NotFound, "Unknown feed", &ev.feed_id, false));
                    return PluginEffectBatch { effects };
                };
                if !self.has_api_key {
                    effects.push(op_failed(
                        &ev.op_id,
                        ErrorCode::NeedsSetup,
                        "Sign in to itch.io first",
                        "not configured",
                        true,
                    ));
                    return PluginEffectBatch { effects };
                }
                let (page, offset) = parse_browse_token(&ev.page_token);
                let ch = &BROWSE_CHANNELS[channel_idx];
                if !self.is_prod_api() {
                    let path = format!("/search/games?query={}&page={page}", url_encode_query(ch.fallback_query));
                    effects.push(self.auth_api_get(
                        &path,
                        true,
                        PendingHttp::SearchGames {
                            op_id: ev.op_id,
                            page,
                            page_size: ev.page_size,
                            free_only: ch.free_only,
                            windows_only: true,
                        },
                    ));
                } else {
                    let url = format!("https://itch.io{}?page={page}&format=json", ch.browse_path);
                    effects.push(self.public_get(
                        url,
                        PendingHttp::BrowseFeed { op_id: ev.op_id, channel_idx, page, offset, page_size: ev.page_size },
                    ));
                }
            }
            PluginEventPayload::GetGame(ev) => {
                if !self.has_api_key {
                    effects.push(op_failed(
                        &ev.op_id,
                        ErrorCode::NeedsSetup,
                        "Sign in to itch.io first",
                        "not configured",
                        true,
                    ));
                    return PluginEffectBatch { effects };
                }
                let Ok(game_id) = ev.source_game_id.parse::<u64>() else {
                    effects.push(PluginEffect::new(PluginEffectPayload::GameDetailResult(GameDetailResultEffect {
                        op_id: ev.op_id,
                        found: false,
                        game: None,
                    })));
                    return PluginEffectBatch { effects };
                };
                if let Some(known) = self.known_by_id.get(&game_id).cloned()
                    && (known.is_owned() || self.owned_keys_loaded)
                {
                    self.continue_get_game(ev.op_id, known, &mut effects);
                } else if !self.owned_keys_loaded {
                    effects.push(self.auth_api_get(
                        "/profile/owned-keys?page=1",
                        true,
                        PendingHttp::LazyOwnedKeys {
                            op_id: ev.op_id,
                            owned_page: 1,
                            collected: Vec::new(),
                            target: LazyOwnedTarget::GetGame { game_id },
                        },
                    ));
                } else {
                    let path = format!("/games/{game_id}");
                    effects.push(self.auth_api_get(&path, true, PendingHttp::GetGameInfo { op_id: ev.op_id }));
                }
            }
            PluginEventPayload::StartInstall(ev) => {
                if !self.has_api_key {
                    effects.push(op_failed(
                        &ev.op_id,
                        ErrorCode::NeedsSetup,
                        "Sign in to itch.io first",
                        "not configured",
                        true,
                    ));
                    return PluginEffectBatch { effects };
                }
                let (Ok(game_id), Ok(upload_id)) = (ev.source_game_id.parse::<u64>(), ev.variant_id.parse::<u64>())
                else {
                    effects.push(op_failed(
                        &ev.op_id,
                        ErrorCode::NotFound,
                        "Invalid game or upload ID",
                        "parse id failed",
                        false,
                    ));
                    return PluginEffectBatch { effects };
                };
                if let Some(known) = self.known_by_id.get(&game_id).cloned()
                    && (known.is_owned() || self.owned_keys_loaded)
                {
                    self.continue_start_install(
                        ev.op_id,
                        known,
                        upload_id,
                        ev.installed_token,
                        ev.verify,
                        ev.existing_files,
                        &mut effects,
                    );
                } else if !self.owned_keys_loaded {
                    effects.push(self.auth_api_get(
                        "/profile/owned-keys?page=1",
                        true,
                        PendingHttp::LazyOwnedKeys {
                            op_id: ev.op_id,
                            owned_page: 1,
                            collected: Vec::new(),
                            target: LazyOwnedTarget::StartInstall {
                                game_id,
                                upload_id,
                                installed_token: ev.installed_token,
                                verify: ev.verify,
                                existing_files: ev.existing_files,
                            },
                        },
                    ));
                } else {
                    let path = format!("/games/{game_id}");
                    effects.push(self.auth_api_get(
                        &path,
                        true,
                        PendingHttp::InstallFetchGame {
                            op_id: ev.op_id,
                            upload_id,
                            installed_token: ev.installed_token,
                            verify: ev.verify,
                            existing_files: ev.existing_files,
                        },
                    ));
                }
            }
            PluginEventPayload::CancelOperation(ev) => {
                self.active_installs.remove(&ev.op_id);
                self.pending_http.retain(|_, p| p.op_id() != ev.op_id);
            }
            PluginEventPayload::HttpResponse(ev) => self.on_http_response(ev, &mut effects),
            PluginEventPayload::TransferDone(ev) => self.on_transfer_done(ev, &mut effects),
            PluginEventPayload::SourceAuthExpired(ev) => {
                if let Some(active) = self.active_installs.get(&ev.op_id) {
                    let path = download_resolve_path(active.upload.id, active.game.download_key_id);
                    effects.push(self.auth_api_get(
                        &path,
                        false,
                        PendingHttp::InstallResolveDownload { op_id: ev.op_id, refresh_source_id: Some(ev.source_id) },
                    ));
                }
            }
            PluginEventPayload::WsOpened(_)
            | PluginEventPayload::WsMessage(_)
            | PluginEventPayload::WsClosed(_)
            | PluginEventPayload::TimerFired(_)
            | PluginEventPayload::SecretValue(_)
            | PluginEventPayload::PrepareLaunch(_) => {}
        }
        PluginEffectBatch { effects }
    }

    fn on_kv_value(&mut self, ev: KvValueEvent, effects: &mut Vec<PluginEffect>) {
        let Some(kind) = self.pending_kv.remove(&ev.req_id) else {
            return;
        };
        match kind {
            PendingKv::InitAccountName => {
                if ev.found {
                    self.account_name = String::from_utf8(ev.value).unwrap_or_default();
                }
            }
            PendingKv::InitKnownGames => {
                if ev.found
                    && let Ok(games) = serde_json::from_slice::<Vec<ItchGame>>(&ev.value)
                {
                    for g in games {
                        self.known_by_id.insert(g.id, g);
                    }
                }
            }
        }
        self.init_pending = self.init_pending.saturating_sub(1);
        if self.init_pending == 0 {
            effects.push(self.status_effect());
        }
    }

    fn on_secret_status(&mut self, ev: SecretStatusEvent, effects: &mut Vec<PluginEffect>) {
        let Some(PendingSecret::InitApiKey) = self.pending_secret.remove(&ev.req_id) else {
            return;
        };
        self.has_api_key = ev.exists;
        self.init_pending = self.init_pending.saturating_sub(1);
        if self.init_pending == 0 {
            effects.push(self.status_effect());
        }
    }

    fn start_list_games(&mut self, op_id: String, page_token: String, page_size: u32, effects: &mut Vec<PluginEffect>) {
        if !self.has_api_key {
            effects.push(op_failed(&op_id, ErrorCode::NeedsSetup, "Sign in to itch.io first", "not configured", true));
            return;
        }
        if !page_token.is_empty()
            && let Some(cached) = self.cached_library.as_ref()
        {
            effects.push(slice_catalog_page(&op_id, cached, &page_token, page_size));
            return;
        }
        let state = LibraryFetchState {
            op_id,
            page_token,
            page_size,
            owned_page: 1,
            by_id: HashMap::new(),
            order: Vec::new(),
            remaining_collections: VecDeque::new(),
        };
        effects.push(self.auth_api_get("/profile/owned-keys?page=1", true, PendingHttp::ListOwnedKeys(state)));
    }

    fn on_http_response(&mut self, ev: HttpResponseEvent, effects: &mut Vec<PluginEffect>) {
        let Some(pending) = self.pending_http.remove(&ev.req_id) else {
            return;
        };
        match pending {
            PendingHttp::AuthProfile { op_id, is_fallback_creds } => {
                if ev.status == 404 && !is_fallback_creds {
                    effects.push(self.auth_api_get(
                        "/credentials/info",
                        true,
                        PendingHttp::AuthProfile { op_id, is_fallback_creds: true },
                    ));
                    return;
                }
                match parse_api_json(&ev) {
                    Ok(json) => {
                        let Some(user) = json.get("user") else {
                            effects.push(op_failed(
                                &op_id,
                                ErrorCode::NeedsSetup,
                                "Invalid itch.io API key",
                                "missing user field",
                                true,
                            ));
                            return;
                        };
                        let dn = user.get("display_name").and_then(Value::as_str).unwrap_or("").trim();
                        let un = user.get("username").and_then(Value::as_str).unwrap_or("").trim();
                        let label = if !dn.is_empty() { dn } else { un }.to_owned();
                        self.has_api_key = true;
                        self.account_name = label.clone();
                        self.owned_keys_loaded = false;
                        self.cached_library = None;
                        effects.push(PluginEffect::new(PluginEffectPayload::KvPut(KvPutEffect {
                            key: KV_ACCOUNT_NAME.to_owned(),
                            value: label.into_bytes(),
                        })));
                        effects.push(self.status_effect());
                        effects.push(op_complete(&op_id, "authenticated"));
                    }
                    Err(fail) => effects.push(fail_with_op(&op_id, fail)),
                }
            }
            PendingHttp::ListOwnedKeys(mut st) => match parse_api_json(&ev) {
                Ok(json) => {
                    let arr = json.get("owned_keys").and_then(Value::as_array);
                    let count = arr.map(Vec::len).unwrap_or(0);
                    if let Some(items) = arr {
                        for item in items {
                            let key_id = item.get("id").and_then(Value::as_u64).filter(|&v| v > 0);
                            if let Some(g_obj) = item.get("game")
                                && let Some(g) = parse_game(g_obj, key_id)
                            {
                                insert_unique(&mut st.by_id, &mut st.order, g);
                            }
                        }
                    }
                    let per_page = json
                        .get("per_page")
                        .and_then(Value::as_u64)
                        .map(|v| v as usize)
                        .unwrap_or(DEFAULT_ITCH_PAGE_SIZE);
                    if count >= per_page && count > 0 && st.owned_page < MAX_OWNED_PAGES {
                        st.owned_page += 1;
                        let path = format!("/profile/owned-keys?page={}", st.owned_page);
                        effects.push(self.auth_api_get(&path, true, PendingHttp::ListOwnedKeys(st)));
                    } else {
                        self.owned_keys_loaded = true;
                        effects.push(self.auth_api_get("/profile/collections", true, PendingHttp::ListCollections(st)));
                    }
                }
                Err(fail) => effects.push(fail_with_op(&st.op_id, fail)),
            },
            PendingHttp::ListCollections(mut st) => {
                if let Ok(json) = parse_api_json(&ev)
                    && let Some(cols) = json.get("collections").and_then(Value::as_array)
                {
                    for c in cols.iter().take(MAX_COLLECTIONS) {
                        if let Some(cid) = c.get("id").and_then(Value::as_u64).filter(|&v| v > 0) {
                            st.remaining_collections.push_back(cid);
                        }
                    }
                }
                self.advance_collections(st, effects);
            }
            PendingHttp::ListCollectionGames(mut st) => {
                if let Ok(json) = parse_api_json(&ev)
                    && let Some(items) = json.get("collection_games").and_then(Value::as_array)
                {
                    for item in items {
                        if let Some(g_obj) = item.get("game")
                            && let Some(g) = parse_game(g_obj, None)
                            && !g.requires_purchase()
                        {
                            insert_unique(&mut st.by_id, &mut st.order, g);
                        }
                    }
                }
                self.advance_collections(st, effects);
            }
            PendingHttp::ListCreatorGames(mut st) => {
                if let Ok(json) = parse_api_json(&ev)
                    && let Some(items) = json.get("games").and_then(Value::as_array)
                {
                    for item in items {
                        if let Some(mut g) = parse_game(item, None) {
                            g.creator_owned = true;
                            if let Some(existing) = st.by_id.get_mut(&g.id) {
                                existing.creator_owned = true;
                            } else {
                                insert_unique(&mut st.by_id, &mut st.order, g);
                            }
                        }
                    }
                }
                let games: Vec<ItchGame> = st.order.into_iter().filter_map(|id| st.by_id.remove(&id)).collect();
                self.remember_games(&games, effects);
                self.cached_library = Some(games.clone());
                effects.push(slice_catalog_page(&st.op_id, &games, &st.page_token, st.page_size));
            }
            PendingHttp::LazyOwnedKeys { op_id, owned_page, mut collected, target } => {
                let mut fetch_next = false;
                if let Ok(json) = parse_api_json(&ev) {
                    let arr = json.get("owned_keys").and_then(Value::as_array);
                    let count = arr.map(Vec::len).unwrap_or(0);
                    if let Some(items) = arr {
                        for item in items {
                            let key_id = item.get("id").and_then(Value::as_u64).filter(|&v| v > 0);
                            if let Some(g_obj) = item.get("game")
                                && let Some(g) = parse_game(g_obj, key_id)
                            {
                                collected.push(g);
                            }
                        }
                    }
                    let per_page = json
                        .get("per_page")
                        .and_then(Value::as_u64)
                        .map(|v| v as usize)
                        .unwrap_or(DEFAULT_ITCH_PAGE_SIZE);
                    if count >= per_page && count > 0 && owned_page < MAX_OWNED_PAGES {
                        fetch_next = true;
                    }
                }
                if fetch_next {
                    let next_page = owned_page + 1;
                    let path = format!("/profile/owned-keys?page={next_page}");
                    effects.push(self.auth_api_get(
                        &path,
                        true,
                        PendingHttp::LazyOwnedKeys { op_id, owned_page: next_page, collected, target },
                    ));
                    return;
                }
                self.owned_keys_loaded = true;
                if !collected.is_empty() {
                    self.remember_games(&collected, effects);
                }
                match target {
                    LazyOwnedTarget::GetGame { game_id } => {
                        if let Some(known) = self.known_by_id.get(&game_id).cloned() {
                            self.continue_get_game(op_id, known, effects);
                        } else {
                            let path = format!("/games/{game_id}");
                            effects.push(self.auth_api_get(&path, true, PendingHttp::GetGameInfo { op_id }));
                        }
                    }
                    LazyOwnedTarget::StartInstall { game_id, upload_id, installed_token, verify, existing_files } => {
                        if let Some(known) = self.known_by_id.get(&game_id).cloned() {
                            self.continue_start_install(
                                op_id,
                                known,
                                upload_id,
                                installed_token,
                                verify,
                                existing_files,
                                effects,
                            );
                        } else {
                            let path = format!("/games/{game_id}");
                            effects.push(self.auth_api_get(
                                &path,
                                true,
                                PendingHttp::InstallFetchGame {
                                    op_id,
                                    upload_id,
                                    installed_token,
                                    verify,
                                    existing_files,
                                },
                            ));
                        }
                    }
                }
            }
            PendingHttp::SearchGames { op_id, page, page_size, free_only, windows_only } => match parse_api_json(&ev) {
                Ok(json) => {
                    let arr = json.get("games").and_then(Value::as_array);
                    let count = arr.map(Vec::len).unwrap_or(0);
                    let mut found = Vec::with_capacity(count);
                    if let Some(items) = arr {
                        for obj in items {
                            let Some(mut g) = parse_game(obj, None) else {
                                continue;
                            };
                            if !g.classification.is_empty() && g.classification != "game" {
                                continue;
                            }
                            if let Some(dk) = self.known_by_id.get(&g.id).and_then(|k| k.download_key_id) {
                                g.download_key_id = Some(dk);
                            }
                            if windows_only && !g.p_windows {
                                continue;
                            }
                            if free_only && g.requires_purchase() {
                                continue;
                            }
                            found.push(g);
                        }
                    }
                    self.remember_games(&found, effects);
                    let per_page = json
                        .get("per_page")
                        .and_then(Value::as_u64)
                        .map(|v| v as usize)
                        .unwrap_or(DEFAULT_ITCH_PAGE_SIZE);
                    let has_more = count >= per_page && page < MAX_SEARCH_PAGES && !self.is_prod_api();
                    let limit = page_size.clamp(1, 100) as usize;
                    let proto_games = found.iter().take(limit).map(ItchGame::to_proto_summary).collect();
                    effects.push(PluginEffect::new(PluginEffectPayload::CatalogPageResult(CatalogPageResultEffect {
                        op_id,
                        games: proto_games,
                        next_page_token: if has_more { (page + 1).to_string() } else { String::new() },
                    })));
                }
                Err(fail) => effects.push(fail_with_op(&op_id, fail)),
            },
            PendingHttp::BrowseFeed { op_id, channel_idx, page, offset, page_size } => {
                let ch = &BROWSE_CHANNELS[channel_idx];
                if ev.error.is_empty()
                    && (200..=299).contains(&ev.status)
                    && let Ok(json) = serde_json::from_slice::<Value>(&ev.body)
                {
                    let html = json.get("content").and_then(Value::as_str).unwrap_or("");
                    let num_items = json.get("num_items").and_then(Value::as_u64).unwrap_or(0);
                    let owned_keys: HashMap<u64, u64> =
                        self.known_by_id.iter().filter_map(|(&id, g)| g.download_key_id.map(|dk| (id, dk))).collect();
                    let games = parse_browse_html(html, &owned_keys);
                    if !games.is_empty() || page > 1 {
                        self.remember_games(&games, effects);
                        let limit = page_size.clamp(1, 100) as usize;
                        let start = offset.min(games.len());
                        let end = (start + limit).min(games.len());
                        let has_more_in_page = end < games.len();
                        let has_next_page = num_items >= 36 && !games.is_empty() && page < MAX_BROWSE_PAGES;
                        let next_page_token = if has_more_in_page {
                            format!("{page}:{end}")
                        } else if has_next_page {
                            format!("{}:0", page + 1)
                        } else {
                            String::new()
                        };
                        effects.push(PluginEffect::new(PluginEffectPayload::CatalogPageResult(
                            CatalogPageResultEffect {
                                op_id,
                                games: games[start..end].iter().map(ItchGame::to_proto_summary).collect(),
                                next_page_token,
                            },
                        )));
                        return;
                    }
                }
                if page > 1 {
                    effects.push(PluginEffect::new(PluginEffectPayload::CatalogPageResult(CatalogPageResultEffect {
                        op_id,
                        games: Vec::new(),
                        next_page_token: String::new(),
                    })));
                } else {
                    let path = format!("/search/games?query={}&page=1", url_encode_query(ch.fallback_query));
                    effects.push(self.auth_api_get(
                        &path,
                        true,
                        PendingHttp::SearchGames {
                            op_id,
                            page: 1,
                            page_size,
                            free_only: ch.free_only,
                            windows_only: true,
                        },
                    ));
                }
            }
            PendingHttp::GetGameInfo { op_id } => {
                if ev.status == 404 {
                    effects.push(PluginEffect::new(PluginEffectPayload::GameDetailResult(GameDetailResultEffect {
                        op_id,
                        found: false,
                        game: None,
                    })));
                    return;
                }
                match parse_api_json(&ev) {
                    Ok(json) => {
                        let Some(g_obj) = json.get("game") else {
                            effects.push(PluginEffect::new(PluginEffectPayload::GameDetailResult(
                                GameDetailResultEffect { op_id, found: false, game: None },
                            )));
                            return;
                        };
                        let Some(game) = parse_game(g_obj, None) else {
                            effects.push(PluginEffect::new(PluginEffectPayload::GameDetailResult(
                                GameDetailResultEffect { op_id, found: false, game: None },
                            )));
                            return;
                        };
                        self.remember_games(std::slice::from_ref(&game), effects);
                        if game.requires_purchase() {
                            effects.push(PluginEffect::new(PluginEffectPayload::GameDetailResult(
                                GameDetailResultEffect { op_id, found: true, game: Some(game.to_proto_detail(&[])) },
                            )));
                        } else {
                            let path = uploads_path(game.id, game.download_key_id);
                            effects.push(self.auth_api_get(&path, true, PendingHttp::GetGameUploads { op_id, game }));
                        }
                    }
                    Err(fail) => effects.push(fail_with_op(&op_id, fail)),
                }
            }
            PendingHttp::GetGameUploads { op_id, game } => {
                match parse_api_json(&ev) {
                    Ok(json) => {
                        let uploads = parse_uploads(&json);
                        effects.push(PluginEffect::new(PluginEffectPayload::GameDetailResult(
                            GameDetailResultEffect { op_id, found: true, game: Some(game.to_proto_detail(&uploads)) },
                        )));
                    }
                    Err(fail) => effects.push(fail_with_op(&op_id, fail)),
                }
            }
            PendingHttp::InstallFetchGame { op_id, upload_id, installed_token, verify, existing_files } => {
                match parse_api_json(&ev) {
                    Ok(json) => {
                        let Some(game) = json.get("game").and_then(|o| parse_game(o, None)) else {
                            effects.push(op_failed(
                                &op_id,
                                ErrorCode::NotFound,
                                "Game not found",
                                "missing game",
                                false,
                            ));
                            return;
                        };
                        self.remember_games(std::slice::from_ref(&game), effects);
                        let path = uploads_path(game.id, game.download_key_id);
                        effects.push(self.auth_api_get(
                            &path,
                            true,
                            PendingHttp::InstallFetchUploads {
                                op_id,
                                game,
                                upload_id,
                                installed_token,
                                verify,
                                existing_files,
                            },
                        ));
                    }
                    Err(fail) => effects.push(fail_with_op(&op_id, fail)),
                }
            }
            PendingHttp::InstallFetchUploads { op_id, game, upload_id, installed_token, verify, existing_files } => {
                match parse_api_json(&ev) {
                    Ok(json) => {
                        let uploads = parse_uploads(&json);
                        let Some(upload) = uploads.into_iter().find(|u| u.id == upload_id) else {
                            effects.push(op_failed(
                                &op_id,
                                ErrorCode::NotFound,
                                "Selected build no longer exists",
                                "upload_id not found",
                                false,
                            ));
                            return;
                        };
                        if !upload.is_windows_runnable() {
                            effects.push(op_failed(
                                &op_id,
                                ErrorCode::Unsupported,
                                "Selected upload is not a Windows build",
                                &upload.filename,
                                false,
                            ));
                            return;
                        }
                        // Convergence fast-path: identical build already on disk with valid .exe
                        if !verify && !installed_token.is_empty() && installed_token == upload.build_token() {
                            let targets = pick_launch_targets(&game.title, &existing_files);
                            if !targets.is_empty() {
                                let total_size: u64 = existing_files.iter().map(|f| f.size_bytes).sum();
                                effects.push(PluginEffect::new(PluginEffectPayload::InstallComplete(
                                    InstallCompleteEffect {
                                        op_id,
                                        source_game_id: game.id.to_string(),
                                        variant_id: upload.id.to_string(),
                                        build_token: upload.build_token(),
                                        size_bytes: total_size,
                                        launch_targets: targets,
                                    },
                                )));
                                return;
                            }
                        }

                        let path = download_resolve_path(upload.id, game.download_key_id);
                        self.active_installs.insert(
                            op_id.clone(),
                            ActiveInstall {
                                op_id: op_id.clone(),
                                game,
                                upload,
                                installed_token,
                                verify,
                                existing_files,
                            },
                        );
                        effects.push(self.auth_api_get(
                            &path,
                            false,
                            PendingHttp::InstallResolveDownload { op_id, refresh_source_id: None },
                        ));
                    }
                    Err(fail) => effects.push(fail_with_op(&op_id, fail)),
                }
            }
            PendingHttp::InstallResolveDownload { op_id, refresh_source_id } => {
                let url = match extract_download_url(&ev, self.base_url()) {
                    Ok(u) => u,
                    Err(fail) => {
                        if refresh_source_id.is_none() {
                            self.active_installs.remove(&op_id);
                            effects.push(fail_with_op(&op_id, fail));
                        }
                        return;
                    }
                };
                if let Some(source_id) = refresh_source_id {
                    effects.push(PluginEffect::new(PluginEffectPayload::UpdateTransferSource(
                        UpdateTransferSourceEffect { op_id, source_id, url, url_query: String::new() },
                    )));
                    return;
                }
                let Some(active) = self.active_installs.get(&op_id) else {
                    return;
                };
                let format =
                    if active.upload.is_archive() { ArchiveFormatKind::Zip } else { ArchiveFormatKind::SingleFile };
                let md5_hex = if active.upload.md5_hash.len() == 32
                    && active.upload.md5_hash.bytes().all(|b| b.is_ascii_hexdigit())
                {
                    active.upload.md5_hash.to_ascii_lowercase()
                } else {
                    String::new()
                };
                // Butler builds (`build_id > 0`) report wharf/uncompressed build size in `/uploads`,
                // which frequently differs from the generated ZIP's `Content-Length` on `cdn.itch.zone`.
                // Pass `expected_size = 0` with a generous ceiling so `TransferStreamSink` never aborts on byte 0.
                let is_butler = active.upload.build_id > 0;
                let expected_size = if is_butler { 0 } else { active.upload.size_bytes };
                let max_download_bytes = if is_butler {
                    active.upload.size_bytes.saturating_mul(4).max(512 * 1024 * 1024)
                } else {
                    active.upload.size_bytes
                };
                effects.push(PluginEffect::new(PluginEffectPayload::RunArchiveJob(RunArchiveJobEffect {
                    op_id: active.op_id.clone(),
                    url,
                    expected_size,
                    max_download_bytes,
                    md5_hex,
                    sha256_hex: String::new(),
                    format: format as i32,
                    strip_components: 0,
                    target_filename: active.upload.filename.clone(),
                    target_runtime_dir: false,
                    target_subdir: String::new(),
                    extract_prefix: String::new(),
                    extract_allowlist: Vec::new(),
                })));
            }
        }
    }

    fn on_transfer_done(&mut self, ev: TransferDoneEvent, effects: &mut Vec<PluginEffect>) {
        let Some(active) = self.active_installs.remove(&ev.op_id) else {
            return;
        };
        if !ev.ok {
            effects.push(op_failed(&ev.op_id, ErrorCode::Network, "Download or extraction failed", &ev.error, true));
            return;
        }
        let targets = pick_launch_targets(&active.game.title, &ev.files);
        if targets.is_empty() {
            effects.push(op_failed(
                &ev.op_id,
                ErrorCode::Corrupt,
                "No Windows executable found in downloaded archive",
                "ExePicker returned empty",
                false,
            ));
            return;
        }
        let total_size: u64 = ev.files.iter().map(|f| f.size_bytes).sum();
        let _ = (&active.installed_token, active.verify, &active.existing_files);
        effects.push(PluginEffect::new(PluginEffectPayload::InstallComplete(InstallCompleteEffect {
            op_id: ev.op_id,
            source_game_id: active.game.id.to_string(),
            variant_id: active.upload.id.to_string(),
            build_token: active.upload.build_token(),
            size_bytes: total_size.max(ev.bytes_extracted),
            launch_targets: targets,
        })));
    }

    fn continue_get_game(&mut self, op_id: String, known: ItchGame, effects: &mut Vec<PluginEffect>) {
        if known.requires_purchase() {
            effects.push(PluginEffect::new(PluginEffectPayload::GameDetailResult(GameDetailResultEffect {
                op_id,
                found: true,
                game: Some(known.to_proto_detail(&[])),
            })));
        } else {
            let path = uploads_path(known.id, known.download_key_id);
            effects.push(self.auth_api_get(&path, true, PendingHttp::GetGameUploads { op_id, game: known }));
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn continue_start_install(
        &mut self,
        op_id: String,
        known: ItchGame,
        upload_id: u64,
        installed_token: String,
        verify: bool,
        existing_files: Vec<InstalledFile>,
        effects: &mut Vec<PluginEffect>,
    ) {
        let path = uploads_path(known.id, known.download_key_id);
        effects.push(self.auth_api_get(
            &path,
            true,
            PendingHttp::InstallFetchUploads { op_id, game: known, upload_id, installed_token, verify, existing_files },
        ));
    }

    fn advance_collections(&mut self, mut st: LibraryFetchState, effects: &mut Vec<PluginEffect>) {
        if let Some(col_id) = st.remaining_collections.pop_front() {
            let path = format!("/collections/{col_id}/collection-games");
            effects.push(self.auth_api_get(&path, true, PendingHttp::ListCollectionGames(st)));
        } else {
            effects.push(self.auth_api_get("/profile/games", true, PendingHttp::ListCreatorGames(st)));
        }
    }

    fn remember_games(&mut self, games: &[ItchGame], effects: &mut Vec<PluginEffect>) {
        let mut changed = false;
        for g in games {
            let update = match self.known_by_id.get(&g.id) {
                None => true,
                Some(prev) => {
                    (prev.download_key_id.is_none() && g.download_key_id.is_some())
                        || (!prev.creator_owned && g.creator_owned)
                }
            };
            if update {
                let mut merged = g.clone();
                if let Some(prev) = self.known_by_id.get(&g.id) {
                    merged.download_key_id = merged.download_key_id.or(prev.download_key_id);
                    merged.creator_owned = merged.creator_owned || prev.creator_owned;
                }
                self.known_by_id.insert(g.id, merged);
                changed = true;
            }
        }
        if self.known_by_id.len() > MAX_KNOWN_GAMES {
            // Never evict owned games (download keys or creator games); evict only unowned browse cache entries.
            let mut evictable: Vec<u64> =
                self.known_by_id.iter().filter(|(_, g)| !g.is_owned()).map(|(&id, _)| id).collect();
            evictable.sort_unstable();
            let drop_count = (self.known_by_id.len() - MAX_KNOWN_GAMES).min(evictable.len());
            for id in evictable.into_iter().take(drop_count) {
                self.known_by_id.remove(&id);
                changed = true;
            }
        }
        if changed {
            let mut snapshot: Vec<ItchGame> = self.known_by_id.values().cloned().collect();
            snapshot.sort_by_key(|g| g.id);
            if let Ok(bytes) = serde_json::to_vec(&snapshot) {
                effects.push(PluginEffect::new(PluginEffectPayload::KvPut(KvPutEffect {
                    key: KV_KNOWN_GAMES.to_owned(),
                    value: bytes,
                })));
            }
        }
    }
}

impl PendingHttp {
    fn op_id(&self) -> &str {
        match self {
            PendingHttp::AuthProfile { op_id, .. }
            | PendingHttp::SearchGames { op_id, .. }
            | PendingHttp::BrowseFeed { op_id, .. }
            | PendingHttp::LazyOwnedKeys { op_id, .. }
            | PendingHttp::GetGameInfo { op_id }
            | PendingHttp::GetGameUploads { op_id, .. }
            | PendingHttp::InstallFetchGame { op_id, .. }
            | PendingHttp::InstallFetchUploads { op_id, .. }
            | PendingHttp::InstallResolveDownload { op_id, .. } => op_id,
            PendingHttp::ListOwnedKeys(st)
            | PendingHttp::ListCollections(st)
            | PendingHttp::ListCollectionGames(st)
            | PendingHttp::ListCreatorGames(st) => &st.op_id,
        }
    }
}

fn parse_browse_token(token: &str) -> (u32, usize) {
    let trimmed = token.trim();
    if let Some((p, o)) = trimmed.split_once(':') {
        (p.parse::<u32>().unwrap_or(1).max(1), o.parse::<usize>().unwrap_or(0))
    } else {
        (trimmed.parse::<u32>().unwrap_or(1).max(1), 0)
    }
}

fn insert_unique(by_id: &mut HashMap<u64, ItchGame>, order: &mut Vec<u64>, game: ItchGame) {
    if let std::collections::hash_map::Entry::Vacant(e) = by_id.entry(game.id) {
        order.push(game.id);
        e.insert(game);
    }
}

fn slice_catalog_page(op_id: &str, games: &[ItchGame], page_token: &str, page_size: u32) -> PluginEffect {
    let limit = page_size.clamp(1, 100) as usize;
    let start = page_token.parse::<usize>().unwrap_or(0);
    if start >= games.len() {
        return PluginEffect::new(PluginEffectPayload::CatalogPageResult(CatalogPageResultEffect {
            op_id: op_id.to_owned(),
            games: Vec::new(),
            next_page_token: String::new(),
        }));
    }
    let end = (start + limit).min(games.len());
    let slice = games[start..end].iter().map(ItchGame::to_proto_summary).collect();
    PluginEffect::new(PluginEffectPayload::CatalogPageResult(CatalogPageResultEffect {
        op_id: op_id.to_owned(),
        games: slice,
        next_page_token: if end < games.len() { end.to_string() } else { String::new() },
    }))
}

fn uploads_path(game_id: u64, download_key_id: Option<u64>) -> String {
    match download_key_id {
        Some(dk) => format!("/games/{game_id}/uploads?download_key_id={dk}"),
        None => format!("/games/{game_id}/uploads"),
    }
}

fn download_resolve_path(upload_id: u64, download_key_id: Option<u64>) -> String {
    match download_key_id {
        Some(dk) => format!("/uploads/{upload_id}/download?download_key_id={dk}"),
        None => format!("/uploads/{upload_id}/download"),
    }
}

struct ApiErr {
    code: ErrorCode,
    user: String,
    debug: String,
    retryable: bool,
}

fn parse_api_json(ev: &HttpResponseEvent) -> Result<Value, ApiErr> {
    if !ev.error.is_empty() && ev.status == 0 {
        return Err(ApiErr {
            code: ErrorCode::Network,
            user: "Could not reach itch.io".to_owned(),
            debug: ev.error.clone(),
            retryable: true,
        });
    }
    if !(200..=299).contains(&ev.status) {
        let code = match ev.status {
            401 | 403 => ErrorCode::NeedsSetup,
            404 => ErrorCode::NotFound,
            _ => ErrorCode::Network,
        };
        let user = if code == ErrorCode::NeedsSetup {
            "Sign in to itch.io in plugin settings".to_owned()
        } else {
            "Could not reach itch.io".to_owned()
        };
        let snippet: String = String::from_utf8_lossy(&ev.body).chars().take(200).collect();
        return Err(ApiErr {
            code,
            user,
            debug: format!("HTTP {}: {snippet}", ev.status),
            retryable: code != ErrorCode::NotFound,
        });
    }
    let json: Value = serde_json::from_slice(&ev.body).map_err(|e| ApiErr {
        code: ErrorCode::Corrupt,
        user: "Invalid JSON from itch.io".to_owned(),
        debug: e.to_string(),
        retryable: false,
    })?;
    if let Some((is_auth, joined)) = check_api_errors(&json) {
        return Err(ApiErr {
            code: if is_auth { ErrorCode::NeedsSetup } else { ErrorCode::Unknown },
            user: if is_auth { "Sign in to itch.io in plugin settings".to_owned() } else { joined.clone() },
            debug: joined,
            retryable: true,
        });
    }
    Ok(json)
}

fn extract_download_url(ev: &HttpResponseEvent, api_base: &str) -> Result<String, ApiErr> {
    if (300..=399).contains(&ev.status)
        && let Some(loc) = ev.headers.iter().find(|h| h.key.eq_ignore_ascii_case("location")).map(|h| h.value.trim())
        && !loc.is_empty()
    {
        if loc.starts_with("http://") || loc.starts_with("https://") {
            return Ok(loc.to_owned());
        }
        let origin = extract_origin(api_base);
        if loc.starts_with('/') {
            return Ok(format!("{origin}{loc}"));
        }
        return Ok(format!("{}/{}", api_base.trim_end_matches('/'), loc));
    }
    let json = parse_api_json(ev)?;
    let url = json.get("url").and_then(Value::as_str).unwrap_or("").trim();
    if url.is_empty() {
        return Err(ApiErr {
            code: ErrorCode::Corrupt,
            user: "itch.io returned no download URL".to_owned(),
            debug: "empty url field".to_owned(),
            retryable: false,
        });
    }
    Ok(url.to_owned())
}

fn extract_origin(url: &str) -> String {
    if let Some((scheme, rest)) = url.split_once("://") {
        let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
        format!("{scheme}://{}", &rest[..end])
    } else {
        url.trim_end_matches('/').to_owned()
    }
}

fn fail_with_op(op_id: &str, err: ApiErr) -> PluginEffect {
    op_failed(op_id, err.code, &err.user, &err.debug, err.retryable)
}

fn op_complete(op_id: &str, msg: &str) -> PluginEffect {
    PluginEffect::new(PluginEffectPayload::OpComplete(OpCompleteEffect {
        op_id: op_id.to_owned(),
        message: msg.to_owned(),
    }))
}

fn op_failed(op_id: &str, code: ErrorCode, user: &str, debug: &str, retryable: bool) -> PluginEffect {
    PluginEffect::new(PluginEffectPayload::OpFailed(OpFailedEffect {
        op_id: op_id.to_owned(),
        code: code as i32,
        user_message: user.to_owned(),
        debug_message: debug.to_owned(),
        retryable,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exe_picker_ranks_game_exe_above_helpers_and_nested_binaries() {
        let files = vec![
            InstalledFile { rel_path: "UnityCrashHandler64.exe".to_owned(), size_bytes: 2_000_000 },
            InstalledFile { rel_path: "sub/Tool.exe".to_owned(), size_bytes: 5_000_000 },
            InstalledFile { rel_path: "Celeste.exe".to_owned(), size_bytes: 1_000_000 },
            InstalledFile { rel_path: "vcredist_x64.exe".to_owned(), size_bytes: 15_000_000 },
        ];
        let picked = pick_launch_targets("Celeste", &files);
        assert_eq!(picked.len(), 2);
        assert_eq!(picked[0].exe_rel_path, "Celeste.exe");
        assert!(picked[0].primary);
        assert_eq!(picked[1].exe_rel_path, "sub/Tool.exe");
        assert!(!picked[1].primary);
    }

    #[test]
    fn browse_html_parser_extracts_game_cells_and_entities() {
        let html = r#"
          <div class="game_cell has_cover" data-game_id="9001">
            <a class="thumb_link game_link" href="https://dev.itch.io/pixel-quest"><img data-lazy_src="https://img.itch.zone/a.png"/></a>
            <a class="title game_link" href="https://dev.itch.io/pixel-quest">Pixel &amp; Quest &#x2122;</a>
            <div class="game_text">Fast retro &quot;action&quot;</div>
            <div class="game_author"><a href="https://dev.itch.io">IndieDev</a></div>
            <div class="price_value">$4.99</div>
          </div>
        "#;
        let games = parse_browse_html(html, &HashMap::new());
        assert_eq!(games.len(), 1);
        assert_eq!(games[0].id, 9001);
        assert_eq!(games[0].title, "Pixel & Quest ™");
        assert_eq!(games[0].developer.as_deref(), Some("IndieDev"));
        assert_eq!(games[0].summary.as_deref(), Some("Fast retro \"action\""));
        assert_eq!(games[0].min_price_cents, 499);
        assert_eq!(games[0].cover_url.as_deref(), Some("https://img.itch.zone/a.png"));

        // European decimal comma and multi-class sale badge
        let sale_html = r#"
          <div class="game_cell has_cover" data-game_id="9002">
            <a class="title game_link extra" href="https://dev.itch.io/euro">Euro Game</a>
            <div class="price_value on_sale">4,99 €</div>
          </div>
        "#;
        let sale_games = parse_browse_html(sale_html, &HashMap::new());
        assert_eq!(sale_games.len(), 1);
        assert_eq!(sale_games[0].min_price_cents, 499);
        assert!(!sale_games[0].is_owned());
    }

    #[test]
    fn windows_runnable_rejects_7z_and_empty_filenames() {
        let mk = |name: &str| ItchUpload {
            id: 1,
            filename: name.to_owned(),
            display_name: String::new(),
            size_bytes: 100,
            md5_hash: String::new(),
            updated_at: String::new(),
            channel_name: String::new(),
            build_id: 0,
            p_windows: true,
        };
        assert!(mk("game.zip").is_windows_runnable());
        assert!(mk("game.exe").is_windows_runnable());
        assert!(!mk("game.7z").is_windows_runnable());
        assert!(!mk("game.rar").is_windows_runnable());
        assert!(!mk("setup.msi").is_windows_runnable());
        assert!(!mk("").is_windows_runnable());
    }
}
