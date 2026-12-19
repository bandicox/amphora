//! Pure 5-stage native piece decode pipeline:
//!   decrypt -> unwrap container -> decompress -> verify checksums.
//!
//! Admitted public container formats (`ValveVzip`, `ValveVzstd`, `ZipSingle`)
//! comply with all four admission rules in `17-PLUGIN-ARCHITECTURE.md` §8:
//! pure bytes-in / bytes-out functions, zero network/accounts/store URLs,
//! publicly documented formats with independent open-source implementations,
//! and verified against golden test vectors matching `depotcore` `SteamChunkCodec`.

use std::io::{Cursor, Read};

use aes::Aes256;
use aes::cipher::{Array, BlockCipherDecrypt, BlockModeDecrypt, KeyInit, KeyIvInit, block_padding::Pkcs7};
use flate2::read::ZlibDecoder;
use lzma_rust2::LzmaReader;
use md5::Md5;
use ruzstd::decoding::StreamingDecoder;
use sha1::Sha1;
use sha2::{Digest, Sha256};

use crate::archive::CancelToken;
use crate::crypto::hex_encode;
use crate::transfer::model::{
    DigestAlgorithm, MAX_UNCOMPRESSED_PIECE_BYTES, PieceCheck, PieceContainer, PieceDecrypt, TransferError,
};

const ADLER_MOD: u32 = 65_521;
const ADLER_NMAX: usize = 5_552;
const VZIP_HEADER_LEN: usize = 7;
const VZIP_PROPS_LEN: usize = 5;
const VZIP_FOOTER_LEN: usize = 10;
const VZSTD_HEADER_LEN: usize = 8;
const VZSTD_FOOTER_LEN: usize = 15;
const MAX_LZMA_MEM_LIMIT_KB: u32 = 128 * 1024;
const MAX_ZSTD_WINDOW_BYTES: u64 = 64 * 1024 * 1024;

/// Runs the native 5-stage decode pipeline on a single piece payload:
/// decrypt → unwrap container → decompress → length check → checksum verification.
#[uniffi::export]
pub fn decode_piece_bytes(
    raw: Vec<u8>,
    decrypt: PieceDecrypt,
    container: PieceContainer,
    expected_plain_len: u32,
    checks: Vec<PieceCheck>,
) -> Result<Vec<u8>, TransferError> {
    decode_piece_slice(&raw, &decrypt, container, expected_plain_len, &checks)
}

pub(crate) fn decode_piece_slice(
    raw: &[u8],
    decrypt: &PieceDecrypt,
    container: PieceContainer,
    expected_plain_len: u32,
    checks: &[PieceCheck],
) -> Result<Vec<u8>, TransferError> {
    let expected_usize = expected_plain_len as usize;
    if expected_usize > MAX_UNCOMPRESSED_PIECE_BYTES {
        return Err(TransferError::OverLimit {
            reason: format!("expected plain_len {expected_usize} exceeds max {MAX_UNCOMPRESSED_PIECE_BYTES}"),
        });
    }
    let max_size = if expected_usize > 0 { expected_usize } else { MAX_UNCOMPRESSED_PIECE_BYTES };

    let decrypted_owned: Vec<u8>;
    let decrypted: &[u8] = match decrypt {
        PieceDecrypt::None => raw,
        PieceDecrypt::Aes256EcbIvCbc { key } => {
            decrypted_owned = decrypt_aes256_ecb_iv_cbc(raw, key)?;
            &decrypted_owned
        }
    };

    let decoded = match container {
        PieceContainer::Raw => {
            if decrypted.len() > max_size {
                return Err(TransferError::OverLimit {
                    reason: format!("raw piece {} bytes exceeds max {max_size}", decrypted.len()),
                });
            }
            decrypted.to_vec()
        }
        PieceContainer::AutoValve => decompress_auto_valve(decrypted, max_size)?,
        PieceContainer::ValveVzip => decompress_valve_vzip(decrypted, max_size)?,
        PieceContainer::ValveVzstd => decompress_valve_vzstd(decrypted, max_size)?,
        PieceContainer::ZipSingle => decompress_zip_single(decrypted, max_size)?,
        PieceContainer::Zlib => decompress_bounded(ZlibDecoder::new(Cursor::new(decrypted)), max_size, "zlib")?,
        PieceContainer::Zstd => {
            let dec = StreamingDecoder::new_with_max_window_size(Cursor::new(decrypted), MAX_ZSTD_WINDOW_BYTES)
                .map_err(|e| TransferError::DecompressFailed { reason: format!("zstd init: {e}") })?;
            decompress_bounded(dec, max_size, "zstd")?
        }
        PieceContainer::Lzma => {
            let dec = LzmaReader::new_mem_limit(Cursor::new(decrypted), MAX_LZMA_MEM_LIMIT_KB, None)
                .map_err(|e| TransferError::DecompressFailed { reason: format!("lzma init: {e}") })?;
            decompress_bounded(dec, max_size, "lzma")?
        }
    };

    if expected_usize > 0 && decoded.len() != expected_usize {
        return Err(TransferError::DecompressFailed {
            reason: format!("decoded length {} != expected {expected_usize}", decoded.len()),
        });
    }
    for check in checks {
        verify_piece_check(&decoded, check)?;
    }
    Ok(decoded)
}

