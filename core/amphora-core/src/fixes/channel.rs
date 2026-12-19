//! Sans-I/O signed per-game fixes channel (`amphora-channel-v1`, `kind=fixes`,
//! `target=all`, `slot=v1`) with full-snapshot semantics, monotonic `channelSeq`
//! anti-downgrade, `expiresAt` verification, and per-target sanitization.
//!
//! Full-snapshot semantics:
//! - `load_cached_fixes` returns `None` when no verified OTA snapshot is cached
//!   (or was purged on tamper / `fixesSeq` catch-up) → host uses bundled fixes.
//! - `load_cached_fixes` returns `Some(FixesSnapshot { fixes: vec![], .. })` when
//!   a verified OTA snapshot explicitly removes all fixes → host MUST replace
//!   the bundled layer with `[]` rather than falling back to bundled fixes.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use serde::{Deserialize, Serialize};

use crate::crypto::{
    TrustedPublicKey, canonical_channel_message, decode_hex, is_valid_sha256_hex, is_valid_signature_hex,
    parse_rfc3339_utc_ms, sha256_hex, verify_ed25519_slice,
};
use crate::fixes::model::{GameFix, parse_game_fix_value, sanitize_fixes_for_target_slice};
use crate::runtime::channel::{
    ChannelSyncStatus, DISABLED_503_BACKOFF_MS, ERROR_BACKOFF_MS, HttpGetResponse, HttpGetSpec, MAX_META_BYTES,
    SUCCESS_TTL_MS, SignedEnvelope, write_atomic_fsync,
};
use crate::runtime::manifest::RuntimeTarget;

