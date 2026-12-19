//! Cross-platform `amphora-runtime.json` manifest schema and validation (D21).
//!
//! Single unified format across Android (`android-arm64-bionic`) and macOS
//! (`macos-arm64-darwin`): no redundant `format` field, required `target`, and
//! unified regular-file `files`/`bytes` counts excluding `amphora-runtime.json`.

use std::fs;
use std::path::Path;

use serde::{Deserialize, Serialize};

use crate::archive::normalize_rel_path;

/// File name of the manifest placed at the root of every runtime archive.
pub const RUNTIME_MANIFEST_FILE_NAME: &str = "amphora-runtime.json";

/// Supported Amphora runtime targets.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum RuntimeTarget {
    #[serde(rename = "android-arm64-bionic")]
    AndroidArm64Bionic,
    #[serde(rename = "macos-arm64-darwin")]
    MacosArm64Darwin,
}

impl RuntimeTarget {
    pub fn slug(self) -> &'static str {
        match self {
            Self::AndroidArm64Bionic => "android-arm64-bionic",
            Self::MacosArm64Darwin => "macos-arm64-darwin",
        }
    }

    pub fn expected_abi(self) -> &'static str {
        match self {
            Self::AndroidArm64Bionic => "arm64-v8a",
            Self::MacosArm64Darwin => "arm64",
        }
    }

    /// Android runtime archives are strictly symlink-free; macOS runtime
    /// archives carry relative intra-tree symlinks (SONAME dylibs, fonts, loader).
    pub fn allow_symlinks(self) -> bool {
        match self {
            Self::AndroidArm64Bionic => false,
            Self::MacosArm64Darwin => true,
        }
    }
}

/// Pinned runtime archive metadata (from bundled recipe or signed channel).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeArtifact {
    pub name: String,
    pub url: String,
    pub sha256: String,
    pub size: u64,
    /// Regular payload files once extracted, excluding `amphora-runtime.json`.
    pub files: u64,
    /// Regular payload bytes once extracted, excluding `amphora-runtime.json`.
    pub bytes: u64,
}

impl RuntimeArtifact {
    pub fn archive_name(&self) -> String {
        format!("{}.tar.xz", self.name)
    }
}

