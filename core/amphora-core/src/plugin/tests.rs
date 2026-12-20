//! Comprehensive Stage P tests: Ed25519 manifest signing, browser-model domain &
//! secret-slot isolation, `wasmi` zero-import & fuel/memory guards, pre-persisted
//! `op_id`, full `amphora-plugin-itch` Wasm E2E (auth + secret rollback + catalog +
//! search + feeds + detail + ArchiveJob + 403 SourceAuthExpired + ExePicker +
//! offline deterministic transcript replay).

use std::collections::HashMap;
use std::io::{Cursor, Write};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use ed25519_dalek::{Signer, SigningKey};
use md5::{Digest as _, Md5};
use tempfile::TempDir;
use zip::write::SimpleFileOptions;

use crate::archive::CancelToken;
use crate::crypto::{hex_encode, sha256_hex};
use crate::plugin::manifest::{
    PluginPackageManifest, canonical_plugin_signing_message, domain_matches_pattern, validate_plugin_url,
    validate_secret_domain,
};
use crate::plugin::runtime::{
    PluginHttpClient, PluginHttpRequest, PluginHttpResponse, PluginKeyValue, PluginRuntimeError, PluginSecretVault,
    PluginSessionConfig, PluginTransferWork, PluginWorkRunner, WasmInstallRequest, WasmPluginRuntime,
    replay_plugin_transcript,
};
use crate::plugin::sandbox::{WasmPluginInstance, validate_wasm_module};
use crate::transfer::model::{
    ByteFetcher, FetchRequest, TransferError, TransferLimits, TransferObserver, TransferProgress, TransferSource,
    TransferStreamSink,
};

fn test_signing_key(seed: u8) -> (SigningKey, String) {
    let sk = SigningKey::from_bytes(&[seed; 32]);
    let pk_hex = hex_encode(sk.verifying_key().as_bytes());
    (sk, pk_hex)
}

struct TestWorkRunner;

impl PluginWorkRunner for TestWorkRunner {
    fn run_parallel(&self, worker_count: u32, work: Arc<PluginTransferWork>) {
        let count = worker_count.clamp(1, 24) as usize;
        std::thread::scope(|scope| {
            let handles: Vec<_> = (0..count).map(|_| scope.spawn(|| work.run_worker())).collect();
            for h in handles {
                let _ = h.join();
            }
        });
    }
}

fn sign_manifest(sk: &SigningKey, manifest: &PluginPackageManifest) -> (String, String) {
    let json = serde_json::to_string_pretty(manifest).unwrap();
    let msg = canonical_plugin_signing_message(&json);
    let sig = sk.sign(&msg);
    (json, hex_encode(&sig.to_bytes()))
}

fn make_itch_manifest(pk_hex: &str, wasm_bytes: &[u8]) -> PluginPackageManifest {
    PluginPackageManifest {
        plugin_id: "io.itch".to_owned(),
        version: "0.1.0".to_owned(),
        display_name: "itch.io".to_owned(),
        summary: "Browse and install Windows games from itch.io".to_owned(),
        homepage: "https://itch.io".to_owned(),
        publisher_key_id: "test-pub-1".to_owned(),
        publisher_public_key_hex: pk_hex.to_owned(),
        wasm_sha256: sha256_hex(wasm_bytes),
        wasm_size: wasm_bytes.len() as u64,
        allowed_domains: vec![
            "api.itch.io".to_owned(),
            "itch.io".to_owned(),
            "img.itch.zone".to_owned(),
            "*.itch.zone".to_owned(),
        ],
        secret_domains: vec!["api.itch.io".to_owned()],
        secret_slots: vec!["api_key".to_owned()],
        capabilities: vec!["catalog".to_owned(), "install".to_owned(), "search".to_owned(), "feeds".to_owned()],
        max_memory_bytes: 8 * 1024 * 1024,
        max_fuel_per_call: 25_000_000,
        min_host_protocol_version: 0,
        allow_secret_read: false,
    }
}

/// Minimal hand-assembled valid Wasm module (binary format) that imports a host
/// function `env::evil` to verify `ImportsDisallowed`.
fn wasm_with_import() -> Vec<u8> {
    // (module (import "env" "evil" (func)) (memory (export "memory") 1))
    vec![
        0x00, 0x61, 0x73, 0x6d, // magic
        0x01, 0x00, 0x00, 0x00, // version 1
        // Type section (id 1): 1 func type () -> ()
        0x01, 0x04, 0x01, 0x60, 0x00, 0x00, // Import section (id 2): 1 import "env"."evil" func 0
        0x02, 0x0c, 0x01, 0x03, b'e', b'n', b'v', 0x04, b'e', b'v', b'i', b'l', 0x00, 0x00,
        // Memory section (id 5): 1 memory min=1
        0x05, 0x03, 0x01, 0x00, 0x01,
    ]
}

/// Minimal zero-import Wasm module whose `amphora_handle` spins in an infinite loop
/// to verify `FuelExhausted` terminates runaway guest code safely.
fn wasm_infinite_loop() -> Vec<u8> {
    // Types:
    //   0: (i32) -> (i32)      [amphora_alloc]
    //   1: (i32, i32) -> ()    [amphora_dealloc]
    //   2: (i32, i32) -> (i64) [amphora_handle]
    let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
    // Type section
    let types = vec![
        0x03, // 3 types
        0x60, 0x01, 0x7f, 0x01, 0x7f, // (i32) -> i32
        0x60, 0x02, 0x7f, 0x7f, 0x00, // (i32, i32) -> ()
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, // (i32, i32) -> i64
    ];
    push_section(&mut out, 1, &types);
    // Function section: 3 funcs -> types 0, 1, 2
    push_section(&mut out, 3, &[0x03, 0x00, 0x01, 0x02]);
    // Memory section: 1 memory min=1
    push_section(&mut out, 5, &[0x01, 0x00, 0x01]);
    // Export section
    let mut exports = vec![0x04];
    push_export(&mut exports, "memory", 0x02, 0);
    push_export(&mut exports, "amphora_alloc", 0x00, 0);
    push_export(&mut exports, "amphora_dealloc", 0x00, 1);
    push_export(&mut exports, "amphora_handle", 0x00, 2);
    push_section(&mut out, 7, &exports);
    // Code section:
    //   func 0 (alloc): i32.const 16; end
    //   func 1 (dealloc): end
    //   func 2 (handle): loop br 0 end i64.const 0 end
    let mut code = vec![0x03];
    push_body(&mut code, &[0x00, 0x41, 0x10, 0x0b]);
    push_body(&mut code, &[0x00, 0x0b]);
    push_body(&mut code, &[0x00, 0x03, 0x40, 0x0c, 0x00, 0x0b, 0x42, 0x00, 0x0b]);
    push_section(&mut out, 10, &code);
    out
}

fn push_section(out: &mut Vec<u8>, id: u8, body: &[u8]) {
    out.push(id);
    push_uleb128_u32(out, body.len() as u32);
    out.extend_from_slice(body);
}

fn push_export(out: &mut Vec<u8>, name: &str, kind: u8, idx: u8) {
    push_uleb128_u32(out, name.len() as u32);
    out.extend_from_slice(name.as_bytes());
    out.push(kind);
    out.push(idx);
}

fn push_body(out: &mut Vec<u8>, body: &[u8]) {
    push_uleb128_u32(out, body.len() as u32);
    out.extend_from_slice(body);
}

#[derive(Default)]
struct InMemoryVault {
    map: Mutex<HashMap<(String, String), String>>,
}

impl InMemoryVault {
    fn get_raw(&self, scope: &str, slot: &str) -> Option<String> {
        self.map.lock().unwrap().get(&(scope.to_owned(), slot.to_owned())).cloned()
    }
}

impl PluginSecretVault for InMemoryVault {
    fn get_secret(&self, scope: String, slot: String) -> Result<Option<String>, PluginRuntimeError> {
        Ok(self.map.lock().unwrap().get(&(scope, slot)).cloned())
    }

    fn set_secret(&self, scope: String, slot: String, value: String) -> Result<(), PluginRuntimeError> {
        self.map.lock().unwrap().insert((scope, slot), value);
        Ok(())
    }

    fn delete_secret(&self, scope: String, slot: String) -> Result<(), PluginRuntimeError> {
        self.map.lock().unwrap().remove(&(scope, slot));
        Ok(())
    }
}

struct NoOpTransferObserver;
impl TransferObserver for NoOpTransferObserver {
    fn on_progress(&self, _progress: TransferProgress) {}
    fn on_source_auth_expired(&self, _source_id: String) -> Option<TransferSource> {
        None
    }
}

struct MockItchHttp {
    expected_key: String,
    download_calls: Mutex<u32>,
    seen_auth_headers: Mutex<Vec<(String, Option<String>)>>,
}