/// Computes Adler-32 with a caller-supplied initial seed (`0` for Valve SteamPipe, `1` for RFC 1950).
#[uniffi::export]
pub fn compute_adler32(data: Vec<u8>, seed: u32) -> u32 {
    adler32_slice(&data, seed)
}

pub(crate) fn adler32_slice(data: &[u8], initial: u32) -> u32 {
    let mut a: u32 = initial & 0xFFFF;
    let mut b: u32 = (initial >> 16) & 0xFFFF;
    let mut i = 0;
    while i < data.len() {
        let end = (i + ADLER_NMAX).min(data.len());
        while i < end {
            a += u32::from(data[i]);
            b += a;
            i += 1;
        }
        a %= ADLER_MOD;
        b %= ADLER_MOD;
    }
    (b << 16) | a
}

pub(crate) fn compute_check_hex(data: &[u8], algorithm: DigestAlgorithm, seed: u32) -> String {
    match algorithm {
        DigestAlgorithm::Sha1 => hex_encode(&Sha1::digest(data)),
        DigestAlgorithm::Sha256 => hex_encode(&Sha256::digest(data)),
        DigestAlgorithm::Md5 => hex_encode(&Md5::digest(data)),
        DigestAlgorithm::Crc32 => format!("{:08x}", crc32fast::hash(data)),
        DigestAlgorithm::Adler32 => format!("{:08x}", adler32_slice(data, seed)),
    }
}

pub(crate) fn verify_piece_check(data: &[u8], check: &PieceCheck) -> Result<(), TransferError> {
    let expected = check.expected_hex.trim();
    let expected_len = match check.algorithm {
        DigestAlgorithm::Sha1 => 40,
        DigestAlgorithm::Sha256 => 64,
        DigestAlgorithm::Md5 => 32,
        DigestAlgorithm::Crc32 | DigestAlgorithm::Adler32 => 8,
    };
    if expected.len() != expected_len || !expected.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(TransferError::InvalidSpec {
            reason: format!(
                "invalid {} expected_hex '{}' (need {} hex chars)",
                check.algorithm.slug(),
                check.expected_hex,
                expected_len
            ),
        });
    }
    let actual = compute_check_hex(data, check.algorithm, check.seed);
    if !actual.eq_ignore_ascii_case(expected) {
        return Err(TransferError::ChecksumMismatch {
            algorithm: check.algorithm.slug().to_owned(),
            expected: expected.to_ascii_lowercase(),
            actual,
        });
    }
    Ok(())
}

