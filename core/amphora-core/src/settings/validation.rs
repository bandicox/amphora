//! Pure parsers and validators for all `SettingsCatalog` value types.

use crate::settings::catalog::catalog_spec_by_id;
use crate::settings::model::{
    KeyValuePair, ResolutionDimensions, SettingErrorCode, SettingSpec, SettingValidationError, SettingValueKind,
    TextValidationRule,
};

pub const TOGGLE_ON: &str = "on";
pub const TOGGLE_OFF: &str = "off";

/// Parses `"1280x720"` / `"1920 × 1080"` into bounded, aligned desktop dimensions.
#[uniffi::export]
pub fn parse_resolution(text: String) -> Option<ResolutionDimensions> {
    parse_resolution_str(&text)
}

pub(crate) fn parse_resolution_str(text: &str) -> Option<ResolutionDimensions> {
    let trimmed = text.trim();
    let sep_idx = trimmed.find(['x', 'X', '×'])?;
    let sep_len = trimmed[sep_idx..].chars().next()?.len_utf8();
    let left = trimmed[..sep_idx].trim();
    let right = trimmed[sep_idx + sep_len..].trim();
    if !(3..=4).contains(&left.len()) || !(3..=4).contains(&right.len()) {
        return None;
    }
    if !left.bytes().all(|b| b.is_ascii_digit()) || !right.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let width: u32 = left.parse().ok()?;
    let height: u32 = right.parse().ok()?;
    if (640..=3840).contains(&width)
        && (360..=2160).contains(&height)
        && width.is_multiple_of(8)
        && height.is_multiple_of(2)
    {
        Some(ResolutionDimensions { width, height })
    } else {
        None
    }
}

/// Resolves `"screen"`, `"custom"`, or fixed `WxH` desktop resolution.
#[uniffi::export]
pub fn resolve_resolution(
    choice: String,
    custom: String,
    screen_width: u32,
    screen_height: u32,
) -> ResolutionDimensions {
    if choice == "screen" && screen_width > 0 && screen_height > 0 {
        let long = screen_width.max(screen_height) as f64;
        let short = screen_width.min(screen_height) as f64;
        let width = ((720.0 * long / short / 8.0) as u32) * 8;
        return ResolutionDimensions { width: width.clamp(960, 1920), height: 720 };
    }
    if choice == "custom"
        && let Some(r) = parse_resolution_str(&custom)
    {
        return r;
    }
    parse_resolution_str(&choice).unwrap_or(ResolutionDimensions { width: 1280, height: 720 })
}

/// Parses `"a,b=n,b;c="` into lowercase DLL names (without `.dll`) and modes.
/// Returns `None` when any entry is malformed.
#[uniffi::export]
pub fn parse_dll_overrides(text: String) -> Option<Vec<KeyValuePair>> {
    parse_dll_overrides_str(&text)
}

pub(crate) fn parse_dll_overrides_str(text: &str) -> Option<Vec<KeyValuePair>> {
    let mut out = Vec::new();
    for raw in text.split(';') {
        let entry = raw.trim();
        if entry.is_empty() {
            continue;
        }
        let eq = entry.find('=')?;
        if eq == 0 {
            return None;
        }
        let mode: String = entry[eq + 1..].chars().filter(|&c| c != ' ').collect();
        if !matches!(mode.as_str(), "" | "n" | "b" | "n,b" | "b,n") {
            return None;
        }
        for name_raw in entry[..eq].split(',') {
            let n = name_raw.trim();
            if n.is_empty() || !n.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-' | b'*')) {
                return None;
            }
            let lower = n.to_ascii_lowercase();
            let stripped = lower.strip_suffix(".dll").unwrap_or(&lower).to_owned();
            out.push(KeyValuePair { key: stripped, value: mode.clone() });
        }
    }
    Some(out)
}

/// Splits a launch command line: whitespace separates, single/double quotes group.
/// Returns `None` on unbalanced quotes.
#[uniffi::export]
pub fn split_launch_args(text: String) -> Option<Vec<String>> {
    split_launch_args_str(&text)
}

pub(crate) fn split_launch_args_str(text: &str) -> Option<Vec<String>> {
    let mut out = Vec::new();
    let mut current = String::new();
    let mut quote: Option<char> = None;
    let mut in_token = false;
    for c in text.chars() {
        match quote {
            Some(q) if c == q => quote = None,
            Some(_) => current.push(c),
            None if c == '"' || c == '\'' => {
                quote = Some(c);
                in_token = true;
            }
            None if c.is_whitespace() => {
                if in_token {
                    out.push(std::mem::take(&mut current));
                    in_token = false;
                }
            }
            None => {
                current.push(c);
                in_token = true;
            }
        }
    }
    if quote.is_some() {
        return None;
    }
    if in_token {
        out.push(current);
    }
    Some(out)
}

