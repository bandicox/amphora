//! Signed Wasm plugin package manifest, strict Ed25519 verification, and
//! browser-model domain / secret-slot permission guards.

use serde::{Deserialize, Serialize};

use crate::crypto::{decode_hex, is_valid_sha256_hex, is_valid_signature_hex, sha256_hex, verify_ed25519_slice};
use crate::plugin::runtime::PluginRuntimeError;

/// Domain separation prefix for plugin package manifest signatures.
pub const PLUGIN_SIGNING_DOMAIN: &str = "amphora-plugin-v1";

/// Hard ceiling on `.wasm` module size (4 MiB).
pub const MAX_WASM_MODULE_BYTES: u64 = 4 * 1024 * 1024;
/// Minimum allowed guest linear memory limit (64 KiB = 1 Wasm page).
pub const MIN_PLUGIN_MEMORY_BYTES: u32 = 64 * 1024;
/// Default guest linear memory limit (8 MiB).
pub const DEFAULT_PLUGIN_MEMORY_BYTES: u32 = 8 * 1024 * 1024;
/// Hard ceiling on guest linear memory limit (128 MiB — Stage E1 recalibrated for large manifests).
pub const MAX_PLUGIN_MEMORY_BYTES: u32 = 128 * 1024 * 1024;
/// Default fuel budget per `amphora_handle` invocation (2.5B — Stage E1 recalibrated).
pub const DEFAULT_PLUGIN_FUEL_PER_CALL: u64 = 2_500_000_000;
/// Hard ceiling on fuel budget per `amphora_handle` invocation (25B — Stage E1 recalibrated).
pub const MAX_PLUGIN_FUEL_PER_CALL: u64 = 25_000_000_000;

const MAX_ALLOWED_DOMAINS: usize = 32;
const MAX_SECRET_DOMAINS: usize = 8;
const MAX_SECRET_SLOTS: usize = 16;

fn default_memory_bytes() -> u32 {
    DEFAULT_PLUGIN_MEMORY_BYTES
}

fn default_fuel_per_call() -> u64 {
    DEFAULT_PLUGIN_FUEL_PER_CALL
}

/// Signed metadata describing a sandboxed Wasm plugin package and its declared
/// permissions (displayed to the user in plain language before installation).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct PluginPackageManifest {
    pub plugin_id: String,
    pub version: String,
    pub display_name: String,
    #[serde(default)]
    pub summary: String,
    #[serde(default)]
    pub homepage: String,
    pub publisher_key_id: String,
    pub publisher_public_key_hex: String,
    pub wasm_sha256: String,
    pub wasm_size: u64,
    #[serde(default)]
    pub allowed_domains: Vec<String>,
    #[serde(default)]
    pub secret_domains: Vec<String>,
    #[serde(default)]
    pub secret_slots: Vec<String>,
    #[serde(default)]
    pub capabilities: Vec<String>,
    #[serde(default = "default_memory_bytes")]
    pub max_memory_bytes: u32,
    #[serde(default = "default_fuel_per_call")]
    pub max_fuel_per_call: u64,
    #[serde(default)]
    pub min_host_protocol_version: u32,
    #[serde(default)]
    pub allow_secret_read: bool,
}

