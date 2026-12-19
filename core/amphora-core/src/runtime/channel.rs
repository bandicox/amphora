//! Sans-I/O signed runtime channel synchronization (D20, D21).
//!
//! Wire format (matching `amphora-cache`):
//! - `GET <baseUrl>/v1/runtime/<target>/p<protocol>.meta.json`: `ChannelMeta`
//!   signed over UTF-8:
//!   `amphora-channel-v1\nruntime\n{target}\np{protocol}\n{sha256_lower}\n{size}\n{updatedAt}\n{expiresAt}`
//! - `GET <baseUrl>/v1/runtime/<target>/p<protocol>.json?sha=<sha256>`:
//!   `ChannelRuntimeManifest` whose raw bytes match `meta.sha256` and `meta.size`.
//!
//! No HTTP client, no threads, no timers, no global state: hosts drive
//! [`RuntimeChannelSession`] with `begin(now_ms)` / `advance(response, now_ms)`.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use serde::{Deserialize, Serialize};

use crate::crypto::{
    TrustedPublicKey, canonical_channel_message, decode_hex, is_valid_sha256_hex, is_valid_signature_hex,
    parse_rfc3339_utc_ms, sha256_hex, verify_ed25519_slice,
};
use crate::runtime::manifest::{AddonArtifact, RuntimeArtifact, RuntimeTarget};

pub const RUNTIME_CHANNEL_KIND: &str = "runtime";
pub const MAX_META_BYTES: u64 = 16 * 1024;
pub const MAX_MANIFEST_BYTES: u64 = 256 * 1024;
pub const SUCCESS_TTL_MS: i64 = 6 * 60 * 60 * 1000;
pub const ERROR_BACKOFF_MS: i64 = 30 * 60 * 1000;
pub const DISABLED_503_BACKOFF_MS: i64 = 6 * 60 * 60 * 1000;

static TMP_COUNTER: AtomicU64 = AtomicU64::new(0);

/// Verified runtime channel manifest served at `/v1/runtime/<target>/p<protocol>.json`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct ChannelRuntimeManifest {
    pub target: RuntimeTarget,
    pub protocol: u32,
    pub id: String,
    #[serde(default)]
    pub channel_seq: u32,
    #[serde(default)]
    pub updated_at: String,
    pub runtime: RuntimeArtifact,
    pub components: Vec<String>,
    #[serde(default)]
    pub mono: Option<AddonArtifact>,
    #[serde(default)]
    pub notes: Option<String>,
}

/// Signed metadata envelope served at `/v1/runtime/<target>/p<protocol>.meta.json`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ChannelMeta {
    pub target: RuntimeTarget,
    pub protocol: u32,
    #[serde(default)]
    pub id: String,
    pub sha256: String,
    pub size: u64,
    #[serde(default)]
    pub updated_at: String,
    #[serde(default)]
    pub expires_at: String,
    #[serde(default)]
    pub signature: Option<String>,
    #[serde(default)]
    pub key_id: Option<String>,
}