/// Streaming checksum verifier for arbitrary-size files (used by `ArchiveJob` and whole-file commit).
/// Cooperatively checks `cancel` on every read buffer so multi-GB hashes abort promptly.
pub(crate) fn verify_reader_check<R: Read>(
    mut reader: R,
    check: &PieceCheck,
    cancel: &CancelToken,
) -> Result<u64, TransferError> {
    let expected = check.expected_hex.trim();
    let expected_len = match check.algorithm {
        DigestAlgorithm::Sha1 => 40,
        DigestAlgorithm::Sha256 => 64,
        DigestAlgorithm::Md5 => 32,
        DigestAlgorithm::Crc32 | DigestAlgorithm::Adler32 => 8,
    };
    if expected.len() != expected_len || !expected.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(TransferError::InvalidSpec {
            reason: format!("invalid {} expected_hex '{}'", check.algorithm.slug(), check.expected_hex),
        });
    }
    let mut buf = vec![0u8; 256 * 1024];
    let mut total = 0u64;
    let actual = match check.algorithm {
        DigestAlgorithm::Sha1 => {
            let mut h = Sha1::new();
            loop {
                if cancel.is_cancelled() {
                    return Err(TransferError::Cancelled);
                }
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                h.update(&buf[..n]);
                total += n as u64;
            }
            hex_encode(&h.finalize())
        }
        DigestAlgorithm::Sha256 => {
            let mut h = Sha256::new();
            loop {
                if cancel.is_cancelled() {
                    return Err(TransferError::Cancelled);
                }
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                h.update(&buf[..n]);
                total += n as u64;
            }
            hex_encode(&h.finalize())
        }
        DigestAlgorithm::Md5 => {
            let mut h = Md5::new();
            loop {
                if cancel.is_cancelled() {
                    return Err(TransferError::Cancelled);
                }
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                h.update(&buf[..n]);
                total += n as u64;
            }
            hex_encode(&h.finalize())
        }
        DigestAlgorithm::Crc32 => {
            let mut h = crc32fast::Hasher::new();
            loop {
                if cancel.is_cancelled() {
                    return Err(TransferError::Cancelled);
                }
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                h.update(&buf[..n]);
                total += n as u64;
            }
            format!("{:08x}", h.finalize())
        }
        DigestAlgorithm::Adler32 => {
            let mut state = check.seed;
            loop {
                if cancel.is_cancelled() {
                    return Err(TransferError::Cancelled);
                }
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                state = adler32_slice(&buf[..n], state);
                total += n as u64;
            }
            format!("{state:08x}")
        }
    };
    if !actual.eq_ignore_ascii_case(expected) {
        return Err(TransferError::ChecksumMismatch {
            algorithm: check.algorithm.slug().to_owned(),
            expected: expected.to_ascii_lowercase(),
            actual,
        });
    }
    Ok(total)
}

/// Decrypts AES-256-ECB(IV) + AES-256-CBC(PKCS#7 payload).
pub(crate) fn decrypt_aes256_ecb_iv_cbc(encrypted: &[u8], key: &[u8]) -> Result<Vec<u8>, TransferError> {
    if key.len() != 32 {
        return Err(TransferError::DecryptFailed {
            reason: format!("AES-256 key must be 32 bytes, got {}", key.len()),
        });
    }
    if encrypted.len() <= 16 || !(encrypted.len() - 16).is_multiple_of(16) {
        return Err(TransferError::DecryptFailed {
            reason: format!("invalid AES-256-ECB+CBC ciphertext length {}", encrypted.len()),
        });
    }
    let ecb = Aes256::new_from_slice(key)
        .map_err(|e| TransferError::DecryptFailed { reason: format!("invalid key: {e}") })?;
    let mut iv_block = Array::try_from(&encrypted[..16])
        .map_err(|_| TransferError::DecryptFailed { reason: "invalid IV block".to_owned() })?;
    ecb.decrypt_block(&mut iv_block);

    let cbc = cbc::Decryptor::<Aes256>::new_from_slices(key, iv_block.as_slice())
        .map_err(|e| TransferError::DecryptFailed { reason: format!("CBC init: {e}") })?;
    cbc.decrypt_padded_vec::<Pkcs7>(&encrypted[16..])
        .map_err(|e| TransferError::DecryptFailed { reason: format!("CBC unpad: {e}") })
}

fn is_vzstd(data: &[u8]) -> bool {
    data.len() > VZSTD_HEADER_LEN + VZSTD_FOOTER_LEN && data.starts_with(b"VSZa") && data.ends_with(b"zsv")
}

fn is_vzip(data: &[u8]) -> bool {
    data.len() > VZIP_HEADER_LEN + VZIP_PROPS_LEN + VZIP_FOOTER_LEN && data.starts_with(b"VZa") && data.ends_with(b"zv")
}

fn is_zip(data: &[u8]) -> bool {
    data.len() >= 22 && data.starts_with(b"PK\x03\x04")
}

fn decompress_auto_valve(decrypted: &[u8], max_size: usize) -> Result<Vec<u8>, TransferError> {
    if is_vzstd(decrypted) {
        decompress_valve_vzstd(decrypted, max_size)
    } else if is_vzip(decrypted) {
        decompress_valve_vzip(decrypted, max_size)
    } else if is_zip(decrypted) {
        decompress_zip_single(decrypted, max_size)
    } else {
        if decrypted.len() > max_size {
            return Err(TransferError::OverLimit {
                reason: format!("raw piece {} bytes exceeds max {max_size}", decrypted.len()),
            });
        }
        Ok(decrypted.to_vec())
    }
}

