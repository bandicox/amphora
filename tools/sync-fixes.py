#!/usr/bin/env python3
"""Validate, sync, and bundle Amphora maintained per-game fixes (fixes/*.json).

Usage:
  python3 tools/sync-fixes.py --check
  python3 tools/sync-fixes.py --sync
  python3 tools/sync-fixes.py --bundle out/v1.json [--updated-at 2026-12-10T06:00:00Z]
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parent.parent
FIXES_DIR = REPO_ROOT / "fixes"
RECIPE_PATH = REPO_ROOT / "sdk/src/main/assets/amphora/recipe.json"
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
ADDON_SLUG_RE = re.compile(r"^[a-z0-9][a-z0-9_.-]{0,63}$")
DRIVE_PREFIX_RE = re.compile(r"^[A-Za-z]:")
ALLOWED_FIX_KEYS = {"match", "platforms", "values", "reason", "source", "registry", "iniPatches", "exeRewrite", "addons"}
ALLOWED_PLATFORMS = {"android-arm64-bionic", "macos-arm64-darwin"}
ALLOWED_MATCH_KEYS = {"exeSha256", "exeName", "steamAppId"}
ALLOWED_REGISTRY_KEYS = {"hive", "keyPath", "valueName", "stringValue", "dwordValue"}
ALLOWED_HIVES = {"HKCU", "HKLM"}
ALLOWED_INI_KEYS = {"path", "section", "key", "value", "onlyIfMissing"}
ALLOWED_INI_SCOPES = {"game", "prefix", "users"}
ALLOWED_REWRITE_KEYS = {"from", "to"}


def _is_safe_rel_path(value: str) -> bool:
    s = value.strip()
    if not s or s.startswith("/") or s.startswith("\\") or DRIVE_PREFIX_RE.match(s):
        return False
    if any(ch in s for ch in ("\x00", "\n", "\r")):
        return False
    parts = s.replace("\\", "/").split("/")
    return all(part and part not in (".", "..") for part in parts)


def validate_fix(path: Path, raw: Any) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ValueError(f"{path}: root must be a JSON object")
    unknown = set(raw.keys()) - ALLOWED_FIX_KEYS
    if unknown:
        raise ValueError(f"{path}: unknown top-level keys: {sorted(unknown)}")

    match = raw.get("match")
    if not isinstance(match, dict):
        raise ValueError(f"{path}: 'match' must be a JSON object")
    unknown_match = set(match.keys()) - ALLOWED_MATCH_KEYS
    if unknown_match:
        raise ValueError(f"{path}: unknown match keys: {sorted(unknown_match)}")

    exe_sha = match.get("exeSha256")
    exe_name = match.get("exeName")
    app_id = match.get("steamAppId")
    if exe_sha is None and exe_name is None and app_id is None:
        raise ValueError(f"{path}: match must specify at least one of exeSha256, exeName, steamAppId")
    if exe_sha is not None:
        if not isinstance(exe_sha, str) or not SHA256_RE.match(exe_sha.lower()):
            raise ValueError(f"{path}: match.exeSha256 must be a 64-char hex SHA-256")
    if exe_name is not None:
        if not isinstance(exe_name, str) or not exe_name.strip():
            raise ValueError(f"{path}: match.exeName must be a non-empty string")
    if app_id is not None:
        if isinstance(app_id, bool) or not isinstance(app_id, int) or app_id <= 0:
            raise ValueError(f"{path}: match.steamAppId must be a positive integer")

    for forbidden_null_key in ("values", "platforms", "registry", "iniPatches", "exeRewrite", "addons"):
        if forbidden_null_key in raw and raw[forbidden_null_key] is None:
            raise ValueError(f"{path}: explicit null is not allowed for '{forbidden_null_key}'")

    values = raw.get("values", {})
    if not isinstance(values, dict):
        raise ValueError(f"{path}: 'values' must be a JSON object")
    for k, v in values.items():
        if not isinstance(k, str) or not k.strip():
            raise ValueError(f"{path}: setting id must be a non-empty string")
        if not isinstance(v, str):
            raise ValueError(f"{path}: setting value for '{k}' must be a string")

    platforms_raw = raw.get("platforms")
    normalized_platforms: list[str] | None = None
    if platforms_raw is not None:
        if not isinstance(platforms_raw, list) or not all(isinstance(p, str) and p in ALLOWED_PLATFORMS for p in platforms_raw):
            raise ValueError(f"{path}: 'platforms' must be a list of known runtime targets ({sorted(ALLOWED_PLATFORMS)})")
        normalized_platforms = list(dict.fromkeys(platforms_raw))

    registry_raw = raw.get("registry")
    normalized_registry: list[dict[str, Any]] | None = None
    if registry_raw is not None:
        if not isinstance(registry_raw, list):
            raise ValueError(f"{path}: 'registry' must be a list")
        normalized_registry = []
        for idx, entry in enumerate(registry_raw):
            if not isinstance(entry, dict):
                raise ValueError(f"{path}: registry[{idx}] must be an object")
            bad = set(entry.keys()) - ALLOWED_REGISTRY_KEYS
            if bad:
                raise ValueError(f"{path}: registry[{idx}] unknown keys: {sorted(bad)}")
            hive = entry.get("hive")
            if hive not in ALLOWED_HIVES:
                raise ValueError(f"{path}: registry[{idx}].hive must be HKCU or HKLM")
            key_path = entry.get("keyPath")
            if not isinstance(key_path, str) or not key_path.strip():
                raise ValueError(f"{path}: registry[{idx}].keyPath must be a non-empty string")
            value_name = entry.get("valueName")
            if value_name is not None and not isinstance(value_name, str):
                raise ValueError(f"{path}: registry[{idx}].valueName must be a string")
            str_val = entry.get("stringValue")
            dword_val = entry.get("dwordValue")
            if str_val is not None and not isinstance(str_val, str):
                raise ValueError(f"{path}: registry[{idx}].stringValue must be a string")
            if dword_val is not None and (
                isinstance(dword_val, bool) or not isinstance(dword_val, int) or dword_val < 0 or dword_val > 0xFFFFFFFF
            ):
                raise ValueError(f"{path}: registry[{idx}].dwordValue must be an integer in 0..=4294967295")
            if str_val is not None and dword_val is not None:
                raise ValueError(f"{path}: registry[{idx}] cannot set both stringValue and dwordValue")
            item: dict[str, Any] = {"hive": hive, "keyPath": key_path.strip()}
            if value_name is not None:
                item["valueName"] = value_name
            if str_val is not None:
                item["stringValue"] = str_val
            if dword_val is not None:
                item["dwordValue"] = dword_val
            normalized_registry.append(item)

    ini_raw = raw.get("iniPatches")
    normalized_ini: list[dict[str, Any]] | None = None
    if ini_raw is not None:
        if not isinstance(ini_raw, list):
            raise ValueError(f"{path}: 'iniPatches' must be a list")
        normalized_ini = []
        for idx, patch in enumerate(ini_raw):
            if not isinstance(patch, dict):
                raise ValueError(f"{path}: iniPatches[{idx}] must be an object")
            bad = set(patch.keys()) - ALLOWED_INI_KEYS
            if bad:
                raise ValueError(f"{path}: iniPatches[{idx}] unknown keys: {sorted(bad)}")
            p = patch.get("path")
            if not isinstance(p, str) or ":" not in p:
                raise ValueError(f"{path}: iniPatches[{idx}].path must start with game:, prefix:, or users:")
            scope, rel = p.split(":", 1)
            if scope not in ALLOWED_INI_SCOPES or not _is_safe_rel_path(rel):
                raise ValueError(f"{path}: iniPatches[{idx}].path is unsafe: {p!r}")
            for field in ("section", "key", "value"):
                fv = patch.get(field)
                if not isinstance(fv, str) or (field != "value" and not fv.strip()) or "\n" in fv or "\r" in fv:
                    raise ValueError(f"{path}: iniPatches[{idx}].{field} is invalid")
            sec_t = patch["section"].strip()
            key_t = patch["key"].strip()
            if "[" in sec_t or "]" in sec_t:
                raise ValueError(f"{path}: iniPatches[{idx}].section must not contain brackets")
            if "=" in key_t or key_t.startswith((";", "#", "[")):
                raise ValueError(f"{path}: iniPatches[{idx}].key is invalid: {key_t!r}")
            only_if_missing = patch.get("onlyIfMissing", True)
            if not isinstance(only_if_missing, bool):
                raise ValueError(f"{path}: iniPatches[{idx}].onlyIfMissing must be boolean")
            entry_out: dict[str, Any] = {
                "path": f"{scope}:{rel.strip()}",
                "section": patch["section"].strip(),
                "key": patch["key"].strip(),
                "value": patch["value"],
            }
            if not only_if_missing:
                entry_out["onlyIfMissing"] = False
            normalized_ini.append(entry_out)

    rewrite_raw = raw.get("exeRewrite")
    normalized_rewrite: dict[str, str] | None = None
    if rewrite_raw is not None:
        if not isinstance(rewrite_raw, dict):
            raise ValueError(f"{path}: 'exeRewrite' must be an object")
        bad = set(rewrite_raw.keys()) - ALLOWED_REWRITE_KEYS
        if bad:
            raise ValueError(f"{path}: exeRewrite unknown keys: {sorted(bad)}")
        src_exe = rewrite_raw.get("from")
        dst_exe = rewrite_raw.get("to")
        if not isinstance(src_exe, str) or not _is_safe_rel_path(src_exe):
            raise ValueError(f"{path}: exeRewrite.from must be a safe relative path")
        if not isinstance(dst_exe, str) or not _is_safe_rel_path(dst_exe):
            raise ValueError(f"{path}: exeRewrite.to must be a safe relative path")
        if src_exe.strip().lower() == dst_exe.strip().lower():
            raise ValueError(f"{path}: exeRewrite.from and exeRewrite.to cannot be identical")
        normalized_rewrite = {"from": src_exe.strip(), "to": dst_exe.strip()}

    addons_raw = raw.get("addons")
    normalized_addons: list[str] | None = None
    if addons_raw is not None:
        if not isinstance(addons_raw, list):
            raise ValueError(f"{path}: 'addons' must be a list")
        normalized_addons = []
        for idx, slug in enumerate(addons_raw):
            if not isinstance(slug, str) or not ADDON_SLUG_RE.match(slug):
                raise ValueError(f"{path}: addons[{idx}] invalid addon slug: {slug!r}")
            if slug not in normalized_addons:
                normalized_addons.append(slug)

    has_action = bool(normalized_registry or normalized_ini or normalized_rewrite or normalized_addons)
    if not values and not has_action:
        raise ValueError(f"{path}: fix must specify non-empty 'values' or at least one action (registry/iniPatches/exeRewrite/addons)")

    reason = raw.get("reason")
    if not isinstance(reason, str) or not reason.strip():
        raise ValueError(f"{path}: 'reason' must be a non-empty string")

    source = raw.get("source")
    if not isinstance(source, str) or not source.strip():
        raise ValueError(f"{path}: 'source' must be a non-empty string (cite device/test verification)")

    normalized_match: dict[str, Any] = {}
    if exe_name is not None:
        normalized_match["exeName"] = exe_name
    if exe_sha is not None:
        normalized_match["exeSha256"] = exe_sha.lower()
    if app_id is not None:
        normalized_match["steamAppId"] = app_id

    out: dict[str, Any] = {
        "match": normalized_match,
    }
    if normalized_platforms:
        out["platforms"] = normalized_platforms
    out["values"] = dict(values)
    if normalized_registry:
        out["registry"] = normalized_registry
    if normalized_ini:
        out["iniPatches"] = normalized_ini
    if normalized_rewrite:
        out["exeRewrite"] = normalized_rewrite
    if normalized_addons:
        out["addons"] = normalized_addons
    out["reason"] = reason.strip()
    out["source"] = source.strip()
    return out


def load_fixes(fixes_dir: Path) -> list[dict[str, Any]]:
    if not fixes_dir.is_dir():
        raise ValueError(f"fixes directory not found: {fixes_dir}")
    paths = sorted(p for p in fixes_dir.glob("*.json") if p.is_file())
    fixes: list[dict[str, Any]] = []
    seen_matches: dict[str, Path] = {}
    for path in paths:
        raw = json.loads(path.read_text(encoding="utf-8"))
        fix = validate_fix(path, raw)
        key = json.dumps(fix["match"], sort_keys=True)
        if key in seen_matches:
            raise ValueError(f"{path}: duplicate match target also defined in {seen_matches[key]}")
        seen_matches[key] = path
        fixes.append(fix)
    return fixes


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate, sync, and bundle Amphora per-game fixes.")
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--check", action="store_true", help="Verify fixes/*.json and recipe.json are valid and in sync.")
    group.add_argument("--sync", action="store_true", help="Write fixes/*.json into sdk/src/main/assets/amphora/recipe.json.")
    group.add_argument("--bundle", type=Path, help="Emit a canonical v1.json OTA bundle ready for Ed25519 signing.")
    parser.add_argument(
        "--bump",
        action="store_true",
        help="With --sync, force-increment fixesSeq even when fixes/*.json already matches recipe.json (e.g. after parallel branch merge).",
    )
    parser.add_argument(
        "--channel-seq",
        type=int,
        default=0,
        help="Positive channelSeq for --bundle (defaults to recipe.json fixesSeq).",
    )
    parser.add_argument("--updated-at", default=None, help="ISO-8601 UTC timestamp for --bundle (default: current UTC time).")
    args = parser.parse_args()

    fixes = load_fixes(FIXES_DIR)

    if args.check:
        recipe = json.loads(RECIPE_PATH.read_text(encoding="utf-8"))
        fixes_seq = recipe.get("fixesSeq")
        if isinstance(fixes_seq, bool) or not isinstance(fixes_seq, int) or fixes_seq < 1:
            print(
                "ERROR: sdk/src/main/assets/amphora/recipe.json missing positive integer fixesSeq.\n"
                "Run: python3 tools/sync-fixes.py --sync",
                file=sys.stderr,
            )
            return 1
        recipe_fixes = recipe.get("fixes", [])
        if recipe_fixes != fixes:
            print(
                "ERROR: sdk/src/main/assets/amphora/recipe.json fixes differ from fixes/*.json.\n"
                "Run: python3 tools/sync-fixes.py --sync",
                file=sys.stderr,
            )
            return 1
        print(f"OK: {len(fixes)} per-game fix(es) validated and in sync with recipe.json (fixesSeq={fixes_seq})")
        return 0

    if args.sync:
        recipe = json.loads(RECIPE_PATH.read_text(encoding="utf-8"))
        old_seq = recipe.get("fixesSeq")
        valid_old_seq = old_seq if isinstance(old_seq, int) and not isinstance(old_seq, bool) and old_seq >= 1 else 0
        fixes_changed = recipe.get("fixes") != fixes
        next_seq = valid_old_seq + 1 if (fixes_changed or args.bump or valid_old_seq == 0) else valid_old_seq
        if "fixesSeq" in recipe:
            recipe["fixesSeq"] = next_seq
        else:
            # Place fixesSeq cleanly right after channelSeq for readability
            ordered: dict[str, Any] = {}
            inserted = False
            for k, v in recipe.items():
                ordered[k] = v
                if k == "channelSeq":
                    ordered["fixesSeq"] = next_seq
                    inserted = True
            if not inserted:
                ordered["fixesSeq"] = next_seq
            recipe = ordered
        recipe["fixes"] = fixes
        RECIPE_PATH.write_text(json.dumps(recipe, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"Synced {len(fixes)} per-game fix(es) into {RECIPE_PATH} (fixesSeq={next_seq})")
        return 0

    updated_at = args.updated_at or datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    seq = args.channel_seq
    if seq <= 0:
        recipe = json.loads(RECIPE_PATH.read_text(encoding="utf-8"))
        r_seq = recipe.get("fixesSeq")
        seq = r_seq if isinstance(r_seq, int) and not isinstance(r_seq, bool) and r_seq >= 1 else 1
    bundle = {
        "channelSeq": seq,
        "updatedAt": updated_at,
        "fixes": fixes,
    }
    payload = (json.dumps(bundle, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    args.bundle.parent.mkdir(parents=True, exist_ok=True)
    args.bundle.write_bytes(payload)
    digest = hashlib.sha256(payload).hexdigest()
    print(f"Wrote {args.bundle} ({len(payload)} bytes, sha256={digest}, fixes={len(fixes)}, updatedAt={updated_at})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
