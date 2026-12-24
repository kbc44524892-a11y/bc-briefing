# 앱 설정 및 로컬 데이터 경로 관리 (BC 브리핑)
from __future__ import annotations

import json
import os
import sys
import threading
import time
from pathlib import Path
from typing import Any, Callable

APP_NAME = "BC 브리핑"
APP_VERSION = "2.7.2"
APP_AUTHOR = "김병철"
GITHUB_REPO = "kbc44524892-a11y/bc-briefing"

APP_DIR_NAME = "업무브리핑"
DEFAULT_CALENDAR_ID = "primary"
DEFAULT_TASKLIST_ID = "@default"
DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"

_CONFIG_LOCK = threading.RLock()

DEFAULT_CONFIG: dict[str, Any] = {
    "calendar": {
        "calendar_id": DEFAULT_CALENDAR_ID,
    },
    "tasks": {
        "tasklist_id": DEFAULT_TASKLIST_ID,
    },
    "ai": {
        "gemini_api_key": "",
        "model": DEFAULT_GEMINI_MODEL,
    },
    "update": {
        "github_repo": GITHUB_REPO,
    },
    "widget": {
        "x": None,
        "y": None,
        "h_anchor": None,
        "custom_width": None,
        "custom_height": None,
        "opacity_idle": 0.88,
        "opacity_hover": 1.0,
        "always_on_top": True,
        "clip_popup_enabled": False,
        "onboarding_dismissed": False,
    },
}


def get_bundle_dir() -> Path:
    """PyInstaller 실행 파일 내부 리소스 경로 또는 개발 환경 프로젝트 루트 반환."""
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS)  # type: ignore[attr-defined]
    return Path(__file__).resolve().parent.parent


def get_app_data_dir() -> Path:
    local_app = os.environ.get("LOCALAPPDATA")
    if local_app:
        d = Path(local_app) / APP_DIR_NAME
    else:
        d = Path.home() / f".{APP_DIR_NAME}"
    d.mkdir(parents=True, exist_ok=True)
    return d


def atomic_write_text(path: Path, text: str) -> None:
    """임시 파일에 쓴 뒤 교체해, 저장 도중 꺼져도 기존 파일이 깨지지 않게 함."""
    tmp = path.with_name(f"{path.name}.{os.getpid()}.{threading.get_ident()}.tmp")
    tmp.write_text(text, encoding="utf-8")
    for i in range(10):
        try:
            os.replace(tmp, path)
            return
        except PermissionError:
            # 백신 등이 파일을 잠깐 잡고 있는 경우
            if i == 9:
                tmp.unlink(missing_ok=True)
                raise
            time.sleep(0.05)


def keep_corrupt_copy(path: Path) -> None:
    """손상된 파일은 덮어쓰지 않고 이름을 바꿔 보관."""
    try:
        os.replace(path, path.with_name(f"{path.stem}.corrupt-{time.strftime('%Y%m%d-%H%M%S')}{path.suffix}"))
    except OSError:
        pass


def get_hotpatch_dir() -> Path:
    """초경량 핫패치(UI 등)가 저장되는 로컬 폴더."""
    d = get_app_data_dir() / "hotpatch"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _ver_tuple(v: str) -> tuple[int, ...]:
    s = v.strip().lstrip("vV")
    parts = []
    for tok in s.split("."):
        num = "".join(ch for ch in tok if ch.isdigit())
        parts.append(int(num) if num else 0)
    return tuple(parts or [0])


def has_active_hotpatch() -> bool:
    """핫패치 버전이 현재 설치된 APP_VERSION보다 실제로 최신일 때만 True. 구버전 핫패치는 자동 정리."""
    hdir = get_hotpatch_dir()
    ver_file = hdir / "version.txt"
    ui_file = hdir / "briefing_ui.html"
    if not ver_file.exists() or not ui_file.exists():
        return False
    try:
        hp_ver = ver_file.read_text(encoding="utf-8").strip()
        if hp_ver and _ver_tuple(hp_ver) > _ver_tuple(APP_VERSION):
            return True
        # 새 EXE 설치로 APP_VERSION이 핫패치보다 같거나 높아졌으면 구버전 핫패치 자동 삭제
        for f in (ui_file, ver_file):
            try:
                f.unlink(missing_ok=True)
            except OSError:
                pass
    except Exception:
        pass
    return False


def get_effective_version() -> str:
    """유효한 최신 핫패치가 적용되어 있으면 핫패치 버전을, 아니면 앱 기본 버전을 반환."""
    if has_active_hotpatch():
        try:
            v = (get_hotpatch_dir() / "version.txt").read_text(encoding="utf-8").strip()
            if v:
                return v
        except Exception:
            pass
    return APP_VERSION


def get_config_path() -> Path:
    return get_app_data_dir() / "config_v2.json"


def get_credentials_path() -> Path:
    """사용자 AppData의 credentials.json을 우선 사용하고, 없으면 EXE 내장본 사용."""
    user_cred = get_app_data_dir() / "credentials.json"
    if user_cred.exists():
        return user_cred
    bundled = get_bundle_dir() / "credentials.json"
    if bundled.exists():
        return bundled
    return user_cred


def get_token_path() -> Path:
    return get_app_data_dir() / "token.json"


def get_login_info_path() -> Path:
    return get_app_data_dir() / "login_info.json"


def get_db_path() -> Path:
    return get_app_data_dir() / "briefing_db.json"


def _deep_merge(base: dict[str, Any], override: dict[str, Any]) -> dict[str, Any]:
    out = {k: _deep_merge(v, {}) if isinstance(v, dict) else v for k, v in base.items()}
    for k, v in override.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = v
    return out


def load_config() -> dict[str, Any]:
    with _CONFIG_LOCK:
        path = get_config_path()
        if not path.exists():
            cfg = _deep_merge(DEFAULT_CONFIG, {})
            v1 = get_app_data_dir() / "config.json"
            if v1.exists():
                try:
                    old = json.loads(v1.read_text(encoding="utf-8"))
                    cal_id = old.get("calendar", {}).get("calendar_id")
                    if cal_id:
                        cfg["calendar"]["calendar_id"] = cal_id
                except Exception:
                    pass
            save_config(cfg)
            return cfg
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
        except ValueError:
            keep_corrupt_copy(path)
            raw = {}
        except OSError:
            raw = {}
        return _deep_merge(DEFAULT_CONFIG, raw if isinstance(raw, dict) else {})


def save_config(cfg: dict[str, Any]) -> None:
    with _CONFIG_LOCK:
        atomic_write_text(get_config_path(), json.dumps(cfg, ensure_ascii=False, indent=2))


def update_config(change: Callable[[dict[str, Any]], None]) -> dict[str, Any]:
    """최신 설정을 다시 읽어 필요한 값만 바꿔 저장(창 위치 저장이 다른 설정을 되돌리지 않도록)."""
    with _CONFIG_LOCK:
        cfg = load_config()
        change(cfg)
        save_config(cfg)
        return cfg
