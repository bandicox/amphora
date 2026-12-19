//! itch.io data models, JSON parsers, and zero-dependency browse HTML card parser.

use std::collections::{HashMap, HashSet};

use amphora_plugin_proto::{PluginGame, PluginVariant};
use serde::{Deserialize, Serialize};
use serde_json::Value;

const MAX_SUMMARY_CHARS: usize = 240;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ItchGame {
    pub id: u64,
    pub title: String,
    pub developer: Option<String>,
    pub cover_url: Option<String>,
    pub still_cover_url: Option<String>,
    pub p_windows: bool,
    pub download_key_id: Option<u64>,
    #[serde(default)]
    pub creator_owned: bool,
    pub summary: Option<String>,
    pub store_url: Option<String>,
    pub min_price_cents: u32,
    pub classification: String,
}

impl ItchGame {
    pub fn preferred_cover_url(&self) -> Option<&str> {
        self.still_cover_url
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| self.cover_url.as_deref().filter(|s| !s.trim().is_empty()))
    }

    pub fn is_owned(&self) -> bool {
        self.download_key_id.is_some() || self.creator_owned
    }

    pub fn requires_purchase(&self) -> bool {
        self.min_price_cents > 0 && !self.is_owned()
    }

    pub fn format_price(&self) -> String {
        format!("${}.{:02}", self.min_price_cents / 100, self.min_price_cents % 100)
    }

    pub fn to_proto_summary(&self) -> PluginGame {
        let summary =
            self.summary.as_deref().map(|s| s.chars().take(MAX_SUMMARY_CHARS).collect::<String>()).unwrap_or_default();
        PluginGame {
            source_game_id: self.id.to_string(),
            title: if self.title.trim().is_empty() { format!("Game #{}", self.id) } else { self.title.clone() },
            developer: self.developer.clone().unwrap_or_default(),
            steam_app_id: 0,
            size_bytes: 0,
            version: String::new(),
            unsupported_reason: if !self.p_windows { "No Windows build available".to_owned() } else { String::new() },
            variants: Vec::new(),
            summary,
            store_url: self.store_url.clone().unwrap_or_default(),
            owned: self.is_owned(),
            price_label: if self.requires_purchase() { self.format_price() } else { String::new() },
            cover_url: self.preferred_cover_url().unwrap_or("").to_owned(),
        }
    }

    pub fn to_proto_detail(&self, uploads: &[ItchUpload]) -> PluginGame {
        let mut g = self.to_proto_summary();
        if self.requires_purchase() {
            g.variants.clear();
            return g;
        }
        let win_uploads: Vec<&ItchUpload> = uploads.iter().filter(|u| u.is_windows_runnable()).collect();
        if win_uploads.is_empty() {
            g.unsupported_reason = "No Windows build available".to_owned();
            g.variants.clear();
        } else {
            g.unsupported_reason.clear();
            let default_id = pick_default_upload_id(&win_uploads);
            g.variants = win_uploads.iter().map(|u| u.to_proto_variant(Some(u.id) == default_id)).collect();
            g.size_bytes = win_uploads.iter().find(|u| Some(u.id) == default_id).map(|u| u.size_bytes).unwrap_or(0);
        }
        g
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ItchUpload {
    pub id: u64,
    pub filename: String,
    pub display_name: String,
    pub size_bytes: u64,
    pub md5_hash: String,
    pub updated_at: String,
    pub channel_name: String,
    pub build_id: u64,
    pub p_windows: bool,
}

impl ItchUpload {
    pub fn is_archive(&self) -> bool {
        self.filename.to_ascii_lowercase().ends_with(".zip")
    }

    pub fn is_executable(&self) -> bool {
        self.filename.to_ascii_lowercase().ends_with(".exe")
    }

    pub fn is_windows_runnable(&self) -> bool {
        // Stage T ArchiveJob supports .zip archives and standalone .exe files;
        // reject empty filenames and unsupported archive/installer formats (.7z, .rar, .msi, etc.).
        self.p_windows && !self.filename.trim().is_empty() && (self.is_archive() || self.is_executable())
    }

    pub fn build_token(&self) -> String {
        let rev = if self.build_id > 0 {
            format!("b{}", self.build_id)
        } else if !self.md5_hash.trim().is_empty() {
            self.md5_hash.trim().to_owned()
        } else if !self.updated_at.trim().is_empty() {
            self.updated_at.trim().to_owned()
        } else {
            self.size_bytes.to_string()
        };
        format!("{}:{rev}", self.id)
    }

    pub fn to_proto_variant(&self, is_default: bool) -> PluginVariant {
        let label = if !self.display_name.trim().is_empty() {
            self.display_name.clone()
        } else if !self.channel_name.trim().is_empty() {
            self.channel_name.clone()
        } else if !self.filename.trim().is_empty() {
            self.filename.clone()
        } else {
            format!("Upload #{}", self.id)
        };
        PluginVariant {
            id: self.id.to_string(),
            label,
            size_bytes: self.size_bytes,
            build_token: self.build_token(),
            is_default,
        }
    }
}

pub fn pick_default_upload_id(uploads: &[&ItchUpload]) -> Option<u64> {
    let mut sorted: Vec<&ItchUpload> = uploads.to_vec();
    sorted.sort_by(|a, b| {
        let a_run = a.is_archive() || a.is_executable();
        let b_run = b.is_archive() || b.is_executable();
        b_run
            .cmp(&a_run)
            .then_with(|| b.is_archive().cmp(&a.is_archive()))
            .then_with(|| b.size_bytes.cmp(&a.size_bytes))
            .then_with(|| a.id.cmp(&b.id))
    });
    sorted.first().map(|u| u.id)
}

pub fn parse_game(obj: &Value, download_key_id: Option<u64>) -> Option<ItchGame> {
    let id = obj.get("id")?.as_u64().filter(|&v| v > 0)?;
    let user = obj.get("user");
    let dev = user.and_then(|u| {
        let dn = u.get("display_name").and_then(Value::as_str).unwrap_or("").trim();
        if !dn.is_empty() {
            Some(dn.to_owned())
        } else {
            let un = u.get("username").and_then(Value::as_str).unwrap_or("").trim();
            if !un.is_empty() { Some(un.to_owned()) } else { None }
        }
    });
    let traits_has_win = obj
        .get("traits")
        .and_then(Value::as_array)
        .map(|arr| arr.iter().any(|v| v.as_str() == Some("p_windows")))
        .unwrap_or(false);
    let p_windows = obj.get("p_windows").and_then(Value::as_bool).unwrap_or(false) || traits_has_win;
    Some(ItchGame {
        id,
        title: obj.get("title").and_then(Value::as_str).unwrap_or("").to_owned(),
        developer: dev,
        cover_url: opt_non_empty(obj.get("cover_url")),
        still_cover_url: opt_non_empty(obj.get("still_cover_url")),
        p_windows,
        download_key_id,
        creator_owned: false,
        summary: opt_non_empty(obj.get("short_text")),
        store_url: opt_non_empty(obj.get("url")),
        min_price_cents: obj.get("min_price").and_then(Value::as_i64).unwrap_or(0).max(0) as u32,
        classification: obj.get("classification").and_then(Value::as_str).unwrap_or("game").to_owned(),
    })
}

pub fn parse_uploads(json: &Value) -> Vec<ItchUpload> {
    let Some(arr) = json.get("uploads").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(arr.len());
    for obj in arr {
        let Some(id) = obj.get("id").and_then(Value::as_u64).filter(|&v| v > 0) else {
            continue;
        };
        let traits_has_win = obj
            .get("traits")
            .and_then(Value::as_array)
            .map(|a| a.iter().any(|v| v.as_str() == Some("p_windows")))
            .unwrap_or(false);
        let build_id = obj
            .get("build")
            .and_then(|b| b.get("id"))
            .and_then(Value::as_u64)
            .or_else(|| obj.get("build_id").and_then(Value::as_u64))
            .unwrap_or(0);
        let display_name =
            obj.get("display_name").or_else(|| obj.get("displayName")).and_then(Value::as_str).unwrap_or("").to_owned();
        out.push(ItchUpload {
            id,
            filename: obj.get("filename").and_then(Value::as_str).unwrap_or("").to_owned(),
            display_name,
            size_bytes: obj.get("size").and_then(Value::as_i64).unwrap_or(0).max(0) as u64,
            md5_hash: obj.get("md5_hash").and_then(Value::as_str).unwrap_or("").to_owned(),
            updated_at: obj.get("updated_at").and_then(Value::as_str).unwrap_or("").to_owned(),
            channel_name: obj.get("channel_name").and_then(Value::as_str).unwrap_or("").to_owned(),
            build_id,
            p_windows: obj.get("p_windows").and_then(Value::as_bool).unwrap_or(false) || traits_has_win,
        });
    }
    out
}

pub fn check_api_errors(json: &Value) -> Option<(bool, String)> {
    let arr = json.get("errors").and_then(Value::as_array)?;
    if arr.is_empty() {
        return None;
    }
    let joined: String = arr.iter().filter_map(Value::as_str).collect::<Vec<_>>().join("; ");
    let lower = joined.to_ascii_lowercase();
    let auth_err = lower.contains("invalid key")
        || lower.contains("unauthorized")
        || lower.contains("expired")
        || lower.contains("scope");
    Some((auth_err, joined))
}

/// Zero-dependency parser for itch.io's `/games/.../?format=json` HTML `game_cell` cards.
pub fn parse_browse_html(html: &str, owned_keys: &HashMap<u64, u64>) -> Vec<ItchGame> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    let marker = "class=\"game_cell";
    let mut search_from = 0usize;
    let mut starts = Vec::new();

    while let Some(rel) = html[search_from..].find(marker) {
        let abs = search_from + rel;
        let div_start = html[..abs].rfind("<div").unwrap_or(abs);
        starts.push(div_start);
        search_from = abs + marker.len();
    }

    for i in 0..starts.len() {
        let cell_start = starts[i];
        let cell_end = if i + 1 < starts.len() { starts[i + 1] } else { html.len() };
        let cell = &html[cell_start..cell_end];
        let open_end = cell.find('>').unwrap_or(cell.len());
        let open_tag = &cell[..open_end];
        let Some(id) = extract_attr(open_tag, "data-game_id").and_then(|s| s.parse::<u64>().ok()) else {
            continue;
        };
        if id == 0 || !seen.insert(id) {
            continue;
        }
        let Some((title_open, title_text)) = extract_tag_with_class(cell, "a", "title game_link") else {
            continue;
        };
        let title = unescape_html(title_text).replace('\u{200B}', "").trim().to_owned();
        if title.is_empty() {
            continue;
        }
        let store_url = extract_attr(title_open, "href").filter(|u| u.starts_with("https://")).map(unescape_html);
        let cover_url = extract_attr(cell, "data-lazy_src")
            .filter(|u| u.starts_with("https://"))
            .or_else(|| {
                cell.find("src=\"https://img.itch.zone/").and_then(|pos| {
                    let rest = &cell[pos + 5..];
                    rest.find('"').map(|end| &rest[..end])
                })
            })
            .map(unescape_html);
        let summary = extract_tag_with_class(cell, "div", "game_text")
            .map(|(_, txt)| unescape_html(txt).trim().to_owned())
            .filter(|s| !s.is_empty());
        let author = cell.find("class=\"game_author\"").and_then(|pos| {
            let sub = &cell[pos..];
            let a_start = sub.find("<a")?;
            let after_a = &sub[a_start..];
            let gt = after_a.find('>')?;
            let body = &after_a[gt + 1..];
            let close = body.find("</a>")?;
            let cleaned = unescape_html(&body[..close]).trim().to_owned();
            if cleaned.is_empty() { None } else { Some(cleaned) }
        });
        let price_cents =
            extract_tag_with_class(cell, "div", "price_value").map(|(_, txt)| parse_price_cents(txt)).unwrap_or(0);

        out.push(ItchGame {
            id,
            title,
            developer: author,
            cover_url,
            still_cover_url: None,
            p_windows: true,
            download_key_id: owned_keys.get(&id).copied(),
            creator_owned: false,
            summary,
            store_url,
            min_price_cents: price_cents,
            classification: "game".to_owned(),
        });
    }
    out
}