/// Single-file atomic persistence envelope pairing raw signed `meta_json` and
/// raw manifest `body_json` so crashes can never tear meta and body apart.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct SignedEnvelope {
    pub meta_json: String,
    pub body_json: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChannelSyncConfig {
    pub base_url: Option<String>,
    pub channel_dir: String,
    pub target: RuntimeTarget,
    pub protocol: u32,
    pub trusted_keys: Vec<TrustedPublicKey>,
    pub force: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HttpGetSpec {
    pub url: String,
    pub max_bytes: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HttpGetResponse {
    pub status_code: u16,
    pub body: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum ChannelSyncStatus {
    Updated,
    UpToDate,
    TtlSkip,
    NotFound,
    Disabled,
    NoUrl,
    HttpError { status: u16 },
    BodyHttpError { status: u16 },
    Rejected { reason: String },
    Error { reason: String },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
#[allow(clippy::large_enum_variant)]
pub enum ChannelSyncStep {
    Fetch { request: HttpGetSpec },
    Done { status: ChannelSyncStatus, manifest: Option<ChannelRuntimeManifest> },
}

/// Returns a canonical short status string (for logs and SDK result mapping).
#[uniffi::export]
pub fn channel_sync_status_code(status: ChannelSyncStatus) -> String {
    match status {
        ChannelSyncStatus::Updated => "updated".to_owned(),
        ChannelSyncStatus::UpToDate => "up_to_date".to_owned(),
        ChannelSyncStatus::TtlSkip => "ttl_skip".to_owned(),
        ChannelSyncStatus::NotFound => "not_found".to_owned(),
        ChannelSyncStatus::Disabled => "disabled".to_owned(),
        ChannelSyncStatus::NoUrl => "no_url".to_owned(),
        ChannelSyncStatus::HttpError { status } => format!("http_{status}"),
        ChannelSyncStatus::BodyHttpError { status } => format!("manifest_http_{status}"),
        ChannelSyncStatus::Rejected { reason } => format!("rejected_{reason}"),
        ChannelSyncStatus::Error { .. } => "error".to_owned(),
    }
}

/// Strict monotonic update ordering: prevents a stale remote manifest from
/// downgrading a newer bundled release. Uses positive `channel_seq` when both
/// sides carry it; otherwise compares `YYYY.MM-m<major>.<minor>` ids, failing
/// closed (`false`) on unparseable ids.
#[uniffi::export]
pub fn is_runtime_update_newer(
    candidate_seq: u32,
    candidate_id: String,
    candidate_runtime_name: String,
    current_seq: u32,
    current_id: String,
    current_runtime_name: String,
) -> bool {
    is_newer_update(
        candidate_seq,
        &candidate_id,
        &candidate_runtime_name,
        current_seq,
        &current_id,
        &current_runtime_name,
    )
}

pub(crate) fn is_newer_update(
    candidate_seq: u32,
    candidate_id: &str,
    candidate_runtime_name: &str,
    current_seq: u32,
    current_id: &str,
    current_runtime_name: &str,
) -> bool {
    if candidate_runtime_name == current_runtime_name && candidate_id == current_id {
        return false;
    }
    if candidate_seq > 0 && current_seq > 0 {
        return candidate_seq > current_seq;
    }
    if candidate_seq > 0 && current_seq == 0 {
        return true;
    }
    let Some(cand) = parse_recipe_version(candidate_id) else {
        return false;
    };
    let Some(curr) = parse_recipe_version(current_id) else {
        return false;
    };
    cand > curr
}

fn parse_recipe_version(id: &str) -> Option<[u32; 4]> {
    let trimmed = id.trim();
    let (ym, rest) = trimmed.split_once("-m")?;
    let (year_s, month_s) = ym.split_once('.')?;
    let (major_s, minor_s) = rest.split_once('.')?;
    if year_s.len() != 4 || month_s.len() != 2 {
        return None;
    }
    Some([year_s.parse().ok()?, month_s.parse().ok()?, major_s.parse().ok()?, minor_s.parse().ok()?])
}

#[derive(Debug)]
enum Phase {
    Initial,
    AwaitingMeta { attempt: u8 },
    AwaitingBody { attempt: u8, meta_text: String, meta: ChannelMeta },
    Finished,
}

struct SessionInner {
    config: ChannelSyncConfig,
    clean_base: String,
    phase: Phase,
}

/// Sans-I/O state machine for checking and caching one signed runtime channel.
#[derive(uniffi::Object)]
pub struct RuntimeChannelSession {
    inner: Mutex<SessionInner>,
}

#[uniffi::export]
impl RuntimeChannelSession {
    #[uniffi::constructor]
    pub fn new(config: ChannelSyncConfig) -> Arc<Self> {
        let clean_base =
            config.base_url.as_deref().map(|s| s.trim().trim_end_matches('/').to_owned()).unwrap_or_default();
        Arc::new(Self { inner: Mutex::new(SessionInner { config, clean_base, phase: Phase::Initial }) })
    }

    pub fn begin(&self, now_ms: i64) -> ChannelSyncStep {
        let mut s = self.inner.lock().expect("channel session lock poisoned");
        if !matches!(s.phase, Phase::Initial) {
            return ChannelSyncStep::Done {
                status: ChannelSyncStatus::Error { reason: "session already started".to_owned() },
                manifest: None,
            };
        }
        if s.clean_base.is_empty() {
            s.phase = Phase::Finished;
            return ChannelSyncStep::Done { status: ChannelSyncStatus::NoUrl, manifest: None };
        }
        if s.config.protocol == 0 {
            s.phase = Phase::Finished;
            return ChannelSyncStep::Done {
                status: ChannelSyncStatus::Rejected { reason: "invalid_protocol".to_owned() },
                manifest: None,
            };
        }

        let dir = Path::new(&s.config.channel_dir);
        if !s.config.force {
            let next_allowed = read_next_check_at(dir, s.config.target, s.config.protocol);
            let delta = next_allowed.saturating_sub(now_ms);
            // Ignore corrupted/future-clock-jump `.checked` markers exceeding max backoff (6h).
            if delta > 0 && delta <= DISABLED_503_BACKOFF_MS {
                s.phase = Phase::Finished;
                return ChannelSyncStep::Done { status: ChannelSyncStatus::TtlSkip, manifest: None };
            }
        }

        let url = meta_url(&s.clean_base, s.config.target, s.config.protocol);
        s.phase = Phase::AwaitingMeta { attempt: 0 };
        ChannelSyncStep::Fetch { request: HttpGetSpec { url, max_bytes: MAX_META_BYTES } }
    }

    pub fn advance(&self, response: HttpGetResponse, now_ms: i64) -> ChannelSyncStep {
        let mut s = self.inner.lock().expect("channel session lock poisoned");
        let dir = PathBuf::from(&s.config.channel_dir);
        let target = s.config.target;
        let protocol = s.config.protocol;

        let current = std::mem::replace(&mut s.phase, Phase::Finished);
        match current {
            Phase::AwaitingMeta { attempt } => {
                match response.status_code {
                    404 => {
                        let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(SUCCESS_TTL_MS));
                        return ChannelSyncStep::Done { status: ChannelSyncStatus::NotFound, manifest: None };
                    }
                    503 => {
                        let _ =
                            write_next_check_at(&dir, target, protocol, now_ms.saturating_add(DISABLED_503_BACKOFF_MS));
                        return ChannelSyncStep::Done { status: ChannelSyncStatus::Disabled, manifest: None };
                    }
                    code if !(200..=299).contains(&code) => {
                        let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                        return ChannelSyncStep::Done {
                            status: ChannelSyncStatus::HttpError { status: code },
                            manifest: None,
                        };
                    }
                    _ => {}
                }

                if response.body.len() as u64 > MAX_META_BYTES {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "meta_too_large".to_owned() },
                        manifest: None,
                    };
                }
                let Ok(meta_text) = String::from_utf8(response.body) else {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_meta_utf8".to_owned() },
                        manifest: None,
                    };
                };
                let Ok(meta) = serde_json::from_str::<ChannelMeta>(&meta_text) else {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_meta_json".to_owned() },
                        manifest: None,
                    };
                };

                if let Err(reason) = verify_channel_meta(&meta, target, protocol, &s.config.trusted_keys, Some(now_ms))
                {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done { status: ChannelSyncStatus::Rejected { reason }, manifest: None };
                }

                let expected_sha = meta.sha256.to_ascii_lowercase();
                let new_updated_ms = parse_rfc3339_utc_ms(&meta.updated_at).unwrap_or(0);
                // L1: monotonic updatedAt check against any verified cached or active envelope.
                if let Some((active_meta, _)) = load_verified_envelope_file(
                    &active_envelope_path(&dir, target, protocol),
                    target,
                    protocol,
                    &s.config.trusted_keys,
                    None,
                ) && let Some(active_updated_ms) = parse_rfc3339_utc_ms(&active_meta.updated_at)
                    && new_updated_ms < active_updated_ms
                {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "downgrade".to_owned() },
                        manifest: None,
                    };
                }
                if let Some((cached_meta, cached_manifest)) = load_verified_envelope_file(
                    &cached_envelope_path(&dir, target, protocol),
                    target,
                    protocol,
                    &s.config.trusted_keys,
                    Some(now_ms),
                ) {
                    if let Some(cached_updated_ms) = parse_rfc3339_utc_ms(&cached_meta.updated_at)
                        && new_updated_ms < cached_updated_ms
                    {
                        let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                        return ChannelSyncStep::Done {
                            status: ChannelSyncStatus::Rejected { reason: "downgrade".to_owned() },
                            manifest: None,
                        };
                    }
                    if cached_meta.sha256.eq_ignore_ascii_case(&expected_sha)
                        && cached_meta.expires_at == meta.expires_at
                    {
                        let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(SUCCESS_TTL_MS));
                        return ChannelSyncStep::Done {
                            status: ChannelSyncStatus::UpToDate,
                            manifest: Some(cached_manifest),
                        };
                    }
                }

                let url = body_url(&s.clean_base, target, protocol, &expected_sha);
                s.phase = Phase::AwaitingBody { attempt, meta_text, meta };
                ChannelSyncStep::Fetch { request: HttpGetSpec { url, max_bytes: MAX_MANIFEST_BYTES } }
            }

            Phase::AwaitingBody { attempt, meta_text, meta } => {
                if response.status_code == 409 && attempt == 0 {
                    let url = meta_url(&s.clean_base, target, protocol);
                    s.phase = Phase::AwaitingMeta { attempt: 1 };
                    return ChannelSyncStep::Fetch { request: HttpGetSpec { url, max_bytes: MAX_META_BYTES } };
                }
                if !(200..=299).contains(&response.status_code) {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::BodyHttpError { status: response.status_code },
                        manifest: None,
                    };
                }
                if response.body.len() as u64 > MAX_MANIFEST_BYTES {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "body_too_large".to_owned() },
                        manifest: None,
                    };
                }

                let expected_sha = meta.sha256.to_ascii_lowercase();
                if response.body.len() as u64 != meta.size || sha256_hex(&response.body) != expected_sha {
                    if attempt == 0 {
                        let url = meta_url(&s.clean_base, target, protocol);
                        s.phase = Phase::AwaitingMeta { attempt: 1 };
                        return ChannelSyncStep::Fetch { request: HttpGetSpec { url, max_bytes: MAX_META_BYTES } };
                    }
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "digest_mismatch".to_owned() },
                        manifest: None,
                    };
                }

                let Ok(body_text) = String::from_utf8(response.body) else {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_manifest_utf8".to_owned() },
                        manifest: None,
                    };
                };
                let Ok(manifest) = serde_json::from_str::<ChannelRuntimeManifest>(&body_text) else {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_manifest_json".to_owned() },
                        manifest: None,
                    };
                };
                if let Err(reason) = validate_channel_manifest(&manifest, target, protocol) {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done { status: ChannelSyncStatus::Rejected { reason }, manifest: None };
                }

                let envelope = SignedEnvelope { meta_json: meta_text, body_json: body_text };
                let Ok(encoded) = serde_json::to_vec(&envelope) else {
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Error { reason: "envelope serialize failed".to_owned() },
                        manifest: None,
                    };
                };
                if let Err(err) = write_atomic_fsync(&cached_envelope_path(&dir, target, protocol), &encoded) {
                    let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return ChannelSyncStep::Done {
                        status: ChannelSyncStatus::Error { reason: err.to_string() },
                        manifest: None,
                    };
                }
                let _ = write_next_check_at(&dir, target, protocol, now_ms.saturating_add(SUCCESS_TTL_MS));
                ChannelSyncStep::Done { status: ChannelSyncStatus::Updated, manifest: Some(manifest) }
            }

            Phase::Initial | Phase::Finished => ChannelSyncStep::Done {
                status: ChannelSyncStatus::Error { reason: "unexpected advance() state".to_owned() },
                manifest: None,
            },
        }
    }

    pub fn fail_transport(&self, reason: String, now_ms: i64) -> ChannelSyncStep {
        let mut s = self.inner.lock().expect("channel session lock poisoned");
        s.phase = Phase::Finished;
        let dir = Path::new(&s.config.channel_dir);
        let _ = write_next_check_at(dir, s.config.target, s.config.protocol, now_ms.saturating_add(ERROR_BACKOFF_MS));
        ChannelSyncStep::Done { status: ChannelSyncStatus::Error { reason }, manifest: None }
    }
}

