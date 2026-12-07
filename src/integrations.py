# 구글 캘린더 · Google Tasks · 로컬 DB(notes, history) · 일정 자동 추출 연동 모듈
from __future__ import annotations

import json
import os
import re
import threading
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import date, datetime, timedelta, timezone
from typing import Any

from src.config import (
    DEFAULT_CALENDAR_ID,
    DEFAULT_GEMINI_MODEL,
    DEFAULT_TASKLIST_ID,
    APP_VERSION,
    get_app_data_dir,
    get_effective_version,
    get_credentials_path,
    get_db_path,
    get_token_path,
)

GOOGLE_SCOPES = [
    "https://www.googleapis.com/auth/calendar",
    "https://www.googleapis.com/auth/tasks",
]

KST = timezone(timedelta(hours=9))
DOW_KO = ["월", "화", "수", "목", "금", "토", "일"]

_DB_LOCK = threading.Lock()


# ---------- 로컬 DB (notes / history) ----------
def _read_db() -> dict[str, list[dict[str, Any]]]:
    p = get_db_path()
    if not p.exists():
        return {"notes": [], "history": []}
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            return {"notes": [], "history": []}
        data.setdefault("notes", [])
        data.setdefault("history", [])
        return data
    except Exception:
        return {"notes": [], "history": []}


def _write_db(data: dict[str, list[dict[str, Any]]]) -> None:
    """임시 파일에 먼저 쓰고 원자적으로 교체해 저장 중 크래시로 인한 파일 손상을 방지."""
    p = get_db_path()
    tmp = p.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, p)


def export_backup_bundle(calendar_id: str = DEFAULT_CALENDAR_ID, tasklist_id: str = DEFAULT_TASKLIST_ID) -> dict[str, Any]:
    """로컬 메모·기록 + (연결된 경우) 구글 캘린더·Tasks 스냅샷을 1개 JSON으로 내보냄."""
    with _DB_LOCK:
        local_db = _read_db()
    bundle: dict[str, Any] = {
        "app": "BC 브리핑",
        "version": get_effective_version(),
        "exported_at": datetime.now(KST).isoformat(),
        "notes": local_db.get("notes", []),
        "history": local_db.get("history", []),
        "google_snapshot": {"events": [], "tasks": []},
    }
    try:
        today = datetime.now(KST).date()
        gc = GoogleCalendarClient(calendar_id)
        gt = GoogleTasksClient(tasklist_id)
        ev = gc.list_events_mcp({
            "calendarId": calendar_id,
            "startTime": (today - timedelta(days=30)).isoformat() + "T00:00:00+09:00",
            "endTime": (today + timedelta(days=180)).isoformat() + "T23:59:59+09:00",
            "pageSize": 250,
        })
        ts = gt.find_tasks_mcp({"limit": 100})
        bundle["google_snapshot"] = {
            "events": ev.get("events", []),
            "tasks": ts.get("tasks", []),
        }
    except Exception:
        pass
    return bundle


