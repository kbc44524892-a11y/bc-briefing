# GitHub Releases 기반 자동 업데이트 (초경량 핫패치 + 전체 설치기 지원)
from __future__ import annotations

import io
import json
import os
import subprocess
import sys
import tempfile
import urllib.request
import zipfile
from pathlib import Path
from typing import Any

from src.config import GITHUB_REPO, get_effective_version, get_hotpatch_dir, load_config


def _parse_ver(v: str) -> tuple[int, ...]:
    s = v.strip().lstrip("vV")
    parts = []
    for tok in s.split("."):
        num = "".join(ch for ch in tok if ch.isdigit())
        parts.append(int(num) if num else 0)
    return tuple(parts or [0])


def check_for_update() -> dict[str, Any]:
    cfg = load_config()
    cur_ver = get_effective_version()
    repo = (cfg.get("update", {}).get("github_repo") or GITHUB_REPO or "").strip()
    if not repo or "/" not in repo:
        return {"has_update": False, "current_version": cur_ver, "configured": False}

    url = f"https://api.github.com/repos/{repo}/releases/latest"
    req = urllib.request.Request(
        url,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": f"BC-Briefing/{cur_ver}",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        latest_tag = str(data.get("tag_name") or "").strip()
        if not latest_tag:
            return {"has_update": False, "current_version": cur_ver, "configured": True}

        latest_ver = latest_tag.lstrip("vV")
        has_new = _parse_ver(latest_ver) > _parse_ver(cur_ver)

        patch_url = ""
        exe_url = ""
        exe_name = ""
        for asset in data.get("assets", []):
            name = str(asset.get("name") or "")
            dl = str(asset.get("browser_download_url") or "")
            low = name.lower()
            if low == "patch.zip":
                patch_url = dl
            elif low.endswith(".exe"):
                exe_url = dl
                exe_name = name

        # 소규모 UI 패치(patch.zip)가 있으면 1초 초경량 업데이트 우선 사용
        mode = "hotpatch" if patch_url else "installer"
        return {
            "has_update": has_new,
            "configured": True,
            "mode": mode,
            "current_version": cur_ver,
            "latest_version": latest_ver,
            "release_url": str(data.get("html_url") or ""),
            "patch_url": patch_url,
            "download_url": exe_url,
            "asset_name": exe_name,
            "notes": str(data.get("body") or "")[:300],
        }
    except Exception as e:
        return {
            "has_update": False,
            "configured": True,
            "current_version": cur_ver,
            "error": str(e),
        }


def apply_hotpatch(patch_url: str, latest_version: str) -> dict[str, Any]:
    """수십 KB짜리 patch.zip만 내려받아 핫패치 폴더에 즉시 반영 (설치 마법사 없음)."""
    if not patch_url.startswith("https://"):
        raise ValueError("유효하지 않은 패치 주소입니다.")
    cur_ver = get_effective_version()
    req = urllib.request.Request(patch_url, headers={"User-Agent": f"BC-Briefing/{cur_ver}"})
    with urllib.request.urlopen(req, timeout=20) as resp:
        raw = resp.read()

    hdir = get_hotpatch_dir()
    applied: list[str] = []
    with zipfile.ZipFile(io.BytesIO(raw), "r") as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            fname = Path(info.filename).name
            if fname == "briefing_ui.html":
                (hdir / "briefing_ui.html").write_bytes(zf.read(info))
                applied.append(fname)

    if not applied:
        raise RuntimeError("패치 파일에 적용할 UI 리소스가 없습니다.")
    (hdir / "version.txt").write_text(latest_version.strip().lstrip("vV"), encoding="utf-8")
    return {"ok": True, "mode": "hotpatch", "applied": applied, "version": latest_version}


def download_and_launch_installer(download_url: str, asset_name: str = "BC_Briefing_Setup.exe") -> dict[str, Any]:
    if not download_url.startswith("https://"):
        raise ValueError("유효하지 않은 업데이트 다운로드 주소입니다.")
    cur_ver = get_effective_version()
    safe_name = "".join(ch for ch in (asset_name or "BC_Briefing_Setup.exe") if ch.isalnum() or ch in "._-")
    if not safe_name.lower().endswith(".exe"):
        safe_name += ".exe"
    target = Path(tempfile.gettempdir()) / safe_name
    req = urllib.request.Request(download_url, headers={"User-Agent": f"BC-Briefing/{cur_ver}"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        target.write_bytes(resp.read())

    if sys.platform == "win32":
        os.startfile(str(target))  # type: ignore[attr-defined]
    else:
        subprocess.Popen(["xdg-open", str(target)])
    return {"ok": True, "mode": "installer", "path": str(target)}