impl PluginPackageManifest {
    /// Parses, validates, and verifies the Ed25519 signature over `manifest_json`
    /// plus `wasm_bytes` SHA-256 and exact byte length.
    ///
    /// When `trusted_public_keys_hex` is non-empty, `publisher_public_key_hex` must
    /// match one of those trusted keys. When empty (user-confirmed sideload), the
    /// manifest must still carry a valid Ed25519 signature matching its own
    /// `publisher_public_key_hex`, which becomes the pinned scope key.
    pub fn parse_and_verify(
        manifest_json: &str,
        signature_hex: &str,
        wasm_bytes: &[u8],
        trusted_public_keys_hex: &[String],
    ) -> Result<Self, PluginRuntimeError> {
        let manifest: Self = serde_json::from_str(manifest_json)
            .map_err(|e| PluginRuntimeError::InvalidManifest { reason: format!("invalid manifest JSON: {e}") })?;
        manifest.validate_fields()?;

        let sig_hex = signature_hex.trim();
        if !is_valid_signature_hex(sig_hex) {
            return Err(PluginRuntimeError::SignatureInvalid {
                reason: "signature must be 128 hex characters".to_owned(),
            });
        }
        let pk_bytes = decode_hex(&manifest.publisher_public_key_hex).ok_or_else(|| {
            PluginRuntimeError::InvalidManifest { reason: "invalid publisherPublicKeyHex".to_owned() }
        })?;
        let sig_bytes = decode_hex(sig_hex)
            .ok_or_else(|| PluginRuntimeError::SignatureInvalid { reason: "malformed signature hex".to_owned() })?;

        if !trusted_public_keys_hex.is_empty() {
            let pk_lower = manifest.publisher_public_key_hex.to_ascii_lowercase();
            let trusted = trusted_public_keys_hex.iter().any(|k| k.trim().to_ascii_lowercase() == pk_lower);
            if !trusted {
                return Err(PluginRuntimeError::SignatureInvalid {
                    reason: format!("publisher key {} is not in trusted key list", manifest.publisher_key_id),
                });
            }
        }

        let signing_msg = canonical_plugin_signing_message(manifest_json);
        if !verify_ed25519_slice(&pk_bytes, &signing_msg, &sig_bytes) {
            return Err(PluginRuntimeError::SignatureInvalid {
                reason: "Ed25519 signature verification failed".to_owned(),
            });
        }

        if wasm_bytes.len() as u64 != manifest.wasm_size {
            return Err(PluginRuntimeError::DigestMismatch {
                expected: format!("size={}", manifest.wasm_size),
                actual: format!("size={}", wasm_bytes.len()),
            });
        }
        let actual_sha = sha256_hex(wasm_bytes);
        let expected_sha = manifest.wasm_sha256.to_ascii_lowercase();
        if actual_sha != expected_sha {
            return Err(PluginRuntimeError::DigestMismatch { expected: expected_sha, actual: actual_sha });
        }

        Ok(manifest)
    }

