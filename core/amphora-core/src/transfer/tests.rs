use std::collections::HashMap;
use std::fs;
use std::io::{Cursor, Write};
use std::os::unix::fs::PermissionsExt;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Instant;

use flate2::Compression;
use flate2::write::{GzEncoder, ZlibEncoder};
use lzma_rust2::{XzOptions, XzWriter};
use ruzstd::encoding::CompressionLevel;
use tar::{Builder, Header};
use tempfile::tempdir;
use zip::write::SimpleFileOptions;

use crate::archive::CancelToken;
use crate::transfer::archive_job::run_archive_job;
use crate::transfer::chunk_job::TransferSession;
use crate::transfer::codec::compute_check_hex;
use crate::transfer::model::{
    ArchiveFormat, ArchiveJobSpec, ByteFetcher, DigestAlgorithm, FetchRequest, FileDownloadSpec, FileItemSpec,
    HeaderPair, PieceCheck, PieceContainer, PieceDecrypt, PieceSpec, TransferError, TransferJobSpec, TransferLimits,
    TransferObserver, TransferProgress, TransferSource, TransferStreamSink,
};
use crate::transfer::stream::download_file;

struct FnFetcher<F>(F);

fn fn_fetcher<F>(f: F) -> Box<dyn ByteFetcher>
where
    F: Fn(FetchRequest, Arc<TransferStreamSink>, Arc<CancelToken>) -> Result<(), TransferError> + Send + Sync + 'static,
{
    Box::new(FnFetcher(f))
}

impl<F> ByteFetcher for FnFetcher<F>
where
    F: Fn(FetchRequest, Arc<TransferStreamSink>, Arc<CancelToken>) -> Result<(), TransferError> + Send + Sync,
{
    fn fetch(
        &self,
        request: FetchRequest,
        sink: Arc<TransferStreamSink>,
        cancel: Arc<CancelToken>,
    ) -> Result<(), TransferError> {
        (self.0)(request, sink, cancel)
    }
}

type AuthRefreshFn = Arc<dyn Fn(&str) -> Option<TransferSource> + Send + Sync>;

#[derive(Default)]
struct RecordingObserver {
    progress: Mutex<Vec<TransferProgress>>,
    auth_calls: AtomicUsize,
    auth_refresh: Option<AuthRefreshFn>,
}

impl TransferObserver for RecordingObserver {
    fn on_progress(&self, progress: TransferProgress) {
        self.progress.lock().unwrap().push(progress);
    }

    fn on_source_auth_expired(&self, source_id: String) -> Option<TransferSource> {
        self.auth_calls.fetch_add(1, Ordering::SeqCst);
        self.auth_refresh.as_ref().and_then(|f| f(&source_id))
    }
}

fn fast_limits(attempts: u32) -> TransferLimits {
    TransferLimits {
        max_concurrency: 4,
        max_attempts: attempts,
        base_backoff_ms: 0,
        max_backoff_ms: 0,
        max_bytes_per_sec: 0,
        min_free_bytes: 0,
        available_bytes: None,
    }
}

fn test_source(id: &str, base_url: &str, weight: u32) -> TransferSource {
    TransferSource {
        id: id.to_owned(),
        base_url: base_url.to_owned(),
        url_query: String::new(),
        headers: Vec::new(),
        weight,
    }
}

fn make_tar_bytes(entries: &[(&str, &[u8], u32)]) -> Vec<u8> {
    let mut tar_buf = Vec::new();
    {
        let mut builder = Builder::new(&mut tar_buf);
        for (path, data, mode) in entries {
            let mut hdr = Header::new_ustar();
            hdr.set_size(data.len() as u64);
            hdr.set_mode(*mode);
            hdr.set_cksum();
            builder.append_data(&mut hdr, *path, Cursor::new(*data)).unwrap();
        }
        builder.finish().unwrap();
    }
    tar_buf
}

