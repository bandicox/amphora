//! Strict RFC 8032 Ed25519 verification, SHA-256 helpers, canonical channel
//! signing messages, and strict RFC 3339 UTC timestamp parsing.

use ed25519_dalek::{Signature, VerifyingKey};
use sha2::{Digest, Sha256};

/// Canonical domain prefix shared by signed `amphora-cache` metadata channels
/// (`runtime`, and future `plugin` channels).
pub const CHANNEL_SIGNING_DOMAIN: &str = "amphora-channel-v1";

/// Production `amphora-cache` signing key id.
pub const DEFAULT_SIGNING_KEY_ID: &str = "amphora-cache-2026-12";

/// Production `amphora-cache-2026-12` raw 32-byte Ed25519 public key (hex).
const DEFAULT_SIGNING_PUBLIC_KEY_HEX: &str = "2261e632cf66018879451922133bc3248a77cd47f8f13231d3995ec47ecdc8bb";

/// A trusted Ed25519 public key identified by its `keyId`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TrustedPublicKey {
    pub key_id: String,
    /// Raw 32-byte Ed25519 public key.
    pub public_key: Vec<u8>,
}

/// Built-in production `amphora-cache` trusted public keys.
#[uniffi::export]
pub fn default_trusted_public_keys() -> Vec<TrustedPublicKey> {
    vec![TrustedPublicKey {
        key_id: DEFAULT_SIGNING_KEY_ID.to_owned(),
        public_key: decode_hex(DEFAULT_SIGNING_PUBLIC_KEY_HEX).expect("valid built-in hex key"),
    }]
}

/// Strict RFC 8032 Ed25519 signature verification (rejects small-order public
/// keys and `R` values, non-canonical point encodings, and non-canonical `S >= L`).
#[uniffi::export]
pub fn verify_ed25519(public_key: Vec<u8>, message: Vec<u8>, signature: Vec<u8>) -> bool {
    verify_ed25519_slice(&public_key, &message, &signature)
}

pub(crate) fn verify_ed25519_slice(public_key: &[u8], message: &[u8], signature: &[u8]) -> bool {
    let Ok(pk_bytes): Result<[u8; 32], _> = public_key.try_into() else {
        return false;
    };
    let Ok(sig_bytes): Result<[u8; 64], _> = signature.try_into() else {
        return false;
    };
    let Ok(verifying_key) = VerifyingKey::from_bytes(&pk_bytes) else {
        return false;
    };
    if verifying_key.is_weak() {
        return false;
    }
    let sig = Signature::from_bytes(&sig_bytes);
    verifying_key.verify_strict(message, &sig).is_ok()
}

/// Builds the canonical UTF-8 payload signed by `amphora-cache` for channel metadata:
/// `amphora-channel-v1\n{kind}\n{target}\n{slot}\n{sha256_lower}\n{size}\n{updatedAt}\n{expiresAt}`
pub(crate) fn canonical_channel_message(
    kind: &str,
    target: &str,
    slot: &str,
    sha256: &str,
    size: u64,
    updated_at: &str,
    expires_at: &str,
) -> Vec<u8> {
    format!(
        "{CHANNEL_SIGNING_DOMAIN}\n{kind}\n{target}\n{slot}\n{}\n{size}\n{updated_at}\n{expires_at}",
        sha256.to_ascii_lowercase()
    )
    .into_bytes()
}

pub(crate) fn sha256_hex(bytes: &[u8]) -> String {
    hex_encode(&Sha256::digest(bytes))
}

pub(crate) fn hex_encode(bytes: &[u8]) -> String {
    const LUT: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(LUT[(b >> 4) as usize] as char);
        out.push(LUT[(b & 0x0f) as usize] as char);
    }
    out
}

