//! D15 4-layer settings precedence resolver and atomic mutation planner:
//! `Recipe Default < User Global < Maintained Per-Game Fix < User Per-Game`.

use std::collections::HashMap;

use crate::fixes::model::{GameFix, matching_fixes_slice};
use crate::recipe::Component;
use crate::runtime::manifest::RuntimeTarget;
use crate::settings::catalog::{STEAM_APP_ID, catalog_spec_by_id, default_settings_catalog};
use crate::settings::model::{
    GameIdentity, GameSettingsLayer, ResolvedSetting, ResolvedSettings, SettingAvailability, SettingErrorCode,
    SettingSpec, SettingValidationError, SettingsMutationResult, ValueSource,
};
use crate::settings::validation::{effective_steam_app_id_str, validate_setting_value};

#[uniffi::export]
pub fn setting_availability(
    spec: SettingSpec,
    target: RuntimeTarget,
    components: Vec<Component>,
) -> SettingAvailability {
    setting_availability_ref(&spec, target, &components)
}

pub(crate) fn setting_availability_ref(
    spec: &SettingSpec,
    target: RuntimeTarget,
    components: &[Component],
) -> SettingAvailability {
    if !spec.platforms.is_empty() && !spec.platforms.contains(&target) {
        return SettingAvailability::UnsupportedPlatform;
    }
    if let Some(req) = spec.requires
        && !components.contains(&req)
    {
        return SettingAvailability::NeedsComponent { component: req };
    }
    if let Some(note) = &spec.planned {
        return SettingAvailability::Planned { note: note.clone() };
    }
    SettingAvailability::Available
}

/// Pure D15 resolver over arbitrary `specs` (used both by production hosts and
/// synthetic-spec unit tests).
#[uniffi::export]
pub fn resolve_settings(
    specs: Vec<SettingSpec>,
    target: RuntimeTarget,
    components: Vec<Component>,
    global: HashMap<String, String>,
    game: Option<GameSettingsLayer>,
) -> ResolvedSettings {
    resolve_settings_ref(&specs, target, &components, &global, game.as_ref())
}

/// Convenience wrapper resolving the built-in `default_settings_catalog()`.
#[uniffi::export]
pub fn resolve_catalog_settings(
    target: RuntimeTarget,
    components: Vec<Component>,
    global: HashMap<String, String>,
    game: Option<GameSettingsLayer>,
) -> ResolvedSettings {
    let specs = default_settings_catalog();
    resolve_settings_ref(&specs, target, &components, &global, game.as_ref())
}

pub(crate) fn resolve_settings_ref(
    specs: &[SettingSpec],
    target: RuntimeTarget,
    components: &[Component],
    global: &HashMap<String, String>,
    game: Option<&GameSettingsLayer>,
) -> ResolvedSettings {
    let items = specs.iter().map(|spec| resolve_single(spec, target, components, global, game)).collect();
    ResolvedSettings { game_id: game.map(|g| g.game_id.clone()), items }
}

fn resolve_single(
    spec: &SettingSpec,
    target: RuntimeTarget,
    components: &[Component],
    global: &HashMap<String, String>,
    game: Option<&GameSettingsLayer>,
) -> ResolvedSetting {
    let mut invalid = Vec::new();

    let mut accept = |raw: Option<&String>, source: ValueSource| -> Option<String> {
        let raw = raw?;
        if validate_setting_value(spec, raw).is_some() {
            invalid.push(source);
            return None;
        }
        Some(raw.clone())
    };

    let g = if spec.scope.allows_global() { accept(global.get(&spec.id), ValueSource::Global) } else { None };
    let matching_fix = if let Some(gl) = game
        && spec.scope.allows_game()
    {
        gl.fixes.iter().rev().find(|f| f.values.contains_key(&spec.id)).cloned()
    } else {
        None
    };
    let fix_value =
        matching_fix.as_ref().and_then(|f| accept(f.values.get(&spec.id), ValueSource::Fix { fix: f.clone() }));
    let gv = if let Some(gl) = game
        && spec.scope.allows_game()
    {
        accept(gl.values.get(&spec.id), ValueSource::Game)
    } else {
        None
    };

    let (value, source) = if let Some(v) = &gv {
        (v.clone(), ValueSource::Game)
    } else if let (Some(f), Some(v)) = (&matching_fix, &fix_value) {
        (v.clone(), ValueSource::Fix { fix: f.clone() })
    } else if let Some(v) = &g {
        (v.clone(), ValueSource::Global)
    } else {
        (spec.default_value.clone(), ValueSource::Default)
    };

    let modified = !matches!(source, ValueSource::Default);
    let fix_overrides_global =
        matches!(source, ValueSource::Fix { .. }) && g.as_deref().is_some_and(|gv_ref| gv_ref != value);

    ResolvedSetting {
        spec_id: spec.id.clone(),
        value,
        source,
        global_value: g,
        game_value: gv,
        fix: matching_fix,
        invalid,
        availability: setting_availability_ref(spec, target, components),
        modified,
        fix_overrides_global,
    }
}