#[test]
fn download_file_resumes_handles_bad_206_overflow_416_404_failover_403_and_disk_full() {
    let dir = tempdir().unwrap();
    let payload: Vec<u8> = (0..64 * 1024).map(|i| ((i * 31 + 7) & 0xFF) as u8).collect();

    // 1. Resume from partial via HTTP 206 + strict Content-Range.
    let part = dir.path().join("resume.part");
    fs::write(&part, &payload[..16 * 1024]).unwrap();
    let seen_range = Arc::new(Mutex::new(None));
    let payload_c = payload.clone();
    let seen_c = Arc::clone(&seen_range);
    let written = download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn1", "https://cdn.example", 10)],
            url_path: "/file.bin".to_owned(),
            part_path: part.to_string_lossy().into_owned(),
            expected_size: payload.len() as u64,
            max_download_bytes: 0,
            limits: fast_limits(3),
        },
        fn_fetcher(move |req, sink, _cancel| {
            *seen_c.lock().unwrap() = req.range;
            let start = req.range.map(|r| r.start as usize).unwrap_or(0);
            let slice = &payload_c[start..];
            let cr = format!("bytes {}-{}/{}", start, payload_c.len() - 1, payload_c.len());
            sink.on_response(206, Some(slice.len() as u64), Some(cr), None)?;
            sink.write(slice.to_vec())
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap();
    assert_eq!(written, payload.len() as u64);
    assert_eq!(seen_range.lock().unwrap().unwrap().start, 16 * 1024);
    assert_eq!(fs::read(&part).unwrap(), payload);

    // 2. Bad 206 (missing Content-Range) deletes corrupt .part and recovers on retry with 200.
    let bad206 = dir.path().join("bad206.part");
    fs::write(&bad206, &payload[..4096]).unwrap();
    let calls = Arc::new(AtomicUsize::new(0));
    let calls_c = Arc::clone(&calls);
    let payload_c = payload.clone();
    let written = download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn1", "https://cdn.example", 10)],
            url_path: "/bad206".to_owned(),
            part_path: bad206.to_string_lossy().into_owned(),
            expected_size: payload.len() as u64,
            max_download_bytes: 0,
            limits: fast_limits(2),
        },
        fn_fetcher(move |_req, sink, _cancel| {
            if calls_c.fetch_add(1, Ordering::SeqCst) == 0 {
                sink.on_response(206, Some(100), None, None)?;
                sink.write(vec![0; 100])
            } else {
                sink.on_response(200, Some(payload_c.len() as u64), None, None)?;
                sink.write(payload_c.clone())
            }
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap();
    assert_eq!(written, payload.len() as u64);
    assert_eq!(calls.load(Ordering::SeqCst), 2);
    assert_eq!(fs::read(&bad206).unwrap(), payload);

    // 3. Byte overflow aborts immediately (no retry) and deletes corrupt .part.
    let overflow_part = dir.path().join("overflow.part");
    let err = download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn1", "https://cdn.example", 10)],
            url_path: "/overflow".to_owned(),
            part_path: overflow_part.to_string_lossy().into_owned(),
            expected_size: 1024,
            max_download_bytes: 0,
            limits: fast_limits(3),
        },
        fn_fetcher(|_req, sink, _cancel| {
            sink.on_response(200, None, None, None)?;
            sink.write(vec![0x2A; 2048])
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::SizeOverflow { expected: 1024, actual: 2048 }), "got {err:?}");
    assert!(!overflow_part.exists());

    // 4. Single-source 404 fails fast without retry.
    let calls_404 = Arc::new(AtomicUsize::new(0));
    let calls_404_c = Arc::clone(&calls_404);
    let err = download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn1", "https://cdn.example", 10)],
            url_path: "/missing".to_owned(),
            part_path: dir.path().join("missing.part").to_string_lossy().into_owned(),
            expected_size: 1024,
            max_download_bytes: 0,
            limits: fast_limits(4),
        },
        fn_fetcher(move |_req, sink, _cancel| {
            calls_404_c.fetch_add(1, Ordering::SeqCst);
            sink.on_response(404, None, None, None)
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::HttpStatus { status: 404, retryable: false, .. }));
    assert_eq!(calls_404.load(Ordering::SeqCst), 1);

    // 5. Mirror failover: higher-weight mirror returns 500, backup mirror serves 200.
    let failover_part = dir.path().join("failover.part");
    let payload_c = payload.clone();
    let written = download_file(
        FileDownloadSpec {
            sources: vec![
                test_source("backup", "https://backup.example", 5),
                test_source("primary", "https://primary.example", 20),
            ],
            url_path: "/pkg.bin".to_owned(),
            part_path: failover_part.to_string_lossy().into_owned(),
            expected_size: payload.len() as u64,
            max_download_bytes: 0,
            limits: fast_limits(3),
        },
        fn_fetcher(move |req, sink, _cancel| {
            if req.url.starts_with("https://primary.example") {
                sink.on_response(503, None, None, None)
            } else {
                sink.on_response(200, Some(payload_c.len() as u64), None, None)?;
                sink.write(payload_c.clone())
            }
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap();
    assert_eq!(written, payload.len() as u64);
    assert_eq!(fs::read(&failover_part).unwrap(), payload);

    // 6. HTTP 403 triggers on_source_auth_expired and retries with updated headers.
    let auth_part = dir.path().join("auth.part");
    let payload_c = payload.clone();
    let obs = RecordingObserver {
        auth_refresh: Some(Arc::new(|src_id| {
            assert_eq!(src_id, "cdn-auth");
            Some(TransferSource {
                id: "cdn-auth".to_owned(),
                base_url: "https://auth.example".to_owned(),
                url_query: String::new(),
                headers: vec![HeaderPair { name: "Authorization".to_owned(), value: "Bearer fresh".to_owned() }],
                weight: 10,
            })
        })),
        ..Default::default()
    };
    let written = download_file(
        FileDownloadSpec {
            sources: vec![TransferSource {
                id: "cdn-auth".to_owned(),
                base_url: "https://auth.example".to_owned(),
                url_query: String::new(),
                headers: vec![HeaderPair { name: "Authorization".to_owned(), value: "Bearer stale".to_owned() }],
                weight: 10,
            }],
            url_path: "/secret.bin".to_owned(),
            part_path: auth_part.to_string_lossy().into_owned(),
            expected_size: payload.len() as u64,
            max_download_bytes: 0,
            limits: fast_limits(2),
        },
        fn_fetcher(move |req, sink, _cancel| {
            let fresh = req.headers.iter().any(|h| h.value == "Bearer fresh");
            if !fresh {
                sink.on_response(403, None, None, None)
            } else {
                sink.on_response(200, Some(payload_c.len() as u64), None, None)?;
                sink.write(payload_c.clone())
            }
        }),
        Box::new(obs),
        CancelToken::new(),
    )
    .unwrap();
    assert_eq!(written, payload.len() as u64);

    // 7. Disk-full pre-flight check returns InsufficientSpace before touching network.
    let mut disk_limits = fast_limits(1);
    disk_limits.available_bytes = Some(4096);
    disk_limits.min_free_bytes = 2048;
    let err = download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn1", "https://cdn.example", 10)],
            url_path: "/big.bin".to_owned(),
            part_path: dir.path().join("big.part").to_string_lossy().into_owned(),
            expected_size: 10_000,
            max_download_bytes: 0,
            limits: disk_limits,
        },
        fn_fetcher(|_req, _sink, _cancel| panic!("network must not be called when disk is full")),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::InsufficientSpace { needed: 12_048, available: 4096 }));
}

#[test]
fn download_file_rate_limit_paces_and_preserves_partial_on_cancel() {
    let dir = tempdir().unwrap();
    let part = dir.path().join("paced.part");
    let payload = vec![0x5Au8; 128 * 1024];

    // 1. Rate-limit to 256 KiB/s with initial burst 256 KiB -> 320 KiB total takes > 150ms.
    let large = vec![0x33u8; 320 * 1024];
    let mut limits = fast_limits(1);
    limits.max_bytes_per_sec = 256 * 1024;
    let start = Instant::now();
    let large_c = large.clone();
    download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn", "https://cdn.example", 1)],
            url_path: "/paced".to_owned(),
            part_path: part.to_string_lossy().into_owned(),
            expected_size: large.len() as u64,
            max_download_bytes: 0,
            limits,
        },
        fn_fetcher(move |_req, sink, _cancel| {
            sink.on_response(200, Some(large_c.len() as u64), None, None)?;
            for chunk in large_c.chunks(32 * 1024) {
                sink.write(chunk.to_vec())?;
            }
            Ok(())
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap();
    assert!(start.elapsed().as_millis() >= 150, "rate limiter did not pace: {:?}", start.elapsed());

    // 2. Cancelling mid-stream preserves valid partial bytes on disk for clean resume.
    let cancel_part = dir.path().join("cancel.part");
    let cancel = CancelToken::new();
    let payload_c = payload.clone();
    let err = download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn", "https://cdn.example", 1)],
            url_path: "/cancel".to_owned(),
            part_path: cancel_part.to_string_lossy().into_owned(),
            expected_size: payload.len() as u64,
            max_download_bytes: 0,
            limits: fast_limits(2),
        },
        fn_fetcher(move |_req, sink, cancel| {
            sink.on_response(200, Some(payload_c.len() as u64), None, None)?;
            sink.write(payload_c[..32 * 1024].to_vec())?;
            cancel.cancel();
            sink.write(payload_c[32 * 1024..].to_vec())
        }),
        Box::new(RecordingObserver::default()),
        cancel,
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::Cancelled));
    assert_eq!(fs::metadata(&cancel_part).unwrap().len(), 32 * 1024);
}

