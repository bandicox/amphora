//! Unified cross-platform `recipe.json` schema and parser (D19–D21).
//!
//! Single source of truth consumed by both Android (`:sdk`) and macOS
//! (`AmphoraKit` / `amphora-cli`). Replaces duplicated Kotlin / Swift parsers.

use serde::{Deserialize, Serialize};

use crate::crypto::is_valid_sha256_hex;
use crate::fixes::model::GameFix;
use crate::runtime::manifest::{AddonArtifact, RuntimeArtifact, RuntimeTarget};

/// Parts of the runtime stack a recipe can provide across Android & macOS.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Serialize, Deserialize, uniffi::Enum)]
pub enum Component {
    #[serde(rename = "wine")]
    Wine,
    #[serde(rename = "fex")]
    Fex,
    #[serde(rename = "dxvk")]
    Dxvk,
    #[serde(rename = "vkd3d")]
    Vkd3d,
    #[serde(rename = "mesa")]
    Mesa,
    #[serde(rename = "opengl")]
    OpenGl,
    #[serde(rename = "audio")]
    Audio,
    #[serde(rename = "media")]
    Media,
    #[serde(rename = "kosmickrisp")]
    KosmicKrisp,
    #[serde(rename = "dxmt")]
    Dxmt,
    #[serde(rename = "mullion")]
    Mullion,
}

impl Component {
    pub fn slug(self) -> &'static str {
        match self {
            Self::Wine => "wine",
            Self::Fex => "fex",
            Self::Dxvk => "dxvk",
            Self::Vkd3d => "vkd3d",
            Self::Mesa => "mesa",
            Self::OpenGl => "opengl",
            Self::Audio => "audio",
            Self::Media => "media",
            Self::KosmicKrisp => "kosmickrisp",
            Self::Dxmt => "dxmt",
            Self::Mullion => "mullion",
        }
    }

    pub fn from_slug(slug: &str) -> Option<Self> {
        match slug {
            "wine" => Some(Self::Wine),
            "fex" => Some(Self::Fex),
            "dxvk" => Some(Self::Dxvk),
            "vkd3d" => Some(Self::Vkd3d),
            "mesa" => Some(Self::Mesa),
            "opengl" => Some(Self::OpenGl),
            "audio" => Some(Self::Audio),
            "media" => Some(Self::Media),
            "kosmickrisp" => Some(Self::KosmicKrisp),
            "dxmt" => Some(Self::Dxmt),
            "mullion" => Some(Self::Mullion),
            _ => None,
        }
    }
}

#[uniffi::export]
pub fn component_slug(component: Component) -> String {
    component.slug().to_owned()
}

#[uniffi::export]
pub fn component_from_slug(slug: String) -> Option<Component> {
    Component::from_slug(slug.trim())
}

/// The single pinned combination of runtime, components, add-ons, and bundled
/// per-game fixes shipped with a host app (`recipe.json`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Recipe {
    pub target: RuntimeTarget,
    pub id: String,
    #[serde(default)]
    pub channel_seq: u32,
    #[serde(default)]
    pub fixes_seq: u32,
    #[serde(default)]
    pub shader_cache_url: Option<String>,
    pub runtime: RuntimeArtifact,
    #[serde(default)]
    pub mono: Option<AddonArtifact>,
    pub components: Vec<Component>,
    #[serde(default)]
    pub fixes: Vec<GameFix>,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum RecipeError {
    #[error("invalid recipe JSON: {detail}")]
    InvalidJson { detail: String },
    #[error("invalid recipe field '{field}': {detail}")]
    InvalidField { field: String, detail: String },
    #[error("recipe target '{actual}' does not match host target '{expected}'")]
    TargetMismatch { expected: String, actual: String },
}

/// Parses and validates a unified `recipe.json` document.
#[uniffi::export]
pub fn parse_recipe_json(json: String) -> Result<Recipe, RecipeError> {
    let recipe: Recipe = serde_json::from_str(&json).map_err(|e| RecipeError::InvalidJson { detail: e.to_string() })?;
    validate_recipe(&recipe)?;
    Ok(recipe)
}

/// Parses and validates `recipe.json`, enforcing `recipe.target == expected_target`.
#[uniffi::export]
pub fn parse_recipe_json_for_target(json: String, expected_target: RuntimeTarget) -> Result<Recipe, RecipeError> {
    let recipe = parse_recipe_json(json)?;
    if recipe.target != expected_target {
        return Err(RecipeError::TargetMismatch {
            expected: expected_target.slug().to_owned(),
            actual: recipe.target.slug().to_owned(),
        });
    }
    Ok(recipe)
}