/// Computes the next global settings map after setting (or clearing) `id`.
/// Choosing the catalog default removes the key so "modified" stays accurate.
#[uniffi::export]
pub fn plan_set_global(
    target: RuntimeTarget,
    current_global: HashMap<String, String>,
    id: String,
    value: Option<String>,
) -> SettingsMutationResult {
    let Some(spec) = catalog_spec_by_id(&id) else {
        return SettingsMutationResult {
            values: current_global,
            applied_count: 0,
            error: Some(SettingValidationError {
                code: SettingErrorCode::UnknownSetting,
                detail: format!("Unknown setting: {id}"),
            }),
        };
    };
    if !spec.scope.allows_global() {
        return SettingsMutationResult {
            values: current_global,
            applied_count: 0,
            error: Some(SettingValidationError {
                code: SettingErrorCode::GameOnly,
                detail: format!("\"{}\" can only be set per game", spec.doc.title),
            }),
        };
    }
    if !spec.platforms.is_empty() && !spec.platforms.contains(&target) {
        return SettingsMutationResult {
            values: current_global,
            applied_count: 0,
            error: Some(SettingValidationError {
                code: SettingErrorCode::UnsupportedPlatform,
                detail: format!("\"{}\" is not supported on {}", spec.doc.title, target.slug()),
            }),
        };
    }
    if let Some(ref v) = value
        && let Some(err) = validate_setting_value(&spec, v)
    {
        return SettingsMutationResult { values: current_global, applied_count: 0, error: Some(err) };
    }
    let mut next = current_global;
    match value {
        None => {
            next.remove(&id);
        }
        Some(v) if v == spec.default_value => {
            next.remove(&id);
        }
        Some(v) => {
            next.insert(id, v);
        }
    }
    SettingsMutationResult { values: next, applied_count: 1, error: None }
}

/// Computes the next per-game settings map after setting (or clearing) `id`.
/// Evaluates matching fixes using the game's remaining settings (notably
/// `wine.steamAppId`) so choosing the inherited value clears the override.
#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn plan_set_game(
    target: RuntimeTarget,
    components: Vec<Component>,
    current_global: HashMap<String, String>,
    current_game: HashMap<String, String>,
    game: GameIdentity,
    fixes: Vec<GameFix>,
    id: String,
    value: Option<String>,
) -> SettingsMutationResult {
    let Some(spec) = catalog_spec_by_id(&id) else {
        return SettingsMutationResult {
            values: current_game,
            applied_count: 0,
            error: Some(SettingValidationError {
                code: SettingErrorCode::UnknownSetting,
                detail: format!("Unknown setting: {id}"),
            }),
        };
    };
    if !spec.scope.allows_game() {
        return SettingsMutationResult {
            values: current_game,
            applied_count: 0,
            error: Some(SettingValidationError {
                code: SettingErrorCode::GlobalOnly,
                detail: format!("\"{}\" can only be set globally", spec.doc.title),
            }),
        };
    }
    if !spec.platforms.is_empty() && !spec.platforms.contains(&target) {
        return SettingsMutationResult {
            values: current_game,
            applied_count: 0,
            error: Some(SettingValidationError {
                code: SettingErrorCode::UnsupportedPlatform,
                detail: format!("\"{}\" is not supported on {}", spec.doc.title, target.slug()),
            }),
        };
    }
    if let Some(ref v) = value
        && let Some(err) = validate_setting_value(&spec, v)
    {
        return SettingsMutationResult { values: current_game, applied_count: 0, error: Some(err) };
    }

    let mut others = current_game.clone();
    others.remove(&id);
    let app_id =
        effective_steam_app_id_str(others.get(STEAM_APP_ID).map(String::as_str).unwrap_or(""), game.detected_app_id);
    let matched = matching_fixes_slice(&fixes, target, &game.exe_sha256, &game.exe_name, app_id);
    let layer = GameSettingsLayer { game_id: game.game_id, values: others, fixes: matched };
    let inherited = resolve_single(&spec, target, &components, &current_global, Some(&layer)).value;

    let mut next = current_game;
    match value {
        None => {
            next.remove(&id);
        }
        Some(v) if v == inherited => {
            next.remove(&id);
        }
        Some(v) => {
            next.insert(id, v);
        }
    }
    SettingsMutationResult { values: next, applied_count: 1, error: None }
}

