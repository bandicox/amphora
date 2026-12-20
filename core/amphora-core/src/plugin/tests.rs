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
    PluginSessionConfig, WasmInstallRequest, WasmPluginRuntime, replay_plugin_transcript,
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
    out.push(body.len() as u8);
    out.extend_from_slice(body);
}

fn push_export(out: &mut Vec<u8>, name: &str, kind: u8, idx: u8) {
    out.push(name.len() as u8);
    out.extend_from_slice(name.as_bytes());
    out.push(kind);
    out.push(idx);
}

fn push_body(out: &mut Vec<u8>, body: &[u8]) {
    out.push(body.len() as u8);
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
        )
        .unwrap();
    let unk_err = sess_unk.sign_out(CancelToken::new()).unwrap_err();
    assert!(
        matches!(unk_err, PluginRuntimeError::ProtocolError { .. }),
        "unknown/empty effect payload must fail with ProtocolError, got {unk_err:?}"
    );
}