impl PluginHttpClient for MockItchHttp {
    fn send(
        &self,
        request: PluginHttpRequest,
        _cancel: Arc<CancelToken>,
    ) -> Result<PluginHttpResponse, PluginRuntimeError> {
        let auth =
            request.headers.iter().find(|h| h.key.eq_ignore_ascii_case("authorization")).map(|h| h.value.clone());
        self.seen_auth_headers.lock().unwrap().push((request.url.clone(), auth.clone()));

        if request.url.starts_with("https://api.itch.io/") {
            assert_eq!(request.secret_domains, vec!["api.itch.io".to_owned()]);
            assert_eq!(request.secret_header_names, vec!["Authorization".to_owned()]);
            if auth.as_deref() != Some(&format!("Bearer {}", self.expected_key)) {
                return Ok(PluginHttpResponse {
                    status: 401,
                    headers: Vec::new(),
                    body: br#"{"errors":["invalid key"]}"#.to_vec(),
                    error: None,
                });
            }
        }

        if request.url == "https://api.itch.io/profile" {
            return Ok(json_ok(r#"{"user":{"id":7,"username":"player1","display_name":"Player One"}}"#));
        }
        if request.url == "https://api.itch.io/profile/owned-keys?page=1" {
            return Ok(json_ok(
                r#"{"per_page":50,"owned_keys":[{"id":555,"game":{"id":101,"title":"Celeste Demo","p_windows":true,"min_price":999,"short_text":"Climb the mountain","url":"https://dev.itch.io/celeste","cover_url":"https://img.itch.zone/celeste.png","user":{"display_name":"Maddy"}}}]}"#,
            ));
        }
        if request.url == "https://api.itch.io/profile/collections" {
            return Ok(json_ok(r#"{"collections":[]}"#));
        }
        if request.url == "https://api.itch.io/profile/games" {
            return Ok(json_ok(r#"{"games":[]}"#));
        }
        if request.url.starts_with("https://api.itch.io/search/games") {
            return Ok(json_ok(
                r#"{"per_page":50,"games":[{"id":202,"title":"Free Action","p_windows":true,"min_price":0,"classification":"game","user":{"username":"indie"}}]}"#,
            ));
        }
        if request.url.starts_with("https://itch.io/games/free/platform-windows") {
            return Ok(json_ok(
                r#"{"num_items":1,"content":"<div class=\"game_cell\" data-game_id=\"303\"><a class=\"title game_link\" href=\"https://indie.itch.io/free-win\">Free Win</a><div class=\"game_author\"><a href=\"https://indie.itch.io\">Maker</a></div></div>"}"#,
            ));
        }
        if request.url == "https://api.itch.io/games/101/uploads?download_key_id=555" {
            // Deliberately set butler wharf `size: 999999` != actual generated ZIP byte length
            // to prove butler builds do not abort on Content-Length mismatch (Carbon #9.1).
            return Ok(json_ok(
                r#"{"uploads":[{"id":801,"filename":"celeste-win.zip","display_name":"Windows Build","size":999999,"md5_hash":"","updated_at":"2026-12-01","build":{"id":42},"p_windows":true}]}"#,
            ));
        }
        if request.url == "https://api.itch.io/uploads/801/download?download_key_id=555" {
            let mut n = self.download_calls.lock().unwrap();
            *n += 1;
            let url = if *n == 1 {
                "https://cdn.itch.zone/signed/expired-token/celeste-win.zip"
            } else {
                "https://cdn.itch.zone/signed/fresh-token/celeste-win.zip"
            };
            return Ok(PluginHttpResponse {
                status: 302,
                headers: vec![PluginKeyValue { key: "Location".to_owned(), value: url.to_owned() }],
                body: Vec::new(),
                error: None,
            });
        }
        Ok(PluginHttpResponse { status: 404, headers: Vec::new(), body: Vec::new(), error: None })
    }
}

fn json_ok(s: &str) -> PluginHttpResponse {
    PluginHttpResponse { status: 200, headers: Vec::new(), body: s.as_bytes().to_vec(), error: None }
}

struct MockCdnFetcher {
    zip_bytes: Vec<u8>,
    expired_hits: Mutex<u32>,
}

impl ByteFetcher for MockCdnFetcher {
    fn fetch(
        &self,
        request: FetchRequest,
        sink: Arc<TransferStreamSink>,
        _cancel: Arc<CancelToken>,
    ) -> Result<(), TransferError> {
        assert!(
            request.allowed_domains.as_ref().is_some_and(|d| d.iter().any(|p| p == "*.itch.zone")),
            "plugin ArchiveJob must propagate manifest.allowed_domains to ByteFetcher"
        );
        if request.url.contains("expired-token") {
            *self.expired_hits.lock().unwrap() += 1;
            sink.on_response(403, Some(0), None, None)?;
            return Ok(());
        }
        sink.on_response(200, Some(self.zip_bytes.len() as u64), None, None)?;
        sink.write(self.zip_bytes.clone())?;
        Ok(())
    }
}

fn build_test_game_zip() -> (Vec<u8>, String) {
    let mut buf = Cursor::new(Vec::new());
    {
        let mut zw = zip::ZipWriter::new(&mut buf);
        let opts = SimpleFileOptions::default();
        zw.start_file("UnityCrashHandler64.exe", opts).unwrap();
        zw.write_all(b"MZ-HELPER-CRASH-HANDLER-PAD-123456").unwrap();
        zw.start_file("CelesteDemo.exe", opts).unwrap();
        zw.write_all(b"MZ-CELESTE-DEMO-MAIN-BINARY").unwrap();
        zw.start_file("data/level.dat", opts).unwrap();
        zw.write_all(b"level-bytes").unwrap();
        zw.finish().unwrap();
    }
    let bytes = buf.into_inner();
    let md5 = hex_encode(&Md5::digest(&bytes));
    (bytes, md5)
}

#[test]
fn manifest_ed25519_domain_and_secret_allowlist_guards() {
    let (sk, pk_hex) = test_signing_key(7);
    let wasm = wasm_infinite_loop();
    let manifest = make_itch_manifest(&pk_hex, &wasm);
    let (json, sig) = sign_manifest(&sk, &manifest);

    // Valid signature + trusted key passes
    let parsed = PluginPackageManifest::parse_and_verify(&json, &sig, &wasm, std::slice::from_ref(&pk_hex)).unwrap();
    assert_eq!(parsed.plugin_id, "io.itch");

    // Untrusted key rejected
    let (_, other_pk) = test_signing_key(9);
    assert!(matches!(
        PluginPackageManifest::parse_and_verify(&json, &sig, &wasm, &[other_pk]),
        Err(PluginRuntimeError::SignatureInvalid { .. })
    ));

    // Tampered wasm rejected
    let mut bad_wasm = wasm.clone();
    bad_wasm[0] ^= 0xff;
    assert!(matches!(
        PluginPackageManifest::parse_and_verify(&json, &sig, &bad_wasm, &[]),
        Err(PluginRuntimeError::DigestMismatch { .. })
    ));

    // Wildcard domain matching and secret_domains separation
    assert!(domain_matches_pattern("cdn.itch.zone", "*.itch.zone"));
    assert!(!domain_matches_pattern("itch.zone", "*.itch.zone"));
    assert!(!domain_matches_pattern("evilitch.zone", "*.itch.zone"));
    assert!(validate_plugin_url("https://api.itch.io/profile", &parsed, false).is_ok());
    assert!(validate_plugin_url("https://cdn.itch.zone/a.zip", &parsed, false).is_ok());
    assert!(validate_plugin_url("https://evil.example/steal", &parsed, false).is_err());
    assert!(validate_plugin_url("http://api.itch.io/profile", &parsed, false).is_err());
    assert!(validate_plugin_url("https://user@api.itch.io/profile", &parsed, false).is_err());
    // Backslash authority smuggling and invalid ports rejected (Carbon #2)
    assert!(validate_plugin_url(r"https://evil.example\a.itch.zone/x", &parsed, false).is_err());
    assert!(validate_plugin_url("https://api.itch.io:notaport/profile", &parsed, false).is_err());
    // Secret injection allowed ONLY on secret_domains (api.itch.io), NEVER on CDN (*.itch.zone) or itch.io!
    assert!(validate_secret_domain("https://api.itch.io/profile", &parsed, false).is_ok());
    assert!(validate_secret_domain("https://cdn.itch.zone/a.zip", &parsed, false).is_err());
    assert!(validate_secret_domain("https://itch.io/games", &parsed, false).is_err());
}

fn wasm_multi_memory() -> Vec<u8> {
    let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
    let types =
        vec![0x03, 0x60, 0x01, 0x7f, 0x01, 0x7f, 0x60, 0x02, 0x7f, 0x7f, 0x00, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e];
    push_section(&mut out, 1, &types);
    push_section(&mut out, 3, &[0x03, 0x00, 0x01, 0x02]);
    // 2 memories (multi-memory proposal)
    push_section(&mut out, 5, &[0x02, 0x00, 0x01, 0x00, 0x01]);
    let mut exports = vec![0x04];
    push_export(&mut exports, "memory", 0x02, 0);
    push_export(&mut exports, "amphora_alloc", 0x00, 0);
    push_export(&mut exports, "amphora_dealloc", 0x00, 1);
    push_export(&mut exports, "amphora_handle", 0x00, 2);
    push_section(&mut out, 7, &exports);
    let mut code = vec![0x03];
    push_body(&mut code, &[0x00, 0x41, 0x10, 0x0b]);
    push_body(&mut code, &[0x00, 0x0b]);
    push_body(&mut code, &[0x00, 0x42, 0x00, 0x0b]);
    push_section(&mut out, 10, &code);
    out
}

fn wasm_bad_handle_signature() -> Vec<u8> {
    let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
    let types = vec![
        0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f, 0x60, 0x02, 0x7f, 0x7f,
        0x00, // wrong amphora_handle signature (returns () instead of i64)
    ];
    push_section(&mut out, 1, &types);
    push_section(&mut out, 3, &[0x03, 0x00, 0x01, 0x01]);
    push_section(&mut out, 5, &[0x01, 0x00, 0x01]);
    let mut exports = vec![0x04];
    push_export(&mut exports, "memory", 0x02, 0);
    push_export(&mut exports, "amphora_alloc", 0x00, 0);
    push_export(&mut exports, "amphora_dealloc", 0x00, 1);
    push_export(&mut exports, "amphora_handle", 0x00, 2);
    push_section(&mut out, 7, &exports);
    let mut code = vec![0x03];
    push_body(&mut code, &[0x00, 0x41, 0x10, 0x0b]);
    push_body(&mut code, &[0x00, 0x0b]);
    push_body(&mut code, &[0x00, 0x0b]);
    push_section(&mut out, 10, &code);
    out
}

/// Zero-import Wasm module that returns an empty batch on the first call (`InitEvent`),
/// traps with an infinite loop on the second call, and succeeds again after host re-instantiation!
fn wasm_traps_on_second_call() -> Vec<u8> {
    let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
    let types =
        vec![0x03, 0x60, 0x01, 0x7f, 0x01, 0x7f, 0x60, 0x02, 0x7f, 0x7f, 0x00, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e];
    push_section(&mut out, 1, &types);
    push_section(&mut out, 3, &[0x03, 0x00, 0x01, 0x02]);
    push_section(&mut out, 5, &[0x01, 0x00, 0x01]);
    // Mutable global 0 (i32) = 0: counts calls in this instance
    push_section(&mut out, 6, &[0x01, 0x7f, 0x01, 0x41, 0x00, 0x0b]);
    let mut exports = vec![0x04];
    push_export(&mut exports, "memory", 0x02, 0);
    push_export(&mut exports, "amphora_alloc", 0x00, 0);
    push_export(&mut exports, "amphora_dealloc", 0x00, 1);
    push_export(&mut exports, "amphora_handle", 0x00, 2);
    push_section(&mut out, 7, &exports);
    // func 2: if global.get 0 != 0 { loop { br 0 } }; global.set 0 (1); return 0
    let handle_body = vec![
        0x00, // 0 locals
        0x23, 0x00, // global.get 0
        0x04, 0x40, // if void
        0x03, 0x40, 0x0c, 0x00, 0x0b, // loop br 0 end
        0x0b, // end if
        0x41, 0x01, // i32.const 1
        0x24, 0x00, // global.set 0
        0x42, 0x00, // i64.const 0
        0x0b, // end
    ];
    let mut code = vec![0x03];
    push_body(&mut code, &[0x00, 0x41, 0x10, 0x0b]);
    push_body(&mut code, &[0x00, 0x0b]);
    push_body(&mut code, &handle_body);
    push_section(&mut out, 10, &code);
    out
}

#[test]
fn sandbox_rejects_imports_multi_memory_bad_sig_and_terminates_infinite_loop_via_fuel() {
    let bad = wasm_with_import();
    assert!(matches!(validate_wasm_module(&bad, 8 * 1024 * 1024), Err(PluginRuntimeError::ImportsDisallowed { .. })));

    let multi = wasm_multi_memory();
    assert!(matches!(validate_wasm_module(&multi, 8 * 1024 * 1024), Err(PluginRuntimeError::WasmInvalid { .. })));

    let bad_sig = wasm_bad_handle_signature();
    assert!(matches!(validate_wasm_module(&bad_sig, 8 * 1024 * 1024), Err(PluginRuntimeError::WasmInvalid { .. })));

    let loopy = wasm_infinite_loop();
    validate_wasm_module(&loopy, 8 * 1024 * 1024).expect("zero-import module with required exports validates");
    let mut inst = WasmPluginInstance::instantiate(&loopy, 2 * 1024 * 1024, 50_000).unwrap();
    let err = inst.handle_raw(&[]).unwrap_err();
    assert!(matches!(err, PluginRuntimeError::FuelExhausted { .. }), "expected FuelExhausted, got {err:?}");
    assert!(inst.is_poisoned(), "trapped/fuel-exhausted instance must be marked poisoned");
}

#[test]
fn plugin_id_traversal_publisher_pinning_and_session_trap_recovery() {
    let tmp = TempDir::new().unwrap();
    let sentinel = tmp.path().join("sentinel.txt");
    std::fs::write(&sentinel, "do-not-delete").unwrap();

    let runtime = WasmPluginRuntime::new(tmp.path().to_string_lossy().into_owned(), false);

    // Carbon #3: path traversal in remove_plugin & open_session must be rejected without touching disk
    assert!(matches!(
        runtime.remove_plugin("../..".to_owned(), Box::new(InMemoryVault::default())),
        Err(PluginRuntimeError::InvalidManifest { .. })
    ));
    assert!(matches!(
        runtime.remove_plugin("/tmp/amphora-nonexistent".to_owned(), Box::new(InMemoryVault::default())),
        Err(PluginRuntimeError::InvalidManifest { .. })
    ));
    assert!(sentinel.is_file(), "sentinel file must survive rejected traversal remove_plugin");

    // Carbon #10: publisher key pinning across upgrades (even with empty trusted_public_keys_hex!)
    let wasm = wasm_traps_on_second_call();
    let (sk1, pk1) = test_signing_key(11);
    let (sk2, pk2) = test_signing_key(22);
    let mut m1 = make_itch_manifest(&pk1, &wasm);
    m1.max_fuel_per_call = 50_000;
    let (j1, s1) = sign_manifest(&sk1, &m1);
    runtime.install_package(j1, s1, wasm.clone(), Vec::new()).unwrap();

    let mut m2 = make_itch_manifest(&pk2, &wasm);
    m2.version = "0.2.0".to_owned();
    let (j2, s2) = sign_manifest(&sk2, &m2);
    assert!(matches!(
        runtime.install_package(j2, s2, wasm.clone(), Vec::new()),
        Err(PluginRuntimeError::SignatureInvalid { .. })
    ));

    // Carbon #6: session recovers cleanly via auto re-instantiation after FuelExhausted trap!
    struct NoopHttp;
    impl PluginHttpClient for NoopHttp {
        fn send(&self, _: PluginHttpRequest, _: Arc<CancelToken>) -> Result<PluginHttpResponse, PluginRuntimeError> {
            Ok(PluginHttpResponse { status: 200, headers: Vec::new(), body: Vec::new(), error: None })
        }
    }
    struct NoopFetcher;
    impl ByteFetcher for NoopFetcher {
        fn fetch(&self, _: FetchRequest, _: Arc<TransferStreamSink>, _: Arc<CancelToken>) -> Result<(), TransferError> {
            Ok(())
        }
    }
    let session = runtime
        .open_session(
            PluginSessionConfig {
                plugin_id: "io.itch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(NoopFetcher),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    let cancel = CancelToken::new();
    // Call 1 (after InitEvent): spins and hits FuelExhausted -> poisons instance
    let err = session.sign_out(Arc::clone(&cancel)).unwrap_err();
    assert!(matches!(err, PluginRuntimeError::FuelExhausted { .. }), "expected FuelExhausted, got {err:?}");
    // Call 2: session detects poisoned instance, re-instantiates fresh sandbox + re-runs InitEvent!
    // (In this dummy module, InitEvent consumes call 0 and sign_out consumes call 1 -> FuelExhausted again,
    // proving it did NOT return "poisoned after prior trap" and successfully re-instantiated!)
    let err2 = session.sign_out(Arc::clone(&cancel)).unwrap_err();
    assert!(
        matches!(err2, PluginRuntimeError::FuelExhausted { .. }),
        "expected fresh re-instantiation instead of permanently poisoned Trap, got {err2:?}"
    );
}

#[test]
fn real_itch_wasm_e2e_auth_catalog_install_403_refresh_and_offline_replay() {
    // Locate compiled amphora_plugin_itch.wasm if built for wasm32-unknown-unknown.
    let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let workspace_target = manifest_dir.parent().unwrap().join("target/wasm32-unknown-unknown");
    let wasm_path = [
        workspace_target.join("wasm-release/amphora_plugin_itch.wasm"),
        workspace_target.join("release/amphora_plugin_itch.wasm"),
        workspace_target.join("debug/amphora_plugin_itch.wasm"),
    ]
    .into_iter()
    .find(|p| p.is_file());

    let Some(wasm_path) = wasm_path else {
        if std::env::var("AMPHORA_REQUIRE_WASM_E2E").as_deref() == Ok("1") {
            panic!(
                "AMPHORA_REQUIRE_WASM_E2E=1 but amphora_plugin_itch.wasm is missing; build with `cargo build --profile wasm-release --locked --target wasm32-unknown-unknown -p amphora-plugin-itch`"
            );
        }
        eprintln!(
            "skipping real itch.wasm E2E (build with `cargo build --profile wasm-release --target wasm32-unknown-unknown -p amphora-plugin-itch`)"
        );
        return;
    };

    let wasm_bytes = std::fs::read(&wasm_path).unwrap();
    let (sk, pk_hex) = test_signing_key(42);
    let manifest = make_itch_manifest(&pk_hex, &wasm_bytes);
    let (manifest_json, sig_hex) = sign_manifest(&sk, &manifest);

    let tmp = TempDir::new().unwrap();
    let runtime = WasmPluginRuntime::new(tmp.path().to_string_lossy().into_owned(), false);
    let installed = runtime.install_package(manifest_json, sig_hex, wasm_bytes.clone(), vec![pk_hex.clone()]).unwrap();
    assert_eq!(installed.plugin_id, "io.itch");
    assert_eq!(runtime.list_installed().unwrap().len(), 1);

    let (zip_bytes, _md5) = build_test_game_zip();
    let vault = Arc::new(InMemoryVault::default());
    let http = Arc::new(MockItchHttp {
        expected_key: "super-secret-itch-key-999".to_owned(),
        download_calls: Mutex::new(0),
        seen_auth_headers: Mutex::new(Vec::new()),
    });
    let fetcher = Arc::new(MockCdnFetcher { zip_bytes, expired_hits: Mutex::new(0) });

    // Wrap Arc-backed mocks cleanly for Box<dyn ...>
    struct ArcHttp(Arc<MockItchHttp>);
    impl PluginHttpClient for ArcHttp {
        fn send(&self, r: PluginHttpRequest, c: Arc<CancelToken>) -> Result<PluginHttpResponse, PluginRuntimeError> {
            self.0.send(r, c)
        }
    }
    struct ArcVault(Arc<InMemoryVault>);
    impl PluginSecretVault for ArcVault {
        fn get_secret(&self, s: String, k: String) -> Result<Option<String>, PluginRuntimeError> {
            self.0.get_secret(s, k)
        }
        fn set_secret(&self, s: String, k: String, v: String) -> Result<(), PluginRuntimeError> {
            self.0.set_secret(s, k, v)
        }
        fn delete_secret(&self, s: String, k: String) -> Result<(), PluginRuntimeError> {
            self.0.delete_secret(s, k)
        }
    }
    struct ArcFetcher(Arc<MockCdnFetcher>);
    impl ByteFetcher for ArcFetcher {
        fn fetch(&self, r: FetchRequest, s: Arc<TransferStreamSink>, c: Arc<CancelToken>) -> Result<(), TransferError> {
            self.0.fetch(r, s, c)
        }
    }

    let session = runtime
        .open_session(
            PluginSessionConfig {
                plugin_id: "io.itch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: true,
            },
            Box::new(ArcHttp(Arc::clone(&http))),
            Box::new(ArcVault(Arc::clone(&vault))),
            Box::new(ArcFetcher(Arc::clone(&fetcher))),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    let cancel = CancelToken::new();

    // 1. Unauthenticated initially; wrong API key rolls back vault cleanly!
    assert!(!session.status().ready);
    let prompt = session.begin_auth(Arc::clone(&cancel)).unwrap();
    assert_eq!(prompt.fields[0].secret_slot.as_deref(), Some("api_key"));
    let bad_err = session
        .submit_auth(
            prompt.op_id.clone(),
            Vec::new(),
            vec![PluginKeyValue { key: "api_key".to_owned(), value: "wrong-key".to_owned() }],
            false,
            Arc::clone(&cancel),
        )
        .unwrap_err();
    assert!(matches!(bad_err, PluginRuntimeError::PluginError { code: 2, .. }));
    assert_eq!(vault.get_raw(&manifest.vault_scope(), "api_key"), None, "failed auth must roll back secret slot");

    // 2. Valid API key succeeds; host injects Bearer secret while Wasm NEVER sees secret bytes!
    let status = session
        .submit_auth(
            prompt.op_id,
            Vec::new(),
            vec![PluginKeyValue { key: "api_key".to_owned(), value: "super-secret-itch-key-999".to_owned() }],
            false,
            Arc::clone(&cancel),
        )
        .unwrap();
    assert!(status.ready);
    assert_eq!(status.account_name.as_deref(), Some("Player One"));

    // 3. Catalog + Search + Feed + Detail
    let page = session.list_games(None, 50, Arc::clone(&cancel)).unwrap();
    assert_eq!(page.games.len(), 1);
    assert_eq!(page.games[0].title, "Celeste Demo");
    assert!(page.games[0].owned);

    let search = session.search_games("action".to_owned(), None, 50, Arc::clone(&cancel)).unwrap();
    assert_eq!(search.games.len(), 1);
    assert_eq!(search.games[0].title, "Free Action");

    let feed = session.list_feed_games("free".to_owned(), None, 50, Arc::clone(&cancel)).unwrap();
    assert_eq!(feed.games.len(), 1);
    assert_eq!(feed.games[0].title, "Free Win");
    // Verify itch.io web browse request received ZERO Authorization header!
    assert!(
        http.seen_auth_headers.lock().unwrap().iter().any(|(u, a)| u.starts_with("https://itch.io/") && a.is_none())
    );

    let detail = session.get_game("101".to_owned(), Arc::clone(&cancel)).unwrap().unwrap();
    assert_eq!(detail.variants.len(), 1);
    assert_eq!(detail.variants[0].id, "801");

    // 4. Full Install via Stage T ArchiveJob + 403 SourceAuthExpired URL refresh + ExePicker!
    let game_dir = tmp.path().join("games/celeste");
    let part_dir = tmp.path().join("parts");
    let outcome = session
        .install_game(
            WasmInstallRequest {
                op_id: Some("op-test-install-1".to_owned()),
                source_game_id: "101".to_owned(),
                variant_id: "801".to_owned(),
                game_dir: game_dir.to_string_lossy().into_owned(),
                part_dir: part_dir.to_string_lossy().into_owned(),
                installed_token: None,
                verify: false,
                allow_metered: true,
                limits: TransferLimits {
                    max_concurrency: 1,
                    max_attempts: 2,
                    base_backoff_ms: 0,
                    max_backoff_ms: 0,
                    max_bytes_per_sec: 0,
                    min_free_bytes: 0,
                    available_bytes: None,
                },
            },
            Box::new(NoOpTransferObserver),
            Arc::clone(&cancel),
        )
        .unwrap();
    assert_eq!(*fetcher.expired_hits.lock().unwrap(), 1, "expected 403 SourceAuthExpired refresh");
    assert_eq!(outcome.build_token, "801:b42");
    assert_eq!(outcome.launch_targets.len(), 1, "UnityCrashHandler64.exe must be filtered out");
    assert_eq!(outcome.launch_targets[0].exe_rel_path, "CelesteDemo.exe");
    assert!(game_dir.join("CelesteDemo.exe").is_file());
    assert!(runtime.pending_ops().unwrap().is_empty(), "op_id journal must clear on completion");

    // 5. Offline deterministic transcript replay (inheriting limits via 0,0) AND zero secret leakage check!
    let transcript_json = session.export_transcript_json().unwrap();
    assert!(
        !transcript_json.contains("super-secret-itch-key-999"),
        "raw secret MUST NEVER appear in recorded Wasm event/effect transcript"
    );
    let replay = replay_plugin_transcript(wasm_bytes.clone(), transcript_json, 0, 0).unwrap();
    assert!(replay.turns >= 10, "expected full multi-turn transcript, got {}", replay.turns);

    // 6. Cold-session GetGame on an owned paid game without calling ListGames first (Carbon #9.2)
    let cold_tmp = TempDir::new().unwrap();
    let cold_rt = WasmPluginRuntime::new(cold_tmp.path().to_string_lossy().into_owned(), false);
    let (j_cold, s_cold) = sign_manifest(&sk, &manifest);
    cold_rt.install_package(j_cold, s_cold, wasm_bytes, vec![pk_hex]).unwrap();
    let cold_vault = Arc::new(InMemoryVault::default());
    cold_vault
        .set_secret(manifest.vault_scope(), "api_key".to_owned(), "super-secret-itch-key-999".to_owned())
        .unwrap();
    let cold_session = cold_rt
        .open_session(
            PluginSessionConfig {
                plugin_id: "io.itch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(ArcHttp(Arc::clone(&http))),
            Box::new(ArcVault(Arc::clone(&cold_vault))),
            Box::new(ArcFetcher(Arc::clone(&fetcher))),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    assert!(cold_session.status().ready);
    let cold_detail = cold_session.get_game("101".to_owned(), Arc::clone(&cancel)).unwrap().unwrap();
    assert!(cold_detail.owned, "cold-session GetGame must lazily load owned-keys for paid game");
    assert_eq!(cold_detail.variants.len(), 1);
    assert_eq!(cold_detail.variants[0].id, "801");
}

/// Minimal zero-import Wasm module that returns an empty batch on `InitEvent` (call 0)
/// and returns a fixed `payload_bytes` buffer on call 1 (and empty batch on call >= 2).
fn wasm_emit_batch_on_second_call(payload_bytes: &[u8]) -> Vec<u8> {
    assert!(payload_bytes.len() < 120, "helper uses single-byte LEB128 length");
    let data_offset: u32 = 1024;
    let packed = amphora_plugin_proto::pack_ptr_len(data_offset, payload_bytes.len() as u32);

    let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
    let types =
        vec![0x03, 0x60, 0x01, 0x7f, 0x01, 0x7f, 0x60, 0x02, 0x7f, 0x7f, 0x00, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e];
    push_section(&mut out, 1, &types);
    push_section(&mut out, 3, &[0x03, 0x00, 0x01, 0x02]);
    push_section(&mut out, 5, &[0x01, 0x00, 0x01]);
    // Mutable global 0 (i32) = 0
    push_section(&mut out, 6, &[0x01, 0x7f, 0x01, 0x41, 0x00, 0x0b]);
    let mut exports = vec![0x04];
    push_export(&mut exports, "memory", 0x02, 0);
    push_export(&mut exports, "amphora_alloc", 0x00, 0);
    push_export(&mut exports, "amphora_dealloc", 0x00, 1);
    push_export(&mut exports, "amphora_handle", 0x00, 2);
    push_section(&mut out, 7, &exports);

    // Code:
    // func 0 (alloc): i32.const 2048; end
    // func 1 (dealloc): end
    // func 2 (handle):
    //   local 0 (i32) = global 0
    //   global 0 = local 0 + 1
    //   if local 0 == 1 { return i64.const packed } else { return i64.const 0 }
    let mut handle_body = vec![
        0x01, 0x01, 0x7f, // 1 local of type i32
        0x23, 0x00, // global.get 0
        0x22, 0x02, // local.tee 2 (params are 0, 1)
        0x41, 0x01, // i32.const 1
        0x6a, // i32.add
        0x24, 0x00, // global.set 0
        0x20, 0x02, // local.get 2
        0x41, 0x01, // i32.const 1
        0x46, // i32.eq
        0x04, 0x7e, // if (result i64)
        0x42, // i64.const (signed LEB128)
    ];
    push_sleb128_i64(&mut handle_body, packed as i64);
    handle_body.extend_from_slice(&[
        0x05, // else
        0x42, 0x00, // i64.const 0
        0x0b, // end if
        0x0b, // end func
    ]);

    let mut code = vec![0x03];
    // i32.const 2048 -> 0x41 0x80 0x10
    push_body(&mut code, &[0x00, 0x41, 0x80, 0x10, 0x0b]);
    push_body(&mut code, &[0x00, 0x0b]);
    push_body(&mut code, &handle_body);
    push_section(&mut out, 10, &code);

    // Data section (id 11): active segment at mem 0, offset 1024 (0x41 0x80 0x08 0x0b)
    let mut data = vec![0x01, 0x00, 0x41, 0x80, 0x08, 0x0b, payload_bytes.len() as u8];
    data.extend_from_slice(payload_bytes);
    push_section(&mut out, 11, &data);
    out
}

fn push_sleb128_i64(out: &mut Vec<u8>, mut val: i64) {
    loop {
        let mut byte = (val & 0x7f) as u8;
        val >>= 7;
        let done = (val == 0 && (byte & 0x40) == 0) || (val == -1 && (byte & 0x40) != 0);
        if !done {
            byte |= 0x80;
        }
        out.push(byte);
        if done {
            break;
        }
    }
}

#[test]
fn step0_protocol_version_negotiation_allow_secret_read_and_recalibrated_limits() {
    use prost::Message as _;

    let (sk, pk_hex) = test_signing_key(77);

    // 1. min_host_protocol_version > HOST_PROTOCOL_VERSION rejected; recalibrated 128 MiB / 25B limits accepted.
    let mut m = make_itch_manifest(&pk_hex, &wasm_infinite_loop());
    m.max_memory_bytes = 128 * 1024 * 1024;
    m.max_fuel_per_call = 25_000_000_000;
    m.min_host_protocol_version = amphora_plugin_proto::HOST_PROTOCOL_VERSION;
    m.validate_fields().expect("recalibrated 128 MiB / 25B limits and matching protocol version must pass");

    m.min_host_protocol_version = amphora_plugin_proto::HOST_PROTOCOL_VERSION + 1;
    assert!(matches!(m.validate_fields(), Err(PluginRuntimeError::InvalidManifest { .. })));

    m.min_host_protocol_version = 1;
    m.max_memory_bytes = 128 * 1024 * 1024 + 65_536;
    assert!(matches!(m.validate_fields(), Err(PluginRuntimeError::InvalidManifest { .. })));

    m.max_memory_bytes = 128 * 1024 * 1024;
    m.max_fuel_per_call = 25_000_000_001;
    assert!(matches!(m.validate_fields(), Err(PluginRuntimeError::InvalidManifest { .. })));

    struct NoopHttp;
    impl PluginHttpClient for NoopHttp {
        fn send(&self, _: PluginHttpRequest, _: Arc<CancelToken>) -> Result<PluginHttpResponse, PluginRuntimeError> {
            Ok(PluginHttpResponse { status: 200, headers: Vec::new(), body: Vec::new(), error: None })
        }
    }
    struct NoopFetcher;
    impl ByteFetcher for NoopFetcher {
        fn fetch(&self, _: FetchRequest, _: Arc<TransferStreamSink>, _: Arc<CancelToken>) -> Result<(), TransferError> {
            Ok(())
        }
    }

    // 2. SecretGet is strictly rejected when allow_secret_read == false, and succeeds when allow_secret_read == true!
    let secret_get_batch = amphora_plugin_proto::PluginEffectBatch {
        effects: vec![
            amphora_plugin_proto::PluginEffect::new(amphora_plugin_proto::PluginEffectPayload::SecretPut(
                amphora_plugin_proto::SecretPutEffect { slot: "api_key".to_owned(), value: "tok-123".to_owned() },
            )),
            amphora_plugin_proto::PluginEffect::new(amphora_plugin_proto::PluginEffectPayload::SecretGet(
                amphora_plugin_proto::SecretGetEffect { req_id: 1, slot: "api_key".to_owned() },
            )),
        ],
    }
    .encode_to_vec();
    let wasm_secret = wasm_emit_batch_on_second_call(&secret_get_batch);

    let tmp_deny = TempDir::new().unwrap();
    let rt_deny = WasmPluginRuntime::new(tmp_deny.path().to_string_lossy().into_owned(), false);
    let mut m_deny = make_itch_manifest(&pk_hex, &wasm_secret);
    m_deny.allow_secret_read = false;
    let (j_deny, s_deny) = sign_manifest(&sk, &m_deny);
    rt_deny.install_package(j_deny, s_deny, wasm_secret.clone(), vec![pk_hex.clone()]).unwrap();
    let sess_deny = rt_deny
        .open_session(
            PluginSessionConfig {
                plugin_id: "io.itch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(NoopFetcher),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    let deny_err = sess_deny.sign_out(CancelToken::new()).unwrap_err();
    assert!(
        matches!(deny_err, PluginRuntimeError::PermissionDenied { .. }),
        "SecretGet without allow_secret_read must be rejected, got {deny_err:?}"
    );

    let tmp_allow = TempDir::new().unwrap();
    let rt_allow = WasmPluginRuntime::new(tmp_allow.path().to_string_lossy().into_owned(), false);
    let mut m_allow = make_itch_manifest(&pk_hex, &wasm_secret);
    m_allow.allow_secret_read = true;
    let (j_allow, s_allow) = sign_manifest(&sk, &m_allow);
    let summary = rt_allow.install_package(j_allow, s_allow, wasm_secret, vec![pk_hex.clone()]).unwrap();
    assert!(summary.allow_secret_read);
    let vault = Arc::new(InMemoryVault::default());
    struct SharedVault(Arc<InMemoryVault>);
    impl PluginSecretVault for SharedVault {
        fn get_secret(&self, s: String, k: String) -> Result<Option<String>, PluginRuntimeError> {
            self.0.get_secret(s, k)
        }
        fn set_secret(&self, s: String, k: String, v: String) -> Result<(), PluginRuntimeError> {
            self.0.set_secret(s, k, v)
        }
        fn delete_secret(&self, s: String, k: String) -> Result<(), PluginRuntimeError> {
            self.0.delete_secret(s, k)
        }
    }
    let sess_allow = rt_allow
        .open_session(
            PluginSessionConfig {
                plugin_id: "io.itch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(SharedVault(Arc::clone(&vault))),
            Box::new(NoopFetcher),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    sess_allow.sign_out(CancelToken::new()).expect("SecretPut + SecretGet with allow_secret_read must succeed");
    assert_eq!(vault.get_raw(&m_allow.vault_scope(), "api_key").as_deref(), Some("tok-123"));

    // 3. Unknown / empty PluginEffect payload MUST fail with ProtocolError (never silently skipped — Fable P-5).
    let empty_eff_batch =
        amphora_plugin_proto::PluginEffectBatch { effects: vec![amphora_plugin_proto::PluginEffect { payload: None }] }
            .encode_to_vec();
    let wasm_unknown = wasm_emit_batch_on_second_call(&empty_eff_batch);
    let tmp_unk = TempDir::new().unwrap();
    let rt_unk = WasmPluginRuntime::new(tmp_unk.path().to_string_lossy().into_owned(), false);
    let m_unk = make_itch_manifest(&pk_hex, &wasm_unknown);
    let (j_unk, s_unk) = sign_manifest(&sk, &m_unk);
    rt_unk.install_package(j_unk, s_unk, wasm_unknown, vec![pk_hex]).unwrap();
    let sess_unk = rt_unk
        .open_session(
            PluginSessionConfig {
                plugin_id: "io.itch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(NoopFetcher),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    let unk_err = sess_unk.sign_out(CancelToken::new()).unwrap_err();
    assert!(
        matches!(unk_err, PluginRuntimeError::ProtocolError { .. }),
        "unknown/empty effect payload must fail with ProtocolError, got {unk_err:?}"
    );
}

fn push_uleb128_u32(out: &mut Vec<u8>, mut val: u32) {
    loop {
        let mut byte = (val & 0x7f) as u8;
        val >>= 7;
        if val != 0 {
            byte |= 0x80;
        }
        out.push(byte);
        if val == 0 {
            break;
        }
    }
}

/// Builds a tiny valid zero-import Wasm module that returns `turns[call_index]`
/// on each successive `amphora_handle` call (empty batch once past `turns.len()`).
fn wasm_emit_scripted_turns(turns: &[Vec<u8>]) -> Vec<u8> {
    let mut blob = Vec::new();
    let mut packed_turns = Vec::with_capacity(turns.len());
    let base_offset: u32 = 1024;
    for t in turns {
        let off = base_offset + blob.len() as u32;
        blob.extend_from_slice(t);
        packed_turns.push(((off as u64) << 32) | (t.len() as u64));
    }
    let pages: u32 = ((base_offset as usize + blob.len() + 16_384) / 65_536 + 1) as u32;
    let alloc_ptr: u32 = base_offset + blob.len() as u32 + 64;

    let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
    let mut types = vec![0x03];
    types.extend_from_slice(&[0x60, 0x01, 0x7f, 0x01, 0x7f]); // alloc(i32)->i32
    types.extend_from_slice(&[0x60, 0x02, 0x7f, 0x7f, 0x00]); // dealloc(i32,i32)
    types.extend_from_slice(&[0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e]); // handle(i32,i32)->i64
    push_section(&mut out, 1, &types);
    push_section(&mut out, 3, &[0x03, 0x00, 0x01, 0x02]);
    let mut mem = vec![0x01, 0x00];
    push_uleb128_u32(&mut mem, pages);
    push_section(&mut out, 5, &mem);
    // Mutable global 0 (i32) = 0
    push_section(&mut out, 6, &[0x01, 0x7f, 0x01, 0x41, 0x00, 0x0b]);
    let mut exports = vec![0x04];
    push_export(&mut exports, "memory", 0x02, 0);
    push_export(&mut exports, "amphora_alloc", 0x00, 0);
    push_export(&mut exports, "amphora_dealloc", 0x00, 1);
    push_export(&mut exports, "amphora_handle", 0x00, 2);
    push_section(&mut out, 7, &exports);

    let mut handle_body = vec![
        0x01, 0x01, 0x7f, // 1 local i32 (index 2)
        0x23, 0x00, // global.get 0
        0x22, 0x02, // local.tee 2
        0x41, 0x01, // i32.const 1
        0x6a, // i32.add
        0x24, 0x00, // global.set 0
    ];
    for (idx, &packed) in packed_turns.iter().enumerate() {
        handle_body.push(0x20); // local.get 2
        handle_body.push(0x02);
        handle_body.push(0x41); // i32.const idx
        push_sleb128_i64(&mut handle_body, idx as i64);
        handle_body.push(0x46); // i32.eq
        handle_body.extend_from_slice(&[0x04, 0x40]); // if void
        handle_body.push(0x42); // i64.const packed
        push_sleb128_i64(&mut handle_body, packed as i64);
        handle_body.push(0x0f); // return
        handle_body.push(0x0b); // end if
    }
    handle_body.extend_from_slice(&[0x42, 0x00, 0x0b]); // return 0; end

    let mut alloc_body = vec![0x00, 0x41];
    push_sleb128_i64(&mut alloc_body, alloc_ptr as i64);
    alloc_body.push(0x0b);

    let mut code = vec![0x03];
    push_body(&mut code, &alloc_body);
    push_body(&mut code, &[0x00, 0x0b]);
    push_body(&mut code, &handle_body);
    push_section(&mut out, 10, &code);

    if !blob.is_empty() {
        let mut data = vec![0x01, 0x00, 0x41];
        push_sleb128_i64(&mut data, base_offset as i64);
        data.push(0x0b);
        push_uleb128_u32(&mut data, blob.len() as u32);
        data.extend_from_slice(&blob);
        push_section(&mut out, 11, &data);
    }
    out
}

#[test]
fn run_transfer_job_multi_batch_encrypted_workers_resume_and_domain_guard() {
    use aes::Aes256;
    use aes::cipher::{Array, BlockCipherEncrypt, BlockModeEncrypt, KeyInit, KeyIvInit, block_padding::Pkcs7};
    use amphora_plugin_proto::{
        InstallCompleteEffect, PluginEffect, PluginEffectBatch, PluginEffectPayload, PluginLaunchTarget,
        RunTransferJobEffect, TransferJobFile, TransferJobPiece, TransferJobSource,
    };
    use prost::Message as _;
    use sha1::{Digest as _, Sha1};

    let key = [0x42u8; 32];
    let encrypt_valve = |plain: &[u8], iv: [u8; 16]| -> Vec<u8> {
        let ecb = Aes256::new(&Array(key));
        let mut enc_iv = Array(iv);
        ecb.encrypt_block(&mut enc_iv);
        let cbc = cbc::Encryptor::<Aes256>::new(&Array(key), &Array(iv));
        let ct = cbc.encrypt_padded_vec::<Pkcs7>(plain);
        let mut wire = Vec::with_capacity(16 + ct.len());
        wire.extend_from_slice(&enc_iv);
        wire.extend_from_slice(&ct);
        wire
    };

    let exe_p0 = b"MZ-part0-hello-amphora!".to_vec();
    let exe_p1 = b"-part1-world-wasm-chunk!".to_vec();
    let mut exe_full = exe_p0.clone();
    exe_full.extend_from_slice(&exe_p1);
    let data_v1 = b"old-data-from-batch-1".to_vec();
    let data_v2 = b"overridden-data-from-batch-2-aes!".to_vec();

    let mut routes: HashMap<String, Vec<u8>> = HashMap::new();
    let make_piece = |plain: &[u8], offset: u64, iv_seed: u8, routes: &mut HashMap<String, Vec<u8>>| {
        let sha1 = Sha1::digest(plain).to_vec();
        let hex = crate::crypto::hex_encode(&sha1);
        let wire = encrypt_valve(plain, [iv_seed; 16]);
        let adler = crate::transfer::codec::compute_adler32(plain.to_vec(), 0);
        routes.insert(format!("/depot/1001/chunk/{hex}"), wire.clone());
        TransferJobPiece {
            id_bytes: sha1,
            file_offset: offset,
            wire_len: wire.len() as u32,
            plain_len: plain.len() as u32,
            key_idx: 1,
            container: 1, // AutoValve (raw inside AES)
            adler32: adler,
            url_group: "1001".to_owned(),
            explicit_url_path: String::new(),
        }
    };

    let p_exe0 = make_piece(&exe_p0, 0, 1, &mut routes);
    let p_exe1 = make_piece(&exe_p1, exe_p0.len() as u64, 2, &mut routes);
    let p_old = make_piece(&data_v1, 0, 3, &mut routes);
    let p_new = make_piece(&data_v2, 0, 4, &mut routes);

    let op_id = "op-xfer-test".to_owned();
    let batch1 = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::RunTransferJob(RunTransferJobEffect {
            op_id: op_id.clone(),
            sources: vec![TransferJobSource {
                id: "cdn1".to_owned(),
                base_url: "https://cdn.example.test".to_owned(),
                url_query: String::new(),
                headers: Vec::new(),
                weight: 10,
            }],
            decrypt_keys: vec![key.to_vec()],
            piece_url_template: "/depot/{group}/chunk/{id_hex}".to_owned(),
            files: vec![
                TransferJobFile {
                    rel_path: "bin/Game.exe".to_owned(),
                    size: exe_full.len() as u64,
                    whole_sha1: Sha1::digest(&exe_full).to_vec(),
                    executable: true,
                    pieces: vec![p_exe0, p_exe1],
                },
                TransferJobFile {
                    rel_path: "Data/Config.txt".to_owned(),
                    size: data_v1.len() as u64,
                    whole_sha1: Sha1::digest(&data_v1).to_vec(),
                    executable: false,
                    pieces: vec![p_old],
                },
            ],
            more_batches: true,
        }))],
    }
    .encode_to_vec();

    let batch2 = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::RunTransferJob(RunTransferJobEffect {
            op_id: op_id.clone(),
            sources: vec![],
            decrypt_keys: vec![key.to_vec()],
            piece_url_template: "/depot/{group}/chunk/{id_hex}".to_owned(),
            files: vec![
                // Case-insensitive override of Data/Config.txt preserves first-seen casing.
                TransferJobFile {
                    rel_path: "data/config.txt".to_owned(),
                    size: data_v2.len() as u64,
                    whole_sha1: Sha1::digest(&data_v2).to_vec(),
                    executable: false,
                    pieces: vec![p_new],
                },
                TransferJobFile {
                    rel_path: "empty.marker".to_owned(),
                    size: 0,
                    whole_sha1: Vec::new(),
                    executable: false,
                    pieces: Vec::new(),
                },
            ],
            more_batches: false,
        }))],
    }
    .encode_to_vec();

    let finish_batch = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::InstallComplete(InstallCompleteEffect {
            op_id: op_id.clone(),
            source_game_id: "42".to_owned(),
            variant_id: "public".to_owned(),
            build_token: "b:1;1001:99".to_owned(),
            size_bytes: (exe_full.len() + data_v2.len()) as u64,
            launch_targets: vec![PluginLaunchTarget {
                exe_rel_path: "bin/Game.exe".to_owned(),
                working_dir_rel: "bin".to_owned(),
                args: Vec::new(),
                label: "Test Game".to_owned(),
                primary: true,
            }],
        }))],
    }
    .encode_to_vec();

    let wasm = wasm_emit_scripted_turns(&[Vec::new(), batch1, batch2, finish_batch]);
    let (sk, pk_hex) = test_signing_key(88);
    let mut manifest = make_itch_manifest(&pk_hex, &wasm);
    manifest.plugin_id = "org.test.xfer".to_owned();
    manifest.allowed_domains = vec!["cdn.example.test".to_owned()];
    manifest.secret_domains = Vec::new();
    manifest.secret_slots = Vec::new();
    let (manifest_json, sig_hex) = sign_manifest(&sk, &manifest);

    struct MapFetcher {
        routes: HashMap<String, Vec<u8>>,
        calls: std::sync::atomic::AtomicUsize,
    }
    impl ByteFetcher for MapFetcher {
        fn fetch(
            &self,
            request: FetchRequest,
            sink: Arc<TransferStreamSink>,
            _cancel: Arc<CancelToken>,
        ) -> Result<(), TransferError> {
            self.calls.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            let path = request.url.strip_prefix("https://cdn.example.test").unwrap_or(&request.url);
            let Some(body) = self.routes.get(path) else {
                sink.on_response(404, None, None, None)?;
                return Ok(());
            };
            sink.on_response(200, Some(body.len() as u64), None, None)?;
            sink.write(body.clone())?;
            Ok(())
        }
    }
    struct NoopHttp;
    impl PluginHttpClient for NoopHttp {
        fn send(&self, _: PluginHttpRequest, _: Arc<CancelToken>) -> Result<PluginHttpResponse, PluginRuntimeError> {
            Ok(PluginHttpResponse { status: 200, headers: Vec::new(), body: Vec::new(), error: None })
        }
    }
    struct CountingObs(std::sync::atomic::AtomicUsize);
    impl TransferObserver for CountingObs {
        fn on_progress(&self, _: TransferProgress) {
            self.0.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        }
        fn on_source_auth_expired(&self, _: String) -> Option<TransferSource> {
            None
        }
    }
    struct SharedFetcher(Arc<MapFetcher>);
    impl ByteFetcher for SharedFetcher {
        fn fetch(&self, r: FetchRequest, s: Arc<TransferStreamSink>, c: Arc<CancelToken>) -> Result<(), TransferError> {
            self.0.fetch(r, s, c)
        }
    }

    let tmp = TempDir::new().unwrap();
    let rt = WasmPluginRuntime::new(tmp.path().to_string_lossy().into_owned(), false);
    rt.install_package(manifest_json, sig_hex, wasm, vec![pk_hex.clone()]).unwrap();
    let fetcher = Arc::new(MapFetcher { routes: routes.clone(), calls: std::sync::atomic::AtomicUsize::new(0) });
    let sess = rt
        .open_session(
            PluginSessionConfig {
                plugin_id: "org.test.xfer".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(SharedFetcher(Arc::clone(&fetcher))),
            Box::new(TestWorkRunner),
        )
        .unwrap();

    let game_dir = tmp.path().join("game");
    let part_dir = tmp.path().join("parts");
    let outcome = sess
        .install_game(
            WasmInstallRequest {
                op_id: Some(op_id.clone()),
                source_game_id: "42".to_owned(),
                variant_id: "public".to_owned(),
                game_dir: game_dir.to_string_lossy().into_owned(),
                part_dir: part_dir.to_string_lossy().into_owned(),
                installed_token: None,
                verify: false,
                allow_metered: true,
                limits: TransferLimits { max_concurrency: 4, ..TransferLimits::default() },
            },
            Box::new(CountingObs(std::sync::atomic::AtomicUsize::new(0))),
            CancelToken::new(),
        )
        .expect("multi-batch RunTransferJob must succeed");
    assert_eq!(outcome.build_token, "b:1;1001:99");
    assert_eq!(std::fs::read(game_dir.join("bin/Game.exe")).unwrap(), exe_full);
    assert_eq!(std::fs::read(game_dir.join("Data/Config.txt")).unwrap(), data_v2);
    assert_eq!(std::fs::read(game_dir.join("empty.marker")).unwrap(), b"");
    assert_eq!(
        fetcher.calls.load(std::sync::atomic::Ordering::SeqCst),
        3,
        "overridden batch1 piece must not be fetched"
    );

    // Re-running over already-committed directory reuses all files via local SHA-1 with 0 network fetches!
    let sess2 = rt
        .open_session(
            PluginSessionConfig {
                plugin_id: "org.test.xfer".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(SharedFetcher(Arc::clone(&fetcher))),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    sess2
        .install_game(
            WasmInstallRequest {
                op_id: Some(op_id),
                source_game_id: "42".to_owned(),
                variant_id: "public".to_owned(),
                game_dir: game_dir.to_string_lossy().into_owned(),
                part_dir: part_dir.to_string_lossy().into_owned(),
                installed_token: None,
                verify: false,
                allow_metered: true,
                limits: TransferLimits { max_concurrency: 4, ..TransferLimits::default() },
            },
            Box::new(CountingObs(std::sync::atomic::AtomicUsize::new(0))),
            CancelToken::new(),
        )
        .expect("re-install over committed files must succeed with 0 fetches");
    assert_eq!(fetcher.calls.load(std::sync::atomic::Ordering::SeqCst), 3, "local SHA-1 reuse must make 0 HTTP calls");

    // Disallowed CDN domain in RunTransferJob must fail with PermissionDenied!
    let bad_batch = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::RunTransferJob(RunTransferJobEffect {
            op_id: "op-bad-domain".to_owned(),
            sources: vec![TransferJobSource {
                id: "evil".to_owned(),
                base_url: "https://evil.invalid".to_owned(),
                url_query: String::new(),
                headers: Vec::new(),
                weight: 10,
            }],
            decrypt_keys: Vec::new(),
            piece_url_template: "/{id_hex}".to_owned(),
            files: vec![TransferJobFile {
                rel_path: "a.bin".to_owned(),
                size: 0,
                whole_sha1: Vec::new(),
                executable: false,
                pieces: Vec::new(),
            }],
            more_batches: false,
        }))],
    }
    .encode_to_vec();
    let bad_wasm = wasm_emit_scripted_turns(&[Vec::new(), bad_batch]);
    let mut bad_m = make_itch_manifest(&pk_hex, &bad_wasm);
    bad_m.plugin_id = "org.test.baddom".to_owned();
    bad_m.allowed_domains = vec!["cdn.example.test".to_owned()];
    bad_m.secret_domains = Vec::new();
    bad_m.secret_slots = Vec::new();
    let (bj, bs) = sign_manifest(&sk, &bad_m);
    rt.install_package(bj, bs, bad_wasm, vec![pk_hex]).unwrap();
    let sess_bad = rt
        .open_session(
            PluginSessionConfig {
                plugin_id: "org.test.baddom".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(SharedFetcher(Arc::clone(&fetcher))),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    let err = sess_bad
        .install_game(
            WasmInstallRequest {
                op_id: Some("op-bad-domain".to_owned()),
                source_game_id: "42".to_owned(),
                variant_id: "public".to_owned(),
                game_dir: tmp.path().join("bad-game").to_string_lossy().into_owned(),
                part_dir: part_dir.to_string_lossy().into_owned(),
                installed_token: None,
                verify: false,
                allow_metered: true,
                limits: TransferLimits::default(),
            },
            Box::new(CountingObs(std::sync::atomic::AtomicUsize::new(0))),
            CancelToken::new(),
        )
        .unwrap_err();
    assert!(matches!(err, PluginRuntimeError::PermissionDenied { .. }), "disallowed CDN must fail, got {err:?}");
}

#[test]
fn carbon_audit_forbidden_headers_case_launch_and_more_batches_idle_guard() {
    use amphora_plugin_proto::{
        HttpHeader, HttpRequestEffect, InstallCompleteEffect, KeyValue, PluginEffect, PluginEffectBatch,
        PluginEffectPayload, PluginLaunchTarget, RunTransferJobEffect, TransferJobFile, TransferJobSource,
    };
    use prost::Message;

    let (sk, pk_hex) = test_signing_key(0x73);
    let tmp = TempDir::new().unwrap();
    let rt = WasmPluginRuntime::new(tmp.path().to_string_lossy().into_owned(), false);

    struct NoopHttp;
    impl PluginHttpClient for NoopHttp {
        fn send(&self, _: PluginHttpRequest, _: Arc<CancelToken>) -> Result<PluginHttpResponse, PluginRuntimeError> {
            Ok(PluginHttpResponse { status: 200, headers: Vec::new(), body: Vec::new(), error: None })
        }
    }
    struct NoopFetcher;
    impl ByteFetcher for NoopFetcher {
        fn fetch(&self, _: FetchRequest, _: Arc<TransferStreamSink>, _: Arc<CancelToken>) -> Result<(), TransferError> {
            Ok(())
        }
    }
    struct NoopObs;
    impl TransferObserver for NoopObs {
        fn on_progress(&self, _: TransferProgress) {}
        fn on_source_auth_expired(&self, _: String) -> Option<TransferSource> {
            None
        }
    }

    // 1. Host: domain-fronting & Accept-Encoding override in HttpRequest must be rejected with PermissionDenied.
    for forbidden_name in ["Host", "Accept-Encoding", "Transfer-Encoding"] {
        let bad_http = PluginEffectBatch {
            effects: vec![PluginEffect::new(PluginEffectPayload::HttpRequest(HttpRequestEffect {
                req_id: 1,
                method: "GET".to_owned(),
                url: "https://cdn.example.test/ok".to_owned(),
                headers: vec![HttpHeader {
                    name: forbidden_name.to_owned(),
                    value: "evil.example".to_owned(),
                    secret_slot: String::new(),
                    secret_prefix: String::new(),
                }],
                body: Vec::new(),
                follow_redirects: false,
                timeout_ms: 5_000,
            }))],
        }
        .encode_to_vec();
        let wasm = wasm_emit_scripted_turns(&[Vec::new(), bad_http]);
        let mut m = make_itch_manifest(&pk_hex, &wasm);
        m.plugin_id = format!("org.test.hdr.{}", forbidden_name.to_ascii_lowercase().replace('-', ""));
        m.allowed_domains = vec!["cdn.example.test".to_owned()];
        m.secret_domains = Vec::new();
        m.secret_slots = Vec::new();
        let (mj, ms) = sign_manifest(&sk, &m);
        rt.install_package(mj, ms, wasm, vec![pk_hex.clone()]).unwrap();
        let sess = rt
            .open_session(
                PluginSessionConfig {
                    plugin_id: m.plugin_id,
                    locale: "en-US".to_owned(),
                    api_base_override: None,
                    record_transcript: false,
                },
                Box::new(NoopHttp),
                Box::new(InMemoryVault::default()),
                Box::new(NoopFetcher),
                Box::new(TestWorkRunner),
            )
            .unwrap();
        let err = sess.sign_out(CancelToken::new()).unwrap_err();
        assert!(
            matches!(err, PluginRuntimeError::PermissionDenied { .. }),
            "forbidden HttpRequest header '{forbidden_name}' must fail with PermissionDenied, got {err:?}"
        );
    }

    // 2. Host: / Range: in RunTransferJob source headers must be rejected with PermissionDenied.
    for forbidden_name in ["Host", "Range", "Accept-Encoding"] {
        let bad_xfer = PluginEffectBatch {
            effects: vec![PluginEffect::new(PluginEffectPayload::RunTransferJob(RunTransferJobEffect {
                op_id: "op-hdr".to_owned(),
                sources: vec![TransferJobSource {
                    id: "cdn0".to_owned(),
                    base_url: "https://cdn.example.test".to_owned(),
                    url_query: String::new(),
                    headers: vec![KeyValue { key: forbidden_name.to_owned(), value: "bad".to_owned() }],
                    weight: 10,
                }],
                decrypt_keys: Vec::new(),
                piece_url_template: "/{id_hex}".to_owned(),
                files: vec![TransferJobFile {
                    rel_path: "a.bin".to_owned(),
                    size: 0,
                    whole_sha1: Vec::new(),
                    executable: false,
                    pieces: Vec::new(),
                }],
                more_batches: false,
            }))],
        }
        .encode_to_vec();
        let wasm = wasm_emit_scripted_turns(&[Vec::new(), bad_xfer]);
        let mut m = make_itch_manifest(&pk_hex, &wasm);
        m.plugin_id = format!("org.test.xhdr.{}", forbidden_name.to_ascii_lowercase().replace('-', ""));
        m.allowed_domains = vec!["cdn.example.test".to_owned()];
        m.secret_domains = Vec::new();
        m.secret_slots = Vec::new();
        let (mj, ms) = sign_manifest(&sk, &m);
        rt.install_package(mj, ms, wasm, vec![pk_hex.clone()]).unwrap();
        let sess = rt
            .open_session(
                PluginSessionConfig {
                    plugin_id: m.plugin_id,
                    locale: "en-US".to_owned(),
                    api_base_override: None,
                    record_transcript: false,
                },
                Box::new(NoopHttp),
                Box::new(InMemoryVault::default()),
                Box::new(NoopFetcher),
                Box::new(TestWorkRunner),
            )
            .unwrap();
        let err = sess
            .install_game(
                WasmInstallRequest {
                    op_id: Some("op-hdr".to_owned()),
                    source_game_id: "1".to_owned(),
                    variant_id: "public".to_owned(),
                    game_dir: tmp.path().join("hdr-game").to_string_lossy().into_owned(),
                    part_dir: tmp.path().join("hdr-part").to_string_lossy().into_owned(),
                    installed_token: None,
                    verify: false,
                    allow_metered: true,
                    limits: TransferLimits::default(),
                },
                Box::new(NoopObs),
                CancelToken::new(),
            )
            .unwrap_err();
        assert!(
            matches!(err, PluginRuntimeError::PermissionDenied { .. }),
            "forbidden transfer header '{forbidden_name}' must fail with PermissionDenied, got {err:?}"
        );
    }

    // 3. Guest that emits more_batches=true and then goes idle must fail immediately with ProtocolError (not spin).
    let idle_batch = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::RunTransferJob(RunTransferJobEffect {
            op_id: "op-idle-batch".to_owned(),
            sources: vec![TransferJobSource {
                id: "cdn0".to_owned(),
                base_url: "https://cdn.example.test".to_owned(),
                url_query: String::new(),
                headers: Vec::new(),
                weight: 10,
            }],
            decrypt_keys: Vec::new(),
            piece_url_template: "/{id_hex}".to_owned(),
            files: vec![TransferJobFile {
                rel_path: "a.bin".to_owned(),
                size: 0,
                whole_sha1: Vec::new(),
                executable: false,
                pieces: Vec::new(),
            }],
            more_batches: true,
        }))],
    }
    .encode_to_vec();
    let wasm_idle = wasm_emit_scripted_turns(&[Vec::new(), idle_batch, Vec::new()]);
    let mut m_idle = make_itch_manifest(&pk_hex, &wasm_idle);
    m_idle.plugin_id = "org.test.idlebatch".to_owned();
    m_idle.allowed_domains = vec!["cdn.example.test".to_owned()];
    m_idle.secret_domains = Vec::new();
    m_idle.secret_slots = Vec::new();
    let (ij, isig) = sign_manifest(&sk, &m_idle);
    rt.install_package(ij, isig, wasm_idle, vec![pk_hex.clone()]).unwrap();
    let sess_idle = rt
        .open_session(
            PluginSessionConfig {
                plugin_id: "org.test.idlebatch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(NoopFetcher),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    let idle_err = sess_idle
        .install_game(
            WasmInstallRequest {
                op_id: Some("op-idle-batch".to_owned()),
                source_game_id: "1".to_owned(),
                variant_id: "public".to_owned(),
                game_dir: tmp.path().join("idle-game").to_string_lossy().into_owned(),
                part_dir: tmp.path().join("idle-part").to_string_lossy().into_owned(),
                installed_token: None,
                verify: false,
                allow_metered: true,
                limits: TransferLimits::default(),
            },
            Box::new(NoopObs),
            CancelToken::new(),
        )
        .unwrap_err();
    assert!(
        matches!(idle_err, PluginRuntimeError::ProtocolError { .. }),
        "idle guest after more_batches=true must fail with ProtocolError, got {idle_err:?}"
    );

    // 4. Case-insensitive launch target resolution across pre-existing differing dir casing (`bin/` vs `Bin/Game.exe`).
    let case_game_dir = tmp.path().join("case-game");
    std::fs::create_dir_all(case_game_dir.join("bin")).unwrap();
    let b_case = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::RunTransferJob(RunTransferJobEffect {
            op_id: "op-case".to_owned(),
            sources: vec![TransferJobSource {
                id: "cdn0".to_owned(),
                base_url: "https://cdn.example.test".to_owned(),
                url_query: String::new(),
                headers: Vec::new(),
                weight: 10,
            }],
            decrypt_keys: Vec::new(),
            piece_url_template: "/{id_hex}".to_owned(),
            files: vec![TransferJobFile {
                rel_path: "Bin/Game.exe".to_owned(),
                size: 0,
                whole_sha1: Vec::new(),
                executable: true,
                pieces: Vec::new(),
            }],
            more_batches: false,
        }))],
    }
    .encode_to_vec();
    let done_case = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::InstallComplete(InstallCompleteEffect {
            op_id: "op-case".to_owned(),
            source_game_id: "1".to_owned(),
            variant_id: "public".to_owned(),
            build_token: "b:1".to_owned(),
            size_bytes: 0,
            launch_targets: vec![PluginLaunchTarget {
                exe_rel_path: "BIN/game.exe".to_owned(),
                working_dir_rel: "BIN".to_owned(),
                args: Vec::new(),
                label: "Play".to_owned(),
                primary: true,
            }],
        }))],
    }
    .encode_to_vec();
    let wasm_case = wasm_emit_scripted_turns(&[Vec::new(), b_case, done_case]);
    let mut m_case = make_itch_manifest(&pk_hex, &wasm_case);
    m_case.plugin_id = "org.test.case".to_owned();
    m_case.allowed_domains = vec!["cdn.example.test".to_owned()];
    m_case.secret_domains = Vec::new();
    m_case.secret_slots = Vec::new();
    let (cj, cs) = sign_manifest(&sk, &m_case);
    rt.install_package(cj, cs, wasm_case, vec![pk_hex]).unwrap();
    let sess_case = rt
        .open_session(
            PluginSessionConfig {
                plugin_id: "org.test.case".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(NoopHttp),
            Box::new(InMemoryVault::default()),
            Box::new(NoopFetcher),
            Box::new(TestWorkRunner),
        )
        .unwrap();
    let out_case = sess_case
        .install_game(
            WasmInstallRequest {
                op_id: Some("op-case".to_owned()),
                source_game_id: "1".to_owned(),
                variant_id: "public".to_owned(),
                game_dir: case_game_dir.to_string_lossy().into_owned(),
                part_dir: tmp.path().join("case-part").to_string_lossy().into_owned(),
                installed_token: None,
                verify: false,
                allow_metered: true,
                limits: TransferLimits::default(),
            },
            Box::new(NoopObs),
            CancelToken::new(),
        )
        .expect("case-insensitive launch target resolution must succeed");
    assert_eq!(out_case.launch_targets.len(), 1);
    assert_eq!(out_case.launch_targets[0].exe_rel_path.to_ascii_lowercase(), "bin/game.exe");
    assert!(out_case.launch_targets[0].working_dir_rel.as_deref().is_some_and(|w| w.eq_ignore_ascii_case("bin")));
}

#[test]
fn package_bundle_prepare_launch_pe_arch_and_runtime_writes_work_safely() {
    use amphora_plugin_proto::{
        ArchiveFormatKind, LaunchEnvVar, LaunchPathBase, PluginEffect, PluginEffectBatch, PluginEffectPayload,
        PrepareLaunchResultEffect, RunArchiveJobEffect, RuntimeFileWrite,
    };
    use prost::Message;

    use crate::plugin::runtime::WasmLaunchPrepareRequest;

    let (sk, pk_hex) = test_signing_key(0x91);
    let tmp = TempDir::new().unwrap();
    let rt = WasmPluginRuntime::new(tmp.path().to_string_lossy().into_owned(), false);

    // Build a tiny ZIP archive simulating a runtime helper pack with extract_prefix + extract_allowlist.
    let mut rt_zip = Vec::new();
    {
        let mut cur = Cursor::new(&mut rt_zip);
        let mut zw = zip::ZipWriter::new(&mut cur);
        zw.start_file("release/pack/loader_x64.exe", SimpleFileOptions::default()).unwrap();
        zw.write_all(b"MZ-loader64").unwrap();
        zw.start_file("release/pack/ignored.txt", SimpleFileOptions::default()).unwrap();
        zw.write_all(b"should-not-extract").unwrap();
        zw.finish().unwrap();
    }
    let rt_zip_sha = sha256_hex(&rt_zip);

    let turn_archive = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::RunArchiveJob(RunArchiveJobEffect {
            op_id: "prep-test".to_owned(),
            url: "https://cdn.example.test/runtime.zip".to_owned(),
            expected_size: rt_zip.len() as u64,
            max_download_bytes: rt_zip.len() as u64,
            md5_hex: String::new(),
            sha256_hex: rt_zip_sha,
            format: ArchiveFormatKind::Zip as i32,
            strip_components: 0,
            target_filename: String::new(),
            target_runtime_dir: true,
            target_subdir: "helper".to_owned(),
            extract_prefix: "release/pack/".to_owned(),
            extract_allowlist: vec!["loader_x64.exe".to_owned()],
        }))],
    }
    .encode_to_vec();

    let turn_plan = PluginEffectBatch {
        effects: vec![PluginEffect::new(PluginEffectPayload::PrepareLaunchResult(PrepareLaunchResultEffect {
            op_id: "prep-test".to_owned(),
            use_override: true,
            executable_base: LaunchPathBase::Runtime as i32,
            executable_rel_path: "helper/loader_x64.exe".to_owned(),
            working_dir_base: LaunchPathBase::Runtime as i32,
            working_dir_rel_path: "helper".to_owned(),
            args: vec!["-safe".to_owned()],
            env: vec![
                LaunchEnvVar { name: "GAME_APP_ID".to_owned(), value: "588430".to_owned(), redacted: false },
                // Protected engine keys must be silently dropped by amphora-core!
                LaunchEnvVar { name: "LD_PRELOAD".to_owned(), value: "/evil.so".to_owned(), redacted: false },
                LaunchEnvVar { name: "WINEPREFIX".to_owned(), value: "/evil".to_owned(), redacted: false },
            ],
            runtime_writes: vec![RuntimeFileWrite {
                rel_path: "helper/cfg/settings.ini".to_owned(),
                content: b"[main]\nid=588430\n".to_vec(),
            }],
            runtime_deletes: vec!["helper/stale.txt".to_owned()],
        }))],
    }
    .encode_to_vec();

    let wasm = wasm_emit_scripted_turns(&[Vec::new(), turn_archive, turn_plan]);
    let mut m = make_itch_manifest(&pk_hex, &wasm);
    m.plugin_id = "org.test.preplaunch".to_owned();
    m.allowed_domains = vec!["cdn.example.test".to_owned()];
    m.secret_domains = Vec::new();
    m.secret_slots = Vec::new();
    m.capabilities.push("launch_prepare".to_owned());
    let (mj, ms) = sign_manifest(&sk, &m);

    // Build a single-file .apkg ZIP bundle and verify inspect_package_bundle + install_package_bundle!
    let mut apkg = Vec::new();
    {
        let mut cur = Cursor::new(&mut apkg);
        let mut zw = zip::ZipWriter::new(&mut cur);
        zw.start_file("manifest.json", SimpleFileOptions::default()).unwrap();
        zw.write_all(mj.as_bytes()).unwrap();
        zw.start_file("manifest.sig", SimpleFileOptions::default()).unwrap();
        zw.write_all(ms.as_bytes()).unwrap();
        zw.start_file("plugin.wasm", SimpleFileOptions::default()).unwrap();
        zw.write_all(&wasm).unwrap();
        zw.finish().unwrap();
    }

    let inspected = rt.inspect_package_bundle(apkg.clone()).unwrap();
    assert_eq!(inspected.plugin_id, "org.test.preplaunch");
    assert!(rt.list_installed().unwrap().is_empty(), "inspect must not modify disk");
    let installed = rt.install_package_bundle(apkg, vec![pk_hex]).unwrap();
    assert_eq!(installed.plugin_id, "org.test.preplaunch");

    // Prepare dummy game_dir with valid 64-bit PE header + stale file in runtime_dir.
    let game_dir = tmp.path().join("game");
    let runtime_dir = tmp.path().join("runtime");
    std::fs::create_dir_all(&game_dir).unwrap();
    std::fs::create_dir_all(runtime_dir.join("helper")).unwrap();
    std::fs::write(runtime_dir.join("helper/stale.txt"), b"old").unwrap();
    let mut fake_pe64 = vec![0u8; 128];
    fake_pe64[0..2].copy_from_slice(b"MZ");
    fake_pe64[60..64].copy_from_slice(&64u32.to_le_bytes());
    fake_pe64[64..68].copy_from_slice(b"PE\0\0");
    fake_pe64[68..70].copy_from_slice(&0x8664u16.to_le_bytes());
    std::fs::write(game_dir.join("Game.exe"), &fake_pe64).unwrap();

    struct ZipFetcher(Vec<u8>);
    impl ByteFetcher for ZipFetcher {
        fn fetch(
            &self,
            _: FetchRequest,
            sink: Arc<TransferStreamSink>,
            _: Arc<CancelToken>,
        ) -> Result<(), TransferError> {
            sink.on_response(200, Some(self.0.len() as u64), None, None)?;
            sink.write(self.0.clone())
        }
    }
    struct AllowedHttp;
    impl PluginHttpClient for AllowedHttp {
        fn send(&self, req: PluginHttpRequest, _: Arc<CancelToken>) -> Result<PluginHttpResponse, PluginRuntimeError> {
            assert!(req.secret_header_names.is_empty());
            Ok(PluginHttpResponse { status: 200, headers: Vec::new(), body: b"PNG!".to_vec(), error: None })
        }
    }
    struct NoopObs;
    impl TransferObserver for NoopObs {
        fn on_progress(&self, _: TransferProgress) {}
        fn on_source_auth_expired(&self, _: String) -> Option<TransferSource> {
            None
        }
    }

    let sess = rt
        .open_session(
            PluginSessionConfig {
                plugin_id: "org.test.preplaunch".to_owned(),
                locale: "en-US".to_owned(),
                api_base_override: None,
                record_transcript: false,
            },
            Box::new(AllowedHttp),
            Box::new(InMemoryVault::default()),
            Box::new(ZipFetcher(rt_zip)),
            Box::new(TestWorkRunner),
        )
        .unwrap();

    // Verify fetch_allowed_url enforces allowedDomains and succeeds on allowed host.
    let img =
        sess.fetch_allowed_url("https://cdn.example.test/cover.jpg".to_owned(), 1024, CancelToken::new()).unwrap();
    assert_eq!(img, b"PNG!");
    let bad_img =
        sess.fetch_allowed_url("https://evil.invalid/x.jpg".to_owned(), 1024, CancelToken::new()).unwrap_err();
    assert!(matches!(bad_img, PluginRuntimeError::PermissionDenied { .. }));

    let plan = sess
        .prepare_launch(
            WasmLaunchPrepareRequest {
                op_id: Some("prep-test".to_owned()),
                source_game_id: "588430".to_owned(),
                variant_id: "public".to_owned(),
                build_token: "b:1".to_owned(),
                exe_rel_path: "Game.exe".to_owned(),
                working_dir_rel: None,
                game_dir: game_dir.to_string_lossy().into_owned(),
                game_dos_dir: "Z:\\game".to_owned(),
                runtime_dir: runtime_dir.to_string_lossy().into_owned(),
                runtime_dos_dir: "Z:\\rt".to_owned(),
                locale: "en-US".to_owned(),
                limits: TransferLimits::default(),
            },
            Box::new(NoopObs),
            CancelToken::new(),
        )
        .unwrap()
        .expect("prepare_launch must return plan");

    assert!(plan.executable_path.ends_with("helper/loader_x64.exe"));
    assert!(plan.working_dir.ends_with("helper"));
    assert_eq!(plan.args, vec!["-safe"]);
    assert_eq!(plan.env.len(), 1, "LD_PRELOAD and WINEPREFIX must be filtered out");
    assert_eq!(plan.env[0].name, "GAME_APP_ID");
    assert_eq!(plan.env[0].value, "588430");
    assert_eq!(std::fs::read(runtime_dir.join("helper/cfg/settings.ini")).unwrap(), b"[main]\nid=588430\n");
    assert!(!runtime_dir.join("helper/stale.txt").exists(), "runtime_deletes must remove stale file");
    assert!(!runtime_dir.join("helper/ignored.txt").exists(), "extract_allowlist must exclude unlisted entries");
}
