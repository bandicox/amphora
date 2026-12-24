//! Single declarative cross-platform `SettingsCatalog` (doc 13, D6, D20).
//!
//! All 55 settings live here with exact defaults, options, scopes, platform
//! support (`AndroidArm64Bionic` / `MacosArm64Darwin`), component requirements,
//! `visibleWhen` rules, canonical localization keys, and English fallbacks.

use std::collections::HashMap;
use std::sync::OnceLock;

use crate::recipe::Component;
use crate::runtime::manifest::RuntimeTarget;
use crate::settings::model::{
    ChoiceOption, SettingDoc, SettingGroup, SettingLevel, SettingScope, SettingSpec, SettingValueKind,
    TextValidationRule,
};
use crate::settings::validation::{TOGGLE_OFF, TOGGLE_ON};

pub const RESOLUTION: &str = "display.resolution";
pub const RESOLUTION_CUSTOM: &str = "display.resolution.custom";
pub const SCALE: &str = "display.scale";
pub const HUD: &str = "display.hud";
pub const DPI: &str = "display.dpi";
pub const STEAM_APP_ID: &str = "wine.steamAppId";
pub const WINDOWS_VERSION: &str = "wine.windowsVersion";
pub const CPU_TOPOLOGY: &str = "wine.cpuTopology";
pub const BACKGROUND_PAUSE: &str = "wine.backgroundPause";
pub const ARGS: &str = "wine.args";
pub const ENV: &str = "wine.env";
pub const DLL_OVERRIDES: &str = "wine.dllOverrides";
pub const AUDIO_BUFFER: &str = "audio.buffer";
pub const TOUCH_MODE: &str = "input.touch";
pub const KBM_PRESET: &str = "input.kbmPreset";
pub const GAMEPAD_MODE: &str = "input.gamepadMode";
pub const SHADER_CLOUD: &str = "cache.shaderCloud";
pub const WINE_LOG: &str = "debug.wineLog";
pub const WINE_LOG_CUSTOM: &str = "debug.wineLog.custom";
const VULKAN_DRIVER: &str = "graphics.vulkanDriver";

fn both_platforms() -> Vec<RuntimeTarget> {
    vec![RuntimeTarget::AndroidArm64Bionic, RuntimeTarget::MacosArm64Darwin]
}

fn android_only() -> Vec<RuntimeTarget> {
    vec![RuntimeTarget::AndroidArm64Bionic]
}

fn opt(key: &str, label: &str, label_key: Option<&str>) -> ChoiceOption {
    ChoiceOption {
        key: key.to_owned(),
        label: label.to_owned(),
        label_key: label_key.map(str::to_owned),
        detail: None,
        detail_key: None,
        available: true,
    }
}

fn opt_detail(key: &str, label: &str, label_key: Option<&str>, detail: &str, detail_key: Option<&str>) -> ChoiceOption {
    ChoiceOption {
        key: key.to_owned(),
        label: label.to_owned(),
        label_key: label_key.map(str::to_owned),
        detail: Some(detail.to_owned()),
        detail_key: detail_key.map(str::to_owned),
        available: true,
    }
}

fn opt_unavail(key: &str, label: &str, label_key: Option<&str>) -> ChoiceOption {
    ChoiceOption {
        key: key.to_owned(),
        label: label.to_owned(),
        label_key: label_key.map(str::to_owned),
        detail: None,
        detail_key: None,
        available: false,
    }
}

fn doc(
    title: &str,
    title_key: Option<&str>,
    summary: &str,
    summary_key: &str,
    rationale: &str,
    rationale_key: &str,
    verify: Option<(&str, &str)>,
) -> SettingDoc {
    SettingDoc {
        title: title.to_owned(),
        title_key: title_key.map(str::to_owned),
        summary: summary.to_owned(),
        summary_key: summary_key.to_owned(),
        rationale: rationale.to_owned(),
        rationale_key: rationale_key.to_owned(),
        verify: verify.map(|(v, _)| v.to_owned()),
        verify_key: verify.map(|(_, k)| k.to_owned()),
    }
}

struct CatalogCache {
    specs: Vec<SettingSpec>,
    by_id: HashMap<String, usize>,
}

fn catalog_cache() -> &'static CatalogCache {
    static CACHE: OnceLock<CatalogCache> = OnceLock::new();
    CACHE.get_or_init(|| {
        let mut specs = Vec::with_capacity(55);
        add_display(&mut specs);
        add_direct3d(&mut specs);
        add_opengl(&mut specs);
        add_translation(&mut specs);
        add_windows(&mut specs);
        add_audio_input(&mut specs);
        add_storage(&mut specs);
        add_debug(&mut specs);
        let by_id = specs.iter().enumerate().map(|(i, s)| (s.id.clone(), i)).collect();
        CatalogCache { specs, by_id }
    })
}

/// Returns the complete cross-platform `SettingsCatalog` in canonical display order.
#[uniffi::export]
pub fn default_settings_catalog() -> Vec<SettingSpec> {
    catalog_cache().specs.clone()
}

/// Looks up one setting spec in the built-in catalog by `id`.
#[uniffi::export]
pub fn catalog_spec_by_id(id: &str) -> Option<SettingSpec> {
    let cache = catalog_cache();
    cache.by_id.get(id).map(|&idx| cache.specs[idx].clone())
}

