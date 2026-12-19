//! Maintained per-game compatibility fix schema, per-platform filtering,
//! matching, action sanitization, and pure section-aware INI merging.

use std::collections::{BTreeMap, HashMap, HashSet};

use serde::{Deserialize, Serialize, Serializer};

use crate::runtime::manifest::RuntimeTarget;
use crate::settings::catalog::catalog_spec_by_id;
use crate::settings::validation::validate_setting_value;

fn serialize_sorted_map<S>(map: &HashMap<String, String>, serializer: S) -> Result<S::Ok, S::Error>
where
    S: Serializer,
{
    let ordered: BTreeMap<&String, &String> = map.iter().collect();
    ordered.serialize(serializer)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum RegistryHive {
    #[serde(rename = "HKCU")]
    Hkcu,
    #[serde(rename = "HKLM")]
    Hklm,
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct FixMatch {
    #[serde(default)]
    pub exe_sha256: Option<String>,
    #[serde(default)]
    pub exe_name: Option<String>,
    #[serde(default)]
    pub steam_app_id: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct FixRegistryAction {
    pub hive: RegistryHive,
    pub key_path: String,
    #[serde(default)]
    pub value_name: Option<String>,
    #[serde(default)]
    pub string_value: Option<String>,
    #[serde(default)]
    pub dword_value: Option<u32>,
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct FixIniPatch {
    pub path: String,
    pub section: String,
    pub key: String,
    pub value: String,
    #[serde(default = "default_true")]
    pub only_if_missing: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct FixExeRewrite {
    pub from: String,
    pub to: String,
}

/// Maintained per-game compatibility fix (D15 Layer 3).
///
/// `platforms`: empty means the fix applies to all Amphora platforms; when
/// non-empty, only matching `RuntimeTarget`s receive the fix. Setting values
/// are additionally filtered per-target against the platform's `SettingsCatalog`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct GameFix {
    #[serde(rename = "match")]
    pub match_rule: FixMatch,
    #[serde(default)]
    pub platforms: Vec<RuntimeTarget>,
    #[serde(default, serialize_with = "serialize_sorted_map")]
    pub values: HashMap<String, String>,
    pub reason: String,
    pub source: String,
    #[serde(default)]
    pub registry: Vec<FixRegistryAction>,
    #[serde(default)]
    pub ini_patches: Vec<FixIniPatch>,
    #[serde(default)]
    pub exe_rewrite: Option<FixExeRewrite>,
    #[serde(default)]
    pub addons: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct IniMergeResult {
    pub content: String,
    pub changes: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum IniBytesMergeStatus {
    Merged { bytes: Vec<u8>, changes: u32 },
    Unchanged,
    SkippedUnsupportedEncoding,
}

/// Forward-compatible per-entry JSON parser for a single OTA fix object.
///
/// Drops malformed or unknown-only-platform entries instead of rejecting the
/// entire fixes bundle. Unknown platform slugs are never collapsed into "all":
/// if a fix declares non-empty `platforms` and none match a target known to
/// this client, returns `None`.
pub(crate) fn parse_game_fix_value(raw: serde_json::Value) -> Option<GameFix> {
    let obj = raw.as_object()?;
    let match_rule: FixMatch = serde_json::from_value(obj.get("match")?.clone()).ok()?;
    let reason = obj.get("reason")?.as_str()?.trim();
    let source = obj.get("source")?.as_str()?.trim();
    if reason.is_empty() || source.is_empty() {
        return None;
    }

    let platforms = match obj.get("platforms") {
        None => Vec::new(),
        Some(v) => {
            let arr = v.as_array()?;
            if arr.is_empty() {
                Vec::new()
            } else {
                let mut known = Vec::new();
                for item in arr {
                    let slug = item.as_str()?;
                    if let Ok(target) =
                        serde_json::from_value::<RuntimeTarget>(serde_json::Value::String(slug.to_owned()))
                        && !known.contains(&target)
                    {
                        known.push(target);
                    }
                }
                if known.is_empty() {
                    // Explicit non-empty platform list with no targets known to this client -> not for us.
                    return None;
                }
                known
            }
        }
    };

    let values = match obj.get("values") {
        None => HashMap::new(),
        Some(v) => {
            let map = v.as_object()?;
            let mut out = HashMap::new();
            for (k, val) in map {
                if let Some(s) = val.as_str() {
                    out.insert(k.clone(), s.to_owned());
                }
            }
            out
        }
    };

    let registry = match obj.get("registry") {
        None => Vec::new(),
        Some(v) => {
            let arr = v.as_array()?;
            arr.iter().filter_map(|e| serde_json::from_value::<FixRegistryAction>(e.clone()).ok()).collect()
        }
    };

    let ini_patches = match obj.get("iniPatches") {
        None => Vec::new(),
        Some(v) => {
            let arr = v.as_array()?;
            arr.iter().filter_map(|e| serde_json::from_value::<FixIniPatch>(e.clone()).ok()).collect()
        }
    };

    let exe_rewrite = match obj.get("exeRewrite") {
        None => None,
        Some(v) => Some(serde_json::from_value::<FixExeRewrite>(v.clone()).ok()?),
    };

    let addons = match obj.get("addons") {
        None => Vec::new(),
        Some(v) => {
            let arr = v.as_array()?;
            arr.iter().filter_map(|s| s.as_str().map(str::to_owned)).collect()
        }
    };

    Some(GameFix {
        match_rule,
        platforms,
        values,
        reason: reason.to_owned(),
        source: source.to_owned(),
        registry,
        ini_patches,
        exe_rewrite,
        addons,
    })
}

#[uniffi::export]
pub fn fix_has_actions(fix: GameFix) -> bool {
    fix_has_actions_ref(&fix)
}

pub(crate) fn fix_has_actions_ref(fix: &GameFix) -> bool {
    !fix.registry.is_empty() || !fix.ini_patches.is_empty() || fix.exe_rewrite.is_some() || !fix.addons.is_empty()
}

pub(crate) fn fix_applies_to_target(fix: &GameFix, target: RuntimeTarget) -> bool {
    fix.platforms.is_empty() || fix.platforms.contains(&target)
}

#[uniffi::export]
pub fn is_safe_relative_path(raw: String) -> bool {
    is_safe_relative_path_str(&raw)
}

pub(crate) fn is_safe_relative_path_str(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.contains('\0') || trimmed.contains('\n') || trimmed.contains('\r') {
        return false;
    }
    let norm = trimmed.replace('\\', "/");
    if norm.starts_with('/') {
        return false;
    }
    let bytes = norm.as_bytes();
    if bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
        return false;
    }
    norm.split('/').all(|seg| !seg.is_empty() && seg != "." && seg != "..")
}

#[uniffi::export]
pub fn is_valid_scoped_ini_path(scoped_path: String) -> bool {
    is_valid_scoped_ini_path_str(&scoped_path)
}

pub(crate) fn is_valid_scoped_ini_path_str(scoped_path: &str) -> bool {
    let Some((scope, rel)) = scoped_path.split_once(':') else {
        return false;
    };
    if !matches!(scope, "game" | "prefix" | "users") {
        return false;
    }
    is_safe_relative_path_str(rel)
}

fn is_valid_addon_slug(slug: &str) -> bool {
    let b = slug.as_bytes();
    if b.is_empty() || b.len() > 64 {
        return false;
    }
    let first = b[0];
    if !(first.is_ascii_lowercase() || first.is_ascii_digit()) {
        return false;
    }
    b[1..].iter().all(|&c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, b'_' | b'.' | b'-'))
}

#[uniffi::export]
pub fn sanitize_fix_actions(fix: GameFix) -> GameFix {
    sanitize_fix_actions_ref(&fix)
}

pub(crate) fn sanitize_fix_actions_ref(fix: &GameFix) -> GameFix {
    let clean_registry: Vec<FixRegistryAction> = fix
        .registry
        .iter()
        .filter(|e| !e.key_path.trim().is_empty() && !(e.string_value.is_some() && e.dword_value.is_some()))
        .cloned()
        .collect();
    let clean_ini: Vec<FixIniPatch> = fix
        .ini_patches
        .iter()
        .filter(|p| {
            let sec = p.section.trim();
            let key = p.key.trim();
            is_valid_scoped_ini_path_str(&p.path)
                && !sec.is_empty()
                && !sec.contains(['[', ']', '\n', '\r'])
                && !key.is_empty()
                && !key.contains(['=', '\n', '\r'])
                && !key.starts_with([';', '#', '['])
                && !p.value.contains(['\n', '\r'])
        })
        .cloned()
        .collect();
    let clean_rewrite = fix.exe_rewrite.as_ref().and_then(|rw| {
        if is_safe_relative_path_str(&rw.from)
            && is_safe_relative_path_str(&rw.to)
            && !rw.from.eq_ignore_ascii_case(&rw.to)
        {
            Some(rw.clone())
        } else {
            None
        }
    });
    let mut seen_addons = HashSet::new();
    let clean_addons: Vec<String> =
        fix.addons.iter().filter(|s| is_valid_addon_slug(s) && seen_addons.insert((*s).clone())).cloned().collect();

    let mut out = fix.clone();
    out.registry = clean_registry;
    out.ini_patches = clean_ini;
    out.exe_rewrite = clean_rewrite;
    out.addons = clean_addons;
    out
}

/// Filters and sanitizes a fixes list for `target`:
/// 1. Drops fixes whose `platforms` excludes `target`.
/// 2. Drops fixes missing a valid match target or reason.
/// 3. Keeps only per-game `SettingsCatalog` keys supported on `target` whose
///    values pass validation, and sanitizes declarative actions.
/// 4. Drops fixes left with neither values nor actions after filtering.
#[uniffi::export]
pub fn sanitize_fixes_for_target(fixes: Vec<GameFix>, target: RuntimeTarget) -> Vec<GameFix> {
    sanitize_fixes_for_target_slice(&fixes, target)
}

pub(crate) fn sanitize_fixes_for_target_slice(fixes: &[GameFix], target: RuntimeTarget) -> Vec<GameFix> {
    fixes
        .iter()
        .filter_map(|fix| {
            if !fix_applies_to_target(fix, target) {
                return None;
            }
            let m = &fix.match_rule;
            let has_target = m.exe_sha256.as_deref().is_some_and(|s| !s.trim().is_empty())
                || m.exe_name.as_deref().is_some_and(|s| !s.trim().is_empty())
                || m.steam_app_id.is_some_and(|id| id > 0);
            if !has_target || fix.reason.trim().is_empty() {
                return None;
            }
            let valid_values: HashMap<String, String> = fix
                .values
                .iter()
                .filter(|(id, val)| {
                    let Some(spec) = catalog_spec_by_id(id) else {
                        return false;
                    };
                    spec.scope.allows_game()
                        && (spec.platforms.is_empty() || spec.platforms.contains(&target))
                        && validate_setting_value(&spec, val).is_none()
                })
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect();

            let mut cleaned = sanitize_fix_actions_ref(fix);
            cleaned.values = valid_values;
            if cleaned.values.is_empty() && !fix_has_actions_ref(&cleaned) {
                return None;
            }
            Some(cleaned)
        })
        .collect()
}

#[uniffi::export]
pub fn fix_matches_game(
    match_rule: FixMatch,
    exe_sha256: String,
    exe_name: String,
    resolved_app_id: Option<u64>,
) -> bool {
    fix_matches_game_ref(&match_rule, &exe_sha256, &exe_name, resolved_app_id)
}

pub(crate) fn fix_matches_game_ref(
    match_rule: &FixMatch,
    exe_sha256: &str,
    exe_name: &str,
    resolved_app_id: Option<u64>,
) -> bool {
    let has_target = match_rule.exe_sha256.as_deref().is_some_and(|s| !s.trim().is_empty())
        || match_rule.exe_name.as_deref().is_some_and(|s| !s.trim().is_empty())
        || match_rule.steam_app_id.is_some_and(|id| id > 0);
    if !has_target {
        return false;
    }
    let sha_hit = !exe_sha256.is_empty()
        && match_rule.exe_sha256.as_deref().is_some_and(|s| s.trim().eq_ignore_ascii_case(exe_sha256));
    let name_hit =
        !exe_name.is_empty() && match_rule.exe_name.as_deref().is_some_and(|s| s.trim().eq_ignore_ascii_case(exe_name));
    let app_hit = match (match_rule.steam_app_id, resolved_app_id) {
        (Some(a), Some(b)) if a > 0 && b > 0 => a == b,
        _ => false,
    };
    sha_hit || name_hit || app_hit
}

/// Returns all fixes in `fixes` that apply to `target` and match the given game,
/// preserving declaration order.
#[uniffi::export]
pub fn matching_fixes(
    fixes: Vec<GameFix>,
    target: RuntimeTarget,
    exe_sha256: String,
    exe_name: String,
    resolved_app_id: Option<u64>,
) -> Vec<GameFix> {
    matching_fixes_slice(&fixes, target, &exe_sha256, &exe_name, resolved_app_id)
}

pub(crate) fn matching_fixes_slice(
    fixes: &[GameFix],
    target: RuntimeTarget,
    exe_sha256: &str,
    exe_name: &str,
    resolved_app_id: Option<u64>,
) -> Vec<GameFix> {
    fixes
        .iter()
        .filter(|fix| {
            fix_applies_to_target(fix, target)
                && fix_matches_game_ref(&fix.match_rule, exe_sha256, exe_name, resolved_app_id)
        })
        .cloned()
        .collect()
}

/// Pure section-aware INI merger: preserves unrelated lines, comments, leading
/// UTF-8 BOM, and existing CRLF/LF line endings while applying `patches` idempotently.
#[uniffi::export]
pub fn merge_ini_text(original: String, patches: Vec<FixIniPatch>) -> IniMergeResult {
    let (has_bom, body) = match original.strip_prefix('\u{FEFF}') {
        Some(rest) => (true, rest),
        None => (false, original.as_str()),
    };
    let eol = if body.contains("\r\n") { "\r\n" } else { "\n" };
    let mut lines: Vec<String> = if body.is_empty() {
        Vec::new()
    } else {
        let normalized = body.replace("\r\n", "\n");
        let stripped = normalized.strip_suffix('\n').unwrap_or(&normalized);
        stripped.split('\n').map(str::to_owned).collect()
    };
    let mut changes: u32 = 0;

    for patch in &patches {
        let target_section = patch.section.trim();
        let target_key = patch.key.trim();
        if target_section.is_empty()
            || target_section.contains(['[', ']', '\n', '\r'])
            || target_key.is_empty()
            || target_key.contains(['=', '\n', '\r'])
            || target_key.starts_with([';', '#', '['])
            || patch.value.contains(['\n', '\r'])
        {
            continue;
        }
        let mut section_start: Option<usize> = None;
        let mut section_end: usize = lines.len();

        for (i, line) in lines.iter().enumerate() {
            let trimmed = line.trim();
            if trimmed.starts_with('[') && trimmed.ends_with(']') && trimmed.len() > 2 {
                let name = trimmed[1..trimmed.len() - 1].trim();
                if section_start.is_none() {
                    if name.eq_ignore_ascii_case(target_section) {
                        section_start = Some(i);
                    }
                } else {
                    section_end = i;
                    break;
                }
            }
        }

        let Some(sec_start) = section_start else {
            if lines.last().is_some_and(|l| !l.trim().is_empty()) {
                lines.push(String::new());
            }
            lines.push(format!("[{target_section}]"));
            lines.push(format!("{target_key}={}", patch.value));
            changes += 1;
            continue;
        };

        let mut existing_index: Option<usize> = None;
        for (i, line) in lines.iter().enumerate().take(section_end).skip(sec_start + 1) {
            let trimmed = line.trim();
            if trimmed.is_empty() || trimmed.starts_with(';') || trimmed.starts_with('#') {
                continue;
            }
            if let Some((k, _)) = trimmed.split_once('=')
                && !k.is_empty()
                && k.trim().eq_ignore_ascii_case(target_key)
            {
                existing_index = Some(i);
                break;
            }
        }

        if let Some(idx) = existing_index {
            if !patch.only_if_missing {
                let updated_line = format!("{target_key}={}", patch.value);
                if lines[idx] != updated_line {
                    lines[idx] = updated_line;
                    changes += 1;
                }
            }
        } else {
            let mut insert_at = section_end;
            while insert_at > sec_start + 1 && lines[insert_at - 1].trim().is_empty() {
                insert_at -= 1;
            }
            lines.insert(insert_at, format!("{target_key}={}", patch.value));
            changes += 1;
        }
    }

    let mut content = if lines.is_empty() { String::new() } else { format!("{}{eol}", lines.join(eol)) };
    if has_bom && !content.is_empty() {
        content.insert(0, '\u{FEFF}');
    }
    IniMergeResult { content, changes }
}

/// Encoding-safe byte-level INI merger: handles UTF-8 (with or without BOM) and
/// UTF-16 LE/BE with BOM, and refuses to corrupt legacy non-UTF-8 (GBK/Shift-JIS) files.
#[uniffi::export]
pub fn merge_ini_bytes(raw: Vec<u8>, patches: Vec<FixIniPatch>) -> IniBytesMergeStatus {
    if raw.len() >= 2 && raw[0] == 0xFF && raw[1] == 0xFE {
        let payload = &raw[2..];
        if !payload.len().is_multiple_of(2) {
            return IniBytesMergeStatus::SkippedUnsupportedEncoding;
        }
        let units: Vec<u16> = payload.as_chunks::<2>().0.iter().map(|&c| u16::from_le_bytes(c)).collect();
        let Ok(text) = String::from_utf16(&units) else {
            return IniBytesMergeStatus::SkippedUnsupportedEncoding;
        };
        let merged = merge_ini_text(text, patches);
        if merged.changes == 0 {
            return IniBytesMergeStatus::Unchanged;
        }
        let mut out = Vec::with_capacity(2 + merged.content.len() * 2);
        out.extend_from_slice(&[0xFF, 0xFE]);
        for u in merged.content.encode_utf16() {
            out.extend_from_slice(&u.to_le_bytes());
        }
        return IniBytesMergeStatus::Merged { bytes: out, changes: merged.changes };
    }
    if raw.len() >= 2 && raw[0] == 0xFE && raw[1] == 0xFF {
        let payload = &raw[2..];
        if !payload.len().is_multiple_of(2) {
            return IniBytesMergeStatus::SkippedUnsupportedEncoding;
        }
        let units: Vec<u16> = payload.as_chunks::<2>().0.iter().map(|&c| u16::from_be_bytes(c)).collect();
        let Ok(text) = String::from_utf16(&units) else {
            return IniBytesMergeStatus::SkippedUnsupportedEncoding;
        };
        let merged = merge_ini_text(text, patches);
        if merged.changes == 0 {
            return IniBytesMergeStatus::Unchanged;
        }
        let mut out = Vec::with_capacity(2 + merged.content.len() * 2);
        out.extend_from_slice(&[0xFE, 0xFF]);
        for u in merged.content.encode_utf16() {
            out.extend_from_slice(&u.to_be_bytes());
        }
        return IniBytesMergeStatus::Merged { bytes: out, changes: merged.changes };
    }
    if raw.contains(&0) {
        // BOM-less UTF-16 or binary file: valid ASCII-only UTF-16LE contains NUL bytes and would be corrupted by UTF-8 merge.
        return IniBytesMergeStatus::SkippedUnsupportedEncoding;
    }
    let Ok(text) = String::from_utf8(raw) else {
        return IniBytesMergeStatus::SkippedUnsupportedEncoding;
    };
    let merged = merge_ini_text(text, patches);
    if merged.changes == 0 {
        IniBytesMergeStatus::Unchanged
    } else {
        IniBytesMergeStatus::Merged { bytes: merged.content.into_bytes(), changes: merged.changes }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn per_platform_filtering_drops_android_touch_fixes_on_macos() {
        let touch_only = GameFix {
            match_rule: FixMatch { exe_name: Some("RedAlert.exe".to_owned()), ..Default::default() },
            platforms: vec![],
            values: HashMap::from([
                ("input.touch".to_owned(), "rts".to_owned()),
                ("input.kbmPreset".to_owned(), "rts-classic".to_owned()),
            ]),
            reason: "OpenRA touch preset".to_owned(),
            source: "test".to_owned(),
            registry: vec![],
            ini_patches: vec![],
            exe_rewrite: None,
            addons: vec![],
        };
        let mixed = GameFix {
            match_rule: FixMatch { steam_app_id: Some(1366540), ..Default::default() },
            platforms: vec![],
            values: HashMap::from([
                ("input.touch".to_owned(), "rts".to_owned()),
                ("wine.args".to_owned(), "-NoStartup".to_owned()),
            ]),
            reason: "DSP".to_owned(),
            source: "test".to_owned(),
            registry: vec![],
            ini_patches: vec![],
            exe_rewrite: None,
            addons: vec![],
        };
        let explicit_android = GameFix {
            match_rule: FixMatch { steam_app_id: Some(999), ..Default::default() },
            platforms: vec![RuntimeTarget::AndroidArm64Bionic],
            values: HashMap::from([("wine.args".to_owned(), "-mobile".to_owned())]),
            reason: "Android only".to_owned(),
            source: "test".to_owned(),
            registry: vec![],
            ini_patches: vec![],
            exe_rewrite: None,
            addons: vec![],
        };

        let all = vec![touch_only, mixed, explicit_android];
        let android = sanitize_fixes_for_target(all.clone(), RuntimeTarget::AndroidArm64Bionic);
        assert_eq!(android.len(), 3);
        assert_eq!(android[1].values.len(), 2);

        let macos = sanitize_fixes_for_target(all, RuntimeTarget::MacosArm64Darwin);
        assert_eq!(macos.len(), 1);
        assert_eq!(macos[0].match_rule.steam_app_id, Some(1366540));
        assert_eq!(macos[0].values.len(), 1);
        assert_eq!(macos[0].values.get("wine.args").map(String::as_str), Some("-NoStartup"));
    }

    #[test]
    fn ini_merger_preserves_crlf_comments_and_only_if_missing() {
        let orig = "; comment\r\n[Render]\r\nWidth=1280\r\nFullscreen=0\r\n".to_owned();
        let patches = vec![
            FixIniPatch {
                path: "game:Config/game.ini".to_owned(),
                section: "Render".to_owned(),
                key: "Fullscreen".to_owned(),
                value: "1".to_owned(),
                only_if_missing: true,
            },
            FixIniPatch {
                path: "game:Config/game.ini".to_owned(),
                section: "Render".to_owned(),
                key: "VSync".to_owned(),
                value: "0".to_owned(),
                only_if_missing: true,
            },
            FixIniPatch {
                path: "game:Config/game.ini".to_owned(),
                section: "Audio".to_owned(),
                key: "Driver".to_owned(),
                value: "aaudio".to_owned(),
                only_if_missing: true,
            },
        ];
        let res = merge_ini_text(orig, patches);
        assert_eq!(res.changes, 2);
        assert_eq!(
            res.content,
            "; comment\r\n[Render]\r\nWidth=1280\r\nFullscreen=0\r\nVSync=0\r\n\r\n[Audio]\r\nDriver=aaudio\r\n"
        );
    }

    #[test]
    fn ini_merger_handles_bom_utf16_rejects_bad_keys_and_skips_non_utf8() {
        // UTF-8 BOM on line 1 must not hide [Render]
        let bom_ini = "\u{FEFF}[Render]\nWidth=1280\n".to_owned();
        let patch = FixIniPatch {
            path: "game:a.ini".to_owned(),
            section: "Render".to_owned(),
            key: "VSync".to_owned(),
            value: "0".to_owned(),
            only_if_missing: true,
        };
        let merged = merge_ini_text(bom_ini, vec![patch.clone()]);
        assert_eq!(merged.changes, 1);
        assert_eq!(merged.content, "\u{FEFF}[Render]\nWidth=1280\nVSync=0\n");

        // UTF-16 LE with BOM preserved cleanly
        let mut u16_le = vec![0xFF, 0xFE];
        for u in "[Render]\r\nWidth=1280\r\n".encode_utf16() {
            u16_le.extend_from_slice(&u.to_le_bytes());
        }
        match merge_ini_bytes(u16_le, vec![patch.clone()]) {
            IniBytesMergeStatus::Merged { bytes, changes } => {
                assert_eq!(changes, 1);
                assert_eq!(&bytes[..2], &[0xFF, 0xFE]);
                let units: Vec<u16> = bytes[2..].as_chunks::<2>().0.iter().map(|&c| u16::from_le_bytes(c)).collect();
                assert_eq!(String::from_utf16(&units).unwrap(), "[Render]\r\nWidth=1280\r\nVSync=0\r\n");
            }
            other => panic!("expected UTF-16 LE merge, got {other:?}"),
        }

        // Legacy GBK / Shift-JIS bytes and BOM-less UTF-16 (NUL bytes) skipped untouched
        let gbk = vec![0x5B, 0x52, 0x5D, 0x0A, 0xB2, 0xE2, 0xCA, 0xD4, 0x3D, 0x31, 0x0A];
        assert_eq!(merge_ini_bytes(gbk, vec![patch.clone()]), IniBytesMergeStatus::SkippedUnsupportedEncoding);
        let bomless_utf16 = "[Render]\n".encode_utf16().flat_map(|u| u.to_le_bytes()).collect();
        assert_eq!(
            merge_ini_bytes(bomless_utf16, vec![patch.clone()]),
            IniBytesMergeStatus::SkippedUnsupportedEncoding
        );

        // Keys with '=', or starting with ';', '#', '[' rejected by sanitizer & merger
        let bad_fix = GameFix {
            match_rule: FixMatch { steam_app_id: Some(1), ..Default::default() },
            platforms: vec![],
            values: HashMap::new(),
            reason: "r".to_owned(),
            source: "s".to_owned(),
            registry: vec![],
            ini_patches: vec![
                FixIniPatch { key: "A=B".to_owned(), ..patch.clone() },
                FixIniPatch { key: ";comment".to_owned(), ..patch.clone() },
                FixIniPatch { key: "#comment".to_owned(), ..patch.clone() },
                FixIniPatch { key: "[sec]".to_owned(), ..patch.clone() },
                FixIniPatch { section: "Bad[Sec]".to_owned(), ..patch },
            ],
            exe_rewrite: None,
            addons: vec![],
        };
        assert!(sanitize_fix_actions(bad_fix).ini_patches.is_empty());
    }
}
