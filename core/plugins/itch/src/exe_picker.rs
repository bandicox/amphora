//! Windows executable candidate ranking ported from `amphora-plugin-itch` (`ExePicker`).

use amphora_plugin_proto::{InstalledFile, PluginLaunchTarget};

const IGNORED_PATTERNS: &[&str] = &[
    "unitycrashhandler",
    "crashreportclient",
    "crashpad_handler",
    "unins",
    "uninstall",
    "vcredist",
    "dxsetup",
    "ue4prereq",
    "ueprereq",
    "unrealcefsubprocess",
    "notification_helper",
    "redist",
    "dotnetfx",
];

pub fn pick_launch_targets(game_title: &str, files: &[InstalledFile]) -> Vec<PluginLaunchTarget> {
    let valid: Vec<&InstalledFile> =
        files.iter().filter(|f| f.rel_path.to_ascii_lowercase().ends_with(".exe")).collect();
    if valid.is_empty() {
        return Vec::new();
    }

    let non_helpers: Vec<&InstalledFile> =
        valid.iter().copied().filter(|f| !is_helper(file_name_of(&f.rel_path))).collect();
    let mut ranked = if non_helpers.is_empty() { valid } else { non_helpers };

    let normalized_title = normalize(game_title);
    ranked.sort_by(|a, b| {
        depth_of(&a.rel_path)
            .cmp(&depth_of(&b.rel_path))
            .then_with(|| {
                let sa = title_score(&normalized_title, &normalize(base_name_of(&a.rel_path)));
                let sb = title_score(&normalized_title, &normalize(base_name_of(&b.rel_path)));
                sb.cmp(&sa)
            })
            .then_with(|| b.size_bytes.cmp(&a.size_bytes))
            .then_with(|| a.rel_path.to_ascii_lowercase().cmp(&b.rel_path.to_ascii_lowercase()))
    });

    ranked
        .into_iter()
        .enumerate()
        .map(|(idx, exe)| {
            let working_dir_rel = match exe.rel_path.rfind('/') {
                Some(pos) => exe.rel_path[..pos].to_owned(),
                None => String::new(),
            };
            let label = if idx == 0 && !game_title.trim().is_empty() {
                game_title.trim().to_owned()
            } else {
                base_name_of(&exe.rel_path).to_owned()
            };
            PluginLaunchTarget {
                exe_rel_path: exe.rel_path.clone(),
                working_dir_rel,
                args: Vec::new(),
                label,
                primary: idx == 0,
            }
        })
        .collect()
}

fn is_helper(file_name: &str) -> bool {
    let lower = file_name.to_ascii_lowercase();
    IGNORED_PATTERNS.iter().any(|p| lower.contains(p))
}

fn depth_of(rel_path: &str) -> usize {
    rel_path.bytes().filter(|&b| b == b'/').count()
}

fn file_name_of(rel_path: &str) -> &str {
    rel_path.rsplit('/').next().unwrap_or(rel_path)
}

fn base_name_of(rel_path: &str) -> &str {
    let name = file_name_of(rel_path);
    match name.rsplit_once('.') {
        Some((stem, ext)) if ext.eq_ignore_ascii_case("exe") => stem,
        _ => name,
    }
}

fn normalize(text: &str) -> String {
    text.chars().filter(|c| c.is_alphanumeric()).flat_map(|c| c.to_lowercase()).collect()
}

fn title_score(normalized_title: &str, normalized_base: &str) -> u8 {
    if normalized_title.is_empty() || normalized_base.is_empty() {
        return 0;
    }
    if normalized_base == normalized_title {
        3
    } else if normalized_title.contains(normalized_base) || normalized_base.contains(normalized_title) {
        2
    } else {
        0
    }
}
