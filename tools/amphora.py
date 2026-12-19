#!/usr/bin/env python3
"""Read-only Amphora project status cockpit (pure Python stdlib).

Designed primarily as a fast pre-flight check for AI agents (and a 5-second
traffic-light overview for the founder). Never mutates git branches, working
trees, or device state.

Usage:
  python3 tools/amphora.py status              # full read-only status (includes gh + adb if available)
  python3 tools/amphora.py status --offline    # local git + recipe + docs only (no network)
  python3 tools/amphora.py status --json       # machine-readable JSON output
"""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any, Sequence

REPO_ROOT = Path(__file__).resolve().parents[1]
MCP_DIR = str(REPO_ROOT / "tools/mcp")
if MCP_DIR not in sys.path:
    sys.path.insert(0, MCP_DIR)

import amphora_mcp as mcp  # noqa: E402

SIBLING_REPOS: tuple[tuple[str, str], ...] = (
    ("amphora", "amphora-steam"),
    ("amphora-engine", "amphora-engine"),
    ("proton-wine", "wine-arm64ec"),
    ("wrapper-bionic", "wrapper-bionic"),
    ("amphora-cache", "amphora-cache"),
    ("amphora-plugin-itch", "amphora-plugin-itch"),
    ("depotcore", "depotcore"),
)

RUNTIME_NAME_RE = re.compile(r"amphora-wine-[^-]+-([0-9a-f]+)-fex-([0-9a-f]+)-gfx-([0-9a-f]+)")


