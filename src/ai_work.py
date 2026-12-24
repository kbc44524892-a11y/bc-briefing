# AI 업무관리: 할 일을 어느 AI로 보낼지 정하고, 그 앱을 열고, 진행 상태를 읽는다.
# 모든 자료는 이 PC에만 저장한다. 다른 앱의 상태 파일은 읽기만 한다.
from __future__ import annotations

import json
import os
import re
import sqlite3
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any
from urllib.parse import quote

from src import claude_sidebar
from src.config import atomic_write_text, get_app_data_dir, keep_corrupt_copy
from src.net import AppError

_LOCK = threading.RLock()
KINDS = ("claude_project", "claude_session", "antigravity", "gemini")
SELF = "self"  # AI 없이 직접 하는 일
_TITLE_SUFFIX = re.compile(r"\s[—–-]\sClaude(?: Code)?$")
_REF_RULES = {
    "claude_project": re.compile(r"^(chan_\w{6,120}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$"),
    "claude_session": re.compile(r"^local_[0-9a-f-]{36}$"),
    "antigravity": re.compile(r"^[\w-]{6,80}$"),
    "gemini": re.compile(r"^$"),
}


# ---------- 저장 ----------
def _path() -> Path:
    return get_app_data_dir() / "ai_work.json"


def _load() -> dict[str, Any]:
    data: Any = {}
    p = _path()
    if p.exists():
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
        except ValueError:
            keep_corrupt_copy(p)
    if not isinstance(data, dict):
        data = {}
    out = {"enabled": False, "ask_report": True, "targets": [], "jobs": [], "learned": {}}
    out.update(data)
    return out


def _save(data: dict[str, Any]) -> None:
    atomic_write_text(_path(), json.dumps(data, ensure_ascii=False, indent=2))


def report_dir() -> Path:
    # AppData는 앱마다 따로 보일 수 있어(스토어 앱) 사용자 폴더에 둔다.
    return Path.home() / ".bc-briefing" / "ai_status"


# ---------- 배분 규칙 ----------
def norm_title(title: str) -> str:
    """같은 업무를 다시 알아보도록 날짜 꼬리표와 공백을 뗀 제목."""
    t = re.sub(r"\(\s*\d{1,2}/\d{1,2}[^)]*\)", " ", title or "")
    return re.sub(r"\s+", " ", t).strip().lower()


def suggest(title: str, data: dict[str, Any]) -> str:
    key = norm_title(title)
    ids = {t["id"] for t in data["targets"]}
    learned = data["learned"].get(key)
    if learned == SELF or learned in ids:
        return learned
    best, best_len = "", 0
    flat = key.replace(" ", "")
    for t in data["targets"]:
        for word in t.get("keywords", []):
            w = word.lower().replace(" ", "")
            if w and w in flat and len(w) > best_len:
                best, best_len = t["id"], len(w)
    return best


# ---------- 보낼 곳 ----------
def parse_claude_address(text: str) -> tuple[str, str]:
    """붙여 넣은 클로드 주소에서 (종류, 번호)를 뽑는다."""
    s = (text or "").strip()
    m = re.search(r"\b(chan_\w{6,120})", s)
    if m:
        return "claude_project", m.group(1)
    m = re.search(r"claude\.ai/project/([0-9a-f-]{36})", s)
    if m:
        return "claude_project", m.group(1)
    m = re.search(r"\b(local_[0-9a-f-]{36})", s)
    if m:
        return "claude_session", m.group(1)
    raise AppError("클로드 프로젝트 주소가 아닙니다. claude.ai에서 프로젝트를 연 뒤 주소창 전체를 복사해 주세요.")


def target_url(t: dict[str, Any]) -> str:
    kind, ref = t.get("kind"), str(t.get("ref") or "")
    rule = _REF_RULES.get(str(kind))
    if rule is None or not rule.match(ref):
        raise AppError("등록된 주소가 올바르지 않습니다. 설정에서 다시 등록해 주세요.")
    if kind == "claude_project":
        base = "claude://claude.ai/epitaxy/project/" if ref.startswith("chan_") else "claude://claude.ai/project/"
        return base + ref
    if kind == "claude_session":
        return "claude://claude.ai/epitaxy/" + ref
    if kind == "antigravity":
        return "antigravity://open?project=" + quote(ref)
    app = gemini_app()
    return str(app) if app else "https://gemini.google.com/app"


