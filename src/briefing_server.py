# 로컬 브리핑 API 및 UI 서빙 서버
from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import threading
from datetime import date
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

from src import ai_work
from src.net import AppError
from src.config import (
    APP_AUTHOR,
    APP_NAME,
    DEFAULT_CALENDAR_ID,
    DEFAULT_GEMINI_MODEL,
    DEFAULT_TASKLIST_ID,
    GITHUB_REPO,
    get_app_data_dir,
    get_bundle_dir,
    get_effective_version,
    get_hotpatch_dir,
    has_active_hotpatch,
    load_config,
    update_config,
)
from src.integrations import (
    GoogleCalendarClient,
    GoogleTasksClient,
    authorize_google_interactive,
    db_add,
    db_delete,
    db_list,
    db_update,
    export_backup_bundle,
    extract_content_from_file,
    extract_schedule_from_image,
    extract_schedule_items,
    get_connection_status,
    restore_local_backup,
)
from src.updater import apply_hotpatch, check_for_update, download_and_launch_installer

BRIEFING_PORT = 18766
MAX_BODY_BYTES = 40 * 1024 * 1024
_SERVER_LOCK = threading.Lock()
_SERVER_INSTANCE: ThreadingHTTPServer | None = None


class _LocalServer(ThreadingHTTPServer):
    daemon_threads = True
    # 윈도우의 SO_REUSEADDR은 이미 쓰는 포트에도 겹쳐 붙게 하므로 끈다.
    allow_reuse_address = sys.platform != "win32"


def _resolve_ui_path() -> Path:
    if has_active_hotpatch():
        hp = get_hotpatch_dir() / "briefing_ui.html"
        if hp.exists():
            return hp
    return get_bundle_dir() / "src" / "briefing_ui.html"


def _open_folder(path: Path) -> None:
    if sys.platform == "win32":
        os.startfile(str(path))  # type: ignore[attr-defined]
    elif sys.platform == "darwin":
        subprocess.Popen(["open", str(path)])
    else:
        subprocess.Popen(["xdg-open", str(path)])