/// Atomically replaces all per-game settings for `game` (B1.3 contract):
/// evaluates `wine.steamAppId` FIRST so matching fixes reflect the new AppID
/// before deduplicating remaining entries against inherited values.
#[uniffi::export]
pub fn plan_replace_game(
    target: RuntimeTarget,
    components: Vec<Component>,
    current_global: HashMap<String, String>,
    game: GameIdentity,
    fixes: Vec<GameFix>,
    incoming_values: HashMap<String, String>,
) -> SettingsMutationResult {
    let mut validated: Vec<(SettingSpec, String)> = Vec::new();
    for (id, val) in incoming_values {
        let Some(spec) = catalog_spec_by_id(&id) else {
            continue;
        };
        if !spec.scope.allows_game() {
            continue;
        }
        if !spec.platforms.is_empty() && !spec.platforms.contains(&target) {
            continue;
        }
        if validate_setting_value(&spec, &val).is_some() {
            continue;
        }
        validated.push((spec, val));
    }
    let applied_count = validated.len() as u32;

    let mut next: HashMap<String, String> = HashMap::new();
    if let Some((app_spec, app_val)) = validated.iter().find(|(s, _)| s.id == STEAM_APP_ID) {
        let empty_matched =
            matching_fixes_slice(&fixes, target, &game.exe_sha256, &game.exe_name, game.detected_app_id);
        let empty_layer =
            GameSettingsLayer { game_id: game.game_id.clone(), values: HashMap::new(), fixes: empty_matched };
        let inherited_app = resolve_single(app_spec, target, &components, &current_global, Some(&empty_layer)).value;
        if app_val != &inherited_app {
            next.insert(STEAM_APP_ID.to_owned(), app_val.clone());
        }
    }

    let eff_app_id =
        effective_steam_app_id_str(next.get(STEAM_APP_ID).map(String::as_str).unwrap_or(""), game.detected_app_id);
    let target_matched = matching_fixes_slice(&fixes, target, &game.exe_sha256, &game.exe_name, eff_app_id);
    let target_layer = GameSettingsLayer { game_id: game.game_id, values: next.clone(), fixes: target_matched };

    for (spec, val) in &validated {
        if spec.id == STEAM_APP_ID {
            continue;
        }
        let inherited = resolve_single(spec, target, &components, &current_global, Some(&target_layer)).value;
        if val != &inherited {
            next.insert(spec.id.clone(), val.clone());
        }
    }

    SettingsMutationResult { values: next, applied_count, error: None }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fixes::model::FixMatch;

    #[test]
    fn d15_precedence_and_macos_platform_availability() {
        let components = vec![Component::Wine, Component::Fex, Component::Dxvk, Component::Vkd3d];
        let global = HashMap::from([("fex.tso".to_owned(), "off".to_owned())]);
        let fix = GameFix {
            match_rule: FixMatch { steam_app_id: Some(70), ..Default::default() },
            platforms: vec![],
            values: HashMap::from([("fex.tso".to_owned(), "on".to_owned())]),
            reason: "Needs TSO".to_owned(),
            source: "test".to_owned(),
            registry: vec![],
            ini_patches: vec![],
            exe_rewrite: None,
            addons: vec![],
        };
        let layer = GameSettingsLayer { game_id: "g1".to_owned(), values: HashMap::new(), fixes: vec![fix.clone()] };
        let resolved =
            resolve_catalog_settings(RuntimeTarget::MacosArm64Darwin, components.clone(), global.clone(), Some(layer));
        let tso = resolved.items.iter().find(|i| i.spec_id == "fex.tso").unwrap();
        assert_eq!(tso.value, "on");
        assert_eq!(tso.source, ValueSource::Fix { fix });
        assert!(tso.fix_overrides_global);
        assert_eq!(tso.availability, SettingAvailability::Available);

        // Android-only settings report UnsupportedPlatform on macOS
        let touch = resolved.items.iter().find(|i| i.spec_id == "input.touch").unwrap();
        assert_eq!(touch.availability, SettingAvailability::UnsupportedPlatform);
        let turnip = resolved.items.iter().find(|i| i.spec_id == "debug.turnip").unwrap();
        assert_eq!(turnip.availability, SettingAvailability::UnsupportedPlatform);
    }

    #[test]
    fn plan_replace_game_evaluates_steam_app_id_first() {
        let fix_70 = GameFix {
            match_rule: FixMatch { steam_app_id: Some(70), ..Default::default() },
            platforms: vec![],
            values: HashMap::from([("wine.locale".to_owned(), "ja_JP".to_owned())]),
            reason: "mojibake".to_owned(),
            source: "test".to_owned(),
            registry: vec![],
            ini_patches: vec![],
            exe_rewrite: None,
            addons: vec![],
        };
        // Disabling detected AppID=70 via "none" must keep explicit wine.locale="ja_JP"
        let res = plan_replace_game(
            RuntimeTarget::AndroidArm64Bionic,
            vec![Component::Wine],
            HashMap::new(),
            GameIdentity {
                game_id: "g1".to_owned(),
                exe_sha256: "ff".to_owned(),
                exe_name: "other.exe".to_owned(),
                detected_app_id: Some(70),
            },
            vec![fix_70],
            HashMap::from([
                ("wine.locale".to_owned(), "ja_JP".to_owned()),
                (STEAM_APP_ID.to_owned(), "none".to_owned()),
            ]),
        );
        assert_eq!(res.applied_count, 2);
        assert_eq!(res.values.get(STEAM_APP_ID).map(String::as_str), Some("none"));
        assert_eq!(res.values.get("wine.locale").map(String::as_str), Some("ja_JP"));
    }
}