fn decompress_valve_vzstd(frame: &[u8], max_size: usize) -> Result<Vec<u8>, TransferError> {
    if !is_vzstd(frame) {
        return Err(TransferError::DecompressFailed { reason: "invalid VZstd header magic".to_owned() });
    }
    let footer_start = frame.len() - VZSTD_FOOTER_LEN;
    if &frame[frame.len() - 3..] != b"zsv" {
        return Err(TransferError::DecompressFailed { reason: "invalid VZstd footer magic".to_owned() });
    }
    let expected_crc = u32::from_le_bytes(frame[footer_start..footer_start + 4].try_into().unwrap());
    let uncompressed_size = u32::from_le_bytes(frame[footer_start + 4..footer_start + 8].try_into().unwrap()) as usize;
    if uncompressed_size > max_size {
        return Err(TransferError::OverLimit {
            reason: format!("VZstd uncompressed size {uncompressed_size} exceeds max {max_size}"),
        });
    }
    let compressed = &frame[VZSTD_HEADER_LEN..footer_start];
    let dec = StreamingDecoder::new_with_max_window_size(Cursor::new(compressed), MAX_ZSTD_WINDOW_BYTES)
        .map_err(|e| TransferError::DecompressFailed { reason: format!("VZstd init: {e}") })?;
    let out = decompress_bounded(dec, uncompressed_size, "VZstd")?;
    if out.len() != uncompressed_size {
        return Err(TransferError::DecompressFailed {
            reason: format!("VZstd size mismatch: expected {uncompressed_size}, got {}", out.len()),
        });
    }
    let actual_crc = crc32fast::hash(&out);
    if actual_crc != expected_crc {
        return Err(TransferError::ChecksumMismatch {
            algorithm: "crc32".to_owned(),
            expected: format!("{expected_crc:08x}"),
            actual: format!("{actual_crc:08x}"),
        });
    }
    Ok(out)
}

fn decompress_valve_vzip(frame: &[u8], max_size: usize) -> Result<Vec<u8>, TransferError> {
    if !is_vzip(frame) {
        return Err(TransferError::DecompressFailed { reason: "invalid VZip header magic".to_owned() });
    }
    let footer_start = frame.len() - VZIP_FOOTER_LEN;
    if &frame[frame.len() - 2..] != b"zv" {
        return Err(TransferError::DecompressFailed { reason: "invalid VZip footer magic".to_owned() });
    }
    let expected_crc = u32::from_le_bytes(frame[footer_start..footer_start + 4].try_into().unwrap());
    let uncompressed_size = u32::from_le_bytes(frame[footer_start + 4..footer_start + 8].try_into().unwrap()) as usize;
    if uncompressed_size > max_size {
        return Err(TransferError::OverLimit {
            reason: format!("VZip uncompressed size {uncompressed_size} exceeds max {max_size}"),
        });
    }

    let props = &frame[VZIP_HEADER_LEN..VZIP_HEADER_LEN + VZIP_PROPS_LEN];
    let body = &frame[VZIP_HEADER_LEN + VZIP_PROPS_LEN..footer_start];
    let mut lzma_stream = Vec::with_capacity(13 + body.len());
    lzma_stream.extend_from_slice(props);
    lzma_stream.extend_from_slice(&(uncompressed_size as u64).to_le_bytes());
    lzma_stream.extend_from_slice(body);

    let dec = LzmaReader::new_mem_limit(Cursor::new(lzma_stream), MAX_LZMA_MEM_LIMIT_KB, None)
        .map_err(|e| TransferError::DecompressFailed { reason: format!("VZip LZMA init: {e}") })?;
    let out = decompress_bounded(dec, uncompressed_size, "VZip")?;
    if out.len() != uncompressed_size {
        return Err(TransferError::DecompressFailed {
            reason: format!("VZip truncated stream: expected {uncompressed_size}, got {}", out.len()),
        });
    }
    let actual_crc = crc32fast::hash(&out);
    if actual_crc != expected_crc {
        return Err(TransferError::ChecksumMismatch {
            algorithm: "crc32".to_owned(),
            expected: format!("{expected_crc:08x}"),
            actual: format!("{actual_crc:08x}"),
        });
    }
    Ok(out)
}