#[test]
fn archive_job_extracts_tar_xz_tar_gz_tar_zst_zip_and_rejects_bad_digest_and_traversal() {
    let dir = tempdir().unwrap();
    let tar_raw = make_tar_bytes(&[
        ("game-root/bin/game.exe", b"MZ-GAME-BIN", 0o755),
        ("game-root/data/config.ini", b"[cfg]\nok=1\n", 0o644),
    ]);

    // Build .tar.xz, .tar.gz, .tar.zst, and .zip versions.
    let mut tar_xz = Vec::new();
    {
        let mut xzw = XzWriter::new(&mut tar_xz, XzOptions::with_preset(1)).unwrap();
        xzw.write_all(&tar_raw).unwrap();
        xzw.finish().unwrap();
    }
    let mut tar_gz = Vec::new();
    {
        let mut gzw = GzEncoder::new(&mut tar_gz, Compression::fast());
        gzw.write_all(&tar_raw).unwrap();
        gzw.finish().unwrap();
    }
    let tar_zst = ruzstd::encoding::compress_to_vec(Cursor::new(&tar_raw), CompressionLevel::Fastest);
    let mut zip_bytes = Vec::new();
    {
        let mut cur = Cursor::new(&mut zip_bytes);
        let mut zw = zip::ZipWriter::new(&mut cur);
        zw.start_file("game-root/bin/game.exe", SimpleFileOptions::default().unix_permissions(0o755)).unwrap();
        zw.write_all(b"MZ-GAME-BIN").unwrap();
        zw.start_file("game-root/data/config.ini", SimpleFileOptions::default().unix_permissions(0o644)).unwrap();
        zw.write_all(b"[cfg]\nok=1\n").unwrap();
        zw.finish().unwrap();
    }

    for (name, format, bytes) in [
        ("txz", ArchiveFormat::TarXz, tar_xz),
        ("tgz", ArchiveFormat::TarGz, tar_gz),
        ("tzst", ArchiveFormat::TarZst, tar_zst),
        ("zip", ArchiveFormat::Zip, zip_bytes),
    ] {
        let sha = compute_check_hex(&bytes, DigestAlgorithm::Sha256, 0);
        let part = dir.path().join(format!("{name}.part"));
        let dest = dir.path().join(format!("out-{name}"));
        let bytes_c = bytes.clone();
        let summary = run_archive_job(
            ArchiveJobSpec {
                op_id: format!("op-{name}"),
                sources: vec![test_source("cdn", "https://cdn.example", 10)],
                url_path: format!("/{name}"),
                part_path: part.to_string_lossy().into_owned(),
                dest_dir: dest.to_string_lossy().into_owned(),
                expected_size: bytes.len() as u64,
                max_download_bytes: 0,
                digest: Some(PieceCheck { algorithm: DigestAlgorithm::Sha256, expected_hex: sha, seed: 0 }),
                format,
                strip_components: 1,
                max_files: 16,
                max_extracted_bytes: 1024 * 1024,
                allow_symlinks: false,
                limits: fast_limits(2),
            },
            fn_fetcher(move |_req, sink, _cancel| {
                sink.on_response(200, Some(bytes_c.len() as u64), None, None)?;
                sink.write(bytes_c.clone())
            }),
            Box::new(RecordingObserver::default()),
            CancelToken::new(),
        )
        .unwrap_or_else(|e| panic!("{name} archive job failed: {e}"));

        assert_eq!(summary.files, 2, "{name}");
        let exe = dest.join("bin/game.exe");
        assert_eq!(fs::read(&exe).unwrap(), b"MZ-GAME-BIN");
        assert_ne!(fs::metadata(&exe).unwrap().permissions().mode() & 0o100, 0, "{name} exe bit lost");
        assert_eq!(fs::read(dest.join("data/config.ini")).unwrap(), b"[cfg]\nok=1\n");
        assert!(!part.exists(), "{name} part file should be removed after commit");
    }

    // Bad digest deletes corrupt .part and leaves dest untouched.
    let bad_part = dir.path().join("bad-digest.part");
    let bad_dest = dir.path().join("bad-digest-out");
    let err = run_archive_job(
        ArchiveJobSpec {
            op_id: "op-bad-digest".to_owned(),
            sources: vec![test_source("cdn", "https://cdn.example", 10)],
            url_path: "/bad".to_owned(),
            part_path: bad_part.to_string_lossy().into_owned(),
            dest_dir: bad_dest.to_string_lossy().into_owned(),
            expected_size: 16,
            max_download_bytes: 0,
            digest: Some(PieceCheck { algorithm: DigestAlgorithm::Sha256, expected_hex: "00".repeat(32), seed: 0 }),
            format: ArchiveFormat::SingleFile,
            strip_components: 0,
            max_files: 1,
            max_extracted_bytes: 64,
            allow_symlinks: false,
            limits: fast_limits(1),
        },
        fn_fetcher(|_req, sink, _cancel| {
            sink.on_response(200, Some(16), None, None)?;
            sink.write(vec![0xAB; 16])
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::ChecksumMismatch { .. }));
    assert!(!bad_part.exists());
    assert!(!bad_dest.exists());

    // Zip with traversal entry is rejected before commit.
    let mut evil_zip = Vec::new();
    {
        let mut cur = Cursor::new(&mut evil_zip);
        let mut zw = zip::ZipWriter::new(&mut cur);
        zw.start_file("../escape.txt", SimpleFileOptions::default()).unwrap();
        zw.write_all(b"evil").unwrap();
        zw.finish().unwrap();
    }
    let evil_dest = dir.path().join("evil-out");
    let evil_c = evil_zip.clone();
    let err = run_archive_job(
        ArchiveJobSpec {
            op_id: "op-evil".to_owned(),
            sources: vec![test_source("cdn", "https://cdn.example", 10)],
            url_path: "/evil.zip".to_owned(),
            part_path: dir.path().join("evil.part").to_string_lossy().into_owned(),
            dest_dir: evil_dest.to_string_lossy().into_owned(),
            expected_size: evil_zip.len() as u64,
            max_download_bytes: 0,
            digest: None,
            format: ArchiveFormat::Zip,
            strip_components: 0,
            max_files: 8,
            max_extracted_bytes: 1024,
            allow_symlinks: false,
            limits: fast_limits(1),
        },
        fn_fetcher(move |_req, sink, _cancel| {
            sink.on_response(200, Some(evil_c.len() as u64), None, None)?;
            sink.write(evil_c.clone())
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::ArchiveRejected { .. }), "got {err:?}");
    assert!(!evil_dest.exists());
}

#[test]
fn chunk_session_multi_worker_encrypted_case_folding_auth_dedup_and_20_crash_resumes() {
    use crate::transfer::codec::tests::{
        build_vzip_frame, build_vzstd_frame, build_zip_single_frame, encrypt_aes256_ecb_iv_cbc,
    };

    let dir = tempdir().unwrap();
    let depot_key: Vec<u8> = (0u8..32).map(|i| i.wrapping_mul(13).wrapping_add(5)).collect();
    let iv: [u8; 16] = std::array::from_fn(|i| (i as u8).wrapping_add(3));

    // Build 3 files: a multi-chunk binary (mixed VZip/VZstd/Zip/Raw encrypted), a case-folded sibling
    // ("Data/a.pak" and "data/b.pak"), and an empty marker file.
    let big_content: Vec<u8> = (0..120 * 1024).map(|i| ((i * 17 + 11) & 0xFF) as u8).collect();
    let pak_a: Vec<u8> = b"PAK-ALPHA-CONTENT-".repeat(256);
    let pak_b: Vec<u8> = b"PAK-BETA-CONTENT--".repeat(256);

    let mut chunk_store: HashMap<String, Vec<u8>> = HashMap::new();
    let mut make_pieces = |prefix: &str, data: &[u8], chunk_size: usize| -> Vec<PieceSpec> {
        let mut pieces = Vec::new();
        for (idx, chunk) in data.chunks(chunk_size).enumerate() {
            let offset = (idx * chunk_size) as u64;
            let url_path = format!("/depot/100/chunk/{prefix}-{idx}");
            let (wire, decrypt, container) = match idx % 5 {
                0 => (
                    encrypt_aes256_ecb_iv_cbc(&build_vzstd_frame(chunk), &depot_key, &iv),
                    PieceDecrypt::Aes256EcbIvCbc { key: depot_key.clone() },
                    PieceContainer::AutoValve,
                ),
                1 => (
                    encrypt_aes256_ecb_iv_cbc(&build_vzip_frame(chunk), &depot_key, &iv),
                    PieceDecrypt::Aes256EcbIvCbc { key: depot_key.clone() },
                    PieceContainer::AutoValve,
                ),
                2 => (
                    encrypt_aes256_ecb_iv_cbc(&build_zip_single_frame(chunk), &depot_key, &iv),
                    PieceDecrypt::Aes256EcbIvCbc { key: depot_key.clone() },
                    PieceContainer::AutoValve,
                ),
                3 => {
                    let mut ze = ZlibEncoder::new(Vec::new(), Compression::fast());
                    ze.write_all(chunk).unwrap();
                    (ze.finish().unwrap(), PieceDecrypt::None, PieceContainer::Zlib)
                }
                _ => (chunk.to_vec(), PieceDecrypt::None, PieceContainer::Raw),
            };
            let sha1_hex = compute_check_hex(chunk, DigestAlgorithm::Sha1, 0);
            let adler0_hex = compute_check_hex(chunk, DigestAlgorithm::Adler32, 0);
            let wire_len = wire.len() as u32;
            chunk_store.insert(url_path.clone(), wire);
            pieces.push(PieceSpec {
                url_path,
                range: None,
                file_offset: offset,
                wire_len,
                plain_len: chunk.len() as u32,
                decrypt,
                container,
                checks: vec![
                    PieceCheck { algorithm: DigestAlgorithm::Sha1, expected_hex: sha1_hex, seed: 0 },
                    PieceCheck { algorithm: DigestAlgorithm::Adler32, expected_hex: adler0_hex, seed: 0 },
                ],
            });
        }
        pieces
    };

    let files = vec![
        FileItemSpec {
            rel_path: "bin/Game.exe".to_owned(),
            size: big_content.len() as u64,
            whole_check: Some(PieceCheck {
                algorithm: DigestAlgorithm::Sha1,
                expected_hex: compute_check_hex(&big_content, DigestAlgorithm::Sha1, 0),
                seed: 0,
            }),
            executable: true,
            pieces: make_pieces("exe", &big_content, 4096), // 30 pieces
        },
        FileItemSpec {
            rel_path: "Data/a.pak".to_owned(),
            size: pak_a.len() as u64,
            whole_check: Some(PieceCheck {
                algorithm: DigestAlgorithm::Sha256,
                expected_hex: compute_check_hex(&pak_a, DigestAlgorithm::Sha256, 0),
                seed: 0,
            }),
            executable: false,
            pieces: make_pieces("paka", &pak_a, 2048),
        },
        FileItemSpec {
            rel_path: "data/b.pak".to_owned(),
            size: pak_b.len() as u64,
            whole_check: Some(PieceCheck {
                algorithm: DigestAlgorithm::Sha256,
                expected_hex: compute_check_hex(&pak_b, DigestAlgorithm::Sha256, 0),
                seed: 0,
            }),
            executable: false,
            pieces: make_pieces("pakb", &pak_b, 2048),
        },
        FileItemSpec {
            rel_path: "empty.flag".to_owned(),
            size: 0,
            whole_check: None,
            executable: false,
            pieces: Vec::new(),
        },
    ];
    let total_pieces: u64 = files.iter().map(|f| f.pieces.len() as u64).sum();
    let store = Arc::new(chunk_store);

    // Part A: 4 concurrent workers with 403 deduplicated auth refresh + corrupt mirror failover.
    let dest_a = dir.path().join("dest-a");
    let state_a = dir.path().join("state-a");
    let spec_a = TransferJobSpec {
        op_id: "steam-e1-parallel".to_owned(),
        dest_dir: dest_a.to_string_lossy().into_owned(),
        state_dir: state_a.to_string_lossy().into_owned(),
        sources: vec![
            TransferSource {
                id: "cdn-primary".to_owned(),
                base_url: "https://cdn1.example".to_owned(),
                url_query: String::new(),
                headers: vec![HeaderPair { name: "X-Token".to_owned(), value: "expired".to_owned() }],
                weight: 20,
            },
            TransferSource {
                id: "cdn-backup".to_owned(),
                base_url: "https://cdn2.example".to_owned(),
                url_query: String::new(),
                headers: vec![HeaderPair { name: "X-Token".to_owned(), value: "valid".to_owned() }],
                weight: 10,
            },
        ],
        files: files.clone(),
        limits: fast_limits(4),
    };

    let cancel_a = CancelToken::new();
    let session_a = TransferSession::new(spec_a, Arc::clone(&cancel_a)).unwrap();
    let auth_refreshes = Arc::new(AtomicUsize::new(0));
    let injected_corrupt = Arc::new(AtomicBool::new(false));

    let mut handles = Vec::new();
    for _ in 0..4 {
        let sess = Arc::clone(&session_a);
        let st = Arc::clone(&store);
        let auth_c = Arc::clone(&auth_refreshes);
        let corrupt_c = Arc::clone(&injected_corrupt);
        handles.push(thread::spawn(move || {
            let obs = RecordingObserver {
                auth_refresh: Some(Arc::new(move |id| {
                    auth_c.fetch_add(1, Ordering::SeqCst);
                    Some(TransferSource {
                        id: id.to_owned(),
                        base_url: "https://cdn1.example".to_owned(),
                        url_query: String::new(),
                        headers: vec![HeaderPair { name: "X-Token".to_owned(), value: "valid".to_owned() }],
                        weight: 20,
                    })
                })),
                ..Default::default()
            };
            sess.run_worker(
                fn_fetcher(move |req, sink, _cancel| {
                    let valid = req.headers.iter().any(|h| h.value == "valid");
                    if !valid {
                        return sink.on_response(403, None, None, None);
                    }
                    let path = req.url.split(".example").nth(1).unwrap();
                    let mut bytes = st.get(path).unwrap().clone();
                    // Inject 1 corrupt chunk on cdn1 to verify automatic checksum retry + failover.
                    if req.url.starts_with("https://cdn1.example")
                        && path.ends_with("exe-5")
                        && !corrupt_c.swap(true, Ordering::SeqCst)
                    {
                        bytes[0] ^= 0xFF;
                    }
                    sink.on_response(200, Some(bytes.len() as u64), None, None)?;
                    sink.write(bytes)
                }),
                Box::new(obs),
            )
        }));
    }
    for h in handles {
        h.join().unwrap().unwrap();
    }
    let summary_a = session_a.finish().unwrap();
    assert_eq!(summary_a.files, 4);
    assert_eq!(summary_a.pieces_downloaded, total_pieces);
    assert_eq!(summary_a.pieces_reused, 0);
    // Deduplicated across 4 concurrent workers: primary 403 refreshed at most once!
    assert_eq!(auth_refreshes.load(Ordering::SeqCst), 1);
    assert_eq!(fs::read(dest_a.join("bin/Game.exe")).unwrap(), big_content);
    assert_ne!(fs::metadata(dest_a.join("bin/Game.exe")).unwrap().permissions().mode() & 0o100, 0);
    assert_eq!(fs::read(dest_a.join("empty.flag")).unwrap(), b"");
    // Case-insensitive directory merge: only ONE Data/ or data/ folder exists under dest_a!
    let data_dirs: Vec<_> = fs::read_dir(&dest_a)
        .unwrap()
        .flatten()
        .filter(|e| e.file_name().to_string_lossy().eq_ignore_ascii_case("data"))
        .collect();
    assert_eq!(data_dirs.len(), 1, "Data/ and data/ must fold into one directory");
    assert_eq!(fs::read(data_dirs[0].path().join("a.pak")).unwrap(), pak_a);
    assert_eq!(fs::read(data_dirs[0].path().join("b.pak")).unwrap(), pak_b);

    // Part B: 20 sequential kill-and-resume cycles verifying checkpoint convergence with zero lost work.
    let dest_b = dir.path().join("dest-b");
    let state_b = dir.path().join("state-b");
    let total_fetches = Arc::new(AtomicUsize::new(0));
    let mut final_summary = None;

    for round in 0..25 {
        let cancel = CancelToken::new();
        let spec_b = TransferJobSpec {
            op_id: "steam-e1-crash-loop".to_owned(),
            dest_dir: dest_b.to_string_lossy().into_owned(),
            state_dir: state_b.to_string_lossy().into_owned(),
            sources: vec![test_source("cdn", "https://cdn.example", 10)],
            files: files.clone(),
            limits: fast_limits(2),
        };
        let session = TransferSession::new(spec_b, Arc::clone(&cancel)).unwrap();
        let st = Arc::clone(&store);
        let fetches = Arc::clone(&total_fetches);
        let round_fetches = Arc::new(AtomicUsize::new(0));
        let rf_c = Arc::clone(&round_fetches);
        let kill_after = if round < 20 { 2 } else { usize::MAX };

        let worker_res = session.run_worker(
            fn_fetcher(move |req, sink, cancel| {
                let n = rf_c.fetch_add(1, Ordering::SeqCst);
                if n >= kill_after {
                    cancel.cancel();
                    return Err(TransferError::Cancelled);
                }
                fetches.fetch_add(1, Ordering::SeqCst);
                let path = req.url.split(".example").nth(1).unwrap();
                let bytes = st.get(path).unwrap().clone();
                sink.on_response(200, Some(bytes.len() as u64), None, None)?;
                sink.write(bytes)
            }),
            Box::new(RecordingObserver::default()),
        );

        match worker_res {
            Ok(()) => {
                final_summary = Some(session.finish().unwrap());
                break;
            }
            Err(TransferError::Cancelled) => {
                // Simulate process death: drop session without calling finish().
                assert!(state_b.join("steam-e1-crash-loop.checkpoint.json").is_file());
            }
            Err(other) => panic!("unexpected error on round {round}: {other}"),
        }
    }

    let summary_b = final_summary.expect("should converge within 25 rounds");
    assert_eq!(summary_b.files, 4);
    assert!(summary_b.pieces_reused > 0, "expected checkpoint reuse across kills");
    // Every piece was downloaded EXACTLY once across all 20 kills + resumes!
    assert_eq!(total_fetches.load(Ordering::SeqCst) as u64, total_pieces);
    assert_eq!(fs::read(dest_b.join("bin/Game.exe")).unwrap(), big_content);
    let data_dirs_b: Vec<_> = fs::read_dir(&dest_b)
        .unwrap()
        .flatten()
        .filter(|e| e.file_name().to_string_lossy().eq_ignore_ascii_case("data"))
        .collect();
    assert_eq!(data_dirs_b.len(), 1);
    assert_eq!(fs::read(data_dirs_b[0].path().join("a.pak")).unwrap(), pak_a);
    assert_eq!(fs::read(data_dirs_b[0].path().join("b.pak")).unwrap(), pak_b);
    assert!(!state_b.join("steam-e1-crash-loop.checkpoint.json").exists());
}

#[test]
fn carbon_review_regressions_url_truncation_piece_validation_zip_dos_vz_raw_and_poison_reset() {
    use crate::transfer::codec::decode_piece_bytes;

    let dir = tempdir().unwrap();

    // M1: Loopback prefix bypasses & userinfo must be rejected.
    for bad_url in [
        "http://localhost.attacker.com/x",
        "http://127.0.0.1.nip.io/x",
        "http://localhost@attacker.com/x",
        "http://[::1].evil.example/x",
        "https://user@cdn.example/x",
    ] {
        let err = download_file(
            FileDownloadSpec {
                sources: vec![test_source("bad", "", 1)],
                url_path: bad_url.to_owned(),
                part_path: dir.path().join("bad-url.part").to_string_lossy().into_owned(),
                expected_size: 16,
                max_download_bytes: 16,
                limits: fast_limits(1),
            },
            fn_fetcher(|_req, _sink, _cancel| panic!("must not fetch invalid url")),
            Box::new(RecordingObserver::default()),
            CancelToken::new(),
        )
        .unwrap_err();
        assert!(matches!(err, TransferError::InvalidSpec { .. }), "should reject {bad_url}, got {err:?}");
    }

    // H2: Truncated 200 response with Content-Length when expected_size == 0 must fail IncompleteTransfer.
    let err = download_file(
        FileDownloadSpec {
            sources: vec![test_source("cdn", "https://cdn.example", 1)],
            url_path: "/trunc".to_owned(),
            part_path: dir.path().join("trunc.part").to_string_lossy().into_owned(),
            expected_size: 0,
            max_download_bytes: 1024,
            limits: fast_limits(1),
        },
        fn_fetcher(|_req, sink, _cancel| {
            sink.on_response(200, Some(500), None, None)?;
            sink.write(vec![1u8; 100])
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::IncompleteTransfer { expected: 500, actual: 100 }), "got {err:?}");

    // L1: AutoValve must NOT misidentify a raw chunk starting with "VZ" (missing 'a' & "zv") as VZip.
    let raw_vz = b"VZ-raw-uncompressed-game-texture-data-0123456789".to_vec();
    let decoded = decode_piece_bytes(
        raw_vz.clone(),
        PieceDecrypt::None,
        PieceContainer::AutoValve,
        raw_vz.len() as u32,
        Vec::new(),
    )
    .unwrap();
    assert_eq!(decoded, raw_vz);

    // H1: TransferSession::new rejects plain_len == 0, overlapping pieces, and uncovered gaps.
    let base_job = |pieces: Vec<PieceSpec>, size: u64| TransferJobSpec {
        op_id: "h1-check".to_owned(),
        dest_dir: dir.path().join("h1-dest").to_string_lossy().into_owned(),
        state_dir: dir.path().join("h1-state").to_string_lossy().into_owned(),
        sources: vec![test_source("cdn", "https://cdn.example", 1)],
        files: vec![FileItemSpec { rel_path: "a.bin".to_owned(), size, whole_check: None, executable: false, pieces }],
        limits: fast_limits(1),
    };
    let mk_piece = |off: u64, plen: u32| PieceSpec {
        url_path: "/p".to_owned(),
        range: None,
        file_offset: off,
        wire_len: plen,
        plain_len: plen,
        decrypt: PieceDecrypt::None,
        container: PieceContainer::Raw,
        checks: Vec::new(),
    };
    assert!(matches!(
        TransferSession::new(base_job(vec![mk_piece(0, 0)], 10), CancelToken::new()),
        Err(TransferError::InvalidSpec { .. })
    ));
    assert!(matches!(
        TransferSession::new(base_job(vec![mk_piece(0, 8), mk_piece(4, 6)], 10), CancelToken::new()),
        Err(TransferError::InvalidSpec { .. })
    ));
    assert!(matches!(
        TransferSession::new(base_job(vec![mk_piece(0, 4), mk_piece(6, 4)], 10), CancelToken::new()),
        Err(TransferError::InvalidSpec { .. })
    ));

    // H4 + M3: Zip archive with >255-byte nested path (components <=255) succeeds, preserves empty dest_dir,
    // and rejects directory-flood DoS.
    let deep_rel = format!("{}/{}/{}/game.txt", "a".repeat(90), "b".repeat(90), "c".repeat(90));
    assert!(deep_rel.len() > 255);
    let mut deep_zip = Vec::new();
    {
        let mut cur = Cursor::new(&mut deep_zip);
        let mut zw = zip::ZipWriter::new(&mut cur);
        zw.start_file(&deep_rel, SimpleFileOptions::default()).unwrap();
        zw.write_all(b"deep-ok").unwrap();
        zw.finish().unwrap();
    }
    let precreated_dest = dir.path().join("precreated-empty-dest");
    fs::create_dir(&precreated_dest).unwrap();
    let deep_c = deep_zip.clone();
    let s = run_archive_job(
        ArchiveJobSpec {
            op_id: "deep-zip".to_owned(),
            sources: vec![test_source("cdn", "https://cdn.example", 1)],
            url_path: "/deep.zip".to_owned(),
            part_path: dir.path().join("deep.part").to_string_lossy().into_owned(),
            dest_dir: precreated_dest.to_string_lossy().into_owned(),
            expected_size: deep_zip.len() as u64,
            max_download_bytes: deep_zip.len() as u64,
            digest: None,
            format: ArchiveFormat::Zip,
            strip_components: 0,
            max_files: 4,
            max_extracted_bytes: 1024,
            allow_symlinks: false,
            limits: fast_limits(1),
        },
        fn_fetcher(move |_req, sink, _cancel| {
            sink.on_response(200, Some(deep_c.len() as u64), None, None)?;
            sink.write(deep_c.clone())
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap();
    assert_eq!(s.files, 1);
    assert_eq!(fs::read(precreated_dest.join(&deep_rel)).unwrap(), b"deep-ok");

    // M3: ZIP directory flood rejected under max_files=2 (max_aux_entries=32).
    let mut flood_zip = Vec::new();
    {
        let mut cur = Cursor::new(&mut flood_zip);
        let mut zw = zip::ZipWriter::new(&mut cur);
        for i in 0..40 {
            zw.add_directory(format!("d{i}/"), SimpleFileOptions::default()).unwrap();
        }
        zw.finish().unwrap();
    }
    let flood_c = flood_zip.clone();
    let err = run_archive_job(
        ArchiveJobSpec {
            op_id: "flood-zip".to_owned(),
            sources: vec![test_source("cdn", "https://cdn.example", 1)],
            url_path: "/flood.zip".to_owned(),
            part_path: dir.path().join("flood.part").to_string_lossy().into_owned(),
            dest_dir: dir.path().join("flood-out").to_string_lossy().into_owned(),
            expected_size: flood_zip.len() as u64,
            max_download_bytes: flood_zip.len() as u64,
            digest: None,
            format: ArchiveFormat::Zip,
            strip_components: 0,
            max_files: 2,
            max_extracted_bytes: 1024,
            allow_symlinks: false,
            limits: fast_limits(1),
        },
        fn_fetcher(move |_req, sink, _cancel| {
            sink.on_response(200, Some(flood_c.len() as u64), None, None)?;
            sink.write(flood_c.clone())
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .unwrap_err();
    assert!(matches!(err, TransferError::OverLimit { .. }), "expected OverLimit on dir flood, got {err:?}");

    // B2: Poisoned whole-file ChecksumMismatch clears staging + checkpoint so next run recovers cleanly.
    let poison_dest = dir.path().join("poison-dest");
    let poison_state = dir.path().join("poison-state");
    let good_bytes = b"good-file-payload-123456".to_vec();
    let bad_bytes = b"CORRUPTED-payload-123456".to_vec();
    let good_sha = compute_check_hex(&good_bytes, DigestAlgorithm::Sha256, 0);
    let poison_spec = TransferJobSpec {
        op_id: "poison-reset".to_owned(),
        dest_dir: poison_dest.to_string_lossy().into_owned(),
        state_dir: poison_state.to_string_lossy().into_owned(),
        sources: vec![test_source("cdn", "https://cdn.example", 1)],
        files: vec![FileItemSpec {
            rel_path: "check.bin".to_owned(),
            size: good_bytes.len() as u64,
            whole_check: Some(PieceCheck { algorithm: DigestAlgorithm::Sha256, expected_hex: good_sha, seed: 0 }),
            executable: false,
            pieces: vec![mk_piece(0, good_bytes.len() as u32)],
        }],
        limits: fast_limits(1),
    };
    let s1 = TransferSession::new(poison_spec.clone(), CancelToken::new()).unwrap();
    let bad_c = bad_bytes.clone();
    let err = s1
        .run_worker(
            fn_fetcher(move |_req, sink, _cancel| {
                sink.on_response(200, Some(bad_c.len() as u64), None, None)?;
                sink.write(bad_c.clone())
            }),
            Box::new(RecordingObserver::default()),
        )
        .unwrap_err();
    assert!(matches!(err, TransferError::ChecksumMismatch { .. }), "got {err:?}");

    // Next session on the exact same op_id + state_dir must NOT be wedged: re-downloads cleanly!
    let s2 = TransferSession::new(poison_spec, CancelToken::new()).unwrap();
    let good_c = good_bytes.clone();
    s2.run_worker(
        fn_fetcher(move |_req, sink, _cancel| {
            sink.on_response(200, Some(good_c.len() as u64), None, None)?;
            sink.write(good_c.clone())
        }),
        Box::new(RecordingObserver::default()),
    )
    .unwrap();
    let sum = s2.finish().unwrap();
    assert_eq!(sum.pieces_reused, 0);
    assert_eq!(sum.pieces_downloaded, 1);
    assert_eq!(fs::read(poison_dest.join("check.bin")).unwrap(), good_bytes);
}

#[test]
fn stage_e1_step0_t1_small_files_t3_503_window_and_t4_401_url_query() {
    let dir = tempdir().unwrap();

    // T-4: HTTP 401 triggers on_source_auth_expired + appends url_query token cleanly!
    let dest_401 = dir.path().join("dest-401");
    let state_401 = dir.path().join("state-401");
    let payload = b"steam-chunk-payload-t4".to_vec();
    let sha1 = compute_check_hex(&payload, DigestAlgorithm::Sha1, 0);
    let sess_401 = TransferSession::new(
        TransferJobSpec {
            op_id: "t4-401-query".to_owned(),
            dest_dir: dest_401.to_string_lossy().into_owned(),
            state_dir: state_401.to_string_lossy().into_owned(),
            sources: vec![TransferSource {
                id: "steam-cdn".to_owned(),
                base_url: "https://cdn.example".to_owned(),
                url_query: "token=stale".to_owned(),
                headers: Vec::new(),
                weight: 10,
            }],
            files: vec![FileItemSpec {
                rel_path: "bin/data.bin".to_owned(),
                size: payload.len() as u64,
                whole_check: Some(PieceCheck { algorithm: DigestAlgorithm::Sha1, expected_hex: sha1.clone(), seed: 0 }),
                executable: false,
                pieces: vec![PieceSpec {
                    url_path: "/depot/1/chunk/abc?v=1".to_owned(),
                    range: None,
                    file_offset: 0,
                    wire_len: payload.len() as u32,
                    plain_len: payload.len() as u32,
                    decrypt: PieceDecrypt::None,
                    container: PieceContainer::Raw,
                    checks: vec![PieceCheck { algorithm: DigestAlgorithm::Sha1, expected_hex: sha1.clone(), seed: 0 }],
                }],
            }],
            limits: fast_limits(3),
        },
        CancelToken::new(),
    )
    .unwrap();

    let payload_c = payload.clone();
    let seen_urls = Arc::new(Mutex::new(Vec::<String>::new()));
    let seen_urls_c = Arc::clone(&seen_urls);
    let obs_401 = RecordingObserver {
        auth_refresh: Some(Arc::new(|id| {
            Some(TransferSource {
                id: id.to_owned(),
                base_url: "https://cdn.example".to_owned(),
                url_query: "?token=fresh401".to_owned(),
                headers: Vec::new(),
                weight: 10,
            })
        })),
        ..Default::default()
    };
    sess_401
        .run_worker(
            fn_fetcher(move |req, sink, _cancel| {
                seen_urls_c.lock().unwrap().push(req.url.clone());
                if req.url.contains("token=fresh401") {
                    sink.on_response(200, Some(payload_c.len() as u64), None, None)?;
                    sink.write(payload_c.clone())
                } else {
                    sink.on_response(401, None, None, None)
                }
            }),
            Box::new(obs_401),
        )
        .unwrap();
    sess_401.finish().unwrap();
    let urls = seen_urls.lock().unwrap();
    assert_eq!(urls.len(), 2);
    assert_eq!(urls[0], "https://cdn.example/depot/1/chunk/abc?v=1&token=stale");
    assert_eq!(urls[1], "https://cdn.example/depot/1/chunk/abc?v=1&token=fresh401");
    assert_eq!(fs::read(dest_401.join("bin/data.bin")).unwrap(), payload);

    // T-3: 12 consecutive HTTP 503 responses (exceeding max_attempts=3) succeed within the 24-attempt cold-chunk window!
    let dest_503 = dir.path().join("dest-503");
    let state_503 = dir.path().join("state-503");
    let sess_503 = TransferSession::new(
        TransferJobSpec {
            op_id: "t3-503-window".to_owned(),
            dest_dir: dest_503.to_string_lossy().into_owned(),
            state_dir: state_503.to_string_lossy().into_owned(),
            sources: vec![test_source("edge", "https://edge.example", 10)],
            files: vec![FileItemSpec {
                rel_path: "cold.bin".to_owned(),
                size: payload.len() as u64,
                whole_check: None,
                executable: false,
                pieces: vec![PieceSpec {
                    url_path: "/cold".to_owned(),
                    range: None,
                    file_offset: 0,
                    wire_len: payload.len() as u32,
                    plain_len: payload.len() as u32,
                    decrypt: PieceDecrypt::None,
                    container: PieceContainer::Raw,
                    checks: Vec::new(),
                }],
            }],
            limits: fast_limits(3),
        },
        CancelToken::new(),
    )
    .unwrap();
    let hits_503 = Arc::new(AtomicUsize::new(0));
    let hits_503_c = Arc::clone(&hits_503);
    let payload_c = payload.clone();
    sess_503
        .run_worker(
            fn_fetcher(move |_req, sink, _cancel| {
                if hits_503_c.fetch_add(1, Ordering::SeqCst) < 12 {
                    sink.on_response(503, None, None, None)
                } else {
                    sink.on_response(200, Some(payload_c.len() as u64), None, None)?;
                    sink.write(payload_c.clone())
                }
            }),
            Box::new(RecordingObserver::default()),
        )
        .unwrap();
    sess_503.finish().unwrap();
    assert_eq!(hits_503.load(Ordering::SeqCst), 13);

    // T-1: 2,000 small single-piece files across 40 directories on 8 workers complete rapidly with batched bitset checkpoints!
    let dest_small = dir.path().join("dest-small");
    let state_small = dir.path().join("state-small");
    let small_bytes = vec![0x5Au8; 512];
    let mut small_files = Vec::with_capacity(2_000);
    for i in 0..2_000usize {
        small_files.push(FileItemSpec {
            rel_path: format!("assets/dir_{:02}/f_{i:04}.dat", i % 40),
            size: small_bytes.len() as u64,
            whole_check: None,
            executable: false,
            pieces: vec![PieceSpec {
                url_path: format!("/p/{i}"),
                range: None,
                file_offset: 0,
                wire_len: small_bytes.len() as u32,
                plain_len: small_bytes.len() as u32,
                decrypt: PieceDecrypt::None,
                container: PieceContainer::Raw,
                checks: Vec::new(),
            }],
        });
    }
    let t0 = Instant::now();
    let sess_small = TransferSession::new(
        TransferJobSpec {
            op_id: "t1-small-2000".to_owned(),
            dest_dir: dest_small.to_string_lossy().into_owned(),
            state_dir: state_small.to_string_lossy().into_owned(),
            sources: vec![test_source("mem", "https://mem.example", 10)],
            files: small_files,
            limits: fast_limits(2),
        },
        CancelToken::new(),
    )
    .unwrap();
    let mut workers = Vec::new();
    for _ in 0..8 {
        let s = Arc::clone(&sess_small);
        let b = small_bytes.clone();
        workers.push(thread::spawn(move || {
            s.run_worker(
                fn_fetcher(move |_req, sink, _cancel| {
                    sink.on_response(200, Some(b.len() as u64), None, None)?;
                    sink.write(b.clone())
                }),
                Box::new(RecordingObserver::default()),
            )
        }));
    }
    for w in workers {
        w.join().unwrap().unwrap();
    }
    let summary = sess_small.finish().unwrap();
    let elapsed_ms = t0.elapsed().as_millis();
    assert_eq!(summary.files, 2_000);
    eprintln!(
        "T-1 M4 Pro 2,000 small files (8 workers): {elapsed_ms} ms ({:.0} files/s)",
        2_000_000.0 / (elapsed_ms.max(1) as f64)
    );
    // Previously 2,000 files on M4 Pro took ~25 seconds (81 files/s); with T-1 batched bitset + DirCaseCache it must be < 5 s!
    assert!(elapsed_ms < 5_000, "T-1 small-file batching regressed: 2,000 files took {elapsed_ms} ms");
}

#[test]
fn sparse_zero_run_and_zero_piece_files_with_whole_sha1_succeed() {
    use sha1::{Digest as _, Sha1};
    use tempfile::TempDir;

    use crate::crypto::hex_encode;
    use crate::transfer::chunk_job::run_transfer_job;

    let dir = TempDir::new().unwrap();
    let dest = dir.path().join("sparse-dest");
    let state = dir.path().join("sparse-state");

    // 1. All-zero 4096-byte file with 0 pieces + whole_check SHA-1.
    let all_zero = vec![0u8; 4096];
    let all_zero_sha1 = hex_encode(&Sha1::digest(&all_zero));

    // 2. Multi-piece sparse file with an uncovered zero-gap in the middle and trailing zeros.
    let mut sparse_multi = vec![0u8; 2048];
    sparse_multi[0..256].copy_from_slice(&[0x5Au8; 256]);
    sparse_multi[1024..1280].copy_from_slice(&[0xA5u8; 256]);
    let sparse_multi_sha1 = hex_encode(&Sha1::digest(&sparse_multi));

    // 3. Single-piece sparse file with trailing zeros.
    let mut sparse_single = vec![0u8; 1024];
    sparse_single[0..128].copy_from_slice(&[0x33u8; 128]);
    let sparse_single_sha1 = hex_encode(&Sha1::digest(&sparse_single));

    let spec = TransferJobSpec {
        op_id: "sparse-zero-test".to_owned(),
        dest_dir: dest.to_string_lossy().into_owned(),
        state_dir: state.to_string_lossy().into_owned(),
        sources: vec![test_source("mem", "https://mem.example", 10)],
        files: vec![
            FileItemSpec {
                rel_path: "zeros.bin".to_owned(),
                size: all_zero.len() as u64,
                whole_check: Some(PieceCheck {
                    algorithm: DigestAlgorithm::Sha1,
                    expected_hex: all_zero_sha1,
                    seed: 0,
                }),
                executable: false,
                pieces: Vec::new(),
            },
            FileItemSpec {
                rel_path: "multi_sparse.bin".to_owned(),
                size: sparse_multi.len() as u64,
                whole_check: Some(PieceCheck {
                    algorithm: DigestAlgorithm::Sha1,
                    expected_hex: sparse_multi_sha1,
                    seed: 0,
                }),
                executable: false,
                pieces: vec![
                    PieceSpec {
                        url_path: "/p1".to_owned(),
                        range: None,
                        file_offset: 0,
                        wire_len: 256,
                        plain_len: 256,
                        decrypt: PieceDecrypt::None,
                        container: PieceContainer::Raw,
                        checks: Vec::new(),
                    },
                    PieceSpec {
                        url_path: "/p2".to_owned(),
                        range: None,
                        file_offset: 1024,
                        wire_len: 256,
                        plain_len: 256,
                        decrypt: PieceDecrypt::None,
                        container: PieceContainer::Raw,
                        checks: Vec::new(),
                    },
                ],
            },
            FileItemSpec {
                rel_path: "single_sparse.bin".to_owned(),
                size: sparse_single.len() as u64,
                whole_check: Some(PieceCheck {
                    algorithm: DigestAlgorithm::Sha1,
                    expected_hex: sparse_single_sha1,
                    seed: 0,
                }),
                executable: false,
                pieces: vec![PieceSpec {
                    url_path: "/p3".to_owned(),
                    range: None,
                    file_offset: 0,
                    wire_len: 128,
                    plain_len: 128,
                    decrypt: PieceDecrypt::None,
                    container: PieceContainer::Raw,
                    checks: Vec::new(),
                }],
            },
        ],
        limits: fast_limits(2),
    };

    let summary = run_transfer_job(
        spec,
        fn_fetcher(|req, sink, _cancel| {
            let body = if req.url.ends_with("/p1") {
                vec![0x5Au8; 256]
            } else if req.url.ends_with("/p2") {
                vec![0xA5u8; 256]
            } else {
                vec![0x33u8; 128]
            };
            sink.on_response(200, Some(body.len() as u64), None, None)?;
            sink.write(body)
        }),
        Box::new(RecordingObserver::default()),
        CancelToken::new(),
    )
    .expect("sparse zero-run files with whole_check SHA-1 must succeed");

    assert_eq!(summary.files, 3);
    assert_eq!(summary.bytes, (all_zero.len() + sparse_multi.len() + sparse_single.len()) as u64);
    assert_eq!(fs::read(dest.join("zeros.bin")).unwrap(), all_zero);
    assert_eq!(fs::read(dest.join("multi_sparse.bin")).unwrap(), sparse_multi);
    assert_eq!(fs::read(dest.join("single_sparse.bin")).unwrap(), sparse_single);
}