class BriefingHandler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return

    def _send_json(self, obj: Any, code: int = 200) -> None:
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _send_html(self, html: str, code: int = 200) -> None:
        raw = html.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _read_json(self) -> dict[str, Any]:
        length = int(self.headers.get("Content-Length", "0") or "0")
        if length <= 0:
            return {}
        if length > MAX_BODY_BYTES:
            self.close_connection = True
            raise AppError("보낸 데이터가 너무 큽니다.")
        raw = self.rfile.read(length).decode("utf-8")
        data = json.loads(raw) if raw.strip() else {}
        if not isinstance(data, dict):
            raise AppError("요청 형식이 올바르지 않습니다.")
        return data

    def _is_local_request(self) -> bool:
        """이 위젯 화면에서 온 요청만 허용(다른 웹사이트가 로컬 주소로 보내는 요청 차단)."""
        port = self.server.server_address[1]
        allowed = {f"127.0.0.1:{port}", f"localhost:{port}"}
        if (self.headers.get("Host") or "").lower() not in allowed:
            return False
        origin = self.headers.get("Origin")
        if origin is not None and origin.lower() not in {f"http://{h}" for h in allowed}:
            return False
        if self.headers.get("Sec-Fetch-Site") in ("cross-site", "same-site"):
            return False
        if self.command == "POST":
            return (self.headers.get("Content-Type") or "").lower().startswith("application/json")
        return True

    def _dispatch(self, handler) -> None:
        try:
            if not self._is_local_request():
                self.close_connection = True
                self._send_json({"error": "허용되지 않은 요청입니다."}, code=403)
                return
            handler()
        except (ConnectionError, TimeoutError):
            self.close_connection = True  # 화면이 먼저 닫힌 경우
        except Exception as e:
            payload = {
                "error": str(e) or type(e).__name__,
                "code": getattr(e, "code", "error") if isinstance(e, AppError) else "error",
                "retryable": bool(getattr(e, "retryable", False)),
            }
            try:
                self._send_json(payload, code=500)
            except OSError:
                self.close_connection = True

    def do_GET(self) -> None:
        self._dispatch(self._handle_get)

    def do_POST(self) -> None:
        self._dispatch(self._handle_post)

    def _handle_get(self) -> None:
        path = urlparse(self.path).path
        if path in ("/", "/index.html"):
            ui_path = _resolve_ui_path()
            if ui_path.exists():
                self._send_html(ui_path.read_text(encoding="utf-8"))
            else:
                self._send_html("<h1>briefing_ui.html not found</h1>", code=404)
            return

        if path == "/api/meta":
            cfg = load_config()
            cal_id = cfg.get("calendar", {}).get("calendar_id") or DEFAULT_CALENDAR_ID
            tasklist_id = cfg.get("tasks", {}).get("tasklist_id") or DEFAULT_TASKLIST_ID
            ai_cfg = cfg.get("ai", {})
            w_cfg = cfg.get("widget", {})
            self._send_json(
                {
                    "today": date.today().isoformat(),
                    "config": {
                        "calendar_id": cal_id,
                        "tasklist_id": tasklist_id,
                        "gemini_api_key": ai_cfg.get("gemini_api_key", ""),
                        "gemini_model": ai_cfg.get("model") or DEFAULT_GEMINI_MODEL,
                        "opacity_idle": float(w_cfg.get("opacity_idle", 0.88)),
                        "always_on_top": bool(w_cfg.get("always_on_top", True)),
                        "clip_popup_enabled": bool(w_cfg.get("clip_popup_enabled", False)),
                        "onboarding_dismissed": bool(w_cfg.get("onboarding_dismissed", False)),
                        "github_repo": cfg.get("update", {}).get("github_repo") or GITHUB_REPO,
                        "app_name": APP_NAME,
                        "app_version": get_effective_version(),
                        "app_author": APP_AUTHOR,
                    },
                    "status": get_connection_status(),
                    "notes": db_list("notes"),
                    "history": db_list("history"),
                }
            )
            return

        if path == "/api/backup/export":
            cfg = load_config()
            cal_id = cfg.get("calendar", {}).get("calendar_id") or DEFAULT_CALENDAR_ID
            tasklist_id = cfg.get("tasks", {}).get("tasklist_id") or DEFAULT_TASKLIST_ID
            bundle = export_backup_bundle(cal_id, tasklist_id)
            raw = json.dumps(bundle, ensure_ascii=False, indent=2).encode("utf-8")
            fname = f"BC_Briefing_Backup_{date.today().strftime('%Y%m%d')}.json"
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Disposition", f'attachment; filename="{fname}"')
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(raw)
            return

        if path == "/api/update/check":
            self._send_json(check_for_update())
            return

        self._send_json({"error": "not found"}, code=404)

    def _handle_post(self) -> None:
        path = urlparse(self.path).path
        body = self._read_json()
        if path.startswith("/api/ai/"):
            self._send_json(ai_work.handle(path[len("/api/ai/"):], body))
            return
        cfg = load_config()
        cal_id = cfg.get("calendar", {}).get("calendar_id") or DEFAULT_CALENDAR_ID
        tasklist_id = cfg.get("tasks", {}).get("tasklist_id") or DEFAULT_TASKLIST_ID

        if path == "/api/backup/restore":
            counts = restore_local_backup(body)
            self._send_json({"ok": True, "counts": counts, "notes": db_list("notes"), "history": db_list("history")})
            return

        if path == "/api/update/install":
            if body.get("mode") == "hotpatch" and body.get("patch_url"):
                res = apply_hotpatch(
                    str(body.get("patch_url") or ""),
                    str(body.get("latest_version") or ""),
                )
            else:
                res = download_and_launch_installer(
                    str(body.get("download_url") or ""),
                    str(body.get("asset_name") or "BC_Briefing_Setup.exe"),
                )
            self._send_json(res)
            return

        if path == "/api/extract":
            text = str(body.get("text") or "")
            ai_cfg = cfg.get("ai", {})
            res = extract_schedule_items(
                text,
                gemini_api_key=ai_cfg.get("gemini_api_key", ""),
                model=ai_cfg.get("model") or DEFAULT_GEMINI_MODEL,
            )
            self._send_json(res)
            return

        if path == "/api/extract-image":
            data_url = str(body.get("image_base64") or "")
            mime = "image/png"
            if "," in data_url:
                hdr, b64_part = data_url.split(",", 1)
                if "image/jpeg" in hdr:
                    mime = "image/jpeg"
                elif "image/webp" in hdr:
                    mime = "image/webp"
            else:
                b64_part = data_url
            img_bytes = base64.b64decode(b64_part) if b64_part else b""
            ai_cfg = cfg.get("ai", {})
            res = extract_schedule_from_image(
                img_bytes,
                mime_type=mime,
                gemini_api_key=ai_cfg.get("gemini_api_key", ""),
                model=ai_cfg.get("model") or DEFAULT_GEMINI_MODEL,
            )
            self._send_json(res)
            return

        if path == "/api/extract-file":
            fname = str(body.get("filename") or "")
            b64_data = str(body.get("data_base64") or "")
            if "," in b64_data:
                b64_data = b64_data.split(",", 1)[1]
            raw_bytes = base64.b64decode(b64_data) if b64_data else b""
            parsed = extract_content_from_file(fname, raw_bytes)
            ai_cfg = cfg.get("ai", {})
            if parsed["kind"] == "image":
                res = extract_schedule_from_image(
                    parsed["image_bytes"],
                    mime_type=parsed.get("mime_type", "image/png"),
                    gemini_api_key=ai_cfg.get("gemini_api_key", ""),
                    model=ai_cfg.get("model") or DEFAULT_GEMINI_MODEL,
                )
            else:
                res = extract_schedule_items(
                    parsed.get("text", ""),
                    gemini_api_key=ai_cfg.get("gemini_api_key", ""),
                    model=ai_cfg.get("model") or DEFAULT_GEMINI_MODEL,
                )
            res["filename"] = fname
            self._send_json(res)
            return

        if path == "/api/tool":
            server = body.get("server")
            tool = body.get("tool")
            inp = body.get("input") or {}
            gc = GoogleCalendarClient(cal_id)
            gt = GoogleTasksClient(tasklist_id)

            if server == "Google Calendar":
                if tool == "list_events":
                    self._send_json(gc.list_events_mcp(inp))
                    return
                if tool == "create_event":
                    self._send_json(gc.create_event_mcp(inp))
                    return
                if tool == "update_event":
                    self._send_json(gc.update_event_mcp(inp))
                    return
                if tool == "delete_event":
                    self._send_json(gc.delete_event_mcp(inp))
                    return
            elif server in ("Google Tasks", "Todoist"):
                if tool == "find-tasks":
                    self._send_json(gt.find_tasks_mcp(inp))
                    return
                if tool == "add-tasks":
                    self._send_json(gt.add_tasks_mcp(inp))
                    return
                if tool == "update-tasks":
                    self._send_json(gt.update_tasks_mcp(inp))
                    return
                if tool == "complete-tasks":
                    self._send_json(gt.complete_tasks_mcp(inp))
                    return
                if tool == "uncomplete-tasks":
                    self._send_json(gt.uncomplete_tasks_mcp(inp))
                    return
                if tool == "delete-tasks":
                    self._send_json(gt.delete_tasks_mcp(inp))
                    return

            self._send_json({"error": f"지원하지 않는 도구: {server}/{tool}"}, code=400)
            return

        if path == "/api/notes":
            txt = (body.get("text") or "").strip()
            if not txt:
                self._send_json({"error": "메모 내용이 비어 있습니다."}, code=400)
                return
            item = db_add(
                "notes",
                {
                    "text": txt,
                    "createdAt": body.get("createdAt", ""),
                    "status": body.get("status", "open"),
                },
            )
            self._send_json({"ok": True, "item": item, "notes": db_list("notes")})
            return

        if path == "/api/notes/update":
            nid = str(body.get("id", ""))
            patch = body.get("patch") or {}
            item = db_update("notes", nid, patch)
            self._send_json({"ok": True, "item": item, "notes": db_list("notes")})
            return

        if path == "/api/notes/remove":
            db_delete("notes", str(body.get("id", "")))
            self._send_json({"ok": True, "notes": db_list("notes")})
            return

        if path == "/api/history":
            item = db_add("history", body)
            self._send_json({"ok": True, "item": item, "history": db_list("history")})
            return

        if path == "/api/history/remove":
            db_delete("history", str(body.get("id", "")))
            self._send_json({"ok": True, "history": db_list("history")})
            return

        if path == "/api/settings":
            def change(cfg: dict[str, Any]) -> None:
                if "calendar_id" in body:
                    cfg.setdefault("calendar", {})["calendar_id"] = (
                        body.get("calendar_id") or DEFAULT_CALENDAR_ID
                    ).strip()
                if "tasklist_id" in body:
                    cfg.setdefault("tasks", {})["tasklist_id"] = (
                        body.get("tasklist_id") or DEFAULT_TASKLIST_ID
                    ).strip()
                if "gemini_api_key" in body:
                    cfg.setdefault("ai", {})["gemini_api_key"] = str(body.get("gemini_api_key") or "").strip()
                if "opacity_idle" in body:
                    val = max(0.45, min(1.0, float(body["opacity_idle"])))
                    cfg.setdefault("widget", {})["opacity_idle"] = val
                if "always_on_top" in body:
                    cfg.setdefault("widget", {})["always_on_top"] = bool(body["always_on_top"])
                if "clip_popup_enabled" in body:
                    cfg.setdefault("widget", {})["clip_popup_enabled"] = bool(body["clip_popup_enabled"])
                if "onboarding_dismissed" in body:
                    cfg.setdefault("widget", {})["onboarding_dismissed"] = bool(body["onboarding_dismissed"])
                if "github_repo" in body:
                    cfg.setdefault("update", {})["github_repo"] = str(body["github_repo"] or "").strip()

            update_config(change)
            self._send_json({"ok": True, "status": get_connection_status()})
            return

        if path == "/api/auth/google":
            authorize_google_interactive()
            self._send_json({"ok": True, "status": get_connection_status()})
            return

        if path == "/api/open-appdata":
            _open_folder(get_app_data_dir())
            self._send_json({"ok": True})
            return

        self._send_json({"error": "not found"}, code=404)


def ensure_briefing_server() -> str:
    global _SERVER_INSTANCE
    with _SERVER_LOCK:
        if _SERVER_INSTANCE is None:
            # 포트가 바뀌면 화면에 저장된 상태를 잃으므로 예비 포트도 정해진 순서로 사용
            for port in (*range(BRIEFING_PORT, BRIEFING_PORT + 10), 0):
                try:
                    _SERVER_INSTANCE = _LocalServer(("127.0.0.1", port), BriefingHandler)
                    break
                except OSError:
                    if port == 0:
                        raise
            t = threading.Thread(target=_SERVER_INSTANCE.serve_forever, daemon=True)
            t.start()
        port = _SERVER_INSTANCE.server_address[1]
    return f"http://127.0.0.1:{port}/"
