# GitHub Releases 기반 자동 업데이트 확인 및 설치 실행 모듈
from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path
from typing import Any

from src.config import APP_VERSION, GITHUB_REPO, load_config


def _parse_ver(v: str) -> tuple[int, ...]:
    s = v.strip().lstrip("vV")
    parts = []
    for tok in s.split("."):
        num = "".join(ch for ch in tok if ch.isdigit())
        parts.append(int(num) if num else 0)
    return tuple(parts or [0])


def check_for_update() -> dict[str, Any]:
    cfg = load_config()
    repo = (cfg.get("update", {}).get("github_repo") or GITHUB_REPO or "").strip()
    if not repo or "/" not in repo:
        return {"has_update": False, "current_version": APP_VERSION, "configured": False}

    url = f"https://api.github.com/repos/{repo}/releases/latest"
    req = urllib.request.Request(
        url,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": f"BC-Briefing/{APP_VERSION}",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=8) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        latest_tag = str(data.get("tag_name") or "").strip()
        if not latest_tag:
            return {"has_update": False, "current_version": APP_VERSION, "configured": True}
        has_new = _parse_ver(latest_tag) > _parse_ver(APP_VERSION)
        download_url = ""
        asset_name = ""
        for asset in data.get("assets", []):
            name = str(asset.get("name") or "")
            if name.lower().endswith(".exe"):
                download_url = str(asset.get("browser_download_url") or "")
                asset_name = name
                break
        return {
            "has_update": has_new,
            "configured": True,
            "current_version": APP_VERSION,
            "latest_version": latest_tag.lstrip("vV"),
            "release_url": str(data.get("html_url") or ""),
            "download_url": download_url,
            "asset_name": asset_name,
            "notes": str(data.get("body") or "")[:300],
        }
    except Exception as e:
        return {
            "has_update": False,
            "configured": True,
            "current_version": APP_VERSION,
            "error": str(e),
        }


def download_and_launch_installer(download_url: str, asset_name: str = "BC_Briefing_Setup.exe") -> dict[str, Any]:
    if not download_url.startswith("https://"):
        raise ValueError("유효하지 않은 업데이트 다운로드 주소입니다.")
    safe_name = "".join(ch for ch in (asset_name or "BC_Briefing_Setup.exe") if ch.isalnum() or ch in "._-")
    if not safe_name.lower().endswith(".exe"):
        safe_name += ".exe"
    target = Path(tempfile.gettempdir()) / safe_name
    req = urllib.request.Request(download_url, headers={"User-Agent": f"BC-Briefing/{APP_VERSION}"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        target.write_bytes(resp.read())

    if sys.platform == "win32":
        os.startfile(str(target))  # type: ignore[attr-defined]
    else:
        subprocess.Popen(["xdg-open", str(target)])
    return {"ok": True, "path": str(target)}