fn add_display(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::Display;
    out.push(SettingSpec {
        id: "display.frameRate".to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("screen", "Follow display", Some("amphora_opt_fps_screen")),
                opt("game", "Follow game", Some("amphora_opt_fps_game")),
                opt("unlimited", "Unlimited", Some("amphora_opt_fps_unlimited")),
                opt("30", "30", None),
                opt("45", "45", None),
                opt("60", "60", None),
                opt("90", "90", None),
                opt("120", "120", None),
            ],
        },
        default_value: "screen".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Frame Rate",
            Some("amphora_set_fps_title"),
            "Maximum frame rate rendered by the game.",
            "amphora_set_fps_summary",
            "SurfaceFlinger latches complete frames only, so tearing never occurs regardless of VSync. \
Following the display avoids rendering unseen frames—saving power, reducing heat, and \
keeping frame pacing steady. \"Unlimited\" is intended for benchmarking only; excess \
frames are dropped.",
            "amphora_set_fps_rationale",
            Some(("FPS readout on the performance HUD.", "amphora_set_fps_verify")),
        ),
        targets: vec![
            "WINE_ANDROID_FRAME_RATE (swapchain present mode & pacing)".to_owned(),
            "DXVK_FRAME_RATE / VKD3D_FRAME_RATE".to_owned(),
            "Per-layer setFrameRate".to_owned(),
        ],
        target_keys: vec![
            Some("amphora_target_fps_swapchain".to_owned()),
            None,
            Some("amphora_target_fps_layer".to_owned()),
        ],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: RESOLUTION.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("1280x720", "1280 × 720", None),
                opt("1600x900", "1600 × 900", None),
                opt("1920x1080", "1920 × 1080", None),
                opt("1920x1200", "1920 × 1200", None),
                opt_detail(
                    "screen",
                    "Match display aspect",
                    Some("amphora_opt_res_screen"),
                    "720p height, width matched to display aspect ratio",
                    Some("amphora_opt_res_screen_detail"),
                ),
                opt("custom", "Custom", Some("amphora_opt_custom")),
            ],
        },
        default_value: "1280x720".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Game Resolution",
            Some("amphora_set_res_title"),
            "Size of the Wine virtual desktop and maximum resolution exposed to games.",
            "amphora_set_res_summary",
            "Performance varies widely across Adreno 7xx and 8xx devices, making 720p a reliable baseline. \
Upscaling is handled by the host compositor at zero GPU cost to the game. \
Raise per game on devices with extra headroom.",
            "amphora_set_res_rationale",
            Some(("In-game resolution list; session menu shows the desktop dimensions.", "amphora_set_res_verify")),
        ),
        targets: vec!["Wine desktop dimensions (display mode list)".to_owned()],
        target_keys: vec![Some("amphora_target_wine_desktop_modes".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: RESOLUTION_CUSTOM.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::Resolution,
            placeholder: "WxH, e.g. 1280x800".to_owned(),
            placeholder_key: "amphora_set_res_custom_placeholder".to_owned(),
            multiline: false,
        },
        default_value: String::new(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Custom Resolution",
            Some("amphora_set_res_custom_title"),
            "Used when Game Resolution is set to Custom, in WxH format.",
            "amphora_set_res_custom_summary",
            "Width must be 640–3840 and a multiple of 8 (to avoid driver alignment issues); height 360–2160.",
            "amphora_set_res_custom_rationale",
            None,
        ),
        targets: vec!["Wine desktop dimensions".to_owned()],
        target_keys: vec![Some("amphora_target_wine_desktop".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: Some(RESOLUTION.to_owned()),
        visible_when_value: Some("custom".to_owned()),
    });
    out.push(SettingSpec {
        id: SCALE.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("fit", "Fit (letterbox)", Some("amphora_opt_scale_fit")),
                opt("stretch", "Stretch", Some("amphora_opt_scale_stretch")),
                opt("integer", "Integer", Some("amphora_opt_scale_integer")),
            ],
        },
        default_value: "fit".to_owned(),
        scope: SettingScope::Both,
        platforms: android_only(),
        doc: doc(
            "Scaling",
            Some("amphora_set_scale_title"),
            "How the game image is fitted to the display.",
            "amphora_set_scale_summary",
            "Fit preserves aspect ratio without distortion. Integer scaling fits the largest whole-number \
multiple (avoiding uneven pixel rows, with wider borders; final filtering is still \
performed by the display compositor). Stretch fills the screen but distorts proportions.",
            "amphora_set_scale_rationale",
            None,
        ),
        targets: vec!["Host surface geometry".to_owned()],
        target_keys: vec![Some("amphora_target_host_geometry".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: HUD.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("off", "Off", Some("amphora_opt_off")),
                opt("mini", "Mini", Some("amphora_opt_hud_mini")),
                opt("fps", "Bar", Some("amphora_opt_hud_fps")),
                opt("detail", "Detailed", Some("amphora_opt_hud_detail")),
            ],
        },
        default_value: "off".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Performance HUD",
            Some("amphora_set_hud_title"),
            "Show frame rate or detailed telemetry overlaid on the game.",
            "amphora_set_hud_summary",
            "Off by default to keep the screen unobstructed. \"FPS\" shows a compact telemetry bar (host \
frame rate on desktop windows plus battery, power, and thermals) and enables DXVK's FPS \
counter on D3D9–11. \"Detailed\" expands to a frametime graph, Wine memory, and full DXVK HUD.",
            "amphora_set_hud_rationale",
            None,
        ),
        targets: vec!["Host HUD overlay".to_owned(), "DXVK_HUD".to_owned()],
        target_keys: vec![Some("amphora_target_host_hud".to_owned()), None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: DPI.to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![opt("96", "100%", None), opt("120", "125%", None), opt("144", "150%", None)],
        },
        default_value: "96".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Windows Scaling (DPI)",
            Some("amphora_set_dpi_title"),
            "Logical screen DPI reported to Windows programs.",
            "amphora_set_dpi_summary",
            "Most games ignore DPI, and values other than 96 break layouts in many older apps. \
Let host scaling handle full-screen magnification.",
            "amphora_set_dpi_rationale",
            Some(("Registry value LogPixels under HKCU\\Control Panel\\Desktop.", "amphora_set_dpi_verify")),
        ),
        targets: vec!["Registry LogPixels (written by driver)".to_owned()],
        target_keys: vec![Some("amphora_target_logpixels".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
}

fn add_direct3d(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::Direct3d;
    out.push(SettingSpec {
        id: VULKAN_DRIVER.to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("panvk", "FristOneRR PanVK", None),
                opt("turnip", "Mesa Turnip", None),
                opt("wrapper", "Vulkan Wrapper", None),
                opt("imported", "Imported driver", None),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: android_only(),
        doc: doc(
            "Vulkan Driver",
            Some("amphora_set_vulkan_driver_title"),
            "Choose the Vulkan HAL used by this game.",
            "amphora_set_vulkan_driver_summary",
            "Auto selects a backend for the detected GPU. Manual choices are for compatibility testing; \
an incompatible driver can cause rendering artifacts, a black screen, or a failed launch. \
The selection is stored per game.",
            "amphora_set_vulkan_driver_rationale",
            Some((
                "Session log: vulkan-driver-load reports the selected backend and whether its library was loaded.",
                "amphora_set_vulkan_driver_verify",
            )),
        ),
        targets: vec!["WINE_ANDROID_VULKAN_HAL".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Mesa),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d.d3d11".to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("dxvk", "DXVK", None),
                opt_detail(
                    "wined3d",
                    "WineD3D",
                    None,
                    "Fallback via OpenGL (Zink)",
                    Some("amphora_opt_wined3d_detail"),
                ),
            ],
        },
        default_value: "dxvk".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "D3D9 / 10 / 11 Backend",
            Some("amphora_set_d3d11_title"),
            "How Direct3D 9–11 calls are translated to Vulkan.",
            "amphora_set_d3d11_summary",
            "Proton's default and fastest path on Vulkan. WineD3D goes through two translation layers \
(OpenGL → Zink) and is kept only as a per-game fallback.",
            "amphora_set_d3d11_rationale",
            Some(("DXVK HUD or the DXVK version line in session logs.", "amphora_set_d3d11_verify")),
        ),
        targets: vec!["DLL overrides: d3d9, d3d10core, d3d11, dxgi".to_owned()],
        target_keys: vec![Some("amphora_target_dll_d3d11".to_owned())],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d.d3d8".to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("dxvk", "DXVK", None),
                opt_detail(
                    "wined3d",
                    "WineD3D",
                    None,
                    "Fallback via OpenGL (Zink)",
                    Some("amphora_opt_wined3d_detail"),
                ),
            ],
        },
        default_value: "dxvk".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "D3D8 Backend",
            Some("amphora_set_d3d8_title"),
            "Implementation used for Direct3D 8.",
            "amphora_set_d3d8_summary",
            "Proton defaults D3D8 to WineD3D, but here WineD3D adds a Zink layer while \
DXVK's native D3D8 path is faster and passes our 64/32-bit Turnip suite.",
            "amphora_set_d3d8_rationale",
            None,
        ),
        targets: vec!["DLL override: d3d8".to_owned()],
        target_keys: vec![Some("amphora_target_dll_d3d8".to_owned())],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d.compilerThreads".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("4", "4 (Balanced)", Some("amphora_opt_compiler_balanced")),
                opt("2", "2 (Low thermal)", Some("amphora_opt_compiler_low")),
                opt("6", "6", None),
                opt("auto", "Auto (DXVK default)", Some("amphora_opt_compiler_unlimited")),
            ],
        },
        default_value: "4".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Shader Compiler Threads",
            Some("amphora_set_compiler_threads_title"),
            "Maximum background threads DXVK uses to compile shaders.",
            "amphora_set_compiler_threads_summary",
            "On 8-core mobile SoCs, DXVK's default spawns 9 compiler threads that saturate all cores, \
throttle thermals, and starve render and audio threads. Capping at 4 cuts CPU contention \
while keeping shader compilation fast.",
            "amphora_set_compiler_threads_rationale",
            Some(("DXVK: Using N compiler threads in session logs.", "amphora_set_compiler_threads_verify")),
        ),
        targets: vec!["DXVK_CONFIG: dxvk.numCompilerThreads".to_owned()],
        target_keys: vec![Some("amphora_target_dxvk_compiler_threads".to_owned())],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d.anisotropy".to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("app", "Application-controlled", Some("amphora_opt_aniso_app")),
                opt("2", "2×", None),
                opt("4", "4×", None),
                opt("8", "8×", None),
                opt("16", "16×", None),
            ],
        },
        default_value: "app".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Anisotropic Filtering",
            Some("amphora_set_aniso_title"),
            "Force a minimum anisotropic texture filtering level.",
            "amphora_set_aniso_summary",
            "Forcing high anisotropy increases memory bandwidth usage on mobile GPUs; \
enable per game when needed.",
            "amphora_set_aniso_rationale",
            None,
        ),
        targets: vec!["DXVK_CONFIG: d3d9.samplerAnisotropy, d3d11.samplerAnisotropy".to_owned()],
        target_keys: vec![Some("amphora_target_dxvk_aniso".to_owned())],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d.maxFrameLatency".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("1", "1", None),
                opt("2", "2", None),
                opt("3", "3", None),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Max Frame Latency",
            Some("amphora_set_mfl_title"),
            "Maximum number of frames the CPU may queue ahead of the GPU.",
            "amphora_set_mfl_summary",
            "Managed automatically by DXVK based on the swapchain. Setting 1 lowers input latency \
but may introduce frame drops.",
            "amphora_set_mfl_rationale",
            None,
        ),
        targets: vec![
            "DXVK_CONFIG: dxgi.maxFrameLatency, d3d9.maxFrameLatency".to_owned(),
            "VKD3D_SWAPCHAIN_LATENCY_FRAMES".to_owned(),
        ],
        target_keys: vec![Some("amphora_target_dxvk_mfl".to_owned()), None],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d.vendor".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("real", "Actual (Qualcomm Adreno)", Some("amphora_opt_vendor_real")),
                opt("amd", "AMD", None),
                opt("nvidia", "NVIDIA", None),
            ],
        },
        default_value: "real".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Reported GPU Vendor",
            Some("amphora_set_vendor_title"),
            "GPU vendor identity exposed to the game.",
            "amphora_set_vendor_summary",
            "Spoofing NVIDIA triggers NVAPI/DLSS code paths and spoofing AMD triggers vendor-specific \
paths. Only spoof per game for titles that reject unknown vendors.",
            "amphora_set_vendor_rationale",
            None,
        ),
        targets: vec!["DXVK_CONFIG: dxgi.customVendorId, d3d9.customVendorId".to_owned()],
        target_keys: vec![Some("amphora_target_dxvk_vendor".to_owned())],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d.vram".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("2", "2 GB", None),
                opt("4", "4 GB", None),
                opt("6", "6 GB", None),
                opt("8", "8 GB", None),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Reported VRAM",
            Some("amphora_set_vram_title"),
            "Video memory capacity exposed to the game.",
            "amphora_set_vram_summary",
            "Turnip reports unified memory with live VK_EXT_memory_budget so Auto adapts safely \
to Android's memory headroom. Set a lower cap per game if a title over-allocates.",
            "amphora_set_vram_rationale",
            None,
        ),
        targets: vec!["DXVK_CONFIG: dxgi.maxDeviceMemory, dxgi.maxSharedMemory".to_owned()],
        target_keys: vec![Some("amphora_target_dxvk_vram".to_owned())],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d12.featureLevel".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("11_0", "11_0", None),
                opt("12_0", "12_0", None),
                opt("12_1", "12_1", None),
                opt("12_2", "12_2", None),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "D3D12 Feature Level",
            Some("amphora_set_d3d12_fl_title"),
            "Direct3D 12 feature level reported by vkd3d-proton.",
            "amphora_set_d3d12_fl_summary",
            "\"Auto\" leaves it unset so vkd3d-proton reports actual hardware capabilities. \
Lower per game only when a title misbehaves at higher levels (same as Proton).",
            "amphora_set_d3d12_fl_rationale",
            None,
        ),
        targets: vec!["VKD3D_FEATURE_LEVEL".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Vkd3d),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    let mut sm_opts = vec![opt("auto", "Auto", Some("amphora_opt_auto"))];
    for i in 0..=9 {
        let k = format!("6_{i}");
        sm_opts.push(opt(&k, &k, None));
    }
    out.push(SettingSpec {
        id: "d3d12.shaderModel".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice { options: sm_opts },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "D3D12 Shader Model",
            Some("amphora_set_d3d12_sm_title"),
            "Maximum Shader Model reported by vkd3d-proton.",
            "amphora_set_d3d12_sm_summary",
            "Determined by vkd3d-proton from driver capabilities; forcing an unsupported model may \
prevent games from starting.",
            "amphora_set_d3d12_sm_rationale",
            None,
        ),
        targets: vec!["VKD3D_SHADER_MODEL".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Vkd3d),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "d3d12.raytracing".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("off", "Off", Some("amphora_opt_off")),
                opt("force", "Force", Some("amphora_opt_force")),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "D3D12 Ray Tracing",
            Some("amphora_set_d3d12_rt_title"),
            "Whether DirectX Raytracing (DXR) is exposed to games.",
            "amphora_set_d3d12_rt_summary",
            "vkd3d-proton checks automatically whether the driver safely supports DXR; \
Force bypasses that safety check.",
            "amphora_set_d3d12_rt_rationale",
            None,
        ),
        targets: vec!["VKD3D_CONFIG (nodxr / dxr)".to_owned()],
        target_keys: vec![Some("amphora_target_vkd3d_dxr".to_owned())],
        requires: Some(Component::Vkd3d),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
}