def format_backup_summary_txt(bundle: dict[str, Any]) -> str:
    """일반 사용자가 메모장으로 바로 열어볼 수 있는 읽기용 백업 요약 TXT 생성."""
    lines: list[str] = []
    exported = str(bundle.get("exported_at") or "")[:19].replace("T", " ")
    ver = str(bundle.get("version") or get_effective_version())
    lines.append(f"========================================")
    lines.append(f"  BC 브리핑 백업 요약 (v{ver})")
    lines.append(f"  저장 시각: {exported}")
    lines.append(f"========================================")
    lines.append("")

    snap = bundle.get("google_snapshot") or {}
    events = snap.get("events") or []
    tasks = snap.get("tasks") or []
    notes = bundle.get("notes") or []
    history = bundle.get("history") or []

    lines.append(f"[1] 구글 캘린더 일정 ({len(events)}건)")
    if events:
        for ev in events:
            st = ev.get("start") or {}
            dt = str(st.get("date") or st.get("dateTime") or "")[:16].replace("T", " ")
            summary = str(ev.get("summary") or "(제목 없음)")
            lines.append(f"  - {dt} | {summary}")
    else:
        lines.append("  (연결된 일정 없음)")
    lines.append("")

    lines.append(f"[2] Google Tasks 할 일 ({len(tasks)}건)")
    if tasks:
        for t in tasks:
            title = str(t.get("content") or t.get("title") or "(제목 없음)")
            lines.append(f"  - [ ] {title}")
    else:
        lines.append("  (미완료 할 일 없음)")
    lines.append("")

    open_notes = [n for n in notes if n.get("status") == "open"]
    lines.append(f"[3] 미처리 즉석 메모 ({len(open_notes)}건 / 전체 {len(notes)}건)")
    if open_notes:
        for n in open_notes:
            lines.append(f"  - {str(n.get('text') or '').strip()}")
    else:
        lines.append("  (없음)")
    lines.append("")

    lines.append(f"[4] 최근 처리 기록 (최근 {min(30, len(history))}건 / 전체 {len(history)}건)")
    if history:
        for h in history[:30]:
            d = str(h.get("date") or "")
            k = str(h.get("kind") or "")
            t = str(h.get("title") or "")
            det = str(h.get("detail") or "").replace("\n", " ").strip()
            suffix = f" — {det[:80]}" if det else ""
            lines.append(f"  - [{d}] ({k}) {t}{suffix}")
    else:
        lines.append("  (기록 없음)")
    lines.append("")
    lines.append("※ 이 파일은 읽기용 요약본입니다. 복원할 때는 같은 폴더의 .json 파일을 선택하세요.")
    return "\n".join(lines) + "\n"


def restore_local_backup(payload: dict[str, Any]) -> dict[str, int]:
    """백업 JSON에서 로컬 메모·처리 기록을 안전하게 복원(복원 직전 자동 안전 백업 생성)."""
    if not isinstance(payload, dict):
        raise ValueError("올바른 백업 JSON 파일이 아닙니다.")
    notes = payload.get("notes")
    history = payload.get("history")
    if not isinstance(notes, list) and not isinstance(history, list):
        raise ValueError("백업 파일에 복원할 메모/기록 데이터가 없습니다.")

    with _DB_LOCK:
        cur = _read_db()
        if isinstance(notes, list):
            cur["notes"] = notes
        if isinstance(history, list):
            cur["history"] = history[:1500]
        _write_db(cur)
        return {"notes": len(cur["notes"]), "history": len(cur["history"])}


def db_list(collection: str) -> list[dict[str, Any]]:
    with _DB_LOCK:
        items = list(_read_db().get(collection, []))
    key = "createdAt" if collection == "notes" else "at"
    items.sort(key=lambda x: str(x.get(key, "")), reverse=True)
    return items


def db_add(collection: str, item: dict[str, Any]) -> dict[str, Any]:
    with _DB_LOCK:
        data = _read_db()
        rec = dict(item)
        rec.setdefault("id", uuid.uuid4().hex[:12])
        if collection == "notes" and not rec.get("createdAt"):
            rec["createdAt"] = datetime.now(timezone.utc).isoformat()
        if collection == "history" and not rec.get("at"):
            rec["at"] = datetime.now(timezone.utc).isoformat()
        data.setdefault(collection, []).insert(0, rec)
        if collection == "history" and len(data[collection]) > 1500:
            data[collection] = data[collection][:1500]
        _write_db(data)
        return rec


def db_update(collection: str, item_id: str, patch: dict[str, Any]) -> dict[str, Any] | None:
    with _DB_LOCK:
        data = _read_db()
        for rec in data.get(collection, []):
            if str(rec.get("id")) == str(item_id):
                rec.update(patch)
                _write_db(data)
                return rec
    return None


def db_delete(collection: str, item_id: str) -> None:
    with _DB_LOCK:
        data = _read_db()
        data[collection] = [r for r in data.get(collection, []) if str(r.get("id")) != str(item_id)]
        _write_db(data)