fn meta_url(clean_base: &str, target: RuntimeTarget, protocol: u32) -> String {
    format!("{clean_base}/v1/runtime/{}/p{protocol}.meta.json", target.slug())
}

fn body_url(clean_base: &str, target: RuntimeTarget, protocol: u32, sha: &str) -> String {
    format!("{clean_base}/v1/runtime/{}/p{protocol}.json?sha={sha}", target.slug())
}

pub(crate) fn checked_file_path(dir: &Path, target: RuntimeTarget, protocol: u32) -> PathBuf {
    dir.join(format!("{}-p{protocol}.checked", target.slug()))
}

pub(crate) fn cached_envelope_path(dir: &Path, target: RuntimeTarget, protocol: u32) -> PathBuf {
    dir.join(format!("{}-p{protocol}.cached.json", target.slug()))
}

pub(crate) fn active_envelope_path(dir: &Path, target: RuntimeTarget, protocol: u32) -> PathBuf {
    dir.join(format!("{}-p{protocol}.active.json", target.slug()))
}

pub(crate) fn pending_envelope_path(dir: &Path, target: RuntimeTarget, protocol: u32, env_sha: &str) -> PathBuf {
    dir.join(format!("{}-p{protocol}.pending.{env_sha}.json", target.slug()))
}