/// Pinned upstream add-on archive metadata (e.g. Wine Mono).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct AddonArtifact {
    pub name: String,
    pub version: String,
    pub url: String,
    pub sha256: String,
    pub size: u64,
    pub files: u64,
    pub bytes: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct WineInfo {
    pub version: String,
    pub commit: String,
    #[serde(default)]
    pub upstream_tag: Option<String>,
    #[serde(default)]
    pub tag: Option<String>,
    pub archs: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct FexInfo {
    pub version: String,
    pub commit: String,
    #[serde(default)]
    pub config_dir: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct D3dInfo {
    pub version: String,
    pub commit: String,
    pub dir: String,
    pub dlls: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct WglInfo {
    pub dir: String,
    pub dlls: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct MesaInfo {
    pub version: String,
    pub vulkan_driver: String,
    #[serde(default)]
    pub wgl: Option<WglInfo>,
    #[serde(default)]
    pub vulkan_wrapper: Option<String>,
    #[serde(default)]
    pub wrapper_commit: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct KosmicKrispInfo {
    pub commit: String,
    pub vulkan_driver: String,
    pub icd: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct MetalBackendInfo {
    pub version: String,
    pub dir: String,
    pub dlls: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct MediaInfo {
    #[serde(default)]
    pub gstreamer_version: Option<String>,
    #[serde(default)]
    pub ffmpeg_version: Option<String>,
    #[serde(default = "default_gst_plugin_dir")]
    pub plugin_dir: String,
}

fn default_gst_plugin_dir() -> String {
    "lib/gstreamer-1.0".to_owned()
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct FossilizeInfo {
    pub commit: String,
    #[serde(default = "default_fossilize_layer")]
    pub layer: String,
    #[serde(default = "default_fossilize_replayer")]
    pub replayer: String,
}

fn default_fossilize_layer() -> String {
    "lib/libVkLayer_fossilize.so".to_owned()
}

fn default_fossilize_replayer() -> String {
    "bin/fossilize-replay".to_owned()
}

/// Unified `amphora-runtime.json` written by `amphora-engine` at the root of
/// both Android and macOS runtime archives.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeManifest {
    pub target: RuntimeTarget,
    pub name: String,
    pub abi: String,
    #[serde(default)]
    pub min_sdk: Option<u32>,
    #[serde(default)]
    pub min_os: Option<String>,
    pub wine: WineInfo,
    #[serde(default)]
    pub fex: Option<FexInfo>,
    #[serde(default)]
    pub dxvk: Option<D3dInfo>,
    #[serde(default)]
    pub vkd3d: Option<D3dInfo>,
    #[serde(default)]
    pub mesa: Option<MesaInfo>,
    #[serde(default)]
    pub kosmickrisp: Option<KosmicKrispInfo>,
    #[serde(default)]
    pub dxmt: Option<MetalBackendInfo>,
    #[serde(default)]
    pub mullion: Option<MetalBackendInfo>,
    #[serde(default)]
    pub media: Option<MediaInfo>,
    #[serde(default)]
    pub fossilize: Option<FossilizeInfo>,
    pub loader: String,
    pub server: String,
    pub library_path: Vec<String>,
    /// Regular payload files in the archive, excluding `amphora-runtime.json`.
    pub files: u64,
    /// Regular payload bytes in the archive, excluding `amphora-runtime.json`.
    pub bytes: u64,
}

/// Parses `amphora-runtime.json` from a JSON string.
pub(crate) fn parse_runtime_manifest(json: &str) -> Result<RuntimeManifest, String> {
    serde_json::from_str(json).map_err(|e| format!("invalid {RUNTIME_MANIFEST_FILE_NAME}: {e}"))
}

const MAX_RUNTIME_MANIFEST_BYTES: u64 = 1 << 20;

/// Reads and parses `<dir>/amphora-runtime.json` (bounded to 1 MiB, real file only).
pub(crate) fn read_runtime_manifest(dir: &Path) -> Result<RuntimeManifest, String> {
    let path = dir.join(RUNTIME_MANIFEST_FILE_NAME);
    let meta = fs::symlink_metadata(&path).map_err(|_| format!("archive has no {RUNTIME_MANIFEST_FILE_NAME}"))?;
    if !meta.file_type().is_file() {
        return Err(format!("archive {RUNTIME_MANIFEST_FILE_NAME} is not a regular file"));
    }
    if meta.len() > MAX_RUNTIME_MANIFEST_BYTES {
        return Err(format!("archive {RUNTIME_MANIFEST_FILE_NAME} exceeds size limit"));
    }
    let text = fs::read_to_string(&path).map_err(|e| format!("cannot read {RUNTIME_MANIFEST_FILE_NAME}: {e}"))?;
    parse_runtime_manifest(&text)
}

/// Validates that `manifest` matches `expected_target` and `artifact`, and that
/// every embedded relative path is strictly contained within the runtime root.
pub(crate) fn validate_runtime_manifest(
    manifest: &RuntimeManifest,
    expected_target: RuntimeTarget,
    artifact: &RuntimeArtifact,
) -> Result<(), String> {
    if manifest.target != expected_target {
        return Err(format!(
            "manifest target {} does not match expected {}",
            manifest.target.slug(),
            expected_target.slug()
        ));
    }
    if manifest.name != artifact.name {
        return Err(format!("manifest name {} does not match the recipe", manifest.name));
    }
    if manifest.files != artifact.files {
        return Err(format!("manifest file count {} does not match the recipe", manifest.files));
    }
    if manifest.bytes != artifact.bytes {
        return Err(format!("manifest size {} does not match the recipe", manifest.bytes));
    }
    if manifest.abi != expected_target.expected_abi() {
        return Err(format!("manifest abi {} does not match the recipe", manifest.abi));
    }
    match expected_target {
        RuntimeTarget::AndroidArm64Bionic => {
            if manifest.min_sdk.is_none_or(|v| v == 0) {
                return Err("manifest minSdk is missing or invalid".to_owned());
            }
        }
        RuntimeTarget::MacosArm64Darwin => {
            if manifest.min_os.as_deref().is_none_or(|s| s.trim().is_empty()) {
                return Err("manifest minOs is missing or blank".to_owned());
            }
        }
    }

    let mut rel_paths: Vec<&str> = Vec::with_capacity(16);
    rel_paths.push(&manifest.loader);
    rel_paths.push(&manifest.server);
    for p in &manifest.library_path {
        rel_paths.push(p);
    }
    if let Some(fex) = &manifest.fex
        && let Some(dir) = &fex.config_dir
    {
        rel_paths.push(dir);
    }
    if let Some(dxvk) = &manifest.dxvk {
        rel_paths.push(&dxvk.dir);
    }
    if let Some(vkd3d) = &manifest.vkd3d {
        rel_paths.push(&vkd3d.dir);
    }
    if let Some(mesa) = &manifest.mesa {
        rel_paths.push(&mesa.vulkan_driver);
        if let Some(w) = &mesa.vulkan_wrapper {
            rel_paths.push(w);
        }
        if let Some(wgl) = &mesa.wgl {
            rel_paths.push(&wgl.dir);
        }
    }
    if let Some(kk) = &manifest.kosmickrisp {
        rel_paths.push(&kk.vulkan_driver);
        rel_paths.push(&kk.icd);
    }
    if let Some(dxmt) = &manifest.dxmt {
        rel_paths.push(&dxmt.dir);
    }
    if let Some(mullion) = &manifest.mullion {
        rel_paths.push(&mullion.dir);
    }
    if let Some(media) = &manifest.media {
        rel_paths.push(&media.plugin_dir);
    }
    if let Some(foz) = &manifest.fossilize {
        rel_paths.push(&foz.layer);
        rel_paths.push(&foz.replayer);
    }

    for p in rel_paths {
        normalize_rel_path(p.as_bytes(), false).map_err(|_| format!("manifest path {p} does not match the recipe"))?;
    }
    Ok(())
}

/// Checks that `rel` exists under `root` as a regular file (or on symlink-enabled
/// targets, via symlinks resolving strictly inside `root` to an existing regular file).
/// Unconditionally canonicalizes to catch intermediate symlink directory escapes.
pub(crate) fn verify_runtime_entry_exists(root: &Path, rel: &str, allow_symlinks: bool) -> bool {
    let candidate = root.join(rel);
    if !allow_symlinks {
        let mut cur = root.to_path_buf();
        for part in rel.split('/') {
            cur.push(part);
            let Ok(m) = fs::symlink_metadata(&cur) else {
                return false;
            };
            if m.file_type().is_symlink() {
                return false;
            }
        }
    }
    let Ok(canon_root) = fs::canonicalize(root) else {
        return false;
    };
    let Ok(canon_target) = fs::canonicalize(&candidate) else {
        return false;
    };
    canon_target.starts_with(&canon_root) && canon_target.is_file()
}