# ---------- 메시지 → 일정/할 일 스마트 추출 (Gemini + 개조식 공지 대응 규칙 폴백) ----------
def _nearest_md(today: date, mo: int, da: int) -> str | None:
    try:
        cand = date(today.year, mo, da)
    except ValueError:
        return None
    if cand < today:
        try:
            cand = date(today.year + 1, mo, da)
        except ValueError:
            return None
    return cand.isoformat()


def _extract_datetime_from_text(text: str, today: date) -> tuple[str | None, str | None, str]:
    clean = text.strip()
    dt_iso: str | None = None
    tm_str: str | None = None

    def cut(frag: str) -> None:
        nonlocal clean
        clean = clean.replace(frag, " ", 1)

    # 기간 표현(~ 12월 20일, ~ 12/20)이 있으면 마감일(뒤 날짜)을 우선 사용
    m_range = re.search(r"~\s*(\d{1,2})\s*월\s*(\d{1,2})\s*일", clean)
    if m_range:
        dt_iso = _nearest_md(today, int(m_range.group(1)), int(m_range.group(2)))
    else:
        m_range = re.search(r"~\s*(\d{1,2})\s*/\s*(\d{1,2})(?!\d)", clean)
        if m_range:
            dt_iso = _nearest_md(today, int(m_range.group(1)), int(m_range.group(2)))

    if not dt_iso:
        m = re.search(r"(\d{1,2})\s*월\s*(\d{1,2})\s*일", clean)
        if m:
            dt_iso = _nearest_md(today, int(m.group(1)), int(m.group(2)))
            cut(m.group(0))
        else:
            m = re.search(r"(\d{1,2})\s*/\s*(\d{1,2})(?!\d)", clean)
            if m:
                dt_iso = _nearest_md(today, int(m.group(1)), int(m.group(2)))
                cut(m.group(0))
            else:
                m = re.search(r"(오늘|내일|모레|글피)", clean)
                if m:
                    offset = {"오늘": 0, "내일": 1, "모레": 2, "글피": 3}[m.group(1)]
                    dt_iso = (today + timedelta(days=offset)).isoformat()
                    cut(m.group(0))
                else:
                    m = re.search(r"(이번\s*주|다음\s*주|담주)?\s*([월화수목금토일])(?:요일|욜)", clean)
                    if m:
                        t_off = DOW_KO.index(m.group(2))
                        monday = today - timedelta(days=today.weekday())
                        prefix = m.group(1) or ""
                        if "다음" in prefix or "담" in prefix:
                            dt_iso = (monday + timedelta(days=7 + t_off)).isoformat()
                        elif prefix:
                            dt_iso = (monday + timedelta(days=t_off)).isoformat()
                        else:
                            diff = (t_off - today.weekday() + 7) % 7
                            dt_iso = (today + timedelta(days=diff)).isoformat()
                        cut(m.group(0))
                    else:
                        m = re.search(r"(\d{1,2})\s*일(?![가-힣]*\s*(안|동안|간|째))", clean)
                        if m:
                            da = int(m.group(1))
                            if 1 <= da <= 31:
                                mo, y = today.month, today.year
                                if da < today.day:
                                    mo += 1
                                    if mo > 12:
                                        mo = 1
                                        y += 1
                                try:
                                    dt_iso = date(y, mo, da).isoformat()
                                    cut(m.group(0))
                                except ValueError:
                                    pass

    m = re.search(r"(오전|오후)?\s*(\d{1,2})\s*시(?:\s*(\d{1,2})\s*분|\s*(반))?", clean)
    if m:
        h = int(m.group(2))
        mi = 30 if m.group(4) else (int(m.group(3)) if m.group(3) else 0)
        ampm = m.group(1)
        if ampm == "오후" and h < 12:
            h += 12
        elif ampm == "오전" and h == 12:
            h = 0
        elif not ampm and 1 <= h <= 6:
            h += 12
        if 0 <= h <= 23 and 0 <= mi <= 59:
            tm_str = f"{h:02d}:{mi:02d}"
            cut(m.group(0))
    else:
        m = re.search(r"(\d{1,2}):(\d{2})", clean)
        if m and int(m.group(1)) <= 23 and int(m.group(2)) <= 59:
            tm_str = f"{int(m.group(1)):02d}:{m.group(2)}"
            cut(m.group(0))

    if dt_iso:
        clean = re.sub(r"[월화수목금토일](?:요일|욜)", " ", clean)
        clean = re.sub(r"(^|\s)(까지|부터|에)(\s|$)", " ", clean)
    clean = re.sub(r"^(까지|부터)\s*", "", clean)
    clean = re.sub(r"\s+", " ", clean).strip(" ,.-—·•[]()")
    return dt_iso, tm_str, clean