/// Verifies `meta` against expected `(target, protocol)`, trusted keys, and
/// (when `enforce_not_expired_at_ms` is `Some(now_ms)`) expiry.
pub(crate) fn verify_channel_meta(
    meta: &ChannelMeta,
    expected_target: RuntimeTarget,
    expected_protocol: u32,
    trusted_keys: &[TrustedPublicKey],
    enforce_not_expired_at_ms: Option<i64>,
) -> Result<(), String> {
    if meta.target != expected_target {
        return Err("target_mismatch".to_owned());
    }
    if meta.protocol != expected_protocol {
        return Err("protocol_mismatch".to_owned());
    }
    if !is_valid_sha256_hex(&meta.sha256) {
        return Err("malformed_sha256".to_owned());
    }
    if meta.size < 2 || meta.size > MAX_MANIFEST_BYTES {
        return Err("invalid_size".to_owned());
    }
    let updated_ms = parse_rfc3339_utc_ms(&meta.updated_at).ok_or_else(|| "invalid_updated_at".to_owned())?;
    let expires_ms = parse_rfc3339_utc_ms(&meta.expires_at).ok_or_else(|| "invalid_expires_at".to_owned())?;
    if expires_ms <= updated_ms {
        return Err("invalid_expires_at".to_owned());
    }
    if let Some(now_ms) = enforce_not_expired_at_ms
        && now_ms >= expires_ms
    {
        return Err("expired".to_owned());
    }

    let sig_hex = meta.signature.as_deref().ok_or_else(|| "unsigned".to_owned())?;
    if !is_valid_signature_hex(sig_hex) {
        return Err("malformed_signature".to_owned());
    }
    let key_id = meta.key_id.as_deref().ok_or_else(|| "untrusted_key".to_owned())?;
    let key = trusted_keys.iter().find(|k| k.key_id == key_id).ok_or_else(|| "untrusted_key".to_owned())?;
    let sig_bytes = decode_hex(sig_hex).ok_or_else(|| "malformed_signature".to_owned())?;
    let payload = canonical_channel_message(
        RUNTIME_CHANNEL_KIND,
        expected_target.slug(),
        &format!("p{expected_protocol}"),
        &meta.sha256,
        meta.size,
        &meta.updated_at,
        &meta.expires_at,
    );
    if !verify_ed25519_slice(&key.public_key, &payload, &sig_bytes) {
        return Err("bad_signature".to_owned());
    }
    Ok(())
}