def gemini_app() -> Path | None:
    """제미나이 PC 앱. 없으면 인터넷 창으로 연다."""
    p = Path(os.environ.get("LOCALAPPDATA") or "") / "Google" / "Gemini" / "Gemini.exe"
    return p if sys.platform == "win32" and p.is_absolute() and p.exists() else None


def gemini_answer_at() -> float:
    """제미나이 앱이 마지막으로 보낸 답변 알림의 시각(초). 없으면 0.

    윈도우 알림 기록에서 제목과 시각만 쓴다. 예약 일정 알림은 제목이 달라 빠진다.
    """
    db = Path(os.environ.get("LOCALAPPDATA") or "") / "Microsoft" / "Windows" / "Notifications" / "wpndatabase.db"
    if not db.exists():
        return 0.0
    try:
        con = sqlite3.connect(f"{db.as_uri()}?mode=ro", uri=True, timeout=1)
        try:
            row = con.execute(
                "select max(n.ArrivalTime) from Notification n join NotificationHandler h on h.RecordId = n.HandlerId "
                "where h.PrimaryId = 'com.google.gemini.windows' "
                "and cast(n.Payload as text) like '%>Gemini</text>%'"
            ).fetchone()
        finally:
            con.close()
    except sqlite3.Error:
        return 0.0
    return row[0] / 1e7 - 11644473600 if row and row[0] else 0.0


def launch(url: str) -> None:
    try:
        if sys.platform == "win32":
            os.startfile(url)  # type: ignore[attr-defined]
        else:
            raise OSError
    except OSError as e:
        app = "안티그래비티" if url.startswith("antigravity:") else "클로드" if url.startswith("claude:") else "브라우저"
        raise AppError(f"{app}를 열지 못했습니다. 이 PC에 앱이 설치되어 있는지 확인해 주세요.") from e


def claude_windows() -> list[tuple[int, str]]:
    """클로드 앱 창들의 (창 번호, 떠 있는 프로젝트·대화 이름)."""
    if sys.platform != "win32":
        return []
    import ctypes
    from ctypes import wintypes

    user32, k32 = ctypes.WinDLL("user32"), ctypes.WinDLL("kernel32")
    k32.OpenProcess.restype = wintypes.HANDLE
    k32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    k32.QueryFullProcessImageNameW.argtypes = [
        wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)
    ]
    k32.CloseHandle.argtypes = [wintypes.HANDLE]
    found: list[tuple[int, str]] = []

    @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    def visit(hwnd, _):
        if not user32.IsWindowVisible(hwnd):
            return True
        buf = ctypes.create_unicode_buffer(512)
        user32.GetWindowTextW(hwnd, buf, 512)
        if not _TITLE_SUFFIX.search(buf.value):
            return True
        pid = wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        h = k32.OpenProcess(0x1000, False, pid.value)
        if h:
            exe = ctypes.create_unicode_buffer(1024)
            size = wintypes.DWORD(1024)
            if k32.QueryFullProcessImageNameW(h, 0, exe, ctypes.byref(size)) and exe.value.lower().endswith("\\claude.exe"):
                found.append((hwnd, _TITLE_SUFFIX.sub("", buf.value).strip()))
            k32.CloseHandle(h)
        return True

    user32.EnumWindows(visit, 0)
    return found


def claude_window_title() -> str:
    """맨 앞 클로드 창에 떠 있는 이름. 못 찾으면 빈 글자."""
    return next((title for _hwnd, title in claude_windows()), "")


def _wait_claude_title(want: str = "", seconds: float = 5.0, before: str = "") -> str:
    """원하는 이름이 뜨면 바로, 아니면 이름이 2초쯤 그대로일 때 돌려준다(before 그대로면 끝까지 기다림)."""
    end = time.monotonic() + seconds
    last, since = "", time.monotonic()
    while time.monotonic() < end:
        time.sleep(0.25)
        cur = claude_window_title()
        if want and cur == want:
            return cur
        if cur != last:
            last, since = cur, time.monotonic()
        elif cur and cur != before and time.monotonic() - since >= 2.0:
            break
    return last