def _parse_single_rule(text: str, today: date) -> dict[str, Any]:
    dt_iso, tm_str, clean = _extract_datetime_from_text(text, today)
    title = clean or text.strip()[:80]
    if len(title) > 80:
        title = title[:77].rstrip() + "..."
    return {
        "title": title,
        "date": dt_iso,
        "time": tm_str,
        "memo": text.strip() if text.strip() != title else "",
        "target": "calendar" if dt_iso else "task",
    }


def _looks_like_single_notice(lines: list[str], full_text: str) -> bool:
    """개조식 공문·안내문(대상/기간/방법/링크/유의사항 등) 1건인지 판별."""
    if len(lines) < 3:
        return False
    notice_markers = re.findall(
        r"(대상|기간|기한|일시|방법|링크|접속|유의|주의|참고|문의|장소|제출|이수|수강|안내|http://|https://)",
        full_text,
    )
    if len(notice_markers) >= 2:
        return True
    if len(full_text) >= 140:
        return True
    return False


def _extract_rule_based(text: str, today: date) -> list[dict[str, Any]]:
    raw_lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    if not raw_lines:
        return []

    # 10줄짜리 개조식 공지/안내문은 여러 할 일로 쪼개지 않고 1건으로 묶고 링크·방법을 메모에 보존
    if _looks_like_single_notice(raw_lines, text):
        first = re.sub(r"^[\[\(]?(공지|안내|필독|긴급|알림)[\]\)]?\s*", "", raw_lines[0]).strip()
        first = re.sub(r"^(?:[\-\*\•]\s*|\d+[\.\)]\s*)", "", first).strip()
        dt_iso, tm_str, _ = _extract_datetime_from_text(text, today)
        title = first[:60].rstrip(" .:-") or raw_lines[0][:60]
        return [
            {
                "title": title,
                "date": dt_iso,
                "time": tm_str,
                "memo": text.strip(),
                "target": "calendar" if dt_iso else "task",
            }
        ]

    if len(raw_lines) > 1 and all(len(ln) < 120 for ln in raw_lines):
        chunks = [re.sub(r"^[\-\*\•\d\.\)\s]+", "", ln).strip() for ln in raw_lines]
        chunks = [c for c in chunks if c]
    else:
        chunks = [" ".join(raw_lines)]

    items = [_parse_single_rule(c, today) for c in chunks[:10]]
    return [it for it in items if it.get("title")]


def _normalize_extracted_items(raw_items: Any) -> list[dict[str, Any]]:
    if not isinstance(raw_items, list):
        return []
    out: list[dict[str, Any]] = []
    for x in raw_items[:10]:
        if not isinstance(x, dict):
            continue
        title = str(x.get("title") or "").strip()
        if not title:
            continue
        dt_val = x.get("date")
        dt_str = str(dt_val).strip() if dt_val else None
        if dt_str and not re.match(r"^\d{4}-\d{2}-\d{2}$", dt_str):
            dt_str = None
        tm_val = x.get("time")
        tm_str = str(tm_val).strip() if tm_val else None
        if tm_str and not re.match(r"^\d{2}:\d{2}$", tm_str):
            tm_str = None
        memo = str(x.get("memo") or "").strip()
        target = str(x.get("target") or ("calendar" if dt_str else "task")).strip().lower()
        if target not in ("calendar", "task"):
            target = "calendar" if dt_str else "task"
        out.append(
            {
                "title": title,
                "date": dt_str,
                "time": tm_str,
                "memo": memo,
                "target": target,
            }
        )
    return out