    pub fn validate_fields(&self) -> Result<(), PluginRuntimeError> {
        if !is_valid_plugin_id(&self.plugin_id) {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!("invalid pluginId '{}'", self.plugin_id),
            });
        }
        if self.version.trim().is_empty() || self.version.len() > 64 {
            return Err(PluginRuntimeError::InvalidManifest { reason: "invalid version".to_owned() });
        }
        if self.display_name.trim().is_empty() || self.display_name.len() > 120 {
            return Err(PluginRuntimeError::InvalidManifest { reason: "invalid displayName".to_owned() });
        }
        if self.summary.len() > 300 {
            return Err(PluginRuntimeError::InvalidManifest { reason: "summary exceeds 300 chars".to_owned() });
        }
        if !self.homepage.is_empty() {
            let parsed = parse_url_parts(&self.homepage)?;
            if parsed.scheme != "https" {
                return Err(PluginRuntimeError::InvalidManifest { reason: "homepage must use https://".to_owned() });
            }
        }
        if self.publisher_key_id.trim().is_empty() || self.publisher_key_id.len() > 64 {
            return Err(PluginRuntimeError::InvalidManifest { reason: "invalid publisherKeyId".to_owned() });
        }
        if !is_valid_sha256_hex(&self.publisher_public_key_hex) {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: "publisherPublicKeyHex must be 64 hex chars".to_owned(),
            });
        }
        if !is_valid_sha256_hex(&self.wasm_sha256) {
            return Err(PluginRuntimeError::InvalidManifest { reason: "wasmSha256 must be 64 hex chars".to_owned() });
        }
        if self.wasm_size == 0 || self.wasm_size > MAX_WASM_MODULE_BYTES {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!("wasmSize {} out of bounds (1..={MAX_WASM_MODULE_BYTES})", self.wasm_size),
            });
        }
        if self.allowed_domains.len() > MAX_ALLOWED_DOMAINS {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!("too many allowedDomains (max {MAX_ALLOWED_DOMAINS})"),
            });
        }
        for pat in &self.allowed_domains {
            if !is_valid_domain_pattern(pat) {
                return Err(PluginRuntimeError::InvalidManifest {
                    reason: format!("invalid allowedDomain pattern '{pat}'"),
                });
            }
        }
        if self.secret_domains.len() > MAX_SECRET_DOMAINS {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!("too many secretDomains (max {MAX_SECRET_DOMAINS})"),
            });
        }
        for host in &self.secret_domains {
            if !is_valid_exact_hostname(host) {
                return Err(PluginRuntimeError::InvalidManifest {
                    reason: format!("secretDomain '{host}' must be an exact hostname without wildcards"),
                });
            }
            if !self.allowed_domains.iter().any(|pat| domain_matches_pattern(host, pat)) {
                return Err(PluginRuntimeError::InvalidManifest {
                    reason: format!("secretDomain '{host}' must also be permitted by allowedDomains"),
                });
            }
        }
        if self.secret_slots.len() > MAX_SECRET_SLOTS {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!("too many secretSlots (max {MAX_SECRET_SLOTS})"),
            });
        }
        for slot in &self.secret_slots {
            if !is_valid_slot_name(slot) {
                return Err(PluginRuntimeError::InvalidManifest { reason: format!("invalid secretSlot '{slot}'") });
            }
        }
        for cap in &self.capabilities {
            if !matches!(cap.as_str(), "catalog" | "install" | "search" | "feeds" | "launch_prepare") {
                return Err(PluginRuntimeError::InvalidManifest { reason: format!("unknown capability '{cap}'") });
            }
        }
        if self.max_memory_bytes < MIN_PLUGIN_MEMORY_BYTES || self.max_memory_bytes > MAX_PLUGIN_MEMORY_BYTES {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!(
                    "maxMemoryBytes {} out of range ({MIN_PLUGIN_MEMORY_BYTES}..={MAX_PLUGIN_MEMORY_BYTES})",
                    self.max_memory_bytes
                ),
            });
        }
        if self.max_fuel_per_call == 0 || self.max_fuel_per_call > MAX_PLUGIN_FUEL_PER_CALL {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!(
                    "maxFuelPerCall {} out of range (1..={MAX_PLUGIN_FUEL_PER_CALL})",
                    self.max_fuel_per_call
                ),
            });
        }
        if self.min_host_protocol_version > amphora_plugin_proto::HOST_PROTOCOL_VERSION {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!(
                    "plugin requires host protocol version {}, but this host supports {}",
                    self.min_host_protocol_version,
                    amphora_plugin_proto::HOST_PROTOCOL_VERSION
                ),
            });
        }
        Ok(())
    }

    /// Stable cryptographic scope key combining `plugin_id` and pinned publisher pubkey.
    pub fn vault_scope(&self) -> String {
        format!("{}:{}", self.plugin_id, self.publisher_public_key_hex.to_ascii_lowercase())
    }

    /// Filesystem-safe scope identifier for per-plugin KV storage.
    pub fn storage_scope_dir(&self) -> String {
        let key_hash = sha256_hex(self.publisher_public_key_hex.to_ascii_lowercase().as_bytes());
        format!("{}__{}", self.plugin_id, &key_hash[..16])
    }

    pub fn has_secret_slot(&self, slot: &str) -> bool {
        self.secret_slots.iter().any(|s| s == slot)
    }
}