pub const MAX_FIXES_BUNDLE_BYTES: u64 = 1024 * 1024;
const FIXES_KIND: &str = "fixes";
const FIXES_TARGET: &str = "all";
const FIXES_SLOT: &str = "v1";
const ENVELOPE_FILE: &str = "v1.envelope.json";
const CHECKED_FILE: &str = "v1.checked";
const FIXES_LOCK_FILE: &str = ".fixes.lock";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct FixesChannelMeta {
    #[serde(default)]
    kind: String,
    #[serde(default)]
    target: String,
    #[serde(default)]
    slot: String,
    #[serde(default)]
    channel_seq: u32,
    sha256: String,
    size: u64,
    #[serde(default)]
    updated_at: String,
    #[serde(default)]
    expires_at: String,
    #[serde(default)]
    signature: Option<String>,
    #[serde(default)]
    key_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct FixesBundleRaw {
    #[serde(default)]
    channel_seq: u32,
    #[serde(default)]
    updated_at: String,
    fixes: Vec<serde_json::Value>,
}

struct ParsedFixesBundle {
    channel_seq: u32,
    fixes: Vec<GameFix>,
}

fn parse_fixes_bundle(body_json: &str) -> Result<ParsedFixesBundle, ()> {
    let raw: FixesBundleRaw = serde_json::from_str(body_json).map_err(|_| ())?;
    let fixes = raw.fixes.into_iter().filter_map(parse_game_fix_value).collect();
    Ok(ParsedFixesBundle { channel_seq: raw.channel_seq, fixes })
}

/// Verified, target-filtered OTA fixes snapshot.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FixesSnapshot {
    pub channel_seq: u32,
    pub updated_at: String,
    pub expires_at: String,
    pub fixes: Vec<GameFix>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FixesSyncConfig {
    pub base_url: Option<String>,
    pub fixes_dir: String,
    pub target: RuntimeTarget,
    pub trusted_keys: Vec<TrustedPublicKey>,
    /// Floor from `recipe.json` (`fixesSeq`): OTA snapshots are accepted only
    /// when `channel_seq > min_channel_seq`, so newer bundled fixes are never
    /// overwritten by an older or equal live OTA.
    pub min_channel_seq: u32,
    pub force: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
#[allow(clippy::large_enum_variant)]
pub enum FixesSyncStep {
    Fetch { request: HttpGetSpec },
    Done { status: ChannelSyncStatus, snapshot: Option<FixesSnapshot> },
}

enum Phase {
    Initial,
    AwaitingMeta { clean_base: String, attempt: u8 },
    AwaitingBody { clean_base: String, attempt: u8, meta_text: String, meta: Box<FixesChannelMeta> },
    Finished,
}

struct SessionInner {
    config: FixesSyncConfig,
    phase: Phase,
}

/// Sans-I/O state machine driving `/v1/fixes/v1.{meta.json,json}` sync.
#[derive(uniffi::Object)]
pub struct FixesChannelSession {
    inner: Mutex<SessionInner>,
}

#[uniffi::export]
impl FixesChannelSession {
    #[uniffi::constructor]
    pub fn new(config: FixesSyncConfig) -> Self {
        Self { inner: Mutex::new(SessionInner { config, phase: Phase::Initial }) }
    }

    pub fn begin(&self, now_ms: i64) -> FixesSyncStep {
        let mut s = self.inner.lock().expect("fixes channel session lock poisoned");
        let clean_base = s.config.base_url.as_deref().unwrap_or("").trim().trim_end_matches('/').to_owned();
        if clean_base.is_empty() {
            s.phase = Phase::Finished;
            return FixesSyncStep::Done { status: ChannelSyncStatus::NoUrl, snapshot: None };
        }
        let dir = Path::new(&s.config.fixes_dir);

        if !s.config.force {
            let next_allowed = read_next_check_at(dir);
            if next_allowed > now_ms && next_allowed <= now_ms.saturating_add(SUCCESS_TTL_MS) {
                s.phase = Phase::Finished;
                return FixesSyncStep::Done { status: ChannelSyncStatus::TtlSkip, snapshot: None };
            }
        }
        s.phase = Phase::AwaitingMeta { clean_base: clean_base.clone(), attempt: 0 };
        FixesSyncStep::Fetch { request: HttpGetSpec { url: meta_url(&clean_base), max_bytes: MAX_META_BYTES } }
    }

    pub fn advance(&self, response: HttpGetResponse, now_ms: i64) -> FixesSyncStep {
        let mut s = self.inner.lock().expect("fixes channel session lock poisoned");
        let dir = PathBuf::from(&s.config.fixes_dir);
        let target = s.config.target;
        let trusted_keys = s.config.trusted_keys.clone();
        let min_channel_seq = s.config.min_channel_seq;

        let phase = std::mem::replace(&mut s.phase, Phase::Finished);
        match phase {
            Phase::AwaitingMeta { clean_base, attempt } => {
                match response.status_code {
                    404 => {
                        let _ = write_next_check_at(&dir, now_ms.saturating_add(SUCCESS_TTL_MS));
                        return FixesSyncStep::Done { status: ChannelSyncStatus::NotFound, snapshot: None };
                    }
                    503 => {
                        let _ = write_next_check_at(&dir, now_ms.saturating_add(DISABLED_503_BACKOFF_MS));
                        return FixesSyncStep::Done { status: ChannelSyncStatus::Disabled, snapshot: None };
                    }
                    c if !(200..=299).contains(&c) => {
                        let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                        return FixesSyncStep::Done {
                            status: ChannelSyncStatus::HttpError { status: c },
                            snapshot: None,
                        };
                    }
                    _ => {}
                }
                let Ok(meta_text) = String::from_utf8(response.body) else {
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_utf8".to_owned() },
                        snapshot: None,
                    };
                };
                let Ok(meta) = serde_json::from_str::<FixesChannelMeta>(&meta_text) else {
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_meta_json".to_owned() },
                        snapshot: None,
                    };
                };
                if let Err(reason) = verify_fixes_meta(&meta, &trusted_keys, Some(now_ms)) {
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done { status: ChannelSyncStatus::Rejected { reason }, snapshot: None };
                }

                if meta.channel_seq <= min_channel_seq {
                    // Bundled fixes in recipe.json are already equal to or newer than live OTA.
                    let _lock = acquire_fixes_lock(&dir);
                    if let Some((cached_meta, _)) = load_verified_envelope(&dir, &trusted_keys)
                        && cached_meta.channel_seq <= min_channel_seq
                    {
                        let _ = fs::remove_file(dir.join(ENVELOPE_FILE));
                    }
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(SUCCESS_TTL_MS));
                    return FixesSyncStep::Done { status: ChannelSyncStatus::UpToDate, snapshot: None };
                }

                let cached = load_verified_envelope(&dir, &trusted_keys);
                if let Some((cached_meta, _)) = &cached {
                    let incoming_ts = parse_rfc3339_utc_ms(&meta.updated_at).unwrap_or(0);
                    let cached_ts = parse_rfc3339_utc_ms(&cached_meta.updated_at).unwrap_or(0);
                    if meta.channel_seq < cached_meta.channel_seq
                        || (meta.channel_seq == cached_meta.channel_seq && incoming_ts < cached_ts)
                    {
                        let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                        return FixesSyncStep::Done {
                            status: ChannelSyncStatus::Rejected { reason: "downgrade".to_owned() },
                            snapshot: None,
                        };
                    }
                    let cached_exp_ms = parse_rfc3339_utc_ms(&cached_meta.expires_at).unwrap_or(0);
                    let incoming_exp_ms = parse_rfc3339_utc_ms(&meta.expires_at).unwrap_or(0);
                    if cached_meta.sha256.eq_ignore_ascii_case(&meta.sha256)
                        && cached_meta.channel_seq == meta.channel_seq
                        && cached_exp_ms > now_ms
                        && incoming_exp_ms <= cached_exp_ms
                    {
                        let _ = write_next_check_at(&dir, now_ms.saturating_add(SUCCESS_TTL_MS));
                        return FixesSyncStep::Done { status: ChannelSyncStatus::UpToDate, snapshot: None };
                    }
                }

                let expected_sha = meta.sha256.to_ascii_lowercase();
                s.phase =
                    Phase::AwaitingBody { clean_base: clean_base.clone(), attempt, meta_text, meta: Box::new(meta) };
                FixesSyncStep::Fetch {
                    request: HttpGetSpec {
                        url: body_url(&clean_base, &expected_sha),
                        max_bytes: MAX_FIXES_BUNDLE_BYTES,
                    },
                }
            }
            Phase::AwaitingBody { clean_base, attempt, meta_text, meta } => {
                if response.status_code == 409 && attempt == 0 {
                    s.phase = Phase::AwaitingMeta { clean_base: clean_base.clone(), attempt: 1 };
                    return FixesSyncStep::Fetch {
                        request: HttpGetSpec { url: meta_url(&clean_base), max_bytes: MAX_META_BYTES },
                    };
                }
                if !(200..=299).contains(&response.status_code) {
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::BodyHttpError { status: response.status_code },
                        snapshot: None,
                    };
                }
                let expected_sha = meta.sha256.to_ascii_lowercase();
                if response.body.len() as u64 != meta.size || sha256_hex(&response.body) != expected_sha {
                    if attempt == 0 {
                        s.phase = Phase::AwaitingMeta { clean_base: clean_base.clone(), attempt: 1 };
                        return FixesSyncStep::Fetch {
                            request: HttpGetSpec { url: meta_url(&clean_base), max_bytes: MAX_META_BYTES },
                        };
                    }
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "digest_mismatch".to_owned() },
                        snapshot: None,
                    };
                }
                let Ok(body_text) = String::from_utf8(response.body) else {
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_utf8".to_owned() },
                        snapshot: None,
                    };
                };
                let Ok(bundle) = parse_fixes_bundle(&body_text) else {
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "invalid_bundle_json".to_owned() },
                        snapshot: None,
                    };
                };
                if bundle.channel_seq != meta.channel_seq || bundle.channel_seq == 0 {
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::Rejected { reason: "channel_seq_mismatch".to_owned() },
                        snapshot: None,
                    };
                }

                let envelope = SignedEnvelope { meta_json: meta_text, body_json: body_text };
                let Ok(envelope_bytes) = serde_json::to_vec(&envelope) else {
                    return FixesSyncStep::Done {
                        status: ChannelSyncStatus::Error { reason: "envelope serialization failed".to_owned() },
                        snapshot: None,
                    };
                };
                {
                    let _lock = acquire_fixes_lock(&dir);
                    // Re-check persisted floor under lock so overlapping syncs cannot overwrite seq N+1 with seq N.
                    if let Some((cached_meta, _)) = load_verified_envelope(&dir, &trusted_keys) {
                        let incoming_ts = parse_rfc3339_utc_ms(&meta.updated_at).unwrap_or(0);
                        let cached_ts = parse_rfc3339_utc_ms(&cached_meta.updated_at).unwrap_or(0);
                        if meta.channel_seq < cached_meta.channel_seq
                            || (meta.channel_seq == cached_meta.channel_seq && incoming_ts < cached_ts)
                        {
                            let _ = write_next_check_at(&dir, now_ms.saturating_add(SUCCESS_TTL_MS));
                            return FixesSyncStep::Done { status: ChannelSyncStatus::UpToDate, snapshot: None };
                        }
                    }
                    if let Err(err) = write_atomic_fsync(&dir.join(ENVELOPE_FILE), &envelope_bytes) {
                        return FixesSyncStep::Done {
                            status: ChannelSyncStatus::Error { reason: err.to_string() },
                            snapshot: None,
                        };
                    }
                    let _ = write_next_check_at(&dir, now_ms.saturating_add(SUCCESS_TTL_MS));
                }
                let filtered = sanitize_fixes_for_target_slice(&bundle.fixes, target);
                FixesSyncStep::Done {
                    status: ChannelSyncStatus::Updated,
                    snapshot: Some(FixesSnapshot {
                        channel_seq: meta.channel_seq,
                        updated_at: meta.updated_at,
                        expires_at: meta.expires_at,
                        fixes: filtered,
                    }),
                }
            }
            Phase::Initial | Phase::Finished => FixesSyncStep::Done {
                status: ChannelSyncStatus::Error { reason: "unexpected fixes channel session state".to_owned() },
                snapshot: None,
            },
        }
    }

    pub fn fail_transport(&self, reason: String, now_ms: i64) -> FixesSyncStep {
        let mut s = self.inner.lock().expect("fixes channel session lock poisoned");
        s.phase = Phase::Finished;
        let dir = Path::new(&s.config.fixes_dir);
        let _ = write_next_check_at(dir, now_ms.saturating_add(ERROR_BACKOFF_MS));
        FixesSyncStep::Done { status: ChannelSyncStatus::Error { reason }, snapshot: None }
    }
}