/// Encodes a `Recipe` back to canonical JSON (sorted map keys within fixes).
#[uniffi::export]
pub fn serialize_recipe_json(recipe: Recipe) -> Result<String, RecipeError> {
    validate_recipe(&recipe)?;
    serde_json::to_string_pretty(&recipe).map_err(|e| RecipeError::InvalidJson { detail: e.to_string() })
}

fn is_safe_artifact_name(name: &str) -> bool {
    let trimmed = name.trim();
    !trimmed.is_empty()
        && trimmed == name
        && trimmed != "."
        && trimmed != ".."
        && !trimmed.contains(['/', '\\', '\0'])
        && !trimmed.contains("..")
}

fn is_allowed_artifact_url(url: &str) -> bool {
    let u = url.trim();
    u.starts_with("https://")
        || u.starts_with("http://127.0.0.1:")
        || u.starts_with("http://localhost:")
        || u.starts_with("http://[::1]:")
}

fn validate_recipe(recipe: &Recipe) -> Result<(), RecipeError> {
    if recipe.id.trim().is_empty() {
        return Err(RecipeError::InvalidField { field: "id".to_owned(), detail: "must not be blank".to_owned() });
    }
    if !recipe.components.contains(&Component::Wine) {
        return Err(RecipeError::InvalidField {
            field: "components".to_owned(),
            detail: "must include 'wine'".to_owned(),
        });
    }
    if !is_safe_artifact_name(&recipe.runtime.name) {
        return Err(RecipeError::InvalidField {
            field: "runtime.name".to_owned(),
            detail: "must be a non-empty single path segment".to_owned(),
        });
    }
    let expected_suffix = format!("/{}", recipe.runtime.archive_name());
    if !is_allowed_artifact_url(&recipe.runtime.url) || !recipe.runtime.url.ends_with(&expected_suffix) {
        return Err(RecipeError::InvalidField {
            field: "runtime.url".to_owned(),
            detail: format!("must be https:// (or loopback) ending with '{expected_suffix}'"),
        });
    }
    if !is_valid_sha256_hex(&recipe.runtime.sha256) {
        return Err(RecipeError::InvalidField {
            field: "runtime.sha256".to_owned(),
            detail: "must be a 64-char hex SHA-256".to_owned(),
        });
    }
    if recipe.runtime.size == 0 || recipe.runtime.files == 0 || recipe.runtime.bytes == 0 {
        return Err(RecipeError::InvalidField {
            field: "runtime".to_owned(),
            detail: "size, files, and bytes must be positive".to_owned(),
        });
    }
    if let Some(mono) = &recipe.mono {
        if !is_safe_artifact_name(&mono.name) || mono.version.trim().is_empty() {
            return Err(RecipeError::InvalidField {
                field: "mono".to_owned(),
                detail: "name must be a safe segment and version must not be blank".to_owned(),
            });
        }
        if !is_allowed_artifact_url(&mono.url) {
            return Err(RecipeError::InvalidField {
                field: "mono.url".to_owned(),
                detail: "must be https:// (or loopback)".to_owned(),
            });
        }
        if !is_valid_sha256_hex(&mono.sha256) {
            return Err(RecipeError::InvalidField {
                field: "mono.sha256".to_owned(),
                detail: "must be a 64-char hex SHA-256".to_owned(),
            });
        }
        if mono.size == 0 || mono.files == 0 || mono.bytes == 0 {
            return Err(RecipeError::InvalidField {
                field: "mono".to_owned(),
                detail: "size, files, and bytes must be positive".to_owned(),
            });
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const SHA_A: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    const SHA_B: &str = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    #[test]
    fn parses_android_and_macos_recipes_and_rejects_invalid_fields() {
        let android_json = format!(
            r#"{{
            "target": "android-arm64-bionic",
            "id": "2026.12-m3.38",
            "channelSeq": 38,
            "fixesSeq": 3,
            "shaderCacheUrl": "https://cache.amphora.build",
            "runtime": {{
                "name": "amphora-wine-test",
                "url": "https://example.invalid/amphora-wine-test.tar.xz",
                "sha256": "{SHA_A}",
                "size": 10,
                "files": 2,
                "bytes": 30
            }},
            "components": ["wine", "fex", "dxvk", "vkd3d", "mesa", "opengl", "audio", "media"],
            "fixes": [
                {{
                    "match": {{ "exeName": "Game.exe" }},
                    "values": {{ "display.resolution": "1920x1080", "fex.tso": "off" }},
                    "reason": "needs 1080p",
                    "source": "test"
                }}
            ]
        }}"#
        );
        let parsed = parse_recipe_json_for_target(android_json.clone(), RuntimeTarget::AndroidArm64Bionic).unwrap();
        assert_eq!(parsed.target, RuntimeTarget::AndroidArm64Bionic);
        assert_eq!(parsed.channel_seq, 38);
        assert_eq!(parsed.fixes_seq, 3);
        assert_eq!(parsed.components.len(), 8);
        assert_eq!(parsed.fixes.len(), 1);
        assert!(matches!(
            parse_recipe_json_for_target(android_json, RuntimeTarget::MacosArm64Darwin),
            Err(RecipeError::TargetMismatch { .. })
        ));

        let macos_json = format!(
            r#"{{
            "target": "macos-arm64-darwin",
            "id": "2026.12-mac.1",
            "channelSeq": 1,
            "runtime": {{
                "name": "amphora-macos-test",
                "url": "https://example.invalid/amphora-macos-test.tar.xz",
                "sha256": "{SHA_B}",
                "size": 20,
                "files": 5,
                "bytes": 100
            }},
            "components": ["wine", "fex", "kosmickrisp", "dxmt", "mullion", "dxvk", "vkd3d"]
        }}"#
        );
        let mac = parse_recipe_json_for_target(macos_json, RuntimeTarget::MacosArm64Darwin).unwrap();
        assert_eq!(mac.target, RuntimeTarget::MacosArm64Darwin);
        assert!(mac.components.contains(&Component::KosmicKrisp));
        assert!(mac.components.contains(&Component::Dxmt));
        assert!(mac.components.contains(&Component::Mullion));

        // Reject missing target, unknown top-level key, cleartext http://, bad sha256, path traversal name, missing wine
        for bad in [
            format!(r#"{{"id":"x","runtime":{{"name":"n","url":"https://e/n.tar.xz","sha256":"{SHA_A}","size":1,"files":1,"bytes":1}},"components":["wine"]}}"#),
            format!(r#"{{"target":"android-arm64-bionic","id":"x","fixs":[],"runtime":{{"name":"n","url":"https://e/n.tar.xz","sha256":"{SHA_A}","size":1,"files":1,"bytes":1}},"components":["wine"]}}"#),
            format!(r#"{{"target":"android-arm64-bionic","id":"x","runtime":{{"name":"n","url":"http://evil.invalid/n.tar.xz","sha256":"{SHA_A}","size":1,"files":1,"bytes":1}},"components":["wine"]}}"#),
            r#"{"target":"android-arm64-bionic","id":"x","runtime":{"name":"n","url":"https://e/n.tar.xz","sha256":"zz","size":1,"files":1,"bytes":1},"components":["wine"]}"#.to_owned(),
            format!(r#"{{"target":"android-arm64-bionic","id":"x","runtime":{{"name":"../../n","url":"https://e/../../n.tar.xz","sha256":"{SHA_A}","size":1,"files":1,"bytes":1}},"components":["wine"]}}"#),
            format!(r#"{{"target":"android-arm64-bionic","id":"x","runtime":{{"name":"n","url":"https://e/n.tar.xz","sha256":"{SHA_A}","size":1,"files":1,"bytes":1}},"components":[]}}"#),
        ] {
            assert!(parse_recipe_json(bad.clone()).is_err(), "expected rejection for {bad}");
        }
    }

    #[test]
    fn serialize_recipe_json_is_deterministic_across_runs() {
        let recipe = parse_recipe_json(format!(
            r#"{{
                "target": "android-arm64-bionic",
                "id": "2026.12-m3.38",
                "channelSeq": 38,
                "fixesSeq": 1,
                "runtime": {{ "name": "n", "url": "https://e/n.tar.xz", "sha256": "{SHA_A}", "size": 1, "files": 1, "bytes": 1 }},
                "components": ["wine"],
                "fixes": [{{
                    "match": {{ "steamAppId": 70 }},
                    "values": {{ "wine.args": "-a", "fex.tso": "off", "wine.locale": "ja_JP", "display.dpi": "120" }},
                    "reason": "r",
                    "source": "s"
                }}]
            }}"#
        ))
        .unwrap();
        let first = serialize_recipe_json(recipe.clone()).unwrap();
        for _ in 0..20 {
            assert_eq!(first, serialize_recipe_json(recipe.clone()).unwrap());
        }
    }
}