/// Canonical domain-separated bytes signed for a plugin manifest:
/// `"amphora-plugin-v1\n" + manifest_json`.
pub fn canonical_plugin_signing_message(manifest_json: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(PLUGIN_SIGNING_DOMAIN.len() + 1 + manifest_json.len());
    out.extend_from_slice(PLUGIN_SIGNING_DOMAIN.as_bytes());
    out.push(b'\n');
    out.extend_from_slice(manifest_json.as_bytes());
    out
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedUrl {
    pub scheme: String,
    pub host: String,
}

pub fn parse_url_parts(raw: &str) -> Result<ParsedUrl, PluginRuntimeError> {
    let url = raw.trim();
    if url.is_empty() || url.bytes().any(|b| b <= 0x20 || b == 0x7f || b == b'\\') {
        return Err(PluginRuntimeError::PermissionDenied { reason: format!("invalid URL '{raw}'") });
    }
    let Some((scheme_raw, rest)) = url.split_once("://") else {
        return Err(PluginRuntimeError::PermissionDenied { reason: format!("URL missing scheme: '{raw}'") });
    };
    let scheme = scheme_raw.to_ascii_lowercase();
    let authority_end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..authority_end];
    if authority.is_empty() || authority.contains('@') || authority.bytes().any(|b| !b.is_ascii()) {
        return Err(PluginRuntimeError::PermissionDenied {
            reason: format!("disallowed URL authority or userinfo in '{raw}'"),
        });
    }
    let host_raw = if let Some(bracketed) = authority.strip_prefix('[') {
        let Some(end) = bracketed.find(']') else {
            return Err(PluginRuntimeError::PermissionDenied { reason: format!("malformed IPv6 host in '{raw}'") });
        };
        let inner = &bracketed[..end];
        if inner.is_empty() || !inner.bytes().all(|b| b.is_ascii_hexdigit() || b == b':') {
            return Err(PluginRuntimeError::PermissionDenied { reason: format!("invalid IPv6 host in '{raw}'") });
        }
        let after = &bracketed[end + 1..];
        if !after.is_empty() {
            let Some(port_str) = after.strip_prefix(':') else {
                return Err(PluginRuntimeError::PermissionDenied { reason: format!("malformed host/port in '{raw}'") });
            };
            validate_url_port(port_str, raw)?;
        }
        format!("[{inner}]")
    } else {
        let (host_part, port_opt) = match authority.split_once(':') {
            Some((h, p)) => (h, Some(p)),
            None => (authority, None),
        };
        if let Some(port_str) = port_opt {
            validate_url_port(port_str, raw)?;
        }
        if !host_part.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-') {
            return Err(PluginRuntimeError::PermissionDenied { reason: format!("invalid host characters in '{raw}'") });
        }
        host_part.to_owned()
    };
    let host = host_raw.to_ascii_lowercase();
    if host.is_empty() || host.starts_with('.') || host.ends_with('.') || host.contains("..") {
        return Err(PluginRuntimeError::PermissionDenied { reason: format!("invalid host in '{raw}'") });
    }
    Ok(ParsedUrl { scheme, host })
}

fn validate_url_port(port_str: &str, raw_url: &str) -> Result<(), PluginRuntimeError> {
    if port_str.is_empty() || !port_str.bytes().all(|b| b.is_ascii_digit()) {
        return Err(PluginRuntimeError::PermissionDenied { reason: format!("invalid port in '{raw_url}'") });
    }
    let port: u16 = port_str
        .parse()
        .map_err(|_| PluginRuntimeError::PermissionDenied { reason: format!("port out of range in '{raw_url}'") })?;
    if port == 0 {
        return Err(PluginRuntimeError::PermissionDenied { reason: format!("port 0 disallowed in '{raw_url}'") });
    }
    Ok(())
}

pub fn is_strict_loopback_host(host: &str) -> bool {
    matches!(host, "127.0.0.1" | "localhost" | "[::1]" | "::1")
}

