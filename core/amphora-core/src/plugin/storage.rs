//! Disk persistence for installed Wasm plugin packages, bounded per-plugin KV
//! storage (scoped by `(plugin_id, publisher_key)`), and the pre-persisted `op_id`
//! operation journal (Fable §3.9).

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use serde::{Deserialize, Serialize};

use crate::crypto::{decode_hex, hex_encode};
use crate::plugin::manifest::{PluginPackageManifest, is_valid_plugin_id};
use crate::plugin::runtime::PluginRuntimeError;

const MAX_KV_KEYS: usize = 256;
const MAX_KV_TOTAL_BYTES: usize = 1024 * 1024;
const MAX_KV_KEY_BYTES: usize = 128;

static ATOMIC_TMP_SEQ: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
#[serde(rename_all = "snake_case")]
pub enum PluginOpState {
    PendingStart,
    RunningTransfer,
    Completed,
    Failed,
    Cancelled,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct PluginOpRecord {
    pub op_id: String,
    pub plugin_id: String,
    pub source_game_id: String,
    pub variant_id: String,
    pub game_dir: String,
    pub installed_token: Option<String>,
    pub verify: bool,
    pub allow_metered: bool,
    pub state: PluginOpState,
    pub updated_at_ms: i64,
}

pub struct InstalledPackageFiles {
    pub manifest: PluginPackageManifest,
    pub wasm_bytes: Vec<u8>,
}

/// Manages `<data_dir>/wasm-plugins/{packages,kv,ops.json}`.
pub struct PluginStorage {
    root: PathBuf,
}

impl PluginStorage {
    pub fn new(data_dir: &Path) -> Self {
        Self { root: data_dir.join("wasm-plugins") }
    }

    pub fn packages_dir(&self) -> PathBuf {
        self.root.join("packages")
    }

    pub fn package_dir(&self, plugin_id: &str) -> Result<PathBuf, PluginRuntimeError> {
        if !is_valid_plugin_id(plugin_id) {
            return Err(PluginRuntimeError::InvalidManifest { reason: format!("invalid pluginId '{plugin_id}'") });
        }
        Ok(self.packages_dir().join(plugin_id))
    }

    pub fn kv_path(&self, storage_scope_dir: &str) -> PathBuf {
        self.root.join("kv").join(format!("{storage_scope_dir}.json"))
    }

    pub fn ops_path(&self) -> PathBuf {
        self.root.join("ops.json")
    }

    fn acquire_file_lock(&self, lock_path: &Path) -> Result<File, PluginRuntimeError> {
        if let Some(parent) = lock_path.parent()
            && !parent.as_os_str().is_empty()
        {
            fs::create_dir_all(parent)?;
        }
        let file = OpenOptions::new().create(true).read(true).write(true).truncate(false).open(lock_path)?;
        file.lock()?;
        Ok(file)
    }

    fn acquire_ops_lock(&self) -> Result<File, PluginRuntimeError> {
        self.acquire_file_lock(&self.root.join(".ops.lock"))
    }

    /// Atomically stages and commits a verified Wasm plugin package on disk.
    pub fn write_package(
        &self,
        manifest: &PluginPackageManifest,
        manifest_json: &str,
        signature_hex: &str,
        wasm_bytes: &[u8],
    ) -> Result<(), PluginRuntimeError> {
        let target = self.package_dir(&manifest.plugin_id)?;
        let packages_dir = self.packages_dir();
        fs::create_dir_all(&packages_dir)?;
        let _lock = self.acquire_file_lock(&packages_dir.join(".packages.lock"))?;
        let seq = ATOMIC_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let stage = packages_dir.join(format!(".stage-{}-{}-{seq}", manifest.plugin_id, std::process::id()));
        let _ = fs::remove_dir_all(&stage);
        fs::create_dir_all(&stage)?;

        let write_res = (|| -> Result<(), PluginRuntimeError> {
            write_synced_file(&stage.join("manifest.json"), manifest_json.as_bytes())?;
            write_synced_file(&stage.join("manifest.sig"), signature_hex.trim().as_bytes())?;
            write_synced_file(&stage.join("plugin.wasm"), wasm_bytes)?;
            Ok(())
        })();
        if let Err(e) = write_res {
            let _ = fs::remove_dir_all(&stage);
            return Err(e);
        }

        let backup = packages_dir.join(format!(".prev-{}-{}-{seq}", manifest.plugin_id, std::process::id()));
        let _ = fs::remove_dir_all(&backup);
        let had_existing = target.exists();
        if had_existing {
            fs::rename(&target, &backup)?;
        }
        if let Err(e) = fs::rename(&stage, &target) {
            if had_existing {
                let _ = fs::rename(&backup, &target);
            }
            let _ = fs::remove_dir_all(&stage);
            return Err(PluginRuntimeError::Io { reason: e.to_string() });
        }
        if had_existing {
            let _ = fs::remove_dir_all(&backup);
        }
        Ok(())
    }