fn opt_non_empty(v: Option<&Value>) -> Option<String> {
    v.and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned)
}

fn extract_attr<'a>(snippet: &'a str, name: &str) -> Option<&'a str> {
    let needle = format!("{name}=\"");
    let pos = snippet.find(&needle)?;
    let rest = &snippet[pos + needle.len()..];
    let end = rest.find('"')?;
    Some(&rest[..end])
}

fn extract_tag_with_class<'a>(html: &'a str, tag: &str, class_tokens: &str) -> Option<(&'a str, &'a str)> {
    let open_prefix = format!("<{tag}");
    let close_marker = format!("</{tag}>");
    let required: Vec<&str> = class_tokens.split_whitespace().collect();
    let mut search_from = 0usize;

    while let Some(rel) = html[search_from..].find(&open_prefix) {
        let tag_start = search_from + rel;
        let after_name = tag_start + open_prefix.len();
        search_from = after_name;
        if let Some(next_b) = html.as_bytes().get(after_name)
            && !matches!(next_b, b' ' | b'\t' | b'\n' | b'\r' | b'>' | b'/')
        {
            continue;
        }
        let rest = &html[tag_start..];
        let Some(gt) = rest.find('>') else {
            break;
        };
        let open_tag = &rest[..=gt];
        if let Some(class_val) = extract_attr(open_tag, "class") {
            let classes: Vec<&str> = class_val.split_whitespace().collect();
            if required.iter().all(|req| classes.contains(req)) {
                let body = &rest[gt + 1..];
                let end = body.find(&close_marker)?;
                return Some((open_tag, &body[..end]));
            }
        }
        search_from = tag_start + gt + 1;
    }
    None
}

