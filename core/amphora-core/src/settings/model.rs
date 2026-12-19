//! Cross-platform `SettingsCatalog` data model, error codes, and D15
//! resolution records (D6, D15, D20).

use std::collections::HashMap;

use crate::fixes::model::GameFix;
use crate::recipe::Component;
use crate::runtime::manifest::RuntimeTarget;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum SettingGroup {
    Display,
    Direct3d,
    OpenGl,
    Translation,
    Windows,
    AudioInput,
    Storage,
    Debug,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum SettingLevel {
    Basic,
    Advanced,
    Developer,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum SettingScope {
    Global,
    Game,
    Both,
}

impl SettingScope {
    pub fn allows_global(self) -> bool {
        matches!(self, Self::Global | Self::Both)
    }

    pub fn allows_game(self) -> bool {
        matches!(self, Self::Game | Self::Both)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum TextValidationRule {
    None,
    Resolution,
    GlVersion,
    SteamAppId,
    DllOverrides,
    LaunchArgs,
    EnvLines,
    NoWhitespace,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChoiceOption {
    pub key: String,
    pub label: String,
    pub label_key: Option<String>,
    pub detail: Option<String>,
    pub detail_key: Option<String>,
    pub available: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum SettingValueKind {
    Choice { options: Vec<ChoiceOption> },
    Toggle,
    Text { rule: TextValidationRule, placeholder: String, placeholder_key: String, multiline: bool },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SettingDoc {
    pub title: String,
    pub title_key: Option<String>,
    pub summary: String,
    pub summary_key: String,
    pub rationale: String,
    pub rationale_key: String,
    pub verify: Option<String>,
    pub verify_key: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SettingSpec {
    pub id: String,
    pub group: SettingGroup,
    pub level: SettingLevel,
    pub kind: SettingValueKind,
    pub default_value: String,
    pub scope: SettingScope,
    pub platforms: Vec<RuntimeTarget>,
    pub doc: SettingDoc,
    pub targets: Vec<String>,
    pub target_keys: Vec<Option<String>>,
    pub requires: Option<Component>,
    pub planned: Option<String>,
    pub planned_key: Option<String>,
    pub visible_when_id: Option<String>,
    pub visible_when_value: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum SettingErrorCode {
    UnknownSetting,
    GameOnly,
    GlobalOnly,
    UnsupportedPlatform,
    InvalidOption,
    UnavailableOption,
    InvalidToggle,
    InvalidResolution,
    InvalidGlVersion,
    InvalidSteamAppId,
    InvalidDllOverrides,
    UnbalancedQuotes,
    InvalidEnv,
    ContainsWhitespace,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SettingValidationError {
    pub code: SettingErrorCode,
    pub detail: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
#[allow(clippy::large_enum_variant)]
pub enum ValueSource {
    Default,
    Global,
    Fix { fix: GameFix },
    Game,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum SettingAvailability {
    Available,
    UnsupportedPlatform,
    NeedsComponent { component: Component },
    Planned { note: String },
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ResolvedSetting {
    pub spec_id: String,
    pub value: String,
    pub source: ValueSource,
    pub global_value: Option<String>,
    pub game_value: Option<String>,
    pub fix: Option<GameFix>,
    pub invalid: Vec<ValueSource>,
    pub availability: SettingAvailability,
    pub modified: bool,
    pub fix_overrides_global: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ResolvedSettings {
    pub game_id: Option<String>,
    pub items: Vec<ResolvedSetting>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GameIdentity {
    pub game_id: String,
    pub exe_sha256: String,
    pub exe_name: String,
    pub detected_app_id: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct GameSettingsLayer {
    pub game_id: String,
    pub values: HashMap<String, String>,
    pub fixes: Vec<GameFix>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct ResolutionDimensions {
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct KeyValuePair {
    pub key: String,
    pub value: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SettingsMutationResult {
    pub values: HashMap<String, String>,
    pub applied_count: u32,
    pub error: Option<SettingValidationError>,
}
