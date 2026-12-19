//! Cross-platform atomic on-disk persistence for user global and per-game
//! settings (`settings/global.json`, `settings/games/<id>.json`), with corrupt
//! file quarantine (`<name>.corrupt-<now_ms>`).

use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::runtime::channel::write_atomic_fsync;

#[derive(Debug, Serialize, Deserialize)]
struct SettingsFile {
    #[serde(default)]
    values: BTreeMap<String, String>,
}

const MAX_QUARANTINE_FILES: usize = 3;

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SettingsReadResult {
    pub values: HashMap<String, String>,
    pub quarantined_path: Option<String>,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SettingsStoreError {
    #[error("invalid game id: {game_id}")]
    InvalidGameId { game_id: String },
    #[error("settings I/O error: {detail}")]
    Io { detail: String },
}

/// Synchronous, atomic disk store for global and per-game setting overrides.
#[derive(uniffi::Object)]
pub struct SettingsFileStore {
    settings_dir: PathBuf,
}

#[uniffi::export]
impl SettingsFileStore {
    #[uniffi::constructor]
    pub fn new(settings_dir: String) -> Self {
        Self { settings_dir: PathBuf::from(settings_dir) }
    }

    pub fn read_global(&self, now_ms: i64) -> Result<SettingsReadResult, SettingsStoreError> {
        read_or_quarantine(&self.global_path(), now_ms)
    }

    pub fn write_global(&self, values: HashMap<String, String>) -> Result<(), SettingsStoreError> {
        write_or_remove(&self.global_path(), values)
    }

    pub fn read_game(&self, game_id: String, now_ms: i64) -> Result<SettingsReadResult, SettingsStoreError> {
        let path = self.game_path(&game_id)?;
        read_or_quarantine(&path, now_ms)
    }

    pub fn write_game(&self, game_id: String, values: HashMap<String, String>) -> Result<(), SettingsStoreError> {
        let path = self.game_path(&game_id)?;
        write_or_remove(&path, values)
    }

    pub fn delete_game(&self, game_id: String) -> Result<(), SettingsStoreError> {
        let path = self.game_path(&game_id)?;
        match fs::remove_file(&path) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(SettingsStoreError::Io { detail: e.to_string() }),
        }
    }
}

impl SettingsFileStore {
    fn global_path(&self) -> PathBuf {
        self.settings_dir.join("global.json")
    }

    fn game_path(&self, game_id: &str) -> Result<PathBuf, SettingsStoreError> {
        if game_id.is_empty()
            || game_id == "."
            || game_id == ".."
            || game_id.contains(['/', '\\', '\0'])
            || game_id.contains("..")
        {
            return Err(SettingsStoreError::InvalidGameId { game_id: game_id.to_owned() });
        }
        Ok(self.settings_dir.join("games").join(format!("{game_id}.json")))
    }
}

/// Reads a settings file, quarantining it ONLY when the bytes were read
/// successfully from disk and failed UTF-8 or JSON parsing. Transient OS read
/// errors (`EACCES`, `EMFILE`, `EIO`) are surfaced without touching the file.
fn read_or_quarantine(path: &Path, now_ms: i64) -> Result<SettingsReadResult, SettingsStoreError> {
    let raw = match fs::read(path) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Ok(SettingsReadResult { values: HashMap::new(), quarantined_path: None });
        }
        Err(e) => return Err(SettingsStoreError::Io { detail: e.to_string() }),
    };
    if let Ok(text) = std::str::from_utf8(&raw)
        && let Ok(parsed) = serde_json::from_str::<SettingsFile>(text)
    {
        return Ok(SettingsReadResult { values: parsed.values.into_iter().collect(), quarantined_path: None });
    }
    let quarantined_path = quarantine_corrupt_file(path, now_ms);
    Ok(SettingsReadResult { values: HashMap::new(), quarantined_path })
}

fn quarantine_corrupt_file(path: &Path, now_ms: i64) -> Option<String> {
    let parent = path.parent()?;
    let name = path.file_name()?.to_str()?;
    let prefix = format!("{name}.corrupt-");
    let aside = parent.join(format!("{prefix}{now_ms}"));
    if fs::rename(path, &aside).is_err() {
        return None;
    }
    if let Ok(entries) = fs::read_dir(parent) {
        let mut siblings: Vec<PathBuf> = entries
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.file_name().and_then(|n| n.to_str()).is_some_and(|n| n.starts_with(&prefix)))
            .collect();
        siblings.sort();
        while siblings.len() > MAX_QUARANTINE_FILES {
            let oldest = siblings.remove(0);
            let _ = fs::remove_file(oldest);
        }
    }
    Some(aside.to_string_lossy().into_owned())
}

fn write_or_remove(path: &Path, values: HashMap<String, String>) -> Result<(), SettingsStoreError> {
    if values.is_empty() {
        match fs::remove_file(path) {
            Ok(()) => return Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(SettingsStoreError::Io { detail: e.to_string() }),
        }
    }
    let sorted: BTreeMap<String, String> = values.into_iter().collect();
    let payload = SettingsFile { values: sorted };
    let bytes = serde_json::to_vec_pretty(&payload).map_err(|e| SettingsStoreError::Io { detail: e.to_string() })?;
    write_atomic_fsync(path, &bytes).map_err(|e| SettingsStoreError::Io { detail: e.to_string() })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_empty_delete_quarantine_and_path_safety() {
        let tmp = tempfile::tempdir().unwrap();
        let store = SettingsFileStore::new(tmp.path().join("settings").to_string_lossy().into_owned());

        assert!(store.read_global(1000).unwrap().values.is_empty());
        store.write_global(HashMap::from([("display.dpi".into(), "120".into())])).unwrap();
        assert_eq!(store.read_global(1000).unwrap().values.get("display.dpi").map(String::as_str), Some("120"));

        // Empty write deletes file
        store.write_global(HashMap::new()).unwrap();
        assert!(!tmp.path().join("settings/global.json").exists());

        // Corrupt file quarantined with path surfaced (and pruned to <= MAX_QUARANTINE_FILES)
        fs::create_dir_all(tmp.path().join("settings")).unwrap();
        for ts in [1001i64, 1002, 1003, 4242] {
            fs::write(tmp.path().join("settings/global.json"), b"{broken").unwrap();
            let res = store.read_global(ts).unwrap();
            assert!(res.values.is_empty());
            assert!(res.quarantined_path.is_some());
        }
        assert!(!tmp.path().join("settings/global.json").exists());
        assert!(!tmp.path().join("settings/global.json.corrupt-1001").exists());
        assert!(tmp.path().join("settings/global.json.corrupt-4242").is_file());

        // Directory at file path triggers read error WITHOUT quarantining it!
        fs::create_dir_all(tmp.path().join("settings/global.json")).unwrap();
        assert!(store.read_global(9999).is_err());
        assert!(tmp.path().join("settings/global.json").is_dir());
        assert!(!tmp.path().join("settings/global.json.corrupt-9999").exists());

        // Path traversal rejected
        assert!(store.write_game("../escape".into(), HashMap::new()).is_err());
        assert!(store.read_game("a/b".into(), 1).is_err());
    }
}