    /// Loads and re-verifies an installed package (signature + SHA-256 + size).
    pub fn load_package(&self, plugin_id: &str) -> Result<InstalledPackageFiles, PluginRuntimeError> {
        let dir = self.package_dir(plugin_id)?;
        if !dir.is_dir() {
            return Err(PluginRuntimeError::PluginNotFound { plugin_id: plugin_id.to_owned() });
        }
        let manifest_json = fs::read_to_string(dir.join("manifest.json"))?;
        let signature_hex = fs::read_to_string(dir.join("manifest.sig"))?;
        let wasm_bytes = fs::read(dir.join("plugin.wasm"))?;
        let manifest = PluginPackageManifest::parse_and_verify(&manifest_json, &signature_hex, &wasm_bytes, &[])?;
        if manifest.plugin_id != plugin_id {
            return Err(PluginRuntimeError::InvalidManifest {
                reason: format!("package dir '{plugin_id}' contains manifest for '{}'", manifest.plugin_id),
            });
        }
        Ok(InstalledPackageFiles { manifest, wasm_bytes })
    }

    pub fn list_packages(&self) -> Result<Vec<PluginPackageManifest>, PluginRuntimeError> {
        let dir = self.packages_dir();
        if !dir.is_dir() {
            return Ok(Vec::new());
        }
        let mut out = Vec::new();
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.starts_with('.') || !entry.file_type()?.is_dir() || !is_valid_plugin_id(&name) {
                continue;
            }
            if let Ok(pkg) = self.load_package(&name) {
                out.push(pkg.manifest);
            }
        }
        out.sort_by(|a, b| a.plugin_id.cmp(&b.plugin_id));
        Ok(out)
    }

    pub fn remove_package(&self, plugin_id: &str, storage_scope_dir: Option<&str>) -> Result<(), PluginRuntimeError> {
        let dir = self.package_dir(plugin_id)?;
        let packages_dir = self.packages_dir();
        if packages_dir.is_dir() {
            let _lock = self.acquire_file_lock(&packages_dir.join(".packages.lock"))?;
            if dir.exists() {
                fs::remove_dir_all(&dir)?;
            }
        }
        if let Some(scope) = storage_scope_dir {
            let kv = self.kv_path(scope);
            if kv.exists() {
                let _ = fs::remove_file(&kv);
            }
        }
        Ok(())
    }

    pub fn read_kv(&self, storage_scope_dir: &str) -> Result<ScopedKvStore, PluginRuntimeError> {
        let path = self.kv_path(storage_scope_dir);
        let lock_path = self.root.join("kv").join(format!(".{storage_scope_dir}.lock"));
        let _lock = self.acquire_file_lock(&lock_path)?;
        let entries = read_kv_map(&path)?;
        Ok(ScopedKvStore { path, lock_path, entries })
    }

    pub fn read_ops(&self) -> Result<Vec<PluginOpRecord>, PluginRuntimeError> {
        let _lock = self.acquire_ops_lock()?;
        self.read_ops_unlocked()
    }

    fn read_ops_unlocked(&self) -> Result<Vec<PluginOpRecord>, PluginRuntimeError> {
        let path = self.ops_path();
        if !path.is_file() {
            return Ok(Vec::new());
        }
        let raw = fs::read_to_string(&path)?;
        let ops: Vec<PluginOpRecord> = serde_json::from_str(&raw)
            .map_err(|e| PluginRuntimeError::Io { reason: format!("corrupt ops.json: {e}") })?;
        Ok(ops)
    }

    pub fn upsert_op(&self, record: PluginOpRecord) -> Result<(), PluginRuntimeError> {
        let _lock = self.acquire_ops_lock()?;
        let mut ops = self.read_ops_unlocked()?;
        if let Some(slot) = ops.iter_mut().find(|r| r.op_id == record.op_id) {
            *slot = record;
        } else {
            ops.push(record);
        }
        self.write_ops(&ops)
    }

    pub fn remove_op(&self, op_id: &str) -> Result<bool, PluginRuntimeError> {
        let _lock = self.acquire_ops_lock()?;
        let mut ops = self.read_ops_unlocked()?;
        let before = ops.len();
        ops.retain(|r| r.op_id != op_id);
        if ops.len() != before {
            self.write_ops(&ops)?;
            Ok(true)
        } else {
            Ok(false)
        }
    }