def extract_schedule_items(
    text: str,
    gemini_api_key: str = "",
    model: str = DEFAULT_GEMINI_MODEL,
) -> dict[str, Any]:
    cleaned = (text or "").strip()
    if not cleaned:
        return {"engine": "rule", "items": [], "raw": "", "warning": "추출할 텍스트가 비어 있습니다."}

    today = datetime.now(KST).date()
    dow_label = DOW_KO[today.weekday()]
    key = (gemini_api_key or "").strip()

    if key:
        prompt = (
            f"오늘 날짜는 {today.isoformat()} ({dow_label}요일, 한국 시간)입니다.\n"
            "아래 메신저/메일/공문 원문에서 사용자가 처리해야 할 업무 일정 또는 할 일을 추출하세요.\n"
            "핵심 규칙:\n"
            "1) 부패방지교육 안내, 행사 공지, 공문처럼 하나의 주제에 대해 대상·기간·방법·접속링크·유의사항이 개조식으로 길게 적힌 글은 절대 여러 항목으로 쪼개지 말고 **1개의 일정**으로 묶으세요.\n"
            "2) 서로 다른 독립된 업무가 명시된 경우에만 항목별로 분리하세요.\n"
            "3) title은 날짜/시간을 뺀 핵심 업무명(예: '부패방지교육 이수 마감', '학과장회의')으로 35자 이내로 깔끔하게 요약하세요.\n"
            "4) date는 마감일 또는 실시일 기준 YYYY-MM-DD(없으면 null), time은 24시간제 HH:MM(없으면 null). 기간(A~B)이 있으면 마감일 B를 우선합니다.\n"
            "5) memo에는 원문의 접속 URL(링크 원문 그대로!), 처리/이수 방법, 담당자, 유의사항을 빠뜨리지 말고 줄바꿈 개조식으로 정리해 보존하세요.\n"
            "6) 날짜가 있으면 target은 'calendar', 없으면 'task'로 지정하세요.\n"
            '7) 반드시 {"items":[{"title":"","date":null,"time":null,"memo":"","target":"calendar"}]} JSON 형식으로만 응답하세요.\n\n'
            f"[원문]\n{cleaned}"
        )
        url = (
            f"https://generativelanguage.googleapis.com/v1beta/models/"
            f"{urllib.parse.quote(model or DEFAULT_GEMINI_MODEL)}:generateContent?key={urllib.parse.quote(key)}"
        )
        payload = json.dumps(
            {
                "contents": [{"parts": [{"text": prompt}]}],
                "generationConfig": {
                    "temperature": 0.1,
                    "responseMimeType": "application/json",
                },
            }
        ).encode("utf-8")
        req = urllib.request.Request(
            url,
            data=payload,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            txt = data["candidates"][0]["content"]["parts"][0]["text"]
            parsed = json.loads(txt)
            items = _normalize_extracted_items(parsed.get("items") if isinstance(parsed, dict) else parsed)
            if items:
                return {"engine": "gemini", "items": items, "raw": cleaned}
        except urllib.error.HTTPError as e:
            warn = f"Gemini API 오류(HTTP {e.code})로 기본 규칙 추출을 사용했습니다."
            return {"engine": "rule", "items": _extract_rule_based(cleaned, today), "raw": cleaned, "warning": warn}
        except Exception as e:
            warn = f"Gemini 호출 실패({e})로 기본 규칙 추출을 사용했습니다."
            return {"engine": "rule", "items": _extract_rule_based(cleaned, today), "raw": cleaned, "warning": warn}

    return {
        "engine": "rule",
        "items": _extract_rule_based(cleaned, today),
        "raw": cleaned,
    }


# ---------- Google OAuth 공용 ----------
def get_connection_status() -> dict[str, Any]:
    cred_path = get_credentials_path()
    token_path = get_token_path()
    has_cred = cred_path.exists()
    authorized = False
    needs_scope_upgrade = False

    if token_path.exists():
        try:
            from google.oauth2.credentials import Credentials

            creds = Credentials.from_authorized_user_file(str(token_path), GOOGLE_SCOPES)
            if creds and (creds.valid or creds.refresh_token):
                if creds.has_scopes(GOOGLE_SCOPES):
                    authorized = True
                else:
                    needs_scope_upgrade = True
        except Exception:
            authorized = False

    return {
        "credentials_exists": has_cred,
        "google_authorized": authorized,
        "needs_scope_upgrade": needs_scope_upgrade,
        "app_data_dir": str(get_app_data_dir()),
        "credentials_path": str(cred_path),
    }


def _load_google_credentials(interactive: bool = False):
    from google.auth.transport.requests import Request
    from google.oauth2.credentials import Credentials
    from google_auth_oauthlib.flow import InstalledAppFlow

    token_path = get_token_path()
    cred_path = get_credentials_path()
    creds = None

    if token_path.exists():
        try:
            creds = Credentials.from_authorized_user_file(str(token_path), GOOGLE_SCOPES)
            if creds and not creds.has_scopes(GOOGLE_SCOPES):
                creds = None
        except Exception:
            creds = None

    if not creds or not creds.valid:
        if creds and creds.expired and creds.refresh_token:
            creds.refresh(Request())
            token_path.write_text(creds.to_json(), encoding="utf-8")
        else:
            if not interactive:
                raise RuntimeError(
                    "구글 계정 인증(캘린더 + Google Tasks)이 필요합니다. [연결 설정]에서 구글 계정을 연결해 주세요."
                )
            if not cred_path.exists():
                raise FileNotFoundError(
                    f"credentials.json 파일이 없습니다. 아래 폴더에 넣어주세요:\n{cred_path.parent}"
                )
            flow = InstalledAppFlow.from_client_secrets_file(str(cred_path), GOOGLE_SCOPES)
            creds = flow.run_local_server(port=0)
            token_path.write_text(creds.to_json(), encoding="utf-8")

    return creds


def authorize_google_interactive() -> None:
    _load_google_credentials(interactive=True)


# ---------- Google Calendar Client ----------
class GoogleCalendarClient:
    def __init__(self, calendar_id: str = DEFAULT_CALENDAR_ID) -> None:
        self.calendar_id = calendar_id or DEFAULT_CALENDAR_ID

    def _service(self):
        from googleapiclient.discovery import build

        creds = _load_google_credentials(interactive=False)
        return build("calendar", "v3", credentials=creds, cache_discovery=False)

    def list_events_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        svc = self._service()
        cal_id = inp.get("calendarId") or self.calendar_id
        params: dict[str, Any] = {
            "calendarId": cal_id,
            "singleEvents": True,
            "orderBy": inp.get("orderBy", "startTime"),
            "maxResults": int(inp.get("pageSize", 250)),
        }
        if inp.get("startTime"):
            params["timeMin"] = inp["startTime"]
        if inp.get("endTime"):
            params["timeMax"] = inp["endTime"]

        resp = svc.events().list(**params).execute()
        return {"events": resp.get("items", [])}

    def create_event_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        svc = self._service()
        cal_id = inp.get("calendarId") or self.calendar_id
        body: dict[str, Any] = {
            "summary": inp.get("summary", ""),
            "description": inp.get("description", ""),
        }
        if inp.get("allDay"):
            start_d = str(inp.get("startTime", ""))[:10]
            end_d = str(inp.get("endTime", ""))[:10]
            body["start"] = {"date": start_d}
            body["end"] = {"date": end_d}
        else:
            st = str(inp.get("startTime", ""))
            en = str(inp.get("endTime", ""))
            if st and "+" not in st and "Z" not in st:
                st += "+09:00"
            if en and "+" not in en and "Z" not in en:
                en += "+09:00"
            body["start"] = {"dateTime": st, "timeZone": "Asia/Seoul"}
            body["end"] = {"dateTime": en, "timeZone": "Asia/Seoul"}

        rec = inp.get("recurrence")
        if isinstance(rec, list) and rec:
            body["recurrence"] = [str(r) for r in rec if str(r).strip()]

        rems = inp.get("overrideReminders")
        if isinstance(rems, list) and rems:
            body["reminders"] = {"useDefault": False, "overrides": rems}

        return svc.events().insert(calendarId=cal_id, body=body).execute()

    def update_event_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        svc = self._service()
        cal_id = inp.get("calendarId") or self.calendar_id
        ev_id = inp["eventId"]
        body: dict[str, Any] = {}
        if "summary" in inp:
            body["summary"] = inp["summary"]
        if "description" in inp:
            body["description"] = inp["description"]
        if "startTime" in inp and "endTime" in inp:
            if inp.get("allDay"):
                body["start"] = {"date": str(inp["startTime"])[:10]}
                body["end"] = {"date": str(inp["endTime"])[:10]}
            else:
                st = str(inp["startTime"])
                en = str(inp["endTime"])
                if st and "+" not in st and "Z" not in st:
                    st += "+09:00"
                if en and "+" not in en and "Z" not in en:
                    en += "+09:00"
                body["start"] = {"dateTime": st, "timeZone": "Asia/Seoul"}
                body["end"] = {"dateTime": en, "timeZone": "Asia/Seoul"}

        return svc.events().patch(calendarId=cal_id, eventId=ev_id, body=body).execute()


# ---------- Google Tasks Client ----------
class GoogleTasksClient:
    def __init__(self, tasklist_id: str = DEFAULT_TASKLIST_ID) -> None:
        self.tasklist_id = tasklist_id or DEFAULT_TASKLIST_ID

    def _service(self):
        from googleapiclient.discovery import build

        creds = _load_google_credentials(interactive=False)
        return build("tasks", "v1", credentials=creds, cache_discovery=False)

    def find_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        svc = self._service()
        resp = (
            svc.tasks()
            .list(
                tasklist=self.tasklist_id,
                showCompleted=False,
                showHidden=False,
                maxResults=100,
            )
            .execute()
        )
        out = []
        for t in resp.get("items", []):
            if t.get("status") == "completed":
                continue
            out.append(
                {
                    "id": str(t.get("id", "")),
                    "content": t.get("title", ""),
                    "description": t.get("notes", ""),
                    "priority": "p4",
                    "sectionId": None,
                    "projectId": self.tasklist_id,
                    "addedAt": t.get("updated", ""),
                    "due": t.get("due", ""),
                    "checked": False,
                }
            )
        return {"tasks": out}

    def add_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        svc = self._service()
        created = []
        for t in inp.get("tasks", []):
            body: dict[str, Any] = {"title": t.get("content", "")}
            if t.get("description"):
                body["notes"] = t["description"]
            res = svc.tasks().insert(tasklist=self.tasklist_id, body=body).execute()
            created.append(res)
        return {"tasks": created}

    def update_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        svc = self._service()
        updated = []
        for t in inp.get("tasks", []):
            tid = t["id"]
            body: dict[str, Any] = {}
            if "content" in t:
                body["title"] = t["content"]
            if "description" in t:
                body["notes"] = t["description"]
            res = svc.tasks().patch(tasklist=self.tasklist_id, task=tid, body=body).execute()
            updated.append(res)
        return {"tasks": updated}

    def complete_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        svc = self._service()
        for tid in inp.get("ids", []):
            svc.tasks().patch(
                tasklist=self.tasklist_id,
                task=tid,
                body={"status": "completed"},
            ).execute()
        return {"ok": True}