pub(crate) fn validate_channel_manifest(
    manifest: &ChannelRuntimeManifest,
    expected_target: RuntimeTarget,
    expected_protocol: u32,
) -> Result<(), String> {
    if manifest.target != expected_target {
        return Err("target_mismatch".to_owned());
    }
    if manifest.protocol != expected_protocol {
        return Err("protocol_mismatch".to_owned());
    }
    if manifest.id.trim().is_empty() {
        return Err("blank_id".to_owned());
    }
    if manifest.channel_seq == 0 {
        return Err("invalid_channel_seq".to_owned());
    }
    if !manifest.components.iter().any(|c| c == "wine") {
        return Err("missing_wine_component".to_owned());
    }
    let rt = &manifest.runtime;
    if rt.name.trim().is_empty()
        || !rt.url.starts_with("https://")
        || !rt.url.ends_with(&format!("/{}", rt.archive_name()))
    {
        return Err("invalid_runtime_url".to_owned());
    }
    if !is_valid_sha256_hex(&rt.sha256) {
        return Err("invalid_runtime_sha256".to_owned());
    }
    if rt.size == 0 || rt.files == 0 || rt.bytes == 0 {
        return Err("invalid_runtime_totals".to_owned());
    }
    if let Some(mono) = &manifest.mono {
        if !mono.url.starts_with("https://") {
            return Err("invalid_mono_url".to_owned());
        }
        if !is_valid_sha256_hex(&mono.sha256) {
            return Err("invalid_mono_sha256".to_owned());
        }
        if mono.size == 0 || mono.files == 0 || mono.bytes == 0 {
            return Err("invalid_mono_totals".to_owned());
        }
    }
    Ok(())
}