    fn write_ops(&self, ops: &[PluginOpRecord]) -> Result<(), PluginRuntimeError> {
        let json = serde_json::to_vec_pretty(ops)
            .map_err(|e| PluginRuntimeError::Io { reason: format!("serialize ops.json: {e}") })?;
        atomic_write(&self.ops_path(), &json)
    }
}

fn read_kv_map(path: &Path) -> Result<BTreeMap<String, Vec<u8>>, PluginRuntimeError> {
    if !path.is_file() {
        return Ok(BTreeMap::new());
    }
    let raw = fs::read_to_string(path)?;
    let encoded: BTreeMap<String, String> = serde_json::from_str(&raw)
        .map_err(|e| PluginRuntimeError::Io { reason: format!("corrupt plugin kv store: {e}") })?;
    let mut entries = BTreeMap::new();
    for (k, hex_val) in encoded {
        if let Some(bytes) = if hex_val.is_empty() { Some(Vec::new()) } else { decode_hex(&hex_val) } {
            entries.insert(k, bytes);
        }
    }
    Ok(entries)
}

/// Bounded per-plugin key-value store backed by locked atomic JSON file writes.
pub struct ScopedKvStore {
    path: PathBuf,
    lock_path: PathBuf,
    entries: BTreeMap<String, Vec<u8>>,
}

impl ScopedKvStore {
    pub fn get(&self, key: &str) -> Option<&[u8]> {
        self.entries.get(key).map(Vec::as_slice)
    }

    pub fn put(&mut self, key: String, value: Vec<u8>) -> Result<(), PluginRuntimeError> {
        if key.is_empty() || key.len() > MAX_KV_KEY_BYTES {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("KV key length {} out of bounds (1..={MAX_KV_KEY_BYTES})", key.len()),
            });
        }
        let _lock = self.acquire_lock()?;
        self.entries = read_kv_map(&self.path).unwrap_or_else(|_| std::mem::take(&mut self.entries));
        let next_count = if self.entries.contains_key(&key) { self.entries.len() } else { self.entries.len() + 1 };
        if next_count > MAX_KV_KEYS {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("KV store key limit ({MAX_KV_KEYS}) exceeded"),
            });
        }
        let prev_size = self.entries.get(&key).map(|v| key.len() + v.len()).unwrap_or(0);
        let cur_total: usize = self.entries.iter().map(|(k, v)| k.len() + v.len()).sum();
        let next_total = cur_total.saturating_sub(prev_size).saturating_add(key.len()).saturating_add(value.len());
        if next_total > MAX_KV_TOTAL_BYTES {
            return Err(PluginRuntimeError::PermissionDenied {
                reason: format!("KV store quota ({MAX_KV_TOTAL_BYTES} B) exceeded"),
            });
        }
        self.entries.insert(key, value);
        self.flush_locked()
    }

    pub fn delete(&mut self, key: &str) -> Result<(), PluginRuntimeError> {
        let _lock = self.acquire_lock()?;
        self.entries = read_kv_map(&self.path).unwrap_or_else(|_| std::mem::take(&mut self.entries));
        if self.entries.remove(key).is_some() {
            self.flush_locked()?;
        }
        Ok(())
    }

    fn acquire_lock(&self) -> Result<File, PluginRuntimeError> {
        if let Some(parent) = self.lock_path.parent()
            && !parent.as_os_str().is_empty()
        {
            fs::create_dir_all(parent)?;
        }
        let file = OpenOptions::new().create(true).read(true).write(true).truncate(false).open(&self.lock_path)?;
        file.lock()?;
        Ok(file)
    }

    fn flush_locked(&self) -> Result<(), PluginRuntimeError> {
        let mut encoded = BTreeMap::new();
        for (k, v) in &self.entries {
            encoded.insert(k.clone(), hex_encode(v));
        }
        let json = serde_json::to_vec(&encoded)
            .map_err(|e| PluginRuntimeError::Io { reason: format!("serialize kv: {e}") })?;
        atomic_write(&self.path, &json)
    }
}

pub fn atomic_write(path: &Path, bytes: &[u8]) -> Result<(), PluginRuntimeError> {
    if let Some(parent) = path.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)?;
    }
    let seq = ATOMIC_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let file_name = path.file_name().and_then(|n| n.to_str()).unwrap_or("tmp");
    let tmp = path.with_file_name(format!(".{file_name}.tmp-{}-{seq}", std::process::id()));
    write_synced_file(&tmp, bytes)?;
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(PluginRuntimeError::Io { reason: e.to_string() });
    }
    Ok(())
}

fn write_synced_file(path: &Path, bytes: &[u8]) -> Result<(), PluginRuntimeError> {
    let mut f = File::create(path)?;
    f.write_all(bytes)?;
    f.sync_all()?;
    Ok(())
}