/// Loads the verified local OTA fixes snapshot for `target`.
///
/// - Returns `None` when no cached snapshot exists, when the cached snapshot's
///   `channel_seq <= min_channel_seq` (bundled fixes caught up -> purges stale
///   OTA cache + `.checked`), or when on-disk data fails signature/digest
///   verification (purging corrupt envelope + `.checked`).
/// - Returns `Some(FixesSnapshot)` (even when `fixes` is empty!) when a verified
///   snapshot newer than `min_channel_seq` is present on disk, surviving offline
///   past `expiresAt`.
#[uniffi::export]
pub fn load_cached_fixes(
    fixes_dir: String,
    target: RuntimeTarget,
    trusted_keys: Vec<TrustedPublicKey>,
    min_channel_seq: u32,
) -> Option<FixesSnapshot> {
    let dir = Path::new(&fixes_dir);
    let _lock = acquire_fixes_lock(dir);
    let (meta, bundle) = load_verified_envelope(dir, &trusted_keys)?;
    if meta.channel_seq <= min_channel_seq {
        purge_envelope_and_checked(dir);
        return None;
    }
    let filtered = sanitize_fixes_for_target_slice(&bundle.fixes, target);
    Some(FixesSnapshot {
        channel_seq: meta.channel_seq,
        updated_at: meta.updated_at,
        expires_at: meta.expires_at,
        fixes: filtered,
    })
}