fn add_opengl(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::OpenGl;
    out.push(SettingSpec {
        id: "gl.implementation".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice { options: vec![opt("zink", "Zink", None)] },
        default_value: "zink".to_owned(),
        scope: SettingScope::Global,
        platforms: android_only(),
        doc: doc(
            "OpenGL Backend",
            Some("amphora_set_gl_impl_title"),
            "How OpenGL runs on the GPU (read-only).",
            "amphora_set_gl_impl_summary",
            "Amphora targets Adreno + Turnip exclusively; Zink on Turnip is the sole \
hardware-accelerated path.",
            "amphora_set_gl_impl_rationale",
            None,
        ),
        targets: vec!["Mesa WGL (opengl32)".to_owned()],
        target_keys: vec![Some("amphora_target_mesa_wgl".to_owned())],
        requires: Some(Component::OpenGl),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "gl.oldExtensions".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Toggle,
        default_value: TOGGLE_OFF.to_owned(),
        scope: SettingScope::Game,
        platforms: android_only(),
        doc: doc(
            "Legacy Extension String",
            Some("amphora_set_gl_old_title"),
            "Truncate the OpenGL extension list to pre-2003 extensions.",
            "amphora_set_gl_old_summary",
            "Enable only for old games that crash on long OpenGL extension strings (Proton's oldglstr).",
            "amphora_set_gl_old_rationale",
            None,
        ),
        targets: vec!["MESA_EXTENSION_MAX_YEAR=2003".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::OpenGl),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "gl.versionOverride".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::GlVersion,
            placeholder: "Auto; or e.g. 4.6".to_owned(),
            placeholder_key: "amphora_set_gl_ver_placeholder".to_owned(),
            multiline: false,
        },
        default_value: String::new(),
        scope: SettingScope::Game,
        platforms: android_only(),
        doc: doc(
            "Reported GL Version",
            Some("amphora_set_gl_ver_title"),
            "Override the OpenGL version reported to the game.",
            "amphora_set_gl_ver_summary",
            "Use only for games with overly strict GL version checks.",
            "amphora_set_gl_ver_rationale",
            None,
        ),
        targets: vec!["MESA_GL_VERSION_OVERRIDE".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::OpenGl),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
}

fn add_translation(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::Translation;
    let fex_toggle =
        |id: &str, key: &str, level: SettingLevel, default: &str, scope: SettingScope, d: SettingDoc| SettingSpec {
            id: id.to_owned(),
            group: g,
            level,
            kind: SettingValueKind::Toggle,
            default_value: default.to_owned(),
            scope,
            platforms: both_platforms(),
            doc: d,
            targets: vec![format!("FEX {key}")],
            target_keys: vec![None],
            requires: Some(Component::Fex),
            planned: None,
            planned_key: None,
            visible_when_id: None,
            visible_when_value: None,
        };
    out.push(fex_toggle(
        "fex.tso",
        "TSOEnabled",
        SettingLevel::Basic,
        TOGGLE_ON,
        SettingScope::Both,
        doc(
            "x86 Memory Ordering (TSO)",
            Some("amphora_set_fex_tso_title"),
            "Emulate x86 Total Store Order memory semantics on ARM.",
            "amphora_set_fex_tso_summary",
            "Matches Valve's default. Disabling improves speed but can cause random crashes or data \
races in multithreaded games; disable only for games verified safe.",
            "amphora_set_fex_tso_rationale",
            None,
        ),
    ));
    out.push(fex_toggle(
        "fex.multiblock",
        "Multiblock",
        SettingLevel::Basic,
        TOGGLE_ON,
        SettingScope::Both,
        doc(
            "Multiblock JIT",
            Some("amphora_set_fex_mb_title"),
            "Translate larger x86 code blocks in a single JIT pass.",
            "amphora_set_fex_mb_summary",
            "Matches Valve's default for higher throughput; disable per game if it causes stutters \
or glitches.",
            "amphora_set_fex_mb_rationale",
            None,
        ),
    ));
    out.push(fex_toggle(
        "fex.x87ReducedPrecision",
        "X87ReducedPrecision",
        SettingLevel::Advanced,
        TOGGLE_ON,
        SettingScope::Game,
        doc(
            "x87 Reduced Precision",
            Some("amphora_set_fex_x87_title"),
            "Evaluate 80-bit x87 floating-point operations in 64-bit precision.",
            "amphora_set_fex_x87_summary",
            "Matches Valve's default and is significantly faster. Installers (setup* / unins* / \
Inno *.tmp) automatically disable it via FEX AppOverrides; disable manually per game \
for apps needing exact 80-bit x87.",
            "amphora_set_fex_x87_rationale",
            None,
        ),
    ));
    for (id, key, default) in [
        ("fex.vectorTSOEnabled", "VectorTSOEnabled", TOGGLE_OFF),
        ("fex.memcpySetTSOEnabled", "MemcpySetTSOEnabled", TOGGLE_OFF),
        ("fex.halfBarrierTSOEnabled", "HalfBarrierTSOEnabled", TOGGLE_ON),
    ] {
        out.push(fex_toggle(
            id,
            key,
            SettingLevel::Developer,
            default,
            SettingScope::Game,
            doc(
                key,
                None,
                "Fine-grained TSO toggle for diagnostics only.",
                "amphora_set_fex_tso_sub_summary",
                "Matches Valve's global default.",
                "amphora_set_fex_tso_sub_rationale",
                None,
            ),
        ));
    }
}

fn add_windows(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::Windows;
    out.push(SettingSpec {
        id: STEAM_APP_ID.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::SteamAppId,
            placeholder: "Auto (steam_appid.txt)".to_owned(),
            placeholder_key: "amphora_set_appid_placeholder".to_owned(),
            multiline: false,
        },
        default_value: String::new(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Game Identity (Steam AppID)",
            Some("amphora_set_appid_title"),
            "Identifies the game for Wine, DXVK, and vkd3d-proton. Leave empty for auto-detection, \
or enter \"none\" to unset.",
            "amphora_set_appid_summary",
            "Enables SteamGameId-keyed workarounds in Wine/DXVK/vkd3d-proton and Amphora's built-in \
per-game fixes. Automatically detected when steam_appid.txt exists in the game folder.",
            "amphora_set_appid_rationale",
            Some(("SteamGameId in the Effective Config panel.", "amphora_set_appid_verify")),
        ),
        targets: vec!["SteamGameId".to_owned(), "SteamAppId".to_owned()],
        target_keys: vec![None, None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: WINDOWS_VERSION.to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("win10", "Windows 10", None),
                opt("win7", "Windows 7", None),
                opt("winxp", "Windows XP", None),
            ],
        },
        default_value: "win10".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Windows Version",
            Some("amphora_set_winver_title"),
            "Windows version reported to the program.",
            "amphora_set_winver_summary",
            "Matches Proton's default; older titles occasionally require XP or 7.",
            "amphora_set_winver_rationale",
            None,
        ),
        targets: vec!["Prefix registry".to_owned()],
        target_keys: vec![Some("amphora_target_prefix_reg".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "wine.locale".to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("ja_JP", "Japanese", Some("amphora_opt_locale_ja")),
                opt("zh_CN", "Simplified Chinese", Some("amphora_opt_locale_zh_cn")),
                opt("zh_TW", "Traditional Chinese", Some("amphora_opt_locale_zh_tw")),
                opt("en_US", "English", Some("amphora_opt_locale_en")),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Windows Locale",
            Some("amphora_set_locale_title"),
            "Sets the ANSI codepage and font fallback for legacy Windows games.",
            "amphora_set_locale_summary",
            "Fixes garbled text (mojibake) in older Japanese and Chinese games. Auto follows the \
system language and falls back to English. Wine's ntdll derives the codepage and \
region from LC_ALL and updates registry font links automatically.",
            "amphora_set_locale_rationale",
            None,
        ),
        targets: vec!["LC_ALL".to_owned(), "LANG".to_owned()],
        target_keys: vec![None, None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "wine.sync".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![opt("auto", "Auto", Some("amphora_opt_auto")), opt("wineserver", "wineserver", None)],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Sync Primitive",
            Some("amphora_set_sync_title"),
            "Backend implementing Windows thread synchronization primitives.",
            "amphora_set_sync_summary",
            "Auto enables Android fsync (native Proton 11 fsync + memfd_create + lock-free bitmap \
multi-wait table bypassing seccomp-blocked futex_waitv, with zero cross-process \
mutexes or eventfd overhead). Switch to wineserver to fall back to server-side sync \
when diagnosing synchronization bugs.",
            "amphora_set_sync_rationale",
            None,
        ),
        targets: vec!["WINEFSYNC".to_owned(), "PROTON_NO_FSYNC".to_owned()],
        target_keys: vec![None, None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "wine.largeAddressAware".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("force", "Force on", Some("amphora_opt_force_on")),
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("off", "Off", Some("amphora_opt_off")),
            ],
        },
        default_value: "force".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Large Address Aware",
            Some("amphora_set_laa_title"),
            "Allow 32-bit executables to access a 4 GB address space.",
            "amphora_set_laa_summary",
            "Matches Valve Proton's default (forcelgadd) to prevent 2 GB address-space crashes \
in 32-bit games. Switch to Off only for legacy titles incompatible with >2 GB \
pointers (Proton's noforcelgadd).",
            "amphora_set_laa_rationale",
            None,
        ),
        targets: vec!["WINE_LARGE_ADDRESS_AWARE".to_owned()],
        target_keys: vec![None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    for (id, title, title_key, rationale, rationale_key, var) in [
        (
            "wine.heapDelayFree",
            "Heap: Delay Free",
            "amphora_set_heap_delay_title",
            "Enable only for games with memory-management bugs (Proton's heapdelayfree).",
            "amphora_set_heap_delay_rationale",
            "WINE_HEAP_DELAY_FREE",
        ),
        (
            "wine.heapZeroMemory",
            "Heap: Zero Memory",
            "amphora_set_heap_zero_title",
            "Enable only for games with memory-management bugs (Proton's heapzeromemory).",
            "amphora_set_heap_zero_rationale",
            "WINE_HEAP_ZERO_MEMORY",
        ),
        (
            "wine.heapTopDown",
            "Heap: Top-Down",
            "amphora_set_heap_top_title",
            "Enable only for games with memory-management bugs (Proton's heaptopdown).",
            "amphora_set_heap_top_rationale",
            "WINE_HEAP_TOP_DOWN",
        ),
    ] {
        out.push(SettingSpec {
            id: id.to_owned(),
            group: g,
            level: SettingLevel::Advanced,
            kind: SettingValueKind::Toggle,
            default_value: TOGGLE_OFF.to_owned(),
            scope: SettingScope::Game,
            platforms: both_platforms(),
            doc: doc(
                title,
                Some(title_key),
                "Heap debugging toggle.",
                "amphora_set_heap_summary",
                rationale,
                rationale_key,
                None,
            ),
            targets: vec![var.to_owned()],
            target_keys: vec![None],
            requires: None,
            planned: None,
            planned_key: None,
            visible_when_id: None,
            visible_when_value: None,
        });
    }
    out.push(SettingSpec {
        id: "wine.hideD3d11".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Toggle,
        default_value: TOGGLE_OFF.to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Hide D3D11",
            Some("amphora_set_hided3d11_title"),
            "Hide D3D11 so the game falls back to D3D9 / D3D10.",
            "amphora_set_hided3d11_summary",
            "Matches Proton's nod3d11 workaround.",
            "amphora_set_hided3d11_rationale",
            None,
        ),
        targets: vec!["DLL override: d3d11=".to_owned()],
        target_keys: vec![Some("amphora_target_dll_hided3d11".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "wine.hideD3d10".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Toggle,
        default_value: TOGGLE_OFF.to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Hide D3D10",
            Some("amphora_set_hided3d10_title"),
            "Hide D3D10 from the game.",
            "amphora_set_hided3d10_summary",
            "Matches Proton's nod3d10 workaround.",
            "amphora_set_hided3d10_rationale",
            None,
        ),
        targets: vec!["DLL overrides: d3d10=, d3d10_1=, d3d10core=".to_owned()],
        target_keys: vec![Some("amphora_target_dll_hided3d10".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: DLL_OVERRIDES.to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::DllOverrides,
            placeholder: "e.g. d3dx9_43=n,b;xinput1_3=b".to_owned(),
            placeholder_key: "amphora_set_dll_placeholder".to_owned(),
            multiline: false,
        },
        default_value: String::new(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "DLL Overrides",
            Some("amphora_set_dll_title"),
            "Extra WINEDLLOVERRIDES entries merged with recipe overrides; matching entries here \
take precedence.",
            "amphora_set_dll_summary",
            "Escape hatch; customized entries are highlighted in Effective Config.",
            "amphora_set_dll_rationale",
            None,
        ),
        targets: vec!["WINEDLLOVERRIDES".to_owned()],
        target_keys: vec![None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: ARGS.to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::LaunchArgs,
            placeholder: "e.g. -windowed -dx11".to_owned(),
            placeholder_key: "amphora_set_args_placeholder".to_owned(),
            multiline: false,
        },
        default_value: String::new(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Launch Arguments",
            Some("amphora_set_args_title"),
            "Command-line arguments appended after the executable; quoting supported.",
            "amphora_set_args_summary",
            "Escape hatch.",
            "amphora_set_args_rationale",
            None,
        ),
        targets: vec!["Command line".to_owned()],
        target_keys: vec![Some("amphora_target_cmdline".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: ENV.to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::EnvLines,
            placeholder: "One NAME=value per line".to_owned(),
            placeholder_key: "amphora_set_env_placeholder".to_owned(),
            multiline: true,
        },
        default_value: String::new(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Environment Variables",
            Some("amphora_set_env_title"),
            "Additional environment variables passed to the session.",
            "amphora_set_env_summary",
            "Escape hatch. Engine-owned variables cannot be overridden—rejected entries are flagged \
in Effective Config; use dedicated settings instead.",
            "amphora_set_env_rationale",
            None,
        ),
        targets: vec!["Environment".to_owned()],
        target_keys: vec![Some("amphora_target_env".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: BACKGROUND_PAUSE.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Toggle,
        default_value: TOGGLE_ON.to_owned(),
        scope: SettingScope::Both,
        platforms: android_only(),
        doc: doc(
            "Pause in Background",
            Some("amphora_set_bg_pause_title"),
            "Suspend game processes when switching away or turning the screen off.",
            "amphora_set_bg_pause_summary",
            "Sends SIGSTOP to Wine game processes after 1.5 s in the background and SIGCONT immediately \
on return, cutting idle CPU/GPU draw to near zero. Disable for games that run background \
servers or time-sensitive network sessions.",
            "amphora_set_bg_pause_rationale",
            None,
        ),
        targets: vec!["Host session".to_owned()],
        target_keys: vec![Some("amphora_target_host_session".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: CPU_TOPOLOGY.to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("p", "Performance cores", Some("amphora_opt_cpu_perf")),
                opt("4", "4 cores", Some("amphora_opt_cpu_4")),
                opt("6", "6 cores", Some("amphora_opt_cpu_6")),
                opt("8", "8 cores", Some("amphora_opt_cpu_8")),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "CPU Core Topology",
            Some("amphora_set_cpu_topology_title"),
            "Limit logical CPU cores exposed to the game (prefers big/prime cores).",
            "amphora_set_cpu_topology_summary",
            "Sets WINE_CPU_TOPOLOGY so Proton Wine exposes only performance cores or a smaller core \
count. Helps older titles that crash or stutter on 8+ heterogeneous mobile cores.",
            "amphora_set_cpu_topology_rationale",
            None,
        ),
        targets: vec!["WINE_CPU_TOPOLOGY".to_owned()],
        target_keys: vec![None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
}

fn add_audio_input(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::AudioInput;
    out.push(SettingSpec {
        id: AUDIO_BUFFER.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("low", "Low latency", Some("amphora_opt_audio_low")),
                opt("stable", "Stable", Some("amphora_opt_audio_stable")),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Both,
        platforms: android_only(),
        doc: doc(
            "Audio Buffer",
            Some("amphora_set_audio_title"),
            "AAudio output buffer sizing profile.",
            "amphora_set_audio_summary",
            "Low latency (2 bursts) may crackle under heavy load. Auto (4 bursts, growing on XRuns) \
balances latency and stability. Stable uses the system default buffer.",
            "amphora_set_audio_rationale",
            Some(("WINE_AAUDIO_BUFFER in Effective Config.", "amphora_set_audio_verify")),
        ),
        targets: vec!["WINE_AAUDIO_BUFFER".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Audio),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: TOUCH_MODE.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt_detail(
                    "direct",
                    "Direct touch",
                    Some("amphora_opt_touch_direct"),
                    "Tap/drag directly; 2-finger right-click & scroll, 3-finger keyboard",
                    Some("amphora_opt_touch_direct_detail"),
                ),
                opt_detail(
                    "trackpad",
                    "Trackpad",
                    Some("amphora_opt_touch_pad"),
                    "Relative cursor, tap click, double-tap drag, 2-finger right/scroll, 3-finger keyboard",
                    Some("amphora_opt_touch_pad_detail"),
                ),
                opt_detail(
                    "rts",
                    "RTS / Builder",
                    Some("amphora_opt_touch_rts"),
                    "Direct click/box-select; 2-finger pinch zoom & MMB camera orbit, 3-finger keyboard",
                    Some("amphora_opt_touch_rts_detail"),
                ),
            ],
        },
        default_value: "direct".to_owned(),
        scope: SettingScope::Both,
        platforms: android_only(),
        doc: doc(
            "Touch Input Mode",
            Some("amphora_set_touch_title"),
            "How touch gestures map to mouse input.",
            "amphora_set_touch_summary",
            "All modes share 2-finger right-click and 3-finger keyboard while physical mice pass \
through directly. Direct touch clicks where you tap; Trackpad moves a relative \
cursor; RTS adds 2-finger pinch zoom and middle-mouse relative camera orbit/pan.",
            "amphora_set_touch_rationale",
            None,
        ),
        targets: vec!["Host input".to_owned()],
        target_keys: vec![Some("amphora_target_host_input".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: KBM_PRESET.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("rts", "RTS / Builder", Some("amphora_opt_kbm_rts")),
                opt("dsp", "Dyson Sphere Program", Some("amphora_opt_kbm_dsp")),
                opt("factorio", "Factorio", Some("amphora_opt_kbm_factorio")),
                opt("rimworld", "RimWorld", Some("amphora_opt_kbm_rimworld")),
                opt("rts-classic", "Classic RTS", Some("amphora_opt_kbm_rts_classic")),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Both,
        platforms: android_only(),
        doc: doc(
            "Keyboard & Mouse Preset",
            Some("amphora_set_kbm_preset_title"),
            "Genre-tailored touch KBM overlay, radial menu, and controller-to-KBM layout.",
            "amphora_set_kbm_preset_summary",
            "Gives mouse-and-keyboard PC games (factory builders, RTS, colony sims) an instant \
left WASD + 3-state Shift/Ctrl dock, right camera orbit pad, and 8-sector radial \
menu without hand-building custom control layouts.",
            "amphora_set_kbm_preset_rationale",
            None,
        ),
        targets: vec!["Host input".to_owned()],
        target_keys: vec![Some("amphora_target_host_input".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: GAMEPAD_MODE.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("auto", "Auto", Some("amphora_opt_auto")),
                opt("native", "Native Controller", Some("amphora_opt_gamepad_native")),
                opt("kbm", "Keyboard & Mouse", Some("amphora_opt_gamepad_kbm")),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Both,
        platforms: android_only(),
        doc: doc(
            "Physical Controller Mode",
            Some("amphora_set_gamepad_mode_title"),
            "Pass physical gamepads natively to Wine or translate them to keyboard & mouse.",
            "amphora_set_gamepad_mode_summary",
            "Auto uses native XInput/DirectInput by default and switches to Keyboard & Mouse \
emulation automatically when a game uses a KBM preset (such as Dyson Sphere \
Program or Factorio). You can also switch live in the in-session Controls menu.",
            "amphora_set_gamepad_mode_rationale",
            None,
        ),
        targets: vec!["Host input".to_owned()],
        target_keys: vec![Some("amphora_target_host_input".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
}

fn add_storage(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::Storage;
    out.push(SettingSpec {
        id: "cache.shaderSize".to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("256", "256 MB", None),
                opt("512", "512 MB", None),
                opt("1024", "1 GB", None),
                opt("2048", "2 GB", None),
            ],
        },
        default_value: "1024".to_owned(),
        scope: SettingScope::Both,
        platforms: android_only(),
        doc: doc(
            "Shader Cache Limit",
            Some("amphora_set_shader_size_title"),
            "Maximum Mesa shader cache size per game.",
            "amphora_set_shader_size_summary",
            "Each game gets an isolated shader cache directory (shared by Mesa, DXVK, and \
vkd3d-proton) so titles never evict each other. Steam allows ~5 GB per game; \
mobile storage is tighter.",
            "amphora_set_shader_size_rationale",
            None,
        ),
        targets: vec!["MESA_SHADER_CACHE_MAX_SIZE".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Mesa),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: SHADER_CLOUD.to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Choice {
            options: vec![
                opt_detail(
                    "sync",
                    "Download & Share",
                    Some("amphora_opt_shader_cloud_sync"),
                    "Download shared caches and upload new pipelines on Wi-Fi",
                    Some("amphora_opt_shader_cloud_sync_detail"),
                ),
                opt_detail(
                    "download",
                    "Download Only",
                    Some("amphora_opt_shader_cloud_download"),
                    "Pre-warm from shared caches without uploading",
                    Some("amphora_opt_shader_cloud_download_detail"),
                ),
                opt_detail(
                    "off",
                    "Off",
                    Some("amphora_opt_off"),
                    "Local recording and driver-upgrade replay only",
                    Some("amphora_opt_shader_cloud_off_detail"),
                ),
            ],
        },
        default_value: "download".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Shared Shader Cache",
            Some("amphora_set_shader_cloud_title"),
            "Pre-warm shaders from GPU-agnostic Fossilize pools before launch.",
            "amphora_set_shader_cloud_summary",
            "Downloads compact GPU-agnostic Fossilize databases (signature-verified, large pools \
only on unmetered networks) and compiles them locally for your Adreno GPU before launch \
to eliminate in-game shader stutter. Defaults to download-only: sharing is opt-in and \
uploads only SPIR-V shaders, Vulkan pipeline state, the game's exe name and device model \
(no saves or account data).",
            "amphora_set_shader_cloud_rationale",
            None,
        ),
        targets: vec!["Fossilize".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Mesa),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "cache.fex".to_owned(),
        group: g,
        level: SettingLevel::Basic,
        kind: SettingValueKind::Toggle,
        default_value: TOGGLE_ON.to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "FEX Code Cache",
            Some("amphora_set_fex_cache_title"),
            "Persist translated x86 JIT blocks to disk.",
            "amphora_set_fex_cache_summary",
            "Enabled by default on Proton for aarch64 (FEX_DISKCACHE=1). Reduces translation \
overhead and stutter on subsequent launches (~100 MB per game).",
            "amphora_set_fex_cache_rationale",
            None,
        ),
        targets: vec!["FEX_DISKCACHE".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Fex),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "storage.drives".to_owned(),
        group: g,
        level: SettingLevel::Advanced,
        kind: SettingValueKind::Choice {
            options: vec![
                opt_detail(
                    "auto",
                    "Auto",
                    Some("amphora_opt_auto"),
                    "D: maps to the game's root folder",
                    Some("amphora_opt_drives_auto_detail"),
                ),
                opt_unavail("manual", "Manual", Some("amphora_opt_drives_manual")),
            ],
        },
        default_value: "auto".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "Drive Mapping",
            Some("amphora_set_drives_title"),
            "Which host directories map to Windows drive letters.",
            "amphora_set_drives_summary",
            "Games stay in place without copying into the prefix. C: is the prefix and Z: maps \
the host root filesystem.",
            "amphora_set_drives_rationale",
            None,
        ),
        targets: vec!["Prefix dosdevices/".to_owned()],
        target_keys: vec![Some("amphora_target_dosdevices".to_owned())],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
}

fn add_debug(out: &mut Vec<SettingSpec>) {
    let g = SettingGroup::Debug;
    out.push(SettingSpec {
        id: WINE_LOG.to_owned(),
        group: g,
        level: SettingLevel::Developer,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("off", "Off", Some("amphora_opt_off")),
                opt("err", "Errors", Some("amphora_opt_winelog_err")),
                opt("warn", "Errors & warnings", Some("amphora_opt_winelog_warn")),
                opt("custom", "Custom", Some("amphora_opt_custom")),
            ],
        },
        default_value: "off".to_owned(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "Wine Logging",
            Some("amphora_set_winelog_title"),
            "Verbosity of Wine output written to the session log.",
            "amphora_set_winelog_summary",
            "Logging slows execution; enable per game only when diagnosing issues. \
\"Errors & warnings\" sets err+all,warn+all.",
            "amphora_set_winelog_rationale",
            Some(("err: / warn: lines in the session log.", "amphora_set_winelog_verify")),
        ),
        targets: vec!["WINEDEBUG".to_owned()],
        target_keys: vec![None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: WINE_LOG_CUSTOM.to_owned(),
        group: g,
        level: SettingLevel::Developer,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::NoWhitespace,
            placeholder: "e.g. +relay,+seh".to_owned(),
            placeholder_key: "amphora_set_winelog_custom_placeholder".to_owned(),
            multiline: false,
        },
        default_value: String::new(),
        scope: SettingScope::Both,
        platforms: both_platforms(),
        doc: doc(
            "WINEDEBUG (Custom)",
            Some("amphora_set_winelog_custom_title"),
            "Debug channels used when Wine Logging is set to Custom.",
            "amphora_set_winelog_custom_summary",
            "Passed verbatim to WINEDEBUG.",
            "amphora_set_winelog_custom_rationale",
            None,
        ),
        targets: vec!["WINEDEBUG".to_owned()],
        target_keys: vec![None],
        requires: None,
        planned: None,
        planned_key: None,
        visible_when_id: Some(WINE_LOG.to_owned()),
        visible_when_value: Some("custom".to_owned()),
    });
    out.push(SettingSpec {
        id: "debug.shaderCache".to_owned(),
        group: g,
        level: SettingLevel::Developer,
        kind: SettingValueKind::Toggle,
        default_value: TOGGLE_ON.to_owned(),
        scope: SettingScope::Game,
        platforms: android_only(),
        doc: doc(
            "Shader Cache",
            Some("amphora_set_shader_cache_title"),
            "Enable or disable Mesa's on-disk shader cache.",
            "amphora_set_shader_cache_summary",
            "Disable only if you suspect a corrupted cache is causing rendering artifacts.",
            "amphora_set_shader_cache_rationale",
            None,
        ),
        targets: vec!["MESA_SHADER_CACHE_DISABLE".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Mesa),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "debug.dxvkLog".to_owned(),
        group: g,
        level: SettingLevel::Developer,
        kind: SettingValueKind::Choice {
            options: vec![
                opt("none", "none", None),
                opt("error", "error", None),
                opt("info", "info", None),
                opt("debug", "debug", None),
            ],
        },
        default_value: "none".to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "DXVK / vkd3d-proton Logging",
            Some("amphora_set_dxvklog_title"),
            "Log level for both Direct3D translation layers.",
            "amphora_set_dxvklog_summary",
            "Logging impacts performance; enable per game only when troubleshooting.",
            "amphora_set_dxvklog_rationale",
            None,
        ),
        targets: vec!["DXVK_LOG_LEVEL".to_owned(), "VKD3D_DEBUG".to_owned()],
        target_keys: vec![None, None],
        requires: Some(Component::Dxvk),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "debug.fexLog".to_owned(),
        group: g,
        level: SettingLevel::Developer,
        kind: SettingValueKind::Toggle,
        default_value: TOGGLE_OFF.to_owned(),
        scope: SettingScope::Game,
        platforms: both_platforms(),
        doc: doc(
            "FEX Logging",
            Some("amphora_set_fexlog_title"),
            "Write FEX emulator output into the session log.",
            "amphora_set_fexlog_summary",
            "Logging impacts performance; enable per game only when troubleshooting.",
            "amphora_set_fexlog_rationale",
            None,
        ),
        targets: vec!["FEX SilentLog".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Fex),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
    out.push(SettingSpec {
        id: "debug.turnip".to_owned(),
        group: g,
        level: SettingLevel::Developer,
        kind: SettingValueKind::Text {
            rule: TextValidationRule::NoWhitespace,
            placeholder: "e.g. sysmem,nolrz".to_owned(),
            placeholder_key: "amphora_set_turnip_placeholder".to_owned(),
            multiline: false,
        },
        default_value: String::new(),
        scope: SettingScope::Game,
        platforms: android_only(),
        doc: doc(
            "Turnip Debug Flags",
            Some("amphora_set_turnip_title"),
            "Comma-separated TU_DEBUG flags passed to Turnip.",
            "amphora_set_turnip_summary",
            "For diagnosing GPU driver issues only.",
            "amphora_set_turnip_rationale",
            None,
        ),
        targets: vec!["TU_DEBUG".to_owned()],
        target_keys: vec![None],
        requires: Some(Component::Mesa),
        planned: None,
        planned_key: None,
        visible_when_id: None,
        visible_when_value: None,
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::settings::validation::validate_setting_value;
    use std::collections::HashSet;

    #[test]
    fn catalog_invariants_hold() {
        let all = default_settings_catalog();
        assert_eq!(all.len(), 55);
        let ids: HashSet<&str> = all.iter().map(|s| s.id.as_str()).collect();
        assert_eq!(ids.len(), all.len(), "duplicate setting ids");

        for spec in &all {
            assert!(!spec.platforms.is_empty(), "{} must declare platforms", spec.id);
            assert!(
                validate_setting_value(spec, &spec.default_value).is_none(),
                "{} default '{}' failed validation",
                spec.id,
                spec.default_value
            );
            assert_eq!(spec.targets.len(), spec.target_keys.len(), "{} target_keys mismatch", spec.id);
            if let (Some(pid), Some(pval)) = (&spec.visible_when_id, &spec.visible_when_value) {
                let parent = all.iter().find(|s| &s.id == pid).expect("visible_when parent exists");
                assert!(validate_setting_value(parent, pval).is_none());
            }
        }
    }
}