fn parse_price_cents(raw: &str) -> u32 {
    let cleaned: String = raw.chars().filter(|c| c.is_ascii_digit() || matches!(c, '.' | ',')).collect();
    if cleaned.is_empty() {
        return 0;
    }
    let last_dot = cleaned.rfind('.');
    let last_comma = cleaned.rfind(',');
    let decimal_pos = match (last_dot, last_comma) {
        (Some(d), Some(c)) => Some(d.max(c)),
        (Some(d), None) => {
            let frac_len = cleaned.len() - d - 1;
            if frac_len <= 2 { Some(d) } else { None }
        }
        (None, Some(c)) => {
            let frac_len = cleaned.len() - c - 1;
            if frac_len <= 2 { Some(c) } else { None }
        }
        (None, None) => None,
    };

    let (int_part, frac_part) = match decimal_pos {
        Some(pos) => (&cleaned[..pos], Some(&cleaned[pos + 1..])),
        None => (cleaned.as_str(), None),
    };
    let int_digits: String = int_part.chars().filter(|c| c.is_ascii_digit()).collect();
    let dollars: u32 = int_digits.parse().unwrap_or(0);
    let cents: u32 = match frac_part {
        Some(frac) => {
            let mut chars = frac.chars().filter(|c| c.is_ascii_digit());
            let d1 = chars.next().and_then(|c| c.to_digit(10)).unwrap_or(0);
            let d2 = chars.next().and_then(|c| c.to_digit(10)).unwrap_or(0);
            d1 * 10 + d2
        }
        None => 0,
    };
    dollars.saturating_mul(100).saturating_add(cents)
}

pub fn unescape_html(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let bytes = raw.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'&'
            && let Some(semi_rel) = raw[i..].find(';')
            && semi_rel <= 12
        {
            let entity = &raw[i + 1..i + semi_rel];
            let decoded = match entity {
                "amp" => Some('&'),
                "quot" => Some('"'),
                "apos" => Some('\''),
                "lt" => Some('<'),
                "gt" => Some('>'),
                _ if entity.starts_with("#x") || entity.starts_with("#X") => {
                    u32::from_str_radix(&entity[2..], 16).ok().and_then(char::from_u32)
                }
                _ if entity.starts_with('#') => entity[1..].parse::<u32>().ok().and_then(char::from_u32),
                _ => None,
            };
            if let Some(ch) = decoded {
                out.push(ch);
                i += semi_rel + 1;
                continue;
            }
        }
        if let Some(ch) = raw[i..].chars().next() {
            out.push(ch);
            i += ch.len_utf8();
        } else {
            break;
        }
    }
    out
}

pub fn url_encode_query(raw: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(raw.len());
    for &b in raw.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else if b == b' ' {
            out.push('+');
        } else {
            out.push('%');
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 0x0f) as usize] as char);
        }
    }
    out
}