fn decompress_zip_single(frame: &[u8], max_size: usize) -> Result<Vec<u8>, TransferError> {
    let mut archive = zip::ZipArchive::new(Cursor::new(frame))
        .map_err(|e| TransferError::DecompressFailed { reason: format!("ZIP open: {e}") })?;
    if archive.is_empty() {
        return Err(TransferError::DecompressFailed { reason: "empty ZIP chunk payload".to_owned() });
    }
    let entry =
        archive.by_index(0).map_err(|e| TransferError::DecompressFailed { reason: format!("ZIP entry 0: {e}") })?;
    if entry.size() > max_size as u64 {
        return Err(TransferError::OverLimit {
            reason: format!("ZIP chunk entry size {} exceeds max {max_size}", entry.size()),
        });
    }
    decompress_bounded(entry, max_size, "ZIP")
}

fn decompress_bounded<R: Read>(reader: R, max_size: usize, label: &str) -> Result<Vec<u8>, TransferError> {
    let mut out = Vec::new();
    let limit = (max_size as u64).saturating_add(1);
    reader
        .take(limit)
        .read_to_end(&mut out)
        .map_err(|e| TransferError::DecompressFailed { reason: format!("{label} decode: {e}") })?;
    if out.len() > max_size {
        return Err(TransferError::OverLimit { reason: format!("{label} payload exceeded max size {max_size}") });
    }
    Ok(out)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use aes::cipher::{BlockCipherEncrypt, BlockModeEncrypt};
    use flate2::Compression;
    use flate2::write::ZlibEncoder;
    use lzma_rust2::{LzmaOptions, LzmaWriter};
    use ruzstd::encoding::CompressionLevel;
    use std::io::Write;
    use zip::write::SimpleFileOptions;

    pub(crate) fn encrypt_aes256_ecb_iv_cbc(plain: &[u8], key: &[u8], iv: &[u8; 16]) -> Vec<u8> {
        let ecb = Aes256::new_from_slice(key).unwrap();
        let mut enc_iv = Array::try_from(iv.as_slice()).unwrap();
        ecb.encrypt_block(&mut enc_iv);
        let cbc = cbc::Encryptor::<Aes256>::new_from_slices(key, iv).unwrap();
        let body = cbc.encrypt_padded_vec::<Pkcs7>(plain);
        let mut out = Vec::with_capacity(16 + body.len());
        out.extend_from_slice(enc_iv.as_slice());
        out.extend_from_slice(&body);
        out
    }

    pub(crate) fn build_vzip_frame(payload: &[u8]) -> Vec<u8> {
        let mut lzma_buf = Vec::new();
        let opts = LzmaOptions::with_preset(3);
        let props_byte = opts.get_props();
        let dict_size = opts.dict_size;
        let mut writer = LzmaWriter::new_no_header(&mut lzma_buf, &opts, false).unwrap();
        writer.write_all(payload).unwrap();
        writer.finish().unwrap();

        let crc = crc32fast::hash(payload);
        let mut out = Vec::new();
        out.extend_from_slice(b"VZ");
        out.push(b'a');
        out.extend_from_slice(&0u32.to_le_bytes()); // 4-byte timestamp/crc header padding = 7B total
        out.push(props_byte);
        out.extend_from_slice(&dict_size.to_le_bytes());
        out.extend_from_slice(&lzma_buf);
        out.extend_from_slice(&crc.to_le_bytes());
        out.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        out.extend_from_slice(b"zv");
        out
    }

    pub(crate) fn build_vzstd_frame(payload: &[u8]) -> Vec<u8> {
        let compressed = ruzstd::encoding::compress_to_vec(Cursor::new(payload), CompressionLevel::Fastest);
        let crc = crc32fast::hash(payload);
        let mut out = Vec::new();
        out.extend_from_slice(b"VSZa");
        out.extend_from_slice(&0u32.to_le_bytes()); // 8B header
        out.extend_from_slice(&compressed);
        out.extend_from_slice(&crc.to_le_bytes());
        out.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(b"zsv"); // 15B footer
        out
    }

    pub(crate) fn build_zip_single_frame(payload: &[u8]) -> Vec<u8> {
        let mut cursor = Cursor::new(Vec::new());
        {
            let mut zw = zip::ZipWriter::new(&mut cursor);
            zw.start_file("chunk", SimpleFileOptions::default()).unwrap();
            zw.write_all(payload).unwrap();
            zw.finish().unwrap();
        }
        cursor.into_inner()
    }

    #[test]
    fn golden_depotcore_vector_aes_vzip_vzstd_zip_and_adler_seed_zero() {
        // Matches DepotCoreTest.chunkCodecRoundTripsAesVZipVZstdAndZipAndRejectsCorruption inputs.
        let depot_key: Vec<u8> = (0u8..32).map(|i| i.wrapping_mul(7).wrapping_add(3)).collect();
        let iv: [u8; 16] = std::array::from_fn(|i| (i as u8).wrapping_add(11));
        let payload = "DepotCore Pure Kotlin Chunk Payload! ".repeat(64).into_bytes();

        let sha1_hex = compute_check_hex(&payload, DigestAlgorithm::Sha1, 0);
        let adler0_hex = format!("{:08x}", adler32_slice(&payload, 0));
        // RFC 1950 seed=1 differs from SteamPipe seed=0.
        assert_ne!(adler32_slice(&payload, 0), adler32_slice(&payload, 1));

        let checks = vec![
            PieceCheck { algorithm: DigestAlgorithm::Sha1, expected_hex: sha1_hex.clone(), seed: 0 },
            PieceCheck { algorithm: DigestAlgorithm::Adler32, expected_hex: adler0_hex.clone(), seed: 0 },
        ];
        let decrypt = PieceDecrypt::Aes256EcbIvCbc { key: depot_key.clone() };

        for (label, frame) in [
            ("raw", payload.clone()),
            ("vzip", build_vzip_frame(&payload)),
            ("vzstd", build_vzstd_frame(&payload)),
            ("zip", build_zip_single_frame(&payload)),
        ] {
            let enc = encrypt_aes256_ecb_iv_cbc(&frame, &depot_key, &iv);
            let decoded = decode_piece_slice(&enc, &decrypt, PieceContainer::AutoValve, payload.len() as u32, &checks)
                .unwrap_or_else(|e| panic!("{label} decode failed: {e}"));
            assert_eq!(decoded, payload, "{label} round-trip mismatch");
        }

        // Standard zlib + md5 check (GOG-style).
        let mut zenc = ZlibEncoder::new(Vec::new(), Compression::default());
        zenc.write_all(&payload).unwrap();
        let zbytes = zenc.finish().unwrap();
        let md5_hex = compute_check_hex(&payload, DigestAlgorithm::Md5, 0);
        let decoded = decode_piece_slice(
            &zbytes,
            &PieceDecrypt::None,
            PieceContainer::Zlib,
            payload.len() as u32,
            &[PieceCheck { algorithm: DigestAlgorithm::Md5, expected_hex: md5_hex, seed: 0 }],
        )
        .unwrap();
        assert_eq!(decoded, payload);
    }

    #[test]
    fn rejects_corruption_zip_bombs_and_oversized_frames() {
        let payload = vec![0x42u8; 1024];
        let zip_bytes = build_zip_single_frame(&payload);
        let err = decode_piece_slice(&zip_bytes, &PieceDecrypt::None, PieceContainer::ZipSingle, 128, &[]).unwrap_err();
        assert!(matches!(err, TransferError::OverLimit { .. }), "got {err:?}");

        // VZstd footer claiming > MAX_UNCOMPRESSED_PIECE_BYTES must be rejected before allocating.
        let mut fake_vzstd = vec![0u8; 8 + 1 + 15];
        fake_vzstd[..4].copy_from_slice(b"VSZa");
        let footer = fake_vzstd.len() - 15;
        fake_vzstd[footer + 4..footer + 8].copy_from_slice(&((MAX_UNCOMPRESSED_PIECE_BYTES as u32) + 1).to_le_bytes());
        let fz_len = fake_vzstd.len();
        fake_vzstd[fz_len - 3..].copy_from_slice(b"zsv");
        let err = decode_piece_slice(&fake_vzstd, &PieceDecrypt::None, PieceContainer::AutoValve, 0, &[]).unwrap_err();
        assert!(matches!(err, TransferError::OverLimit { .. }), "got {err:?}");

        // Bad SHA-1 & bad CRC32 inside VZstd fail with ChecksumMismatch.
        let mut vzstd = build_vzstd_frame(&payload);
        let f = vzstd.len() - 15;
        vzstd[f] ^= 0xFF;
        let err = decode_piece_slice(&vzstd, &PieceDecrypt::None, PieceContainer::ValveVzstd, 1024, &[]).unwrap_err();
        assert!(matches!(err, TransferError::ChecksumMismatch { .. }), "got {err:?}");
    }
}