def antigravity_projects() -> list[dict[str, str]]:
    out = []
    for p in (Path.home() / ".gemini" / "config" / "projects").glob("*.json"):
        try:
            j = json.loads(p.read_text(encoding="utf-8"))
            if j.get("id") and j.get("name"):
                out.append({"ref": str(j["id"]), "name": str(j["name"])})
        except (OSError, ValueError, AttributeError):
            continue
    return sorted(out, key=lambda x: x["name"])


def _claude_sessions_raw() -> list[dict[str, Any]]:
    out = []
    for p in (Path.home() / ".claude" / "sessions").glob("*.json"):
        try:
            j = json.loads(p.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if isinstance(j, dict) and _REF_RULES["claude_session"].match(str(j.get("hostSessionId") or "")):
            out.append(j)
    return out


def claude_sessions() -> list[dict[str, str]]:
    seen = {}
    for j in _claude_sessions_raw():
        folder = Path(str(j.get("cwd") or "")).name
        seen[j["hostSessionId"]] = {"ref": j["hostSessionId"], "name": str(j.get("name") or folder or "이름 없는 대화")}
    return sorted(seen.values(), key=lambda x: x["name"])


def claude_projects() -> list[dict[str, str]]:
    """클로드 앱 왼쪽 목록에 보이는 프로젝트."""
    return [{"ref": ref, "name": p["name"]} for ref, p in claude_sidebar.read(wait=6.0).items()]


def _keywords(value: Any) -> list[str]:
    parts = value if isinstance(value, list) else re.split(r"[,\n]", str(value or ""))
    return list(dict.fromkeys(str(x).strip() for x in parts if str(x).strip()))[:20]


def add_target(body: dict[str, Any]) -> dict[str, Any]:
    kind = str(body.get("kind") or "")
    name = str(body.get("name") or "").strip()
    title = ""
    if kind == "claude":
        kind, ref = parse_claude_address(str(body.get("address") or ""))
    else:
        ref = str(body.get("ref") or "")
    if kind not in KINDS or not _REF_RULES[kind].match(ref):
        raise AppError("보낼 곳을 고르거나 주소를 붙여 넣어 주세요.")
    with _LOCK:
        if any(t["kind"] == kind and t["ref"] == ref for t in _load()["targets"]):
            raise AppError("이미 등록된 곳입니다.")
    if kind == "claude_project" and body.get("picked") and name:
        title = name  # 목록에서 고른 이름은 앱에 적힌 그대로다
        name = str(body.get("label") or "").strip() or name
    elif kind == "claude_project":
        before = claude_window_title()
        launch(target_url({"kind": kind, "ref": ref}))
        title = _wait_claude_title(seconds=6.0, before=before)
        name = name or title
        if not name:
            raise AppError("이름을 알아내지 못했습니다. 이름 칸에 프로젝트 이름을 적고 다시 눌러 주세요.")
    if kind == "gemini":
        name = name or "제미나이"
    t = {
        "id": uuid.uuid4().hex[:12], "kind": kind, "ref": ref, "name": name or "이름 없음",
        "title": title, "keywords": _keywords(body.get("keywords")),
    }
    with _LOCK:
        data = _load()
        data["targets"].append(t)
        _save(data)
    return t


def update_target(tid: str, body: dict[str, Any]) -> None:
    with _LOCK:
        data = _load()
        for t in data["targets"]:
            if t["id"] == tid:
                if str(body.get("name") or "").strip():
                    t["name"] = str(body["name"]).strip()
                if "keywords" in body:
                    t["keywords"] = _keywords(body["keywords"])
        _save(data)


def remove_target(tid: str) -> None:
    with _LOCK:
        data = _load()
        for t in data["targets"]:
            if t["id"] == tid:
                data.get("pending", {}).pop(t["ref"], None)
        data["targets"] = [t for t in data["targets"] if t["id"] != tid]
        data["learned"] = {k: v for k, v in data["learned"].items() if v != tid}
        _save(data)


def set_options(body: dict[str, Any]) -> None:
    with _LOCK:
        data = _load()
        for k in ("enabled", "ask_report"):
            if k in body:
                data[k] = bool(body[k])
        _save(data)


def assign(title: str, tid: str) -> None:
    """고른 곳을 기억해 다음에 같은 제목이면 먼저 추천한다."""
    with _LOCK:
        data = _load()
        if tid != SELF and not any(t["id"] == tid for t in data["targets"]):
            data["learned"].pop(norm_title(title), None)
        else:
            data["learned"][norm_title(title)] = tid
        _save(data)


# ---------- 보내기 ----------
def _find(items: list[dict[str, Any]], iid: str, what: str) -> dict[str, Any]:
    for x in items:
        if x["id"] == iid:
            return x
    raise AppError(f"{what}을(를) 찾지 못했습니다. 새로고침해 주세요.")


def build_prompt(job: dict[str, Any], detail: str, ask_report: bool) -> str:
    lines = [job["title"]]
    if job.get("due"):
        lines.append(f"기한: {job['due']}")
    if detail and job["kind"] != "gemini":  # 웹 서비스로는 제목과 기한만 보낸다
        lines += ["", "메모:", detail[:1500]]
    if ask_report and job["kind"] in ("claude_project", "antigravity"):
        lines += [
            "",
            f"(나에게 물어볼 것이 생기거나 일이 끝날 때마다, 이 PC의 {report_dir() / (job['id'] + '.txt')} 파일을 "
            "새로 써 줘. '질문: ' 또는 '완료: '로 시작하는 쉬운 한 문장이면 돼. 개인정보는 쓰지 마.)",
        ]
    return "\n".join(lines)


def send(body: dict[str, Any]) -> dict[str, Any]:
    key, title = str(body.get("key") or ""), str(body.get("title") or "").strip()
    if not key or not title:
        raise AppError("보낼 업무가 비어 있습니다.")
    with _LOCK:
        data = _load()
        t = _find(data["targets"], str(body.get("target") or ""), "보낼 곳")
        url = target_url(t)
        job = {
            "id": uuid.uuid4().hex[:10], "key": key, "title": title, "due": str(body.get("due") or ""),
            "target": t["id"], "target_name": t["name"], "kind": t["kind"], "ref": t["ref"],
            "state": "sent", "note": "", "manual": False, "sent_at": time.time(),
        }
        if t["kind"] == "claude_project":
            # 보내기 전부터 떠 있던 표시는 이 업무의 답이 아니므로 적어 둔다
            mark = claude_sidebar.read().get(t["ref"])
            if mark and mark["state"] == "check":
                job["old_mark"] = mark["text"]
        prompt = job["prompt"] = build_prompt(job, str(body.get("detail") or "").strip(), data["ask_report"])
        report_dir().mkdir(parents=True, exist_ok=True)
        launch(url)
        data["jobs"] = [j for j in data["jobs"] if j["key"] != key] + [job]
        _clean_reports({j["id"] for j in data["jobs"]})
        data["learned"][norm_title(title)] = t["id"]
        data.get("pending", {}).pop(t["ref"], None)
        _save(data)
    return {"job": job, "prompt": prompt, "target": t}


def _clean_reports(keep: set[str]) -> None:
    """목록에서 뺀 일에 나중에 적힌 한 줄은 하루 뒤 지운다."""
    for p in report_dir().glob("*.txt"):
        try:
            if re.fullmatch(r"[0-9a-f]{10}", p.stem) and p.stem not in keep and time.time() - p.stat().st_mtime > 86400:
                p.unlink()
        except OSError:
            continue


def open_job(jid: str) -> dict[str, Any]:
    data = _load()
    job = _find(data["jobs"], jid, "업무")
    launch(target_url(job))
    if job["kind"] == "gemini":
        _ack_gemini()
    return next((t for t in data["targets"] if t["id"] == job["target"]), {"id": "", "name": job["target_name"], "kind": job["kind"]})


def verify_opened(tid: str) -> dict[str, Any]:
    """등록한 프로젝트가 맞게 열렸는지 창 이름으로 확인."""
    t = next((x for x in _load()["targets"] if x["id"] == tid), None)
    if not t or t["kind"] != "claude_project" or not t.get("title"):
        return {"result": "unknown"}
    got = _wait_claude_title(t["title"])
    if not got:
        return {"result": "unknown"}
    return {"result": "ok" if got == t["title"] else "other", "opened": got}


def set_job_state(jid: str, state: str) -> None:
    if state not in ("sent", "working", "check"):
        raise AppError("알 수 없는 상태입니다.")
    with _LOCK:
        data = _load()
        job = _find(data["jobs"], jid, "업무")
        job.pop("reminded", None)
        job.update(state=state, manual=True, note="", wait_at=time.time(), note_ack=job.get("note_at", 0))
        _save(data)


def _ack_gemini() -> None:
    """지금까지 온 제미나이 답변은 본 것으로 적어 둔다."""
    with _LOCK:
        data = _load()
        data["gemini_ack"] = time.time()
        _save(data)


def _ack_target(tid: str) -> None:
    """[다 봤어요]: 맡기지 않은 일의 답을 목록에서 뺀다."""
    with _LOCK:
        data = _load()
        t = _find(data["targets"], tid, "보낼 곳")
        if t["kind"] == "gemini":
            data["gemini_ack"] = time.time()
        else:
            data.get("pending", {}).pop(t["ref"], None)
            mark = claude_sidebar.read().get(t["ref"])
            if mark and mark["state"] == "check":
                data.setdefault("mark_ack", {})[t["ref"]] = mark["text"]
        _save(data)


def remove_job(jid: str) -> None:
    with _LOCK:
        data = _load()
        if any(j["id"] == jid and j["kind"] == "gemini" for j in data["jobs"]):
            data["gemini_ack"] = time.time()
        for j in data["jobs"]:
            if j["id"] == jid and j["kind"] == "claude_project":
                # 끝낸 일이 남긴 표시는 새 글로 다시 알리지 않는다
                mark = claude_sidebar.read().get(j["ref"])
                if mark and mark["state"] == "check":
                    data.setdefault("mark_ack", {})[j["ref"]] = mark["text"]
        data["jobs"] = [j for j in data["jobs"] if j["id"] != jid]
        _save(data)
    if re.fullmatch(r"[0-9a-f]{10}", jid):
        (report_dir() / f"{jid}.txt").unlink(missing_ok=True)


# ---------- 상태 읽기 ----------
_HIDDEN = ("seen", "old_mark", "mark_n", "note_at", "note_ack", "wait_at", "reminded")  # 화면에 보내지 않는 기록
_MARKS: dict[str, str] = {}  # 프로젝트별로 마지막에 알린 표시


def _antigravity_rows(project_ids: set[str], since: float) -> list[tuple[str, str, str]]:
    stamp = datetime.fromtimestamp(since, timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
    rows: list[tuple[str, str, str]] = []
    for d in ("antigravity", "antigravity-cli"):
        db = Path.home() / ".gemini" / d / "conversation_summaries.db"
        if not db.exists():
            continue
        try:
            con = sqlite3.connect(f"{db.as_uri()}?mode=ro", uri=True, timeout=0.5)
            try:
                rows += con.execute(
                    "select project_id, status, last_user_input_time from conversation_summaries "
                    "where parent_conversation_id = '' and last_user_input_time >= ? "
                    "order by last_user_input_time desc limit 200",
                    (stamp,),
                ).fetchall()
            finally:
                con.close()
        except sqlite3.Error:
            continue
    return sorted((r for r in rows if r[0] in project_ids), key=lambda r: r[2], reverse=True)


def _report_note(job: dict[str, Any]) -> str | None:
    """AI가 적어 둔 한 줄. 이미 보고 넘어간 줄은 다시 쓰지 않는다."""
    p = report_dir() / f"{job['id']}.txt"
    try:
        st = p.stat()
        if st.st_mtime <= job.get("note_ack", 0):
            return None
        text = "확인할 내용이 있습니다" if st.st_size > 20000 else p.read_text(encoding="utf-8-sig", errors="replace").strip()
    except OSError:
        return None
    if not text:
        return None
    if st.st_mtime > job.get("note_at", 0) > job.get("note_ack", 0) and job["state"] == "check":
        job["more"] = True  # 아직 안 본 사이에 새로 물어봄
    job["note_at"] = st.st_mtime
    return text.splitlines()[-1].strip()[:300]


def _has_fresh_note(job: dict[str, Any]) -> bool:
    try:
        st = (report_dir() / f"{job['id']}.txt").stat()
    except OSError:
        return False
    return st.st_size > 0 and st.st_mtime > job.get("note_ack", 0)


_SESSION_FILES: dict[str, Path] = {}


def _session_note(job: dict[str, Any]) -> str:
    """클로드 코드 대화가 마지막에 남긴 요약 한 줄. 없으면 빈 글자."""
    ref = job["ref"]
    p = _SESSION_FILES.get(ref)
    if p is None:
        roots = [Path(os.environ.get("LOCALAPPDATA") or "") / "Claude-Data",
                 Path(os.environ.get("APPDATA") or "") / "Claude" / "claude-code-sessions"]
        p = next((f for r in roots if r.is_absolute() and r.is_dir() for f in r.rglob(f"{ref}.json")), None)
        if p is None:
            return ""
        _SESSION_FILES[ref] = p
    try:
        d = json.loads(p.read_text(encoding="utf-8"))
        if float(d.get("lastTurnEdgeAt") or 0) / 1000 < job["sent_at"]:
            return ""
        s = d.get("postTurnSummary") or {}
        ask, done = str(s.get("needs_action") or "").strip(), str(s.get("status_detail") or "").strip()
    except (OSError, ValueError, TypeError, AttributeError):
        return ""
    return ("질문: " + ask if ask else "완료: " + done if done else "")[:300]


def _project_state(job: dict[str, Any], p: dict[str, str]) -> tuple[str, str] | None:
    """클로드 목록의 표시 → 업무 상태."""
    if p["state"] == "check":
        if job.get("old_mark") == p["text"]:
            return None
        n = sum(int(x) for x in re.findall(r"\d+", p["text"]))
        if n > job.get("mark_n", 0) > 0:
            job["more"] = True  # 안 본 사이에 새 글이 더 옴
        job["mark_n"] = n
        return "check", p["text"]
    job.pop("old_mark", None)
    job.pop("mark_n", None)
    if p["state"] == "working":
        return "working", ""
    # 표시가 사라짐 = 사용자가 클로드에서 봄
    if job["state"] in ("check", "read") and not job.get("manual"):
        return "read", ""
    job.pop("seen", None)  # 같은 표시가 다시 떠도 새 답으로 본다
    return None


def _gemini_state(job: dict[str, Any], answer_at: float, ack: float) -> tuple[str, str] | None:
    if answer_at <= job["sent_at"]:
        return None
    if answer_at <= ack:
        return "read", ""
    return "check", time.strftime("%H:%M", time.localtime(answer_at)) + " 답변 도착"


def _read_state(
    job: dict[str, Any],
    sessions: list[dict[str, Any]],
    anti: list[tuple[str, str, str]],
    projects: dict[str, dict[str, str]],
) -> tuple[str, str] | None:
    """앱에서 읽은 (상태, 한 줄). 알 수 없으면 None."""
    if job["kind"] == "claude_project" and job["ref"] in projects:
        got = _project_state(job, projects[job["ref"]])
        note = _report_note(job) if got and got[0] == "check" else None
        return ("check", note) if note else got
    note = _report_note(job)
    if note:
        return "check", note
    if job["kind"] == "claude_session":
        for s in sessions:
            if s["hostSessionId"] != job["ref"]:
                continue
            if float(s.get("promptedAt") or 0) / 1000 < job["sent_at"]:
                return None  # 아직 이 업무를 시작하지 않음
            return ("working", "") if s.get("status") in ("busy", "shell") else ("check", _session_note(job))
    if job["kind"] == "antigravity":
        stamp = datetime.fromtimestamp(job["sent_at"], timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        for pid, status, started in anti:
            if pid == job["ref"] and str(started) >= stamp:
                return ("check", "") if status.endswith("IDLE") else ("working", "")
    return None


REMIND_AFTER = 3600  # 이만큼 그대로 두면 한 번 더 알린다


def _remind(data: dict[str, Any], gemini_at: float) -> bool:
    """오래 그대로인 것이 있으면 한 번만, 여러 개는 묶어서 다시 알린다."""
    now = time.time()
    if now - float(data.get("remind_at") or 0) < REMIND_AFTER / 2:
        return False
    late = [x for x in data["jobs"] if x["state"] in ("check", "read") and x.get("wait_at")]
    late += [x for x in data["pending"].values()]
    # 하나가 때가 되면 절반 넘게 기다린 것도 함께 묶는다
    late = [x for x in late if not x.get("reminded") and now - (x.get("wait_at") or x.get("at")) >= REMIND_AFTER / 2]
    due = any(now - (x.get("wait_at") or x.get("at")) >= REMIND_AFTER for x in late)
    gemini_late = (
        not any(j["kind"] == "gemini" and j["state"] == "check" for j in data["jobs"])
        and gemini_at > float(data.get("gemini_reminded") or 0)
        and now - gemini_at >= REMIND_AFTER
    )
    if not due and not gemini_late:
        return False
    for x in late:
        x["reminded"] = True
    if gemini_late:
        data["gemini_reminded"] = gemini_at
    data["remind_at"] = now
    return True


def snapshot() -> dict[str, Any]:
    """화면에 보여줄 전체 상태. 읽은 상태가 바뀌었으면 저장하고 새로 멈춘 일을 알려준다."""
    with _LOCK:
        data = _load()
        alerts: list[dict[str, str]] = []
        jobs = data["jobs"]
        attention: list[dict[str, str]] = []
        projects: dict[str, dict[str, str]] = {}
        ack = float(data.get("gemini_ack") or 0)
        answer_at = 0.0
        if data["enabled"] and any(t["kind"] == "gemini" for t in data["targets"]):
            # 윈도우가 알림을 지워도 사용자가 볼 때까지 남겨 둔다
            answer_at = float(data.get("gemini_answer") or 0)
            latest = gemini_answer_at()
            if latest > answer_at:
                answer_at = data["gemini_answer"] = latest
                _save(data)
        if data["enabled"] and any(t["kind"] == "claude_project" for t in data["targets"]):
            projects = claude_sidebar.read()
        if data["enabled"] and jobs:
            kinds = {j["kind"] for j in jobs}
            sessions = _claude_sessions_raw() if "claude_session" in kinds else []
            anti = []
            if "antigravity" in kinds:
                mine = [j for j in jobs if j["kind"] == "antigravity"]
                anti = _antigravity_rows({j["ref"] for j in mine}, min(j["sent_at"] for j in mine))
            changed = False
            asked = [j for j in jobs if j["kind"] == "gemini"]
            last_asked = max(asked, key=lambda j: j["sent_at"])["id"] if asked else ""
            noted = [j["ref"] for j in jobs if j["kind"] == "claude_project" and _has_fresh_note(j)]
            for job in jobs:
                before = [job.get(k) for k in _HIDDEN]
                if job["kind"] == "gemini":
                    # 어느 질문의 답인지는 알 수 없어 마지막에 보낸 일로 본다
                    got = _gemini_state(job, answer_at, ack) if job["id"] == last_asked else None
                else:
                    got = _read_state(job, sessions, anti, projects)
                more = job.pop("more", False)
                if got and got[0] == "check" and job["ref"] in noted and not _has_fresh_note(job) \
                        and job.get("mark_n", 0) <= noted.count(job["ref"]):
                    got = None  # 같은 프로젝트에 맡긴 다른 일이 물어본 것
                changed = changed or before != [job.get(k) for k in _HIDDEN]
                # 읽은 값이 지난번과 같으면 사용자가 직접 바꾼 상태를 그대로 둔다
                if got is None or (list(got) == job.get("seen") and not more):
                    continue
                job["seen"] = list(got)
                changed = True
                if got[0] == "check" and (job["state"] != "check" or job["kind"] == "gemini" or more):
                    alerts.append({"title": job["title"], "target": job["target_name"], "kind": job["kind"], "note": got[1]})
                if got[0] == "check" and (job["state"] != "check" or more or not job.get("wait_at")):
                    job["wait_at"] = time.time()
                    job.pop("reminded", None)
                if got[0] != "check":
                    job["note_ack"] = job.get("note_at", 0)
                # 열어 보기만 하고 아직 안 끝낸 일은 물어본 내용을 남겨 둔다
                job.update(state=got[0], note=job["note"] if got[0] == "read" else got[1], manual=False)
            if changed:
                _save(data)
        # 여기서 보내지 않은 일이라도, 등록한 프로젝트에 새 답이 있으면 알린다
        shown = {j["ref"] for j in jobs if j["state"] == "check"}  # 제미나이의 ref는 빈 글자
        dirty = False
        pending = data.setdefault("pending", {})  # 맡기지 않은 일의 답: 다 봤다고 할 때까지 남긴다
        for t in data["targets"]:
            ref = t["ref"]
            if t["kind"] == "gemini":
                text = time.strftime("%H:%M", time.localtime(answer_at)) + " 답변 도착" if answer_at > ack else ""
                if text and ref not in shown:
                    attention.append({"target": t["id"], "name": t["name"], "kind": t["kind"], "text": text,
                                      "seen": answer_at <= float(data.get("gemini_seen") or 0)})
            elif t["kind"] == "claude_project":
                p = projects.get(ref)
                text = p["text"] if p and p["state"] == "check" else ""
                done_mark = data.get("mark_ack", {}).get(ref)
                if p and done_mark is not None:
                    if text == done_mark:
                        text = ""
                    else:
                        del data["mark_ack"][ref]
                        dirty = True
                old = pending.get(ref)
                if ref in shown or (p and p["state"] == "working"):
                    new = None
                elif text:
                    new = old if old and old["text"] == text and not old["seen"] else {"text": text, "seen": False, "at": time.time()}
                else:
                    new = {**old, "seen": True} if old and p else old
                if new != old:
                    dirty = True
                    if new:
                        pending[ref] = new
                    else:
                        del pending[ref]
                if new:
                    attention.append({"target": t["id"], "name": t["name"], "kind": t["kind"], "text": new["text"], "seen": new["seen"]})
            else:
                continue
            if text != _MARKS.get(ref, ""):
                if text and ref not in shown:
                    alerts.append({"title": text, "target": t["name"], "kind": t["kind"], "note": ""})
                _MARKS[ref] = text
        if data["enabled"] and _remind(data, answer_at if answer_at > ack else 0.0):
            dirty = True
            n = len(attention) + sum(j["state"] in ("check", "read") for j in jobs)
            alerts.append({"title": f"아직 안 끝낸 AI 일이 {n}개 있어요", "target": "", "kind": "remind", "note": ""})
        if dirty:
            _save(data)
        return {
            "attention": attention,
            "enabled": data["enabled"], "ask_report": data["ask_report"], "targets": data["targets"],
            "jobs": [{k: v for k, v in j.items() if k not in _HIDDEN} for j in jobs],
            "learned": data["learned"], "alerts": alerts,
        }


def handle(action: str, body: dict[str, Any]) -> dict[str, Any]:
    """/api/ai/<action> 처리."""
    extra: dict[str, Any] = {}
    if action == "status":
        pass
    elif action == "choices":
        return {"claude_project": claude_projects(), "antigravity": antigravity_projects(), "claude_session": claude_sessions()}
    elif action == "suggest":
        data = _load()
        return {"suggest": {str(i.get("key")): suggest(str(i.get("title") or ""), data) for i in body.get("items") or []}}
    elif action == "options":
        set_options(body)
    elif action == "target-add":
        extra["added"] = add_target(body)
    elif action == "target-update":
        update_target(str(body.get("id") or ""), body)
    elif action == "target-remove":
        remove_target(str(body.get("id") or ""))
    elif action == "assign":
        assign(str(body.get("title") or ""), str(body.get("target") or ""))
    elif action == "send":
        extra.update(send(body))
    elif action == "open":
        extra["target"] = open_job(str(body.get("id") or ""))
    elif action == "open-target":
        t = _find(_load()["targets"], str(body.get("id") or ""), "보낼 곳")
        launch(target_url(t))
        if t["kind"] == "gemini":
            with _LOCK:
                data = _load()
                data["gemini_seen"] = time.time()
                _save(data)
    elif action == "ack-target":
        _ack_target(str(body.get("id") or ""))
    elif action == "verify":
        return verify_opened(str(body.get("target") or ""))
    elif action == "state":
        set_job_state(str(body.get("id") or ""), str(body.get("state") or ""))
    elif action == "remove":
        remove_job(str(body.get("id") or ""))
    else:
        raise AppError("지원하지 않는 요청입니다.")
    return {**snapshot(), **extra}