/// Parses `NAME=value` lines (skipping blank lines and `#` comments).
/// Returns `None` when any non-comment line is malformed.
#[uniffi::export]
pub fn parse_env_lines(text: String) -> Option<Vec<KeyValuePair>> {
    parse_env_lines_str(&text)
}

pub(crate) fn parse_env_lines_str(text: &str) -> Option<Vec<KeyValuePair>> {
    let mut out = Vec::new();
    for raw in text.lines() {
        let line = raw.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let eq = line.find('=')?;
        if eq == 0 {
            return None;
        }
        let name = line[..eq].trim();
        if !is_valid_env_name(name) {
            return None;
        }
        out.push(KeyValuePair { key: name.to_owned(), value: line[eq + 1..].to_owned() });
    }
    Some(out)
}

fn is_valid_env_name(name: &str) -> bool {
    let bytes = name.as_bytes();
    let Some(&first) = bytes.first() else {
        return false;
    };
    if !(first.is_ascii_alphabetic() || first == b'_') {
        return false;
    }
    bytes[1..].iter().all(|&b| b.is_ascii_alphanumeric() || b == b'_')
}

fn is_valid_gl_version(v: &str) -> bool {
    if v.is_empty() {
        return true;
    }
    let bytes = v.as_bytes();
    if bytes.len() < 3 || !bytes[0].is_ascii_digit() || bytes[1] != b'.' || !bytes[2].is_ascii_digit() {
        return false;
    }
    matches!(&v[3..], "" | "COMPAT" | "FC")
}

fn is_valid_steam_app_id(v: &str) -> bool {
    if v.is_empty() || v == "none" {
        return true;
    }
    v.len() <= 10 && v.bytes().all(|b| b.is_ascii_digit()) && v.parse::<u64>().is_ok_and(|n| n > 0)
}

/// Evaluates `wine.steamAppId`: empty → detected, `"none"` → None, positive digits → that id.
#[uniffi::export]
pub fn effective_steam_app_id(setting: String, detected: Option<u64>) -> Option<u64> {
    effective_steam_app_id_str(&setting, detected)
}

pub(crate) fn effective_steam_app_id_str(setting: &str, detected: Option<u64>) -> Option<u64> {
    if setting.is_empty() {
        detected
    } else if setting == "none" {
        None
    } else {
        setting.parse::<u64>().ok().filter(|&n| n > 0)
    }
}

pub(crate) fn validate_setting_value(spec: &SettingSpec, value: &str) -> Option<SettingValidationError> {
    match &spec.kind {
        SettingValueKind::Choice { options } => match options.iter().find(|o| o.key == value) {
            None => Some(SettingValidationError {
                code: SettingErrorCode::InvalidOption,
                detail: format!("Invalid option: {value}"),
            }),
            Some(opt) if !opt.available => Some(SettingValidationError {
                code: SettingErrorCode::UnavailableOption,
                detail: format!("Option not available yet: {value}"),
            }),
            Some(_) => None,
        },
        SettingValueKind::Toggle => {
            if value == TOGGLE_ON || value == TOGGLE_OFF {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::InvalidToggle,
                    detail: "Must be on or off".to_owned(),
                })
            }
        }
        SettingValueKind::Text { rule, .. } => validate_text_rule(*rule, value),
    }
}

pub(crate) fn validate_text_rule(rule: TextValidationRule, value: &str) -> Option<SettingValidationError> {
    match rule {
        TextValidationRule::None => None,
        TextValidationRule::Resolution => {
            if value.is_empty() || parse_resolution_str(value).is_some() {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::InvalidResolution,
                    detail: "Use WxH (e.g. 1280x800); width 640–3840 (multiple of 8), height 360–2160".to_owned(),
                })
            }
        }
        TextValidationRule::GlVersion => {
            if is_valid_gl_version(value) {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::InvalidGlVersion,
                    detail: "Use format like 4.6".to_owned(),
                })
            }
        }
        TextValidationRule::SteamAppId => {
            if is_valid_steam_app_id(value) {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::InvalidSteamAppId,
                    detail: "Enter a positive integer, or none".to_owned(),
                })
            }
        }
        TextValidationRule::DllOverrides => {
            if parse_dll_overrides_str(value).is_some() {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::InvalidDllOverrides,
                    detail: "Use format like d3dx9_43=n,b;xinput1_3=b (modes: n, b, n,b, b,n, or empty)".to_owned(),
                })
            }
        }
        TextValidationRule::LaunchArgs => {
            if split_launch_args_str(value).is_some() {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::UnbalancedQuotes,
                    detail: "Unbalanced quotes".to_owned(),
                })
            }
        }
        TextValidationRule::EnvLines => {
            if parse_env_lines_str(value).is_some() {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::InvalidEnv,
                    detail: "One NAME=value per line; names may contain letters, digits, and underscores".to_owned(),
                })
            }
        }
        TextValidationRule::NoWhitespace => {
            if !value.chars().any(char::is_whitespace) {
                None
            } else {
                Some(SettingValidationError {
                    code: SettingErrorCode::ContainsWhitespace,
                    detail: "Must not contain whitespace".to_owned(),
                })
            }
        }
    }
}