pub(crate) fn verify_envelope_bytes(
    raw_bytes: &[u8],
    expected_target: RuntimeTarget,
    expected_protocol: u32,
    trusted_keys: &[TrustedPublicKey],
    enforce_not_expired_at_ms: Option<i64>,
) -> Result<(ChannelMeta, ChannelRuntimeManifest), String> {
    let envelope: SignedEnvelope = serde_json::from_slice(raw_bytes).map_err(|_| "invalid_envelope_json".to_owned())?;
    let meta: ChannelMeta = serde_json::from_str(&envelope.meta_json).map_err(|_| "invalid_meta_json".to_owned())?;
    verify_channel_meta(&meta, expected_target, expected_protocol, trusted_keys, enforce_not_expired_at_ms)?;
    let body_bytes = envelope.body_json.as_bytes();
    if body_bytes.len() as u64 != meta.size || sha256_hex(body_bytes) != meta.sha256.to_ascii_lowercase() {
        return Err("digest_mismatch".to_owned());
    }
    let manifest: ChannelRuntimeManifest =
        serde_json::from_str(&envelope.body_json).map_err(|_| "invalid_manifest_json".to_owned())?;
    validate_channel_manifest(&manifest, expected_target, expected_protocol)?;
    Ok((meta, manifest))
}

pub(crate) fn load_verified_envelope_file(
    path: &Path,
    expected_target: RuntimeTarget,
    expected_protocol: u32,
    trusted_keys: &[TrustedPublicKey],
    enforce_not_expired_at_ms: Option<i64>,
) -> Option<(ChannelMeta, ChannelRuntimeManifest)> {
    let raw = fs::read(path).ok()?;
    match verify_envelope_bytes(&raw, expected_target, expected_protocol, trusted_keys, enforce_not_expired_at_ms) {
        Ok(pair) => Some(pair),
        Err(_) => {
            let _ = fs::remove_file(path);
            None
        }
    }
}

fn read_next_check_at(dir: &Path, target: RuntimeTarget, protocol: u32) -> i64 {
    fs::read_to_string(checked_file_path(dir, target, protocol))
        .ok()
        .and_then(|s| s.trim().parse::<i64>().ok())
        .unwrap_or(0)
}

fn write_next_check_at(dir: &Path, target: RuntimeTarget, protocol: u32, next_ms: i64) -> std::io::Result<()> {
    write_atomic_fsync(&checked_file_path(dir, target, protocol), next_ms.to_string().as_bytes())
}

/// Writes `bytes` to a sibling temp file, fsyncs the file, atomically renames
/// it over `path`, and fsyncs the parent directory.
pub(crate) fn write_atomic_fsync(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let parent = path.parent().ok_or_else(|| std::io::Error::other("path has no parent directory"))?;
    fs::create_dir_all(parent)?;
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("file");
    let seq = TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let tmp = parent.join(format!(".{name}.{}.{seq}.tmp", std::process::id()));
    let write_res = (|| {
        let mut f = fs::OpenOptions::new().write(true).create_new(true).open(&tmp)?;
        f.write_all(bytes)?;
        f.sync_all()?;
        Ok::<(), std::io::Error>(())
    })();
    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    if let Err(err) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    fsync_dir(parent);
    Ok(())
}

pub(crate) fn fsync_dir(dir: &Path) {
    if let Ok(d) = fs::File::open(dir) {
        let _ = d.sync_all();
    }
}
