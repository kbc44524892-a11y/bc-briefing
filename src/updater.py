# GitHub Releases 기반 자동 업데이트 (초경량 핫패치 + 전체 설치기 지원)
from __future__ import annotations

import hashlib
import io
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path
from typing import Any

from src import net
from src.config import (
    APP_VERSION,
    GITHUB_REPO,
    _ver_tuple as _parse_ver,
    atomic_write_text,
    get_effective_version,
    get_hotpatch_dir,
    load_config,
)

# 설치 창 없이 조용히 설치. 설치 후 재실행은 설치 스크립트의 [Run] 항목이 맡는다.
SILENT_INSTALL_ARGS = [
    "/VERYSILENT",
    "/SUPPRESSMSGBOXES",
    "/NORESTART",
    "/CLOSEAPPLICATIONS",
    "/RESTARTAPPLICATIONS",
]

# 최근 업데이트 확인에서 받은 파일별 SHA-256 (내려받은 파일이 원본과 같은지 확인용)
_ASSET_SHA256: dict[str, str] = {}


def _repo() -> str:
    return (load_config().get("update", {}).get("github_repo") or GITHUB_REPO or "").strip()


def _check_release_url(url: str) -> None:
    """이 프로그램의 GitHub 릴리스 파일만 내려받도록 제한."""
    if not re.match(rf"https://github\.com/{re.escape(_repo())}/releases/download/[^?#]+$", url, re.I):
        raise net.AppError("유효하지 않은 업데이트 주소입니다.")


def _verify_sha256(url: str, actual: str) -> None:
    expected = _ASSET_SHA256.get(url)
    if expected and expected != actual:
        raise net.AppError("내려받은 파일이 원본과 달라 설치를 중단했습니다. 다시 시도해 주세요.")


def check_for_update() -> dict[str, Any]:
    cur_ver = get_effective_version()
    repo = _repo()
    if not repo or "/" not in repo:
        return {"has_update": False, "current_version": cur_ver, "configured": False}

    url = f"https://api.github.com/repos/{repo}/releases/latest"
    try:
        resp = net.request(
            "GET",
            url,
            headers={"Accept": "application/vnd.github+json", "User-Agent": f"BC-Briefing/{cur_ver}"},
        )
        if resp.status_code != 200:
            raise net.ApiError(f"업데이트 확인 실패(HTTP {resp.status_code})", resp.status_code)
        data = resp.json()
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
            digest = str(asset.get("digest") or "")
            if digest.startswith("sha256:"):
                _ASSET_SHA256[dl] = digest[7:].lower()
            if low == "patch.zip":
                patch_url = dl
            elif low.endswith(".exe"):
                exe_url = dl
                exe_name = name

        # 화면 패치(patch.zip)는 설치된 프로그램과 앞 두 자리 버전이 같을 때만 사용한다.
        # 버전대가 다르면 프로그램 본체도 바뀐 것이므로 화면만 덮으면 안 된다.
        if _parse_ver(latest_ver)[:2] != _parse_ver(APP_VERSION)[:2]:
            patch_url = ""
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
    _check_release_url(patch_url)
    version = latest_version.strip().lstrip("vV")
    if _parse_ver(version)[:2] != _parse_ver(APP_VERSION)[:2]:
        raise net.AppError("이 패치는 현재 설치된 버전에 적용할 수 없습니다. 설치 파일로 업데이트해 주세요.")
    resp = net.request("GET", patch_url, headers={"User-Agent": f"BC-Briefing/{get_effective_version()}"})
    if resp.status_code != 200:
        raise net.ApiError(f"패치 파일을 받지 못했습니다(HTTP {resp.status_code}).", resp.status_code)
    raw = resp.content
    _verify_sha256(patch_url, hashlib.sha256(raw).hexdigest())

    html = None
    with zipfile.ZipFile(io.BytesIO(raw), "r") as zf:
        for info in zf.infolist():
            if not info.is_dir() and Path(info.filename).name == "briefing_ui.html":
                html = zf.read(info).decode("utf-8")
    if not html or "</html>" not in html:
        raise net.AppError("패치 파일에 적용할 화면 파일이 없거나 손상되었습니다.")

    hdir = get_hotpatch_dir()
    atomic_write_text(hdir / "briefing_ui.html", html)
    atomic_write_text(hdir / "version.txt", version)
    return {"ok": True, "mode": "hotpatch", "applied": ["briefing_ui.html"], "version": version}


def download_and_launch_installer(download_url: str, asset_name: str = "BC_Briefing_Setup.exe") -> dict[str, Any]:
    _check_release_url(download_url)
    safe_name = "".join(ch for ch in (asset_name or "BC_Briefing_Setup.exe") if ch.isalnum() or ch in "._-")
    if not safe_name.lower().endswith(".exe"):
        safe_name += ".exe"
    target = Path(tempfile.mkdtemp(prefix="bc_briefing_update_")) / safe_name
    digest = hashlib.sha256()
    try:
        with net.request(
            "GET",
            download_url,
            headers={"User-Agent": f"BC-Briefing/{get_effective_version()}"},
            stream=True,
            timeout=(net.CONNECT_TIMEOUT, 60),
        ) as resp:
            if resp.status_code != 200:
                raise net.ApiError(f"설치 파일을 받지 못했습니다(HTTP {resp.status_code}).", resp.status_code)
            with target.open("wb") as f:
                for chunk in resp.iter_content(1024 * 1024):
                    f.write(chunk)
                    digest.update(chunk)
        _verify_sha256(download_url, digest.hexdigest())
    except (OSError, net.AppError) as e:  # requests의 통신 예외도 OSError 계열
        target.unlink(missing_ok=True)
        if isinstance(e, net.AppError):
            raise
        raise net.NetworkError("설치 파일을 받는 중 연결이 끊어졌습니다. 다시 시도해 주세요.") from e

    if sys.platform == "win32":
        # 설치 후 새로 켜질 프로그램이 지금 실행 중인 프로그램의 내부 환경값을 물려받지 않게 함
        env = dict(os.environ, PYINSTALLER_RESET_ENVIRONMENT="1")
        subprocess.Popen([str(target), *SILENT_INSTALL_ARGS], cwd=str(target.parent), env=env, close_fds=True)
    else:
        subprocess.Popen(["xdg-open", str(target)])
    return {"ok": True, "mode": "installer", "path": str(target)}
