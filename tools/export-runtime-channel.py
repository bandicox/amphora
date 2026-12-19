#!/usr/bin/env python3
"""Export a protocol-scoped runtime channel manifest (p<N>.json) from recipe.json.

Usage:
  python3 tools/export-runtime-channel.py --protocol 1 --output out/p1.json [--notes "Mesa 26.3.2"]
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import re
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parent.parent
RECIPE_PATH = REPO_ROOT / "sdk/src/main/assets/amphora/recipe.json"
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


def validate_artifact(name: str, obj: Any) -> dict[str, Any]:
    if not isinstance(obj, dict):
        raise ValueError(f"{name}: expected JSON object")
    url = obj.get("url")
    sha = obj.get("sha256")
    if not isinstance(url, str) or not url.startswith("https://"):
        raise ValueError(f"{name}.url must start with https://")
    if not isinstance(sha, str) or not SHA256_RE.match(sha.lower()):
        raise ValueError(f"{name}.sha256 must be 64-char hex")
    for field in ("size", "files", "bytes"):
        val = obj.get(field)
        if isinstance(val, bool) or not isinstance(val, int) or val <= 0:
            raise ValueError(f"{name}.{field} must be a positive integer")
    return obj


def export_manifest(
    recipe: dict[str, Any], target: str, protocol: int, updated_at: str, notes: str
) -> dict[str, Any]:
    if protocol < 1:
        raise ValueError(f"protocol must be >= 1, got {protocol}")
    recipe_id = recipe.get("id")
    if not isinstance(recipe_id, str) or not recipe_id.strip():
        raise ValueError("recipe.id must be non-empty")
    runtime = validate_artifact("runtime", recipe.get("runtime"))
    components = recipe.get("components")
    if not isinstance(components, list) or "wine" not in components:
        raise ValueError("recipe.components must include 'wine'")

    manifest: dict[str, Any] = {
        "target": target,
        "protocol": protocol,
        "id": recipe_id.strip(),
        "updatedAt": updated_at,
        "runtime": runtime,
        "components": components,
    }
    channel_seq = recipe.get("channelSeq")
    if isinstance(channel_seq, int) and not isinstance(channel_seq, bool) and channel_seq > 0:
        manifest["channelSeq"] = channel_seq
    if recipe.get("mono") is not None:
        manifest["mono"] = validate_artifact("mono", recipe["mono"])
    if notes.strip():
        manifest["notes"] = notes.strip()
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description="Export Amphora runtime channel manifest from recipe.json.")
    parser.add_argument("--target", default="android-arm64-bionic", help="Runtime target slug (default: android-arm64-bionic)")
    parser.add_argument("--protocol", type=int, default=1, help="Host-to-runtime protocol version (default: 1)")
    parser.add_argument("--recipe", type=Path, default=RECIPE_PATH, help="Source recipe.json path")
    parser.add_argument("--output", type=Path, required=True, help="Output manifest JSON path (e.g. out/p1.json)")
    parser.add_argument("--updated-at", default=None, help="ISO-8601 UTC timestamp (default: current UTC time)")
    parser.add_argument("--notes", default="", help="Optional short release summary for the update banner")
    args = parser.parse_args()

    recipe = json.loads(args.recipe.read_text(encoding="utf-8"))
    updated_at = args.updated_at or datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    manifest = export_manifest(recipe, args.target, args.protocol, updated_at, args.notes)
    payload = (json.dumps(manifest, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(payload)
    digest = hashlib.sha256(payload).hexdigest()
    print(
        f"Wrote {args.output} ({len(payload)} bytes, sha256={digest}, "
        f"protocol={args.protocol}, id={manifest['id']}, updatedAt={updated_at})"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