/// Validates a value against a built-in `SettingsCatalog` entry by `id`.
#[uniffi::export]
pub fn validate_catalog_setting(id: String, value: String) -> Option<SettingValidationError> {
    let Some(spec) = catalog_spec_by_id(&id) else {
        return Some(SettingValidationError {
            code: SettingErrorCode::UnknownSetting,
            detail: format!("Unknown setting: {id}"),
        });
    };
    validate_setting_value(&spec, &value)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolution_parsing_and_screen_clamping() {
        assert_eq!(parse_resolution("1280x720".into()), Some(ResolutionDimensions { width: 1280, height: 720 }));
        assert_eq!(parse_resolution(" 1280 X 720 ".into()), Some(ResolutionDimensions { width: 1280, height: 720 }));
        assert_eq!(parse_resolution("1920×1080".into()), Some(ResolutionDimensions { width: 1920, height: 1080 }));
        for bad in ["632x360", "640x358", "3848x2160", "3840x2162", "1284x720", "1280x721", "", "12800x720"] {
            assert_eq!(parse_resolution(bad.into()), None, "{bad}");
        }
        assert_eq!(
            resolve_resolution("screen".into(), "".into(), 2400, 1080),
            ResolutionDimensions { width: 1600, height: 720 }
        );
        assert_eq!(
            resolve_resolution("screen".into(), "".into(), 1080, 2400),
            ResolutionDimensions { width: 1600, height: 720 }
        );
        assert_eq!(
            resolve_resolution("screen".into(), "".into(), 1000, 1000),
            ResolutionDimensions { width: 960, height: 720 }
        );
        assert_eq!(
            resolve_resolution("screen".into(), "".into(), 3200, 1000),
            ResolutionDimensions { width: 1920, height: 720 }
        );
        assert_eq!(
            resolve_resolution("custom".into(), "1000x600".into(), 2400, 1080),
            ResolutionDimensions { width: 1000, height: 600 }
        );
    }

    #[test]
    fn dll_args_and_env_parsing() {
        assert_eq!(
            parse_dll_overrides(" D3DX9_43.DLL = n , b ; ; xinput1_3=b;c=".into()),
            Some(vec![
                KeyValuePair { key: "d3dx9_43".into(), value: "n,b".into() },
                KeyValuePair { key: "xinput1_3".into(), value: "b".into() },
                KeyValuePair { key: "c".into(), value: "".into() },
            ])
        );
        for bad in ["d3d11", "=n", "d3d11=x", "d3d11=nb", "d3d 11=n", "a,,b=n"] {
            assert_eq!(parse_dll_overrides(bad.into()), None, "{bad}");
        }
        assert_eq!(
            split_launch_args(r#"-a "b c" 'd "e"' """#.into()),
            Some(vec!["-a".into(), "b c".into(), r#"d "e""#.into(), "".into()])
        );
        assert_eq!(split_launch_args("\"unterminated".into()), None);
        assert_eq!(
            parse_env_lines("A=1\n\n  # comment\nB=\r\nOPTS=-a -b=c\n".into()),
            Some(vec![
                KeyValuePair { key: "A".into(), value: "1".into() },
                KeyValuePair { key: "B".into(), value: "".into() },
                KeyValuePair { key: "OPTS".into(), value: "-a -b=c".into() },
            ])
        );
        assert_eq!(parse_env_lines("1A=x".into()), None);
        assert_eq!(effective_steam_app_id("".into(), Some(70)), Some(70));
        assert_eq!(effective_steam_app_id("none".into(), Some(70)), None);
        assert_eq!(effective_steam_app_id("440".into(), Some(70)), Some(440));
        assert_eq!(effective_steam_app_id("0".into(), Some(70)), None);
    }
}