/// Validates that `url` is permitted by `manifest.allowed_domains` (always HTTPS,
/// or strict loopback HTTP only when `allow_loopback_test == true`).
pub fn validate_plugin_url(
    url: &str,
    manifest: &PluginPackageManifest,
    allow_loopback_test: bool,
) -> Result<ParsedUrl, PluginRuntimeError> {
    let parsed = parse_url_parts(url)?;
    match parsed.scheme.as_str() {
        "https" => {
            if allow_loopback_test && is_strict_loopback_host(&parsed.host) {
                return Ok(parsed);
            }
            if manifest.allowed_domains.iter().any(|p| domain_matches_pattern(&parsed.host, p)) {
                Ok(parsed)
            } else {
                Err(PluginRuntimeError::PermissionDenied {
                    reason: format!(
                        "domain '{}' is not in plugin '{}' allowedDomains",
                        parsed.host, manifest.plugin_id
                    ),
                })
            }
        }
        "http" if allow_loopback_test && is_strict_loopback_host(&parsed.host) => Ok(parsed),
        _ => Err(PluginRuntimeError::PermissionDenied {
            reason: format!("disallowed URL scheme/host for plugin '{}': {url}", manifest.plugin_id),
        }),
    }
}

/// Validates that a URL is authorized to receive injected secrets from `manifest.secret_domains`.
pub fn validate_secret_domain(
    url: &str,
    manifest: &PluginPackageManifest,
    allow_loopback_test: bool,
) -> Result<(), PluginRuntimeError> {
    let parsed = validate_plugin_url(url, manifest, allow_loopback_test)?;
    if allow_loopback_test && is_strict_loopback_host(&parsed.host) {
        return Ok(());
    }
    if manifest.secret_domains.iter().any(|d| d.eq_ignore_ascii_case(&parsed.host)) {
        Ok(())
    } else {
        Err(PluginRuntimeError::PermissionDenied {
            reason: format!(
                "domain '{}' is not authorized in plugin '{}' secretDomains",
                parsed.host, manifest.plugin_id
            ),
        })
    }
}

/// Returns true if `host` (lowercase) matches `pattern` (`api.itch.io` or `*.itch.zone`).
pub fn domain_matches_pattern(host: &str, pattern: &str) -> bool {
    let h = host.to_ascii_lowercase();
    let p = pattern.to_ascii_lowercase();
    if let Some(suffix) = p.strip_prefix("*.") {
        // Must be a strict subdomain (`a.itch.zone` matches `*.itch.zone`, `itch.zone` and `evilitch.zone` do not).
        if h.len() <= suffix.len() + 1 {
            return false;
        }
        let dot_pos = h.len() - suffix.len() - 1;
        h.as_bytes()[dot_pos] == b'.' && &h[dot_pos + 1..] == suffix
    } else {
        h == p
    }
}

pub fn is_valid_plugin_id(id: &str) -> bool {
    let b = id.as_bytes();
    if b.len() < 3 || b.len() > 64 {
        return false;
    }
    if !b[0].is_ascii_lowercase() && !b[0].is_ascii_digit() {
        return false;
    }
    if !b[b.len() - 1].is_ascii_lowercase() && !b[b.len() - 1].is_ascii_digit() {
        return false;
    }
    if id.contains("..") || !id.contains('.') {
        return false;
    }
    b.iter().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, b'.' | b'-' | b'_'))
}

pub fn is_valid_slot_name(slot: &str) -> bool {
    let b = slot.as_bytes();
    !b.is_empty()
        && b.len() <= 64
        && b.iter().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, b'_' | b'-' | b'.'))
}

pub fn is_valid_exact_hostname(host: &str) -> bool {
    if host.is_empty() || host.len() > 253 || host.contains('*') {
        return false;
    }
    let labels: Vec<&str> = host.split('.').collect();
    if labels.len() < 2 {
        return false;
    }
    if labels.last().is_none_or(|tld| tld.bytes().all(|b| b.is_ascii_digit())) {
        return false;
    }
    labels.iter().all(|label| {
        let b = label.as_bytes();
        !b.is_empty()
            && b.len() <= 63
            && b[0].is_ascii_alphanumeric()
            && b[b.len() - 1].is_ascii_alphanumeric()
            && b.iter().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'-')
    })
}

pub fn is_valid_domain_pattern(pat: &str) -> bool {
    if let Some(rest) = pat.strip_prefix("*.") { is_valid_exact_hostname(rest) } else { is_valid_exact_hostname(pat) }
}