def _run(cmd: Sequence[str], *, cwd: Path | None = None, timeout: float = 5.0) -> tuple[int, str, str]:
    try:
        proc = subprocess.run(
            list(cmd),
            cwd=str(cwd) if cwd else None,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
        return proc.returncode, proc.stdout.strip(), proc.stderr.strip()
    except Exception as exc:
        return -1, "", str(exc)


def _git_tree_hash(repo_dir: Path, rev: str) -> str | None:
    rc, out, _ = _run(["git", "rev-parse", "--verify", f"{rev}^{{tree}}"], cwd=repo_dir)
    return out if rc == 0 and out else None


def inspect_git_repo(name: str, repo_dir: Path) -> dict[str, Any]:
    if not (repo_dir / ".git").exists():
        return {"name": name, "path": str(repo_dir), "present": False}

    rc_head, head, _ = _run(["git", "rev-parse", "HEAD"], cwd=repo_dir)
    rc_br, branch, _ = _run(["git", "rev-parse", "--abbrev-ref", "HEAD"], cwd=repo_dir)
    rc_st, porcelain, _ = _run(["git", "status", "--porcelain=v1"], cwd=repo_dir)
    dirty_lines = [l for l in porcelain.splitlines() if l.strip()] if rc_st == 0 else []

    ahead = behind = 0
    upstream = None
    rc_up, up_out, _ = _run(["git", "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"], cwd=repo_dir)
    if rc_up == 0 and up_out:
        upstream = up_out
        rc_ab, ab_out, _ = _run(["git", "rev-list", "--left-right", "--count", f"HEAD...{upstream}"], cwd=repo_dir)
        if rc_ab == 0 and ab_out:
            parts = ab_out.split()
            if len(parts) == 2 and parts[0].isdigit() and parts[1].isdigit():
                ahead, behind = int(parts[0]), int(parts[1])

    return {
        "name": name,
        "path": str(repo_dir),
        "present": True,
        "branch": branch if rc_br == 0 else "?",
        "head": head[:12] if rc_head == 0 and head else "?",
        "head_full": head if rc_head == 0 else "",
        "upstream": upstream,
        "ahead": ahead,
        "behind": behind,
        "dirty_files": len(dirty_lines),
    }


def check_pin_alignment(repo_dir: Path, pinned_rev: str | None) -> dict[str, Any]:
    if not pinned_rev:
        return {"status": "unknown", "pinned": None}
    if not (repo_dir / ".git").exists():
        return {"status": "not_cloned", "pinned": pinned_rev[:12]}

    rc, head, _ = _run(["git", "rev-parse", "HEAD"], cwd=repo_dir)
    if rc != 0 or not head:
        return {"status": "error", "pinned": pinned_rev[:12]}
    if head == pinned_rev or head.startswith(pinned_rev) or pinned_rev.startswith(head):
        return {"status": "exact", "head": head[:12], "pinned": pinned_rev[:12]}

    head_tree = _git_tree_hash(repo_dir, "HEAD")
    pin_tree = _git_tree_hash(repo_dir, pinned_rev)
    if head_tree and pin_tree and head_tree == pin_tree:
        return {
            "status": "tree_equal",
            "head": head[:12],
            "pinned": pinned_rev[:12],
            "tree": head_tree[:12],
        }
    return {"status": "mismatch", "head": head[:12], "pinned": pinned_rev[:12]}


def inspect_device_runtime(device_info: dict[str, Any]) -> dict[str, Any]:
    if not device_info.get("connected"):
        return {"connected": False, "reason": device_info.get("reason", "not connected")}

    serial = device_info["serial"]
    adb = shutil.which("adb")
    if not adb:
        return {"connected": False, "reason": "adb not found"}

    rc_rt, rt_out, _ = _run(
        [adb, "-s", serial, "shell", "run-as build.amphora ls files/amphora/runtimes 2>/dev/null"],
        timeout=6.0,
    )
    installed = [l.strip() for l in rt_out.splitlines() if l.strip()] if rc_rt == 0 else []

    rc_ota, ota_raw, _ = _run(
        [
            adb,
            "-s",
            serial,
            "shell",
            "run-as build.amphora cat files/amphora/runtime-channel/android-arm64-bionic-p1.active.json 2>/dev/null",
        ],
        timeout=6.0,
    )
    active_ota: str | None = None
    if rc_ota == 0 and ota_raw:
        try:
            env = json.loads(ota_raw)
            body = json.loads(env["bodyJson"]) if isinstance(env.get("bodyJson"), str) else env
            active_ota = body.get("id") or body.get("runtime", {}).get("name") or "present"
        except Exception:
            active_ota = "present (unparsed)"

    return {
        "connected": True,
        "serial": serial,
        "model": device_info.get("model", ""),
        "android_version": device_info.get("android_version", ""),
        "installed_runtimes": installed,
        "active_ota": active_ota,
        "stray_wine_processes": device_info.get("stray_wine_processes", 0),
    }


def inspect_github_state(offline: bool) -> dict[str, Any]:
    if offline:
        return {"skipped": True, "reason": "--offline"}
    gh = shutil.which("gh")
    if not gh:
        return {"skipped": True, "reason": "gh CLI not found"}

    out: dict[str, Any] = {"skipped": False}

    cmds = {
        "prs": [gh, "pr", "list", "-R", "amphora-build/amphora", "--state", "open", "--json", "number,title,headRefName"],
        "ci": [
            gh,
            "run",
            "list",
            "-R",
            "amphora-build/amphora",
            "--workflow",
            "device-smoke.yml",
            "--branch",
            "main",
            "--limit",
            "6",
            "--json",
            "databaseId,conclusion,status,createdAt",
        ],
        "rels": [
            gh,
            "release",
            "list",
            "-R",
            "amphora-build/amphora-engine",
            "--limit",
            "10",
            "--json",
            "tagName,publishedAt",
        ],
    }

    with ThreadPoolExecutor(max_workers=3) as pool:
        futs = {k: pool.submit(_run, cmd, timeout=10.0) for k, cmd in cmds.items()}
        results = {k: fut.result() for k, fut in futs.items()}

    rc_pr, pr_raw, pr_err = results["prs"]
    if rc_pr == 0 and pr_raw:
        out["open_prs"] = json.loads(pr_raw)
    else:
        out["open_prs_error"] = pr_err or "gh pr list failed"

    rc_ci, ci_raw, ci_err = results["ci"]
    if rc_ci == 0 and ci_raw:
        runs = json.loads(ci_raw)
        completed = [r for r in runs if r.get("status") == "completed"]
        passed = sum(1 for r in completed if r.get("conclusion") == "success")
        out["device_smoke_main"] = {
            "passed": passed,
            "completed": len(completed),
            "total": len(runs),
            "latest_conclusion": runs[0].get("conclusion") if runs else None,
            "latest_id": runs[0].get("databaseId") if runs else None,
        }
    else:
        out["device_smoke_error"] = ci_err or "gh run list failed"

    rc_rel, rel_raw, rel_err = results["rels"]
    if rc_rel == 0 and rel_raw:
        rels = json.loads(rel_raw)
        android_rel = next((r for r in rels if r.get("tagName", "").startswith("amphora-wine-")), None)
        out["latest_engine_release"] = android_rel.get("tagName") if android_rel else None
    else:
        out["engine_release_error"] = rel_err or "gh release list failed"

    return out


def inspect_doc_and_instruction_drift(repo_root: Path) -> dict[str, Any]:
    warnings: list[str] = []

    old_skill = repo_root / ".kiro/skills/buildstream-runtime-release"
    if old_skill.exists():
        warnings.append("stale BuildStream skill still exists (.kiro/skills/buildstream-runtime-release)")

    agents_md = repo_root / "AGENTS.md"
    if agents_md.is_file():
        text = agents_md.read_text(encoding="utf-8")
        if "D1–D18" in text or "D1-D18" in text:
            warnings.append("AGENTS.md still references old D1-D18 range")

    tracking = mcp.tool_inspect_tracking_evidence({})
    catalog = mcp.tool_audit_recipe_catalog({})

    if catalog["status"] != "PASS":
        for issue in catalog["issues"]:
            warnings.append(f"catalog: {issue}")

    return {
        "pinned_recipe_id": tracking["pinned_recipe_id"],
        "version_drift_files": tracking["version_drift_files"],
        "catalog_status": catalog["status"],
        "catalog_issues": catalog["issues"],
        "warnings": warnings,
    }


def collect_status(
    *,
    repo_root: Path = REPO_ROOT,
    workspace_parent: Path | None = None,
    offline: bool = False,
    skip_adb: bool = False,
) -> dict[str, Any]:
    parent = workspace_parent or repo_root.parent

    # 1. Sibling repos
    repos: dict[str, dict[str, Any]] = {}
    for label, dirname in SIBLING_REPOS:
        target = repo_root if label == "amphora" else (parent / dirname)
        repos[label] = inspect_git_repo(label, target)

    # 2. Recipe & Engine pins (5-layer identity chain)
    recipe_path = repo_root / "sdk/src/main/assets/amphora/recipe.json"
    recipe = json.loads(recipe_path.read_text(encoding="utf-8"))
    recipe_rt_name = recipe.get("runtime", {}).get("name", "")
    recipe_sha = recipe.get("runtime", {}).get("sha256", "")

    engine_dir = parent / "amphora-engine"
    pins_path = engine_dir / "pins.json"
    pins: dict[str, Any] | None = None
    if pins_path.is_file():
        pins = json.loads(pins_path.read_text(encoding="utf-8"))

    pinned_wine_rev = pins["android"]["wine"]["rev"] if pins else None
    pinned_fex_rev = pins["android"]["fex"]["rev"] if pins else None
    pinned_wrapper_rev = pins["android"]["wrapper"]["rev"] if pins else None

    wine_align = check_pin_alignment(parent / "wine-arm64ec", pinned_wine_rev)
    wrapper_align = check_pin_alignment(parent / "wrapper-bionic", pinned_wrapper_rev)

    recipe_matches_pins: bool | None = None
    m = RUNTIME_NAME_RE.match(recipe_rt_name)
    if m and pinned_wine_rev and pinned_fex_rev:
        recipe_matches_pins = pinned_wine_rev.startswith(m.group(1)) and pinned_fex_rev.startswith(m.group(2))

    # 3. GitHub & Device
    github = inspect_github_state(offline=offline)
    device_raw = {"connected": False, "reason": "skipped"} if skip_adb else mcp.tool_check_android_device({})
    device = inspect_device_runtime(device_raw)

    # 4. Docs / Catalog drift
    drift = inspect_doc_and_instruction_drift(repo_root)

    # 5. Aggregate alerts
    alerts: list[str] = []
    if wine_align.get("status") == "mismatch":
        alerts.append(
            f"local proton-wine ({wine_align.get('head')}) != pins.json ({wine_align.get('pinned')})"
        )
    if wrapper_align.get("status") == "mismatch":
        alerts.append(
            f"local wrapper-bionic ({wrapper_align.get('head')}) != pins.json ({wrapper_align.get('pinned')})"
        )
    if recipe_matches_pins is False:
        alerts.append(f"recipe.json runtime ({recipe_rt_name}) != amphora-engine/pins.json")

    latest_rel = github.get("latest_engine_release")
    if latest_rel and recipe_rt_name and latest_rel != recipe_rt_name:
        alerts.append(f"recipe.json ({recipe_rt_name}) != latest engine Release ({latest_rel})")

    for label in ("amphora", "amphora-engine", "proton-wine"):
        r = repos.get(label, {})
        if not r.get("present"):
            continue
        if r.get("behind", 0) > 0:
            alerts.append(f"{label} is behind {r.get('upstream')} by {r['behind']} commit(s)")
        if r.get("ahead", 0) > 0:
            alerts.append(f"{label} has {r['ahead']} unpushed commit(s)")

    if device.get("connected") and device.get("active_ota"):
        alerts.append(f"device {device['serial']} has active OTA override: {device['active_ota']}")
    if device.get("connected") and device.get("stray_wine_processes", 0) > 0:
        alerts.append(f"device {device['serial']} has {device['stray_wine_processes']} stray Wine process(es)")

    smoke = github.get("device_smoke_main")
    if smoke and smoke.get("completed", 0) > 0 and smoke["passed"] < smoke["completed"]:
        alerts.append(
            f"main device-smoke green rate: {smoke['passed']}/{smoke['completed']} (latest={smoke['latest_conclusion']})"
        )

    alerts.extend(drift["warnings"])

    overall = "OK" if not alerts else "ATTENTION"

    return {
        "overall": overall,
        "alerts": alerts,
        "identity": {
            "recipe_id": recipe.get("id"),
            "recipe_runtime": recipe_rt_name,
            "recipe_sha256_prefix": recipe_sha[:12],
            "engine_pins_present": pins is not None,
            "pinned_wine": pinned_wine_rev[:12] if pinned_wine_rev else None,
            "pinned_fex": pinned_fex_rev[:7] if pinned_fex_rev else None,
            "pinned_wrapper": pinned_wrapper_rev[:12] if pinned_wrapper_rev else None,
            "local_wine_vs_pin": wine_align,
            "local_wrapper_vs_pin": wrapper_align,
            "recipe_matches_pins": recipe_matches_pins,
            "latest_engine_release": latest_rel,
            "device": device,
        },
        "repos": repos,
        "github": github,
        "drift": drift,
    }


def render_human(report: dict[str, Any]) -> str:
    lines: list[str] = []
    icon = "GREEN" if report["overall"] == "OK" else "YELLOW"
    lines.append(f"=== Amphora Status: {report['overall']} ({icon}) ===")
    if report["alerts"]:
        for a in report["alerts"]:
            lines.append(f"  ! {a}")
    else:
        lines.append("  All checked layers aligned; no drift detected.")

    ident = report["identity"]
    lines.append("")
    lines.append("[Runtime Identity Chain]")
    lines.append(
        f"  recipe.json : {ident['recipe_id']} -> {ident['recipe_runtime']} (sha {ident['recipe_sha256_prefix']})"
    )
    if ident["engine_pins_present"]:
        w = ident["local_wine_vs_pin"]
        wr = ident["local_wrapper_vs_pin"]
        lines.append(
            f"  engine pins : wine={ident['pinned_wine']} ({w['status']})  fex={ident['pinned_fex']}  "
            f"wrapper={ident['pinned_wrapper']} ({wr['status']})"
        )
    else:
        lines.append("  engine pins : amphora-engine not found in parent dir")
    if ident["latest_engine_release"]:
        match = "match" if ident["latest_engine_release"] == ident["recipe_runtime"] else "DRIFT"
        lines.append(f"  GH Release  : {ident['latest_engine_release']} ({match})")
    dev = ident["device"]
    if dev.get("connected"):
        ota = dev["active_ota"] or "none (bundled)"
        rts = ", ".join(dev["installed_runtimes"]) or "none"
        lines.append(
            f"  device ADB  : {dev['model']} ({dev['serial']}, Android {dev['android_version']}) "
            f"installed=[{rts}] ota={ota} strayWine={dev['stray_wine_processes']}"
        )
    else:
        lines.append(f"  device ADB  : offline ({dev.get('reason', 'not connected')})")

    lines.append("")
    lines.append("[Repos]")
    for name, r in report["repos"].items():
        if not r.get("present"):
            lines.append(f"  {name:<20} (not cloned)")
            continue
        flags: list[str] = []
        if r["dirty_files"]:
            flags.append(f"dirty={r['dirty_files']}")
        if r["ahead"]:
            flags.append(f"ahead={r['ahead']}")
        if r["behind"]:
            flags.append(f"behind={r['behind']}")
        flag_str = " ".join(flags) if flags else "clean"
        lines.append(f"  {name:<20} {r['branch']:<28} {r['head']}  [{flag_str}]")

    gh = report["github"]
    if not gh.get("skipped"):
        lines.append("")
        lines.append("[GitHub / CI]")
        prs = gh.get("open_prs")
        if isinstance(prs, list):
            if prs:
                pr_text = ", ".join(f"#{p['number']}({p['headRefName']})" for p in prs[:5])
            else:
                pr_text = "none"
            lines.append(f"  open PRs    : {pr_text}")
        smoke = gh.get("device_smoke_main")
        if smoke:
            lines.append(
                f"  device-smoke: {smoke['passed']}/{smoke['completed']} green on main "
                f"(latest={smoke['latest_conclusion']}, run {smoke['latest_id']})"
            )

    drift = report["drift"]
    lines.append("")
    lines.append("[Catalog & Docs]")
    lines.append(
        f"  catalog={drift['catalog_status']}  recipe={drift['pinned_recipe_id']}  "
        f"doc_mentions_drift={len(drift['version_drift_files'])}"
    )
    return "\n".join(lines)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read-only Amphora project status cockpit")
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_status = sub.add_parser("status", help="Print cross-repo runtime identity, git, CI, and drift status")
    p_status.add_argument("--offline", action="store_true", help="Skip GitHub CLI network checks")
    p_status.add_argument("--no-adb", action="store_true", help="Skip ADB device probe")
    p_status.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON output")
    p_status.add_argument("--strict", action="store_true", help="Exit 1 if any alerts are present")

    args = parser.parse_args(argv)
    if args.cmd == "status":
        report = collect_status(offline=args.offline, skip_adb=args.no_adb)
        if args.as_json:
            print(json.dumps(report, indent=2))
        else:
            print(render_human(report))
        if args.strict and report["alerts"]:
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