fn meta_url(clean_base: &str) -> String {
    format!("{clean_base}/v1/fixes/v1.meta.json")
}

fn body_url(clean_base: &str, sha: &str) -> String {
    format!("{clean_base}/v1/fixes/v1.json?sha={sha}")
}

fn verify_fixes_meta(
    meta: &FixesChannelMeta,
    trusted_keys: &[TrustedPublicKey],
    enforce_not_expired_at_ms: Option<i64>,
) -> Result<(), String> {
    if meta.kind != FIXES_KIND || meta.target != FIXES_TARGET || meta.slot != FIXES_SLOT {
        return Err("channel_scope_mismatch".to_owned());
    }
    if meta.channel_seq == 0 {
        return Err("invalid_channel_seq".to_owned());
    }
    if !is_valid_sha256_hex(&meta.sha256) {
        return Err("malformed_sha256".to_owned());
    }
    if meta.size < 2 || meta.size > MAX_FIXES_BUNDLE_BYTES {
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
    let key_id = meta.key_id.as_deref().ok_or_else(|| "untrusted_key".to_owned())?;
    let key = trusted_keys.iter().find(|k| k.key_id == key_id).ok_or_else(|| "untrusted_key".to_owned())?;
    if !is_valid_signature_hex(sig_hex) {
        return Err("malformed_signature".to_owned());
    }
    let sig = decode_hex(sig_hex).ok_or_else(|| "malformed_signature".to_owned())?;
    let msg = canonical_channel_message(
        FIXES_KIND,
        FIXES_TARGET,
        FIXES_SLOT,
        &meta.sha256,
        meta.size,
        &meta.updated_at,
        &meta.expires_at,
    );
    if !verify_ed25519_slice(&key.public_key, &msg, &sig) {
        return Err("bad_signature".to_owned());
    }
    Ok(())
}

fn load_verified_envelope(
    dir: &Path,
    trusted_keys: &[TrustedPublicKey],
) -> Option<(FixesChannelMeta, ParsedFixesBundle)> {
    let path = dir.join(ENVELOPE_FILE);
    let raw = fs::read(&path).ok()?;
    let verified = (|| -> Result<(FixesChannelMeta, ParsedFixesBundle), String> {
        let envelope: SignedEnvelope = serde_json::from_slice(&raw).map_err(|_| "invalid_envelope".to_owned())?;
        let meta: FixesChannelMeta =
            serde_json::from_str(&envelope.meta_json).map_err(|_| "invalid_meta".to_owned())?;
        verify_fixes_meta(&meta, trusted_keys, None)?;
        let body_bytes = envelope.body_json.as_bytes();
        if body_bytes.len() as u64 != meta.size || sha256_hex(body_bytes) != meta.sha256.to_ascii_lowercase() {
            return Err("digest_mismatch".to_owned());
        }
        let bundle = parse_fixes_bundle(&envelope.body_json).map_err(|_| "invalid_bundle".to_owned())?;
        if bundle.channel_seq != meta.channel_seq || bundle.channel_seq == 0 {
            return Err("channel_seq_mismatch".to_owned());
        }
        Ok((meta, bundle))
    })();
    match verified {
        Ok(pair) => Some(pair),
        Err(_) => {
            purge_envelope_and_checked(dir);
            None
        }
    }
}

fn purge_envelope_and_checked(dir: &Path) {
    let _ = fs::remove_file(dir.join(ENVELOPE_FILE));
    let _ = fs::remove_file(dir.join(CHECKED_FILE));
}

fn acquire_fixes_lock(dir: &Path) -> Option<fs::File> {
    if !dir.exists() && fs::create_dir_all(dir).is_err() {
        return None;
    }
    let file = fs::OpenOptions::new()
        .create(true)
        .read(true)
        .write(true)
        .truncate(false)
        .open(dir.join(FIXES_LOCK_FILE))
        .ok()?;
    if file.lock().is_ok() { Some(file) } else { None }
}

fn read_next_check_at(dir: &Path) -> i64 {
    fs::read_to_string(dir.join(CHECKED_FILE)).ok().and_then(|s| s.trim().parse::<i64>().ok()).unwrap_or(0)
}

fn write_next_check_at(dir: &Path, next_ms: i64) -> std::io::Result<()> {
    write_atomic_fsync(&dir.join(CHECKED_FILE), next_ms.to_string().as_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signer, SigningKey};

    fn test_keys() -> (SigningKey, Vec<TrustedPublicKey>) {
        let sk = SigningKey::from_bytes(&[0x42u8; 32]);
        let pk = sk.verifying_key().to_bytes().to_vec();
        (sk, vec![TrustedPublicKey { key_id: "k1".to_owned(), public_key: pk }])
    }

    fn sign_bundle(sk: &SigningKey, seq: u32, updated_at: &str, expires_at: &str, body_json: &str) -> String {
        let sha = sha256_hex(body_json.as_bytes());
        let size = body_json.len() as u64;
        let msg = canonical_channel_message("fixes", "all", "v1", &sha, size, updated_at, expires_at);
        let sig = crate::crypto::hex_encode(&sk.sign(&msg).to_bytes());
        serde_json::json!({
            "kind": "fixes",
            "target": "all",
            "slot": "v1",
            "channelSeq": seq,
            "sha256": sha,
            "size": size,
            "updatedAt": updated_at,
            "expiresAt": expires_at,
            "signature": sig,
            "keyId": "k1"
        })
        .to_string()
    }

    #[test]
    fn full_snapshot_empty_ota_freshness_floor_and_anti_downgrade() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("fixes");
        let (sk, keys) = test_keys();
        let now_ms = parse_rfc3339_utc_ms("2026-12-20T00:00:00Z").unwrap();

        // 1. Before sync: load_cached_fixes returns None (host uses bundled fixes).
        assert!(
            load_cached_fixes(dir.to_string_lossy().into_owned(), RuntimeTarget::AndroidArm64Bionic, keys.clone(), 1,)
                .is_none()
        );

        // 2. H1 freshness floor: live seq=1 <= bundled min_channel_seq=1 -> UpToDate (keeps bundled!).
        let body1 =
            serde_json::json!({ "channelSeq": 1, "updatedAt": "2026-12-18T10:00:00Z", "fixes": [] }).to_string();
        let meta1 = sign_bundle(&sk, 1, "2026-12-18T10:00:00Z", "2027-01-17T10:00:00Z", &body1);
        let s_floor = FixesChannelSession::new(FixesSyncConfig {
            base_url: Some("https://cache.test".to_owned()),
            fixes_dir: dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::MacosArm64Darwin,
            trusted_keys: keys.clone(),
            min_channel_seq: 1,
            force: true,
        });
        assert!(matches!(s_floor.begin(now_ms), FixesSyncStep::Fetch { .. }));
        let floor_done =
            s_floor.advance(HttpGetResponse { status_code: 200, body: meta1.clone().into_bytes() }, now_ms);
        assert!(matches!(floor_done, FixesSyncStep::Done { status: ChannelSyncStatus::UpToDate, snapshot: None }));
        assert!(!dir.join(ENVELOPE_FILE).exists());

        // 3. Sync seq=2 (> min_channel_seq=1) with 1 cross-platform fix + 1 Android-only touch fix.
        let body2 = serde_json::json!({
            "channelSeq": 2,
            "updatedAt": "2026-12-19T10:00:00Z",
            "fixes": [
                {
                    "match": { "steamAppId": 250900 },
                    "values": { "fex.tso": "off" },
                    "reason": "Cross-platform",
                    "source": "test"
                },
                {
                    "match": { "exeName": "RedAlert.exe" },
                    "values": { "input.touch": "rts" },
                    "reason": "Android touch",
                    "source": "test"
                }
            ]
        })
        .to_string();
        let meta2 = sign_bundle(&sk, 2, "2026-12-19T10:00:00Z", "2027-01-18T10:00:00Z", &body2);

        let session = FixesChannelSession::new(FixesSyncConfig {
            base_url: Some("https://cache.test".to_owned()),
            fixes_dir: dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::MacosArm64Darwin,
            trusted_keys: keys.clone(),
            min_channel_seq: 1,
            force: true,
        });
        assert!(matches!(session.begin(now_ms), FixesSyncStep::Fetch { .. }));
        assert!(matches!(
            session.advance(HttpGetResponse { status_code: 200, body: meta2.into_bytes() }, now_ms),
            FixesSyncStep::Fetch { .. }
        ));
        let done = session.advance(HttpGetResponse { status_code: 200, body: body2.into_bytes() }, now_ms);
        match done {
            FixesSyncStep::Done { status: ChannelSyncStatus::Updated, snapshot: Some(snap) } => {
                assert_eq!(snap.channel_seq, 2);
                assert_eq!(snap.fixes.len(), 1);
                assert_eq!(snap.fixes[0].match_rule.steam_app_id, Some(250900));
            }
            other => panic!("unexpected step: {other:?}"),
        }

        // 4. Attempting downgrade to seq=1 (with min_channel_seq=0) is rejected.
        let s_down = FixesChannelSession::new(FixesSyncConfig {
            base_url: Some("https://cache.test".to_owned()),
            fixes_dir: dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            trusted_keys: keys.clone(),
            min_channel_seq: 0,
            force: true,
        });
        s_down.begin(now_ms);
        let rej = s_down.advance(HttpGetResponse { status_code: 200, body: meta1.into_bytes() }, now_ms);
        assert!(
            matches!(rej, FixesSyncStep::Done { status: ChannelSyncStatus::Rejected { ref reason }, .. } if reason == "downgrade")
        );

        // 5. Sync seq=3 with EMPTY fixes array -> full-snapshot semantics returns Some(empty)!
        let body3 =
            serde_json::json!({ "channelSeq": 3, "updatedAt": "2026-12-19T12:00:00Z", "fixes": [] }).to_string();
        let meta3 = sign_bundle(&sk, 3, "2026-12-19T12:00:00Z", "2027-01-18T12:00:00Z", &body3);
        let s_empty = FixesChannelSession::new(FixesSyncConfig {
            base_url: Some("https://cache.test".to_owned()),
            fixes_dir: dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            trusted_keys: keys.clone(),
            min_channel_seq: 1,
            force: true,
        });
        s_empty.begin(now_ms);
        s_empty.advance(HttpGetResponse { status_code: 200, body: meta3.into_bytes() }, now_ms);
        let done3 = s_empty.advance(HttpGetResponse { status_code: 200, body: body3.into_bytes() }, now_ms);
        match done3 {
            FixesSyncStep::Done { status: ChannelSyncStatus::Updated, snapshot: Some(snap) } => {
                assert_eq!(snap.channel_seq, 3);
                assert!(snap.fixes.is_empty());
            }
            other => panic!("unexpected step: {other:?}"),
        }
        let reloaded =
            load_cached_fixes(dir.to_string_lossy().into_owned(), RuntimeTarget::AndroidArm64Bionic, keys.clone(), 1)
                .expect("empty verified snapshot must return Some, not None");
        assert!(reloaded.fixes.is_empty());

        // 6. App upgrade shipping fixesSeq=3 (>= cached seq 3) purges stale OTA + .checked and returns None.
        assert!(
            load_cached_fixes(dir.to_string_lossy().into_owned(), RuntimeTarget::AndroidArm64Bionic, keys, 3,)
                .is_none()
        );
        assert!(!dir.join(ENVELOPE_FILE).exists());
        assert!(!dir.join(CHECKED_FILE).exists());
    }

    #[test]
    fn resilient_per_entry_parsing_and_real_repo_fixes_dir() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("fixes-resilient");
        let (sk, keys) = test_keys();
        let now_ms = parse_rfc3339_utc_ms("2026-12-20T00:00:00Z").unwrap();

        // H2: Mix all poison inputs alongside one valid fix + one max-u32 DWORD fix
        let poison_body = serde_json::json!({
            "channelSeq": 2,
            "updatedAt": "2026-12-19T10:00:00Z",
            "fixes": [
                { "match": { "steamAppId": 1 }, "platforms": ["linux-x86_64"], "values": { "fex.tso": "off" }, "reason": "future platform", "source": "s" },
                { "match": { "steamAppId": 2 }, "registry": null, "values": { "fex.tso": "off" }, "reason": "null reg", "source": "s" },
                { "match": { "steamAppId": 3 }, "platforms": null, "values": { "fex.tso": "off" }, "reason": "null plat", "source": "s" },
                { "match": { "steamAppId": 4 }, "values": { "fex.tso": "off" }, "reason": "missing source" },
                { "match": { "steamAppId": 5 }, "values": { "fex.tso": 123 }, "reason": "non-str value", "source": "s" },
                { "match": { "steamAppId": 6 }, "registry": [{ "hive": "HKCR", "keyPath": "X" }], "reason": "unknown hive", "source": "s" },
                {
                    "match": { "steamAppId": 7 },
                    "platforms": ["android-arm64-bionic", "linux-x86_64"],
                    "registry": [{ "hive": "HKCU", "keyPath": "Software\\X", "valueName": "Mask", "dwordValue": 4294967295u32 }],
                    "reason": "u32 max + mixed known/unknown platforms",
                    "source": "s"
                },
                {
                    "match": { "steamAppId": 8 },
                    "values": { "fex.tso": "off" },
                    "reason": "valid cross-platform",
                    "source": "s"
                }
            ]
        })
        .to_string();
        let meta = sign_bundle(&sk, 2, "2026-12-19T10:00:00Z", "2027-01-18T10:00:00Z", &poison_body);
        let session = FixesChannelSession::new(FixesSyncConfig {
            base_url: Some("https://cache.test".to_owned()),
            fixes_dir: dir.to_string_lossy().into_owned(),
            target: RuntimeTarget::AndroidArm64Bionic,
            trusted_keys: keys.clone(),
            min_channel_seq: 1,
            force: true,
        });
        session.begin(now_ms);
        session.advance(HttpGetResponse { status_code: 200, body: meta.into_bytes() }, now_ms);
        let done = session.advance(HttpGetResponse { status_code: 200, body: poison_body.into_bytes() }, now_ms);
        match done {
            FixesSyncStep::Done { status: ChannelSyncStatus::Updated, snapshot: Some(snap) } => {
                let ids: Vec<Option<u64>> = snap.fixes.iter().map(|f| f.match_rule.steam_app_id).collect();
                assert_eq!(ids, vec![Some(7), Some(8)]);
                assert_eq!(snap.fixes[0].registry[0].dword_value, Some(u32::MAX));
            }
            other => panic!("expected resilient Updated, got {other:?}"),
        }

        // Verify tampering deletes BOTH v1.envelope.json AND v1.checked (M2)
        fs::write(dir.join(ENVELOPE_FILE), b"{tampered").unwrap();
        assert!(dir.join(CHECKED_FILE).exists());
        assert!(
            load_cached_fixes(dir.to_string_lossy().into_owned(), RuntimeTarget::AndroidArm64Bionic, keys, 1).is_none()
        );
        assert!(!dir.join(ENVELOPE_FILE).exists());
        assert!(!dir.join(CHECKED_FILE).exists());

        // Verify all real repo fixes/*.json parse cleanly through the OTA bundle parser!
        let repo_fixes_dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../fixes");
        if repo_fixes_dir.is_dir() {
            let mut raw_entries: Vec<serde_json::Value> = Vec::new();
            let mut paths: Vec<PathBuf> =
                fs::read_dir(&repo_fixes_dir).unwrap().filter_map(|e| e.ok().map(|e| e.path())).collect();
            paths.sort();
            for p in paths {
                if p.extension().and_then(|s| s.to_str()) == Some("json") {
                    raw_entries.push(serde_json::from_str(&fs::read_to_string(&p).unwrap()).unwrap());
                }
            }
            let total = raw_entries.len();
            assert!(total >= 200, "expected >=200 repo fixes, found {total}");
            let bundle_str = serde_json::json!({
                "channelSeq": 2,
                "updatedAt": "2026-12-20T00:00:00Z",
                "fixes": raw_entries
            })
            .to_string();
            let parsed = parse_fixes_bundle(&bundle_str).unwrap();
            assert_eq!(parsed.fixes.len(), total);
            let android = sanitize_fixes_for_target_slice(&parsed.fixes, RuntimeTarget::AndroidArm64Bionic);
            let macos = sanitize_fixes_for_target_slice(&parsed.fixes, RuntimeTarget::MacosArm64Darwin);
            assert_eq!(android.len(), total);
            assert!(macos.len() > 200 && macos.len() < android.len());
        }
    }
}