pub(crate) fn decode_hex(hex: &str) -> Option<Vec<u8>> {
    let bytes = hex.as_bytes();
    if bytes.is_empty() || !bytes.len().is_multiple_of(2) {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for pair in bytes.as_chunks::<2>().0 {
        let hi = hex_nibble(pair[0])?;
        let lo = hex_nibble(pair[1])?;
        out.push((hi << 4) | lo);
    }
    Some(out)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

pub(crate) fn is_valid_sha256_hex(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

pub(crate) fn is_valid_signature_hex(s: &str) -> bool {
    s.len() == 128 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Strictly parses an RFC 3339 timestamp (`YYYY-MM-DDTHH:MM:SS(.frac)?(Z|[+-]HH:MM)`)
/// into Unix epoch milliseconds.
pub(crate) fn parse_rfc3339_utc_ms(ts: &str) -> Option<i64> {
    let b = ts.as_bytes();
    if b.len() < 20 || b.len() > 40 {
        return None;
    }
    if b[4] != b'-' || b[7] != b'-' || (b[10] != b'T' && b[10] != b't') || b[13] != b':' || b[16] != b':' {
        return None;
    }
    let year = parse_u32_digits(&b[0..4])? as i64;
    let month = parse_u32_digits(&b[5..7])?;
    let day = parse_u32_digits(&b[8..10])?;
    let hour = parse_u32_digits(&b[11..13])? as i64;
    let minute = parse_u32_digits(&b[14..16])? as i64;
    let second = parse_u32_digits(&b[17..19])? as i64;

    if !(1..=12).contains(&month) || hour > 23 || minute > 59 || second > 59 {
        return None;
    }
    let max_day = days_in_month(year, month);
    if day < 1 || day > max_day {
        return None;
    }

    let mut pos = 19;
    let mut millis = 0i64;
    if pos < b.len() && b[pos] == b'.' {
        pos += 1;
        let frac_start = pos;
        while pos < b.len() && b[pos].is_ascii_digit() {
            pos += 1;
        }
        let frac_len = pos - frac_start;
        if frac_len == 0 || frac_len > 9 {
            return None;
        }
        let mut scale = 100i64;
        for &d in &b[frac_start..frac_start + frac_len.min(3)] {
            millis += ((d - b'0') as i64) * scale;
            scale /= 10;
        }
    }

    let offset_secs: i64 = match b.get(pos) {
        Some(b'Z' | b'z') if pos + 1 == b.len() => 0,
        Some(sign @ (b'+' | b'-')) if pos + 6 == b.len() && b[pos + 3] == b':' => {
            let oh = parse_u32_digits(&b[pos + 1..pos + 3])? as i64;
            let om = parse_u32_digits(&b[pos + 4..pos + 6])? as i64;
            if oh > 23 || om > 59 {
                return None;
            }
            let total = oh * 3600 + om * 60;
            if *sign == b'+' { total } else { -total }
        }
        _ => return None,
    };

    let days = days_from_civil(year, month as i64, day as i64);
    let secs = days.checked_mul(86_400)?.checked_add(hour * 3600 + minute * 60 + second)?.checked_sub(offset_secs)?;
    secs.checked_mul(1000)?.checked_add(millis)
}

fn parse_u32_digits(bytes: &[u8]) -> Option<u32> {
    let mut val = 0u32;
    for &b in bytes {
        if !b.is_ascii_digit() {
            return None;
        }
        val = val * 10 + (b - b'0') as u32;
    }
    Some(val)
}

fn is_leap_year(year: i64) -> bool {
    (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
}

fn days_in_month(year: i64, month: u32) -> u32 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            if is_leap_year(year) {
                29
            } else {
                28
            }
        }
        _ => 0,
    }
}

/// Howard Hinnant's civil-to-days algorithm (days since 1970-01-01).
fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let y = if month <= 2 { year - 1 } else { year };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let doy = (153 * (month + if month > 2 { -3 } else { 9 }) + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rfc8032_test_vectors_and_strict_rejections() {
        // RFC 8032 §7.1 Test 1 (empty message)
        let pk = decode_hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a").unwrap();
        let sig = decode_hex(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155\
             5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        )
        .unwrap();
        assert!(verify_ed25519(pk.clone(), vec![], sig.clone()));
        assert!(!verify_ed25519(pk.clone(), vec![0], sig.clone()));

        // RFC 8032 §7.1 Test 2 (1-byte message 0x72)
        let pk2 = decode_hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c").unwrap();
        let sig2 = decode_hex(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da\
             085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        )
        .unwrap();
        assert!(verify_ed25519(pk2, vec![0x72], sig2));

        // Cross-repo golden Ed25519 vectors (asserted identically in amphora-cache Py/TS, Kotlin, Swift)
        // Public key matching amphora-cache/scripts/test_publish_runtime.py::TEST_PRIV_PEM
        let golden_pk = decode_hex("fafec48f84e32f7bb99ca13cfc136b7faa6b0543977d7752820e58246dffcd74").unwrap();
        let android_msg = canonical_channel_message(
            "runtime",
            "android-arm64-bionic",
            "p1",
            &"12".repeat(32),
            789,
            "2026-12-10T07:00:00Z",
            "2027-01-09T07:00:00Z",
        );
        let android_sig = decode_hex(
            "8124a3df6924cf0c97847b9cb3b7a145887f0f89d893b375cdf78ccb3c115c60\
             82d91f8acca69087a17bd66553a67ef50a2a1c6d63d9916df4ee65fbf0094a00",
        )
        .unwrap();
        assert!(verify_ed25519(golden_pk.clone(), android_msg, android_sig));

        let macos_msg = canonical_channel_message(
            "runtime",
            "macos-arm64-darwin",
            "p1",
            &"34".repeat(32),
            1024,
            "2026-12-10T07:00:00Z",
            "2027-01-09T07:00:00Z",
        );
        let macos_sig = decode_hex(
            "544013d4e5cd9be7ec52fb93f55c75aec1cc17f3b6bb7089b886fbad6dd9f07a\
             98135ef9ea67ebeddba394040e125a5f9a38a15ff6ac45376c34b6beb016f800",
        )
        .unwrap();
        assert!(verify_ed25519(golden_pk.clone(), macos_msg, macos_sig));

        let fixes_msg = canonical_channel_message(
            "fixes",
            "all",
            "v1",
            &"56".repeat(32),
            2048,
            "2026-12-10T07:00:00Z",
            "2027-01-09T07:00:00Z",
        );
        let fixes_sig = decode_hex(
            "7c27e8c561e4b9e056800e0feb26a9159a4a1fae0e7f8bb92d60c2a77eba8c70\
             c145bfd5b8c6fee2313f282704f7c41b58ca589a8698276e65a5061845a09305",
        )
        .unwrap();
        assert!(verify_ed25519(golden_pk, fixes_msg, fixes_sig));

        // Production key verification against historical signed payload
        let prod = default_trusted_public_keys().pop().unwrap();
        let prod_sig = decode_hex(
            "170acdcc55e0396d679447d2587f1f42125c4b1c72f5dbb18bde1235bca5ab5d\
             c2074e8679a23ccfe98ce30581558db009c195ba643d63f1d514eabd5cf43503",
        )
        .unwrap();
        let prod_msg = b"amphora-runtime-v1\n1\n1\n06847a6e19fa8b124278ef6fdc2541a7a317667f2325340de7ca2a7ae2dcca76\n956\n2026-12-10T07:21:34Z";
        assert!(verify_ed25519(prod.public_key, prod_msg.to_vec(), prod_sig));

        // Reject small-order identity point as public key and as R
        let mut identity = vec![0u8; 32];
        identity[0] = 1;
        assert!(!verify_ed25519(identity.clone(), vec![], sig.clone()));
        let mut bad_r = identity;
        bad_r.extend_from_slice(&sig[32..64]);
        assert!(!verify_ed25519(pk.clone(), vec![], bad_r));

        // Reject wrong lengths
        assert!(!verify_ed25519(pk[..31].to_vec(), vec![], sig.clone()));
        assert!(!verify_ed25519(pk, vec![], sig[..63].to_vec()));
    }

    #[test]
    fn rfc3339_parsing_and_bounds() {
        assert_eq!(parse_rfc3339_utc_ms("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(parse_rfc3339_utc_ms("2026-12-10T07:00:00Z"), Some(1_796_886_000_000));
        assert_eq!(parse_rfc3339_utc_ms("2026-12-10T07:00:00.25Z"), Some(1_796_886_000_250));
        assert_eq!(parse_rfc3339_utc_ms("2026-12-10T15:00:00+08:00"), Some(1_796_886_000_000));
        assert_eq!(parse_rfc3339_utc_ms("2024-02-29T00:00:00Z"), Some(1_709_164_800_000));
        assert_eq!(parse_rfc3339_utc_ms("2026-02-29T00:00:00Z"), None);
        assert_eq!(parse_rfc3339_utc_ms("2026-13-01T00:00:00Z"), None);
        assert_eq!(parse_rfc3339_utc_ms("2026-12-10T07:00:00"), None);
        assert_eq!(parse_rfc3339_utc_ms("not-a-date"), None);
    }
}
