# 구글 캘린더 · Google Tasks · 로컬 DB(notes, history) · 일정 자동 추출 연동 모듈
from __future__ import annotations

import base64
import email
from email import policy as email_policy
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import xml.etree.ElementTree as ET
import zipfile
import urllib.parse
import uuid
import calendar
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import requests

from src import net
from src.config import (
    DEFAULT_CALENDAR_ID,
    DEFAULT_GEMINI_MODEL,
    DEFAULT_TASKLIST_ID,
    atomic_write_text,
    get_app_data_dir,
    get_effective_version,
    get_credentials_path,
    get_db_path,
    get_login_info_path,
    get_token_path,
    keep_corrupt_copy,
)

GOOGLE_SCOPES = [
    "https://www.googleapis.com/auth/calendar",
    "https://www.googleapis.com/auth/tasks",
]

KST = timezone(timedelta(hours=9))
DOW_KO = ["월", "화", "수", "목", "금", "토", "일"]

_DB_LOCK = threading.Lock()


# ---------- 로컬 DB (notes / history) ----------
def _norm_newlines(value: Any) -> str:
    return str(value or "").replace("\r\n", "\n").replace("\r", "\n")


def _read_db() -> dict[str, list[dict[str, Any]]]:
    p = get_db_path()
    if not p.exists():
        return {"notes": [], "history": []}
    # 읽기 실패(잠김 등)는 그대로 오류로 올린다. 빈 값으로 넘기면 다음 저장 때 기존 기록이 지워진다.
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
    except ValueError:
        keep_corrupt_copy(p)
        return {"notes": [], "history": []}
    if not isinstance(data, dict):
        keep_corrupt_copy(p)
        return {"notes": [], "history": []}
    for key in ("notes", "history"):
        items = data.get(key)
        data[key] = [x for x in items if isinstance(x, dict)] if isinstance(items, list) else []
    return data


def _write_db(data: dict[str, list[dict[str, Any]]]) -> None:
    atomic_write_text(get_db_path(), json.dumps(data, ensure_ascii=False, indent=2))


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
    except Exception as e:
        # 구글 자료를 못 받아도 메모·기록 백업은 진행하되, 빠졌다는 사실을 남긴다.
        bundle["google_snapshot_error"] = str(e)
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

    if bundle.get("google_snapshot_error"):
        lines.append("※ 구글에 연결하지 못해 캘린더·할 일은 이 백업에 들어 있지 않습니다.")
        lines.append("")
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
        if cur["notes"] or cur["history"]:
            bdir = get_app_data_dir() / "backups"
            bdir.mkdir(parents=True, exist_ok=True)
            stamp = datetime.now(KST).strftime("%Y%m%d-%H%M%S")
            atomic_write_text(bdir / f"before_restore_{stamp}.json", json.dumps(cur, ensure_ascii=False, indent=2))
        if isinstance(notes, list):
            cur["notes"] = [x for x in notes if isinstance(x, dict)]
        if isinstance(history, list):
            cur["history"] = [x for x in history if isinstance(x, dict)][:1500]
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
def _is_month_day(mo: Any, da: Any) -> bool:
    mo_i, da_i = int(mo), int(da)
    return 1 <= mo_i <= 12 and 1 <= da_i <= calendar.monthrange(2028, mo_i)[1]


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
    clean = text.replace("\x00", " ").strip()
    dt_iso: str | None = None
    tm_str: str | None = None

    def cut(frag: str) -> None:
        nonlocal clean
        clean = clean.replace(frag, " ", 1)

    def _safe_date(y: int, mo: int, da: int) -> str | None:
        if not (2000 <= y <= 2099 and 1 <= mo <= 12 and 1 <= da <= 31):
            return None
        try:
            return date(y, mo, da).isoformat()
        except ValueError:
            return None

    # 0) 변경/연장 화살표 표현 ('4월24일(금) => 5월1일(금)', '5.3 -> 5.7')은 변경 후 날짜 우선
    m_rev = re.search(
        r"(?:\d{2,4}\s*[.\-/]\s*)?\d{1,2}\s*(?:월\s*\d{1,2}\s*일|[./]\s*\d{1,2}\.?)\s*(?:\([월화수목금토일]\))?\s*(?:=>|->|→)\s*"
        r"(?:(?:[`'‘’])?(\d{2,4})\s*[.\-/]\s*)?(\d{1,2})\s*(?:월\s*(\d{1,2})\s*일|[./]\s*(\d{1,2})\.?)",
        clean,
    )
    if m_rev:
        ry, rmo = m_rev.group(1), int(m_rev.group(2))
        rda = int(m_rev.group(3) or m_rev.group(4))
        if ry:
            y_val = int(ry) if len(ry) == 4 else 2000 + int(ry)
            dt_iso = _safe_date(y_val, rmo, rda)
        else:
            dt_iso = _nearest_md(today, rmo, rda)
        if dt_iso:
            cut(m_rev.group(0))

    # 1) 기간 표현(~ 2026. 12. 20., ~ '26. 8. 14., ~ 12월 20일, ~ 12/20, ~ 12. 20.)은 마감일(뒤 날짜) 우선
    if not dt_iso:
        m_range = re.search(r"~\s*(20\d{2})\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?", clean)
        if m_range:
            dt_iso = _safe_date(int(m_range.group(1)), int(m_range.group(2)), int(m_range.group(3)))
    if not dt_iso:
        m_range = re.search(r"~\s*(?:[`'‘’])?(2\d)\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?(?!\d)", clean)
        if m_range:
            dt_iso = _safe_date(2000 + int(m_range.group(1)), int(m_range.group(2)), int(m_range.group(3)))
    if not dt_iso:
        m_range = re.search(r"~\s*(\d{1,2})\s*월\s*(\d{1,2})\s*일", clean)
        if m_range:
            dt_iso = _nearest_md(today, int(m_range.group(1)), int(m_range.group(2)))
    if not dt_iso:
        m_range = re.search(r"~\s*(\d{1,2})\s*[./]\s*(\d{1,2})\.?(?!\d)", clean)
        if m_range:
            dt_iso = _nearest_md(today, int(m_range.group(1)), int(m_range.group(2)))

    # 2) 공문서 정식 날짜 (2026. 12. 18. / 2026-12-18 / 2026/12/18)
    if not dt_iso:
        m_full = re.search(r"(20\d{2})\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?", clean)
        if m_full:
            dt_iso = _safe_date(int(m_full.group(1)), int(m_full.group(2)), int(m_full.group(3)))
            if dt_iso:
                cut(m_full.group(0))

    # 2-b) 공문서 2자리 연도 약식 날짜 (`26.8.14., '26. 7. 23., ‘26. 4. 14., 26. 4. 17.)
    if not dt_iso:
        m_yy = re.search(r"(?<![0-9])(?:[`'‘’])?(2\d)\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})\.?(?!\d)", clean)
        if m_yy:
            dt_iso = _safe_date(2000 + int(m_yy.group(1)), int(m_yy.group(2)), int(m_yy.group(3)))
            if dt_iso:
                cut(m_yy.group(0))

    # 2-c) 괄호 내 쉼표 오타 날짜: 금일(11,18 (수)), (11,25, 수)
    if not dt_iso:
        m_ctypo = re.search(r"\(\s*(\d{1,2})\s*,\s*(\d{1,2})(?:\s*[,(\s]\s*[월화수목금토일]|\s*\))", clean)
        if m_ctypo:
            dt_iso = _nearest_md(today, int(m_ctypo.group(1)), int(m_ctypo.group(2)))
            if dt_iso:
                cut(m_ctypo.group(0))

    if not dt_iso:
        m = re.search(r"(?:(내년|명년)\s*)?(\d{1,2})\s*월\s*(\d{1,2})\s*일", clean)
        if m and _is_month_day(m.group(2), m.group(3)):
            if m.group(1):
                dt_iso = _safe_date(today.year + 1, int(m.group(2)), int(m.group(3)))
            else:
                dt_iso = _nearest_md(today, int(m.group(2)), int(m.group(3)))
            if dt_iso:
                cut(m.group(0))
        else:
            m = re.search(r"(?<!\d)(\d{1,2})\s*[./]\s*(\d{1,2})\.?(?!\d)", clean)
            if m and _is_month_day(m.group(1), m.group(2)):
                dt_iso = _nearest_md(today, int(m.group(1)), int(m.group(2)))
                if dt_iso:
                    cut(m.group(0))
            else:
                def _shift_month(y0: int, m0: int, delta: int) -> tuple[int, int]:
                    total = (y0 * 12 + (m0 - 1)) + delta
                    return total // 12, (total % 12) + 1

                monday = today - timedelta(days=today.weekday())

                # 1) 내년/명년 명시적 날짜
                if (m := re.search(r"(?:내년|명년)\s*(\d{1,2})\s*월\s*(\d{1,2})\s*일", clean)):
                    dt_iso = _safe_date(today.year + 1, int(m.group(1)), int(m.group(2)))
                    if dt_iso:
                        cut(m.group(0))
                elif (m := re.search(r"(?:내년|명년)\s*(\d{1,2})\s*월(?:\s*달)?\s*(?:(초|중순|하순|말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에|마감|한))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))", clean)):
                    mo = int(m.group(1))
                    if 1 <= mo <= 12:
                        k = m.group(2)
                        da = 5 if k == "초" else (15 if k == "중순" else (25 if k == "하순" else calendar.monthrange(today.year + 1, mo)[1]))
                        dt_iso = date(today.year + 1, mo, da).isoformat()
                        cut(m.group(0))
                elif (m := re.search(r"(?:내년|명년)\s*초|(?<![가-힣])연초(?:\s*(?:까지|전까지|내로|에))?", clean)):
                    dt_iso = date(today.year + 1, 1, 2).isoformat()
                    cut(m.group(0))
                # 2) 오늘/내일/모레/글피 + 한자어(금일/당일/익일/명일/낼) + 한국어 마감 접미사 조합 매트릭스
                elif (m := re.search(
                    r"(?<![가-힣])(오늘|금일|당일|내일|익일|명일|낼|모레|글피)"
                    r"(?:\s*(?:중으로|중에|중|내로|안으로|안에|이내에?|전까지|까지|마감|한))?"
                    r"(?=[\s,.)!~]|까지|부터|에|오전|오후|아침|점심|저녁|밤|퇴근|\d|$)",
                    clean,
                )):
                    offset = {"오늘": 0, "금일": 0, "당일": 0, "내일": 1, "익일": 1, "명일": 1, "낼": 1, "모레": 2, "글피": 3}[m.group(1)]
                    dt_iso = (today + timedelta(days=offset)).isoformat()
                    cut(m.group(0))
                # 3) 주 + 요일 (요일/욜 생략 포함 + 마감 접미사 조합)
                elif (m := re.search(
                    r"(다다음\s*주|차차주|이번\s*주|금주|다음\s*주|담주|차주|내주)\s*([월화수목금토일])(?:요일|욜)?"
                    r"(?:\s*(?:중으로|중에|중|내로|안으로|안에|이내에?|전까지|까지|마감|한))?"
                    r"(?=[\s,.)!~]|까지|부터|에|오전|오후|아침|점심|저녁|밤|퇴근|\d|$)",
                    clean,
                )):
                    t_off = DOW_KO.index(m.group(2))
                    prefix = m.group(1)
                    if "다다음" in prefix or "차차" in prefix:
                        dt_iso = (monday + timedelta(days=14 + t_off)).isoformat()
                    elif any(k in prefix for k in ("다음", "담", "차주", "내주")):
                        dt_iso = (monday + timedelta(days=7 + t_off)).isoformat()
                    else:
                        dt_iso = (monday + timedelta(days=t_off)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"([월화수목금토일])(?:요일|욜)(?:\s*(?:중으로|중에|중|내로|안으로|안에|이내에?|전까지|까지|마감|한))?", clean)):
                    t_off = DOW_KO.index(m.group(1))
                    diff = (t_off - today.weekday() + 7) % 7
                    dt_iso = (today + timedelta(days=diff)).isoformat()
                    cut(m.group(0))
                # 4) 주 단위 마감 표현
                elif (m := re.search(r"(?:다다음\s*주|차차주)\s*(?:내로|안으로|이내에?|안에|중에?|중으로|말까지|말에?|전까지|까지|마감|한)", clean)):
                    dt_iso = (monday + timedelta(days=18)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:다음\s*주|담주|차주|내주)\s*주말(?:\s*(?:까지|전까지|내로|안으로|이내에?|에|중으로|중에?))?", clean)):
                    dt_iso = (monday + timedelta(days=13)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:다음\s*주|담주|차주|내주)\s*(?:내로|안으로|이내에?|안에|중에?|중으로|말까지|말에?|전까지|까지|마감|한)", clean)):
                    dt_iso = (monday + timedelta(days=11)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:(?:이번\s*주|금주)\s*(?:내로|안으로|이내에?|안에|중에?|중으로|말까지|말에?|전까지|까지|마감|한)|(?<![가-힣])(?:주\s*내로?|주내|주중\s*(?:내로|안으로|중으로|까지|전까지|에?)))", clean)):
                    target_off = 4 if today.weekday() <= 4 else 6
                    dt_iso = (monday + timedelta(days=target_off)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:이번\s*)?주말(?:\s*(?:까지|전까지|내로|안으로|이내에?|에|중으로|중에?))?", clean)):
                    dt_iso = (monday + timedelta(days=6)).isoformat()
                    cut(m.group(0))
                # 5) 월 초/중순/하순/말일 표현 (이번달/다음달/다다음달/N월/월말/월초)
                elif (m := re.search(r"(?:이번\s*달|이달|금월|당월)\s*(초|중순|하순)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?", clean)):
                    da = {"초": 5, "중순": 15, "하순": 25}[m.group(1)]
                    dt_iso = date(today.year, today.month, da).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:이번\s*달|이달|금월|당월)\s*(?:(?:말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))", clean)):
                    last_d = calendar.monthrange(today.year, today.month)[1]
                    dt_iso = date(today.year, today.month, last_d).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:다음\s*달|내달|익월)\s*(초|중순|하순)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?", clean)):
                    ny, nm = _shift_month(today.year, today.month, 1)
                    da = {"초": 5, "중순": 15, "하순": 25}[m.group(1)]
                    dt_iso = date(ny, nm, da).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:다음\s*달|내달|익월)\s*(?:(?:말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))", clean)):
                    ny, nm = _shift_month(today.year, today.month, 1)
                    last_d = calendar.monthrange(ny, nm)[1]
                    dt_iso = date(ny, nm, last_d).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:다다음\s*달|내후월)\s*(?:(초|중순|하순)|(?:말일|마지막\s*날|말)|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지))(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?", clean)):
                    ny, nm = _shift_month(today.year, today.month, 2)
                    k = m.group(1)
                    da = {"초": 5, "중순": 15, "하순": 25}[k] if k else calendar.monthrange(ny, nm)[1]
                    dt_iso = date(ny, nm, da).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(\d{1,2})\s*월(?:\s*달)?\s*(?:(초|중순|하순|말일|마지막\s*날|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중에?|중으로|전까지|까지|마감|한))", clean)):
                    mo = int(m.group(1))
                    if 1 <= mo <= 12:
                        k = m.group(2)
                        y = today.year
                        da = 5 if k == "초" else (15 if k == "중순" else (25 if k == "하순" else calendar.monthrange(y, mo)[1]))
                        cand = date(y, mo, da)
                        if cand < today:
                            y += 1
                            da = 5 if k == "초" else (15 if k == "중순" else (25 if k == "하순" else calendar.monthrange(y, mo)[1]))
                            cand = date(y, mo, da)
                        dt_iso = cand.isoformat()
                        cut(m.group(0))
                # 6) 분기 / 반기 / 연말
                elif (m := re.search(r"([1-4])\s*분기(?:\s*(?:말|말일|내로|안으로|이내에?|전까지|까지|중으로|중에?|에))?", clean)):
                    q_end = {1: (3, 31), 2: (6, 30), 3: (9, 30), 4: (12, 31)}[int(m.group(1))]
                    cand = date(today.year, q_end[0], q_end[1])
                    if cand < today:
                        cand = date(today.year + 1, q_end[0], q_end[1])
                    dt_iso = cand.isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(상반기|하반기)(?:\s*(?:말|내로|안으로|이내에?|전까지|까지|중으로|중에?|에))?", clean)):
                    mo, da = (6, 30) if m.group(1) == "상반기" else (12, 31)
                    cand = date(today.year, mo, da)
                    if cand < today:
                        cand = date(today.year + 1, mo, da)
                    dt_iso = cand.isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:(?:올해|금년)\s*(?:(?:말일|말)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?|(?:내로|안으로|이내에?|안에|중으로|중에?|전까지|까지))|연말(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?)", clean)):
                    dt_iso = date(today.year, 12, 31).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?<![가-힣0-9])(?:월말|말일)(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?", clean)):
                    last_d = calendar.monthrange(today.year, today.month)[1]
                    dt_iso = date(today.year, today.month, last_d).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?<![가-힣0-9])월초(?:\s*(?:까지|전까지|내로|안으로|이내에?|에))?", clean)):
                    cand = date(today.year, today.month, 5)
                    if cand < today:
                        ny, nm = _shift_month(today.year, today.month, 1)
                        cand = date(ny, nm, 5)
                    dt_iso = cand.isoformat()
                    cut(m.group(0))
                # 7) 상대 오프셋 (이틀/사흘/나흘/닷새/열흘/보름, 일주일/N주, 한달/N개월, N일 내로/뒤)
                elif (m := re.search(r"(이틀|사흘|나흘|닷새|열흘|보름)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)", clean)):
                    off = {"이틀": 2, "사흘": 3, "나흘": 4, "닷새": 5, "열흘": 10, "보름": 15}[m.group(1)]
                    dt_iso = (today + timedelta(days=off)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:일주일|한\s*주일|1\s*주일?)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)", clean)):
                    dt_iso = (today + timedelta(days=7)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(?:이주일|2\s*주일?)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)", clean)):
                    dt_iso = (today + timedelta(days=14)).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(\d{1,2})\s*주일?\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)", clean)):
                    nw = int(m.group(1))
                    if 1 <= nw <= 12:
                        dt_iso = (today + timedelta(days=nw * 7)).isoformat()
                        cut(m.group(0))
                elif (m := re.search(r"(?:한\s*달|1\s*개월)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)", clean)):
                    ny, nm = _shift_month(today.year, today.month, 1)
                    dt_iso = date(ny, nm, min(today.day, calendar.monthrange(ny, nm)[1])).isoformat()
                    cut(m.group(0))
                elif (m := re.search(r"(\d{1,2})\s*(?:개월|달)\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)", clean)):
                    nm_add = int(m.group(1))
                    if 1 <= nm_add <= 12:
                        ny, nm = _shift_month(today.year, today.month, nm_add)
                        dt_iso = date(ny, nm, min(today.day, calendar.monthrange(ny, nm)[1])).isoformat()
                        cut(m.group(0))
                elif (m := re.search(r"(\d{1,2})\s*일\s*(?:내로|안으로|이내에?|안에|후에?|뒤에?)", clean)):
                    n_days = int(m.group(1))
                    if 1 <= n_days <= 90:
                        dt_iso = (today + timedelta(days=n_days)).isoformat()
                        cut(m.group(0))
                else:
                    m = re.search(r"(?<!\d)(\d{1,2})\s*일(?![가-힣]*\s*(안|동안|간|째|차|회))", clean)
                    if m:
                        da = int(m.group(1))
                        if 1 <= da <= 31:
                            mo, y = today.month, today.year
                            if da < today.day:
                                mo += 1
                                if mo > 12:
                                    mo = 1
                                    y += 1
                            dt_iso = _safe_date(y, mo, da)
                            if dt_iso:
                                cut(m.group(0))

    # 시간 인식 (오전/오후 H:MM 포함)
    m = re.search(r"(오전|오후|아침|낮|저녁|밤)?\s*(\d{1,2})\s*시(?!\s*간(?!담))(?:\s*(\d{1,2})\s*분|\s*(반))?", clean)
    if m:
        h = int(m.group(2))
        mi = 30 if m.group(4) else (int(m.group(3)) if m.group(3) else 0)
        ampm = m.group(1)
        if ampm in ("오후", "저녁", "밤") and h < 12:
            h += 12
        elif ampm == "낮" and 1 <= h <= 6:
            h += 12
        elif ampm in ("오전", "아침") and h == 12:
            h = 0
        elif not ampm and 1 <= h <= 6:
            h += 12
        if 0 <= h <= 23 and 0 <= mi <= 59:
            tm_str = f"{h:02d}:{mi:02d}"
            cut(m.group(0))
    elif (m := re.search(r"(오전|오후|아침|낮|저녁|밤)?\s*(\d{1,2}):(\d{2})(?::\d{2})?", clean)):
        h, mi = int(m.group(2)), int(m.group(3))
        ampm = m.group(1)
        if ampm in ("오후", "저녁", "밤") and h < 12:
            h += 12
        elif ampm == "낮" and 1 <= h <= 6:
            h += 12
        elif ampm in ("오전", "아침") and h == 12:
            h = 0
        if 0 <= h <= 23 and 0 <= mi <= 59:
            tm_str = f"{h:02d}:{mi:02d}"
            cut(m.group(0))
    elif (m := re.search(r"(?:점심\s*전(?:까지)?|오전\s*중(?:으로|에)?)", clean)):
        tm_str = "11:30"
        cut(m.group(0))
    elif (m := re.search(r"(?:정오|점심\s*시간)", clean)):
        tm_str = "12:00"
        cut(m.group(0))
    elif (m := re.search(r"오후\s*중(?:으로|에)?", clean)):
        tm_str = "17:00"
        cut(m.group(0))
    elif (m := re.search(r"(?:퇴근\s*전(?:까지)?|일과\s*후)", clean)):
        tm_str = "18:00"
        cut(m.group(0))
    elif (m := re.search(r"자정(?:까지)?", clean)):
        tm_str = "23:59"
        cut(m.group(0))

    if dt_iso:
        clean = re.sub(r"[월화수목금토일](?:요일|욜)", " ", clean)
        clean = re.sub(r"(^|\s)(까지|전까지|부터|에|내로|안으로|이내에?|안에|중으로|중에?|마감)(\s|$)", " ", clean)
    clean = re.sub(r"^(까지|전까지|부터|내로|안으로|이내에?|중으로|중에?)\s*", "", clean)
    clean = re.sub(r"\s+", " ", clean).strip(" ,.-—·•[]()")
    return dt_iso, tm_str, clean


def _strip_past_tense_dates(text: str) -> str:
    """'지난주 금요일에', '어제', '작년 12월' 등 과거 날짜 표현만 정밀 제거 (업무명 보존)."""
    t = re.sub(
        r"(?:지난\s*(?:주|달|월)|저번\s*주|어제|그제|작년|전년도)"
        r"(?:\s*(?:[월화수목금토일](?:요일|욜)?|\d{1,2}\s*(?:월|일)|오전|오후|\d{1,2}\s*시))*"
        r"(?:에|께|쯤)?(?:\s*(?:말씀하신|얘기한|이야기한|보낸|받은|공유한))?",
        " ",
        text,
    )
    return t


def _clean_colloquial_title(raw: str) -> str:
    """구어체 카톡·메신저 문장에서 앞쪽 인사·호칭과 뒤쪽 부탁 어미를 정리해 핵심 업무명 추출."""
    t = re.sub(r"\s+", " ", (raw or "").replace("\x00", " ")).strip()
    # RE: / FW: / Fwd: 접두 반복 제거
    t = re.sub(r"^(?:(?:RE|FW|Fwd)\s*[:：]\s*)+", "", t, flags=re.I).strip()
    # 앞쪽 인사말·호칭 제거 (반복 적용)
    lead_patterns = [
        r"^(?:안녕하세요|안녕하십니까|수고하십니다|수고하세요|고생하십니다|감사합니다|죄송합니다|실례합니다|단체메시지\s*양해\s*부탁드립니다)[!.,~\s]*",
        r"^(?:[가-힣]{1,4}\s*)?(?:과장님|팀장님|부장님|차장님|대리님|주임님|주무관님|선생님|교수님|실장님|국장님|원장님|소장님|계장님|담당자님|님)[!,~:\s]*",
        r"^(?:저|저는)\s+[가-힣]{1,5}(?:입니다|예요|에요|인데요|인데)[!.,~\s]*",
        r"^(?:다름이\s*아니라|혹시|저기|그런데|근데|참고로|우선|먼저|아까|방금|조금\s*전(?:에)?|이전(?:에)?)\s*",
        r"^(?:회의\s*때|통화\s*때|전화(?:로)?|메일(?:로)?|카톡(?:으로)?|메신저(?:로)?)\s*(?:말씀하신|얘기한|이야기한|공유드린|전달드린|부탁드린)\s*",
    ]
    for _ in range(4):
        prev = t
        for pat in lead_patterns:
            t = re.sub(pat, "", t).strip()
        if t == prev:
            break

    # 뒤쪽 구어체 부탁/마무리 어미 정리 (2회 적용)
    for _ in range(2):
        t = re.sub(
            r"(?:건인데요|건인데|관련해서요|관련해서|관련입니다|부탁드립니다|부탁드려요|부탁해요|부탁합니다|"
            r"해주시면\s*감사하겠습니다|해주시면\s*좋겠습니다|해\s*주세요|해주세요|주시면\s*감사하겠습니다|"
            r"확인\s*부탁드립니다|확인\s*부탁드려요|공유\s*부탁드립니다|회신\s*부탁드립니다|"
            r"전달\s*부탁드립니다|참고\s*부탁드립니다|바랍니다|요청드립니다|요청합니다)[!.,~\s]*$",
            "",
            t,
        ).strip(" ,.-—·•:;")

    # 너무 길면 첫 절/문장 기준으로 자연스럽게 압축
    if len(t) > 48:
        parts = re.split(r"[.!?]|,\s+|\s+(?:그래서|그런데|그리고|또한|아울러)\s+", t)
        cand = next((p.strip() for p in parts if len(p.strip()) >= 4), t)
        t = cand[:45].rstrip(" ,.-—·•") + ("..." if len(cand) > 45 else "")
    return t


def _strip_official_footer(lines: list[str]) -> list[str]:
    """공문서 '끝.' 이후의 발신기관·기안자·연락처 푸터 제거."""
    out: list[str] = []
    for ln in lines:
        if re.match(r"^끝\.?$", ln.strip()):
            break
        out.append(ln)
    return out or lines


_DEADLINE_POS_STRONG = re.compile(
    r"(?:제출\s*기한|제출\s*시기|제출\s*일|회신\s*기한|신청\s*기한|접수\s*기한|입력\s*기한|마감\s*기한|마감\s*일|제출\s*마감|회신\s*마감)"
)
_DEADLINE_POS_HIGH = re.compile(
    r"(?:회의\s*일시|교육\s*일시|행사\s*일시|일\s*시\s*[:：]|일\s*자\s*[:：]|기\s*한\s*[:：]|지급\s*일\s*[:：]|제출\s*[:：])"
)
_DEADLINE_POS_MED = re.compile(
    r"(?:신청\s*기간|접수\s*기간|입력\s*기간|실시\s*기간|제출\s*기간|수정\s*기간|기\s*간\s*[:：]|"
    r"까지\s*(?:제출|회신|입력|작성|송부|신청|접수|마감|완료|부탁|확인)|중으로|내로|안으로|이내에?|전까지)"
)
_DEADLINE_POS_WEAK = re.compile(r"(?:~|까지|마감|예정|기한엄수)")

_DEADLINE_NEG_STRONG = re.compile(
    r"(?:보낸\s*날짜|받는\s*날짜|등록\s*일자|결재\s*일자|기안\s*일자|시\s*행\s*[:\s]|접\s*수\s*[:\s]|"
    r"발간|공포|제정|개정|시행됨|시행\)|기준\s*(?:소속|재직|근무|퇴직|임용|전임|모든)|임기만료|실적\s*기간|적용\s*\(|"
    r"Copyright|Received|Accepted|Revised|ISSN|eISSN)"
)
_DEADLINE_NEG_MED = re.compile(
    r"(?:^관\s*련\s*[:\s]|추진\s*경과|추진\s*근거|지난\s*주|전\s*월\s*시행|제출\s*완료|선정\s*완료|보고\s*완료)"
)


def _score_deadline_clause(clause: str) -> int:
    """날짜가 포함된 문장/절의 마감일 적합도 점수 계산 (문맥 기반)."""
    score = 0
    if _DEADLINE_POS_STRONG.search(clause):
        score += 100
    elif _DEADLINE_POS_HIGH.search(clause):
        score += 75
    elif _DEADLINE_POS_MED.search(clause):
        score += 45
    elif _DEADLINE_POS_WEAK.search(clause):
        score += 15

    if _DEADLINE_NEG_STRONG.search(clause):
        score -= 130
    if _DEADLINE_NEG_MED.search(clause):
        score -= 65
    return score


def _pick_best_deadline(lines: list[str], today: date) -> tuple[str | None, str | None]:
    """문서/메시지 전체 라인에서 문맥 점수가 가장 높은 마감일·일시 선택."""
    best: tuple[int, int, str, str | None] | None = None
    clause_idx = 0
    for ln in lines:
        # 매우 긴 HWPX 표/요약 줄은 항목 기호 기준으로 절 단위 분리해 정확도 향상
        sub_clauses = re.split(r"(?=[❍○▪●■□]\s*|\n)", ln) if len(ln) > 180 else [ln]
        for cl in sub_clauses:
            cl = cl.strip()
            if not cl or len(cl) < 2:
                continue
            clause_idx += 1
            if _DEADLINE_NEG_STRONG.search(cl) and not _DEADLINE_POS_STRONG.search(cl):
                continue
            d, t, _ = _extract_datetime_from_text(_strip_past_tense_dates(cl), today)
            if not d:
                continue
            sc = _score_deadline_clause(cl)
            # 2000~2024년 같은 오래된 과거 연도는 지침/추진경과일 가능성이 높으므로 강한 감점
            try:
                y_num = int(d[:4])
                if y_num < today.year - 1:
                    sc -= 140
            except ValueError:
                pass
            if sc < 0:
                continue
            # 동점이면 더 높은 점수 > 더 앞쪽(보통 본문 핵심) 우선
            cand = (sc, -clause_idx, d, t)
            if best is None or cand[:2] > best[:2]:
                best = cand
    if best:
        return best[2], best[3]
    return None, None


def _extract_korus_bot_notice(text: str, today: date) -> dict[str, Any] | None:
    """[공문 제출 안내] 자동 알림 카드 전용 파서."""
    if "[공문 제출 안내]" not in text and not (
        re.search(r"공문명\s*[:：]", text) and re.search(r"제출기한\s*[:：]", text)
    ):
        return None

    lines = [ln.strip() for ln in text.splitlines() if ln.strip() and "\x00" not in ln]
    if not lines:
        lines = [ln.replace("\x00", "").strip() for ln in text.splitlines() if ln.strip()]

    title = ""
    dt_iso, tm_str = None, None
    for ln in lines:
        m_t = re.match(r"^공문명\s*[:：]\s*(.+)$", ln)
        if m_t and len(m_t.group(1).strip()) > len(title):
            title = m_t.group(1).strip()
        m_d = re.match(r"^제출기한\s*[:：]\s*(.+)$", ln)
        if m_d and not dt_iso:
            d, t, _ = _extract_datetime_from_text(m_d.group(1), today)
            if d:
                dt_iso, tm_str = d, t

    # 제출기한 줄에 시간이 없으면 본문 마감 줄에서 시간 보완
    if dt_iso and not tm_str:
        _, t2 = _pick_best_deadline(lines, today)
        if t2:
            tm_str = t2
    if not dt_iso:
        dt_iso, tm_str = _pick_best_deadline(lines, today)

    title = re.sub(r"^[「『\[\(]?", "", title)
    title = re.sub(r"[」』\]\)]?$", "", title).strip()
    title = title[:55].rstrip(" .:-") or "공문 제출 안내"
    return {
        "title": title,
        "date": dt_iso,
        "time": tm_str,
        "memo": "\n".join(lines).strip(),
        "target": "calendar" if dt_iso else "task",
    }


def _strip_korus_thread(text: str) -> tuple[str, list[str], bool]:
    """코러스 메신저 답장 체인 헤더(보낸 날짜/받는 사람 등) 제거 및 원제목 추출."""
    is_korus = bool(
        re.search(r"-{5,}\s*원본\s*내용\s*-{5,}", text)
        or re.search(r"(?:^|\n)\s*(?:보낸|받는)\s*날짜\s*[:：]", text)
        or "\x00" in text
    )
    if not is_korus:
        return "", [ln.strip() for ln in text.splitlines() if ln.strip()], False

    raw_lines = text.splitlines()
    best_subj = ""
    clean_lines: list[str] = []

    def _clean_subj(s: str) -> str:
        s = s.replace("\x00", "").strip()
        s = re.sub(r"^(?:(?:RE|FW|Fwd)\s*[:：]\s*)+", "", s, flags=re.I).strip()
        return s

    # 첫 줄에 \x00이 있으면 메신저 제목줄로 취급
    start_i = 0
    if raw_lines and ("\x00" in raw_lines[0] or re.match(r"^(?:RE|FW|Fwd)\s*[:：]", raw_lines[0].strip(), re.I)):
        c0 = _clean_subj(raw_lines[0])
        if c0 and len(c0) >= 3:
            best_subj = c0
        start_i = 1

    for ln in raw_lines[start_i:]:
        s = ln.replace("\x00", "").strip()
        if not s:
            continue
        if re.match(r"^-{5,}\s*원본\s*내용\s*-{5,}$", s):
            continue
        m_subj = re.match(r"^제\s*목\s*[:：]\s*(.*)$", s)
        if m_subj:
            cs = _clean_subj(m_subj.group(1))
            if len(cs) > len(best_subj):
                best_subj = cs
            continue
        if re.match(r"^(?:(?:보낸|\[이름\])\s*사람|받는\s*사람|참\s*조|(?:보낸|받는)\s*날짜)\s*[:：]", s):
            continue
        clean_lines.append(s)

    return best_subj, clean_lines, True


def _extract_official_doc(lines: list[str], full_text: str, today: date) -> dict[str, Any] | None:
    """공문서(수신/제목/시행/관련/제출기한/끝.) 전용 고정밀 파서."""
    joined = "\n".join(lines)
    doc_hits = len(re.findall(r"(?:^|\n)\s*(?:수\s*신|제\s*목|시\s*행|관\s*련|협\s*조|붙\s*임|제출\s*기한|회신\s*기한)", joined))
    if doc_hits < 2 and not re.search(r"(?:^|\n)\s*제\s*목\s*[:\s]", joined):
        return None

    body_lines = _strip_official_footer(lines)
    title = ""
    for ln in body_lines:
        m = re.match(r"^제\s*목\s*[:：]?\s*(.+)$", ln)
        if m:
            title = m.group(1).strip()
            break
    if not title:
        for ln in body_lines:
            if not re.match(r"^(?:수\s*신|경\s*유|시\s*행|접\s*수|관\s*련|협\s*조|우\s*\d)", ln):
                title = ln
                break

    non_header = [
        ln for ln in body_lines
        if not re.match(r"^(?:수\s*신|경\s*유|시\s*행|접\s*수|관\s*련|협\s*조|붙\s*임|우\s*\d)", ln)
    ]
    dt_iso, tm_str = _pick_best_deadline(non_header, today)

    title = re.sub(r"^[\[\(]?(공지|안내|필독|긴급|알림|재안내)[\]\)]?\s*", "", title).strip()
    title = title[:55].rstrip(" .:-") or body_lines[0][:55]
    return {
        "title": title,
        "date": dt_iso,
        "time": tm_str,
        "memo": "\n".join(body_lines).strip(),
        "target": "calendar" if dt_iso else "task",
    }


def _parse_single_rule(text: str, today: date) -> dict[str, Any]:
    clean_raw = text.replace("\x00", " ").strip()
    dt_iso, tm_str, clean = _extract_datetime_from_text(_strip_past_tense_dates(clean_raw), today)
    polished = _clean_colloquial_title(clean)
    title = polished or clean or clean_raw[:60]
    if len(title) > 60:
        title = title[:57].rstrip() + "..."
    return {
        "title": title,
        "date": dt_iso,
        "time": tm_str,
        "memo": clean_raw if clean_raw != title else "",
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


_ACK_ONLY_RE = re.compile(
    r"^(?:(?:네|넵|예|감사합니다|감사드립니다|고맙습니다|확인했습니다|확인하였습니다|확인중입니다|알겠습니다|수고하세요|수고하십니다|죄송합니다|아닙니다|괜찮습니다|오케이|ok|선생님|주무관님|팀장님|과장님)[!.,~^\s;]*)+$",
    re.I,
)


def _extract_rule_based(text: str, today: date) -> list[dict[str, Any]]:
    if not text or not text.strip():
        return []

    # 0) [공문 제출 안내] 정형 카드 최우선
    bot_notice = _extract_korus_bot_notice(text, today)
    if bot_notice:
        return [bot_notice]

    # 1) 코러스 메신저 답장 체인 헤더 제거 (보낸 날짜/받는 사람 노이즈 원천 차단)
    korus_subj, raw_lines, is_korus = _strip_korus_thread(text)
    if not raw_lines and korus_subj:
        raw_lines = [korus_subj]
    if not raw_lines:
        return []

    clean_text = "\n".join(raw_lines)

    # 2) 공문서 구조 우선 판별 (수신/제목/시행/제출기한/끝.)
    if not is_korus:
        official = _extract_official_doc(raw_lines, clean_text, today)
        if official:
            return [official]

    # 3) 코러스 메신저 또는 개조식 공지/안내문은 1건으로 묶고 문맥 점수로 마감일 추출
    if is_korus or _looks_like_single_notice(raw_lines, clean_text):
        body_lines = _strip_official_footer(raw_lines)
        dt_iso, tm_str = _pick_best_deadline(body_lines, today)

        # 제목 후보: 코러스 원제목 > 첫 의미 있는 비인사/비답장 줄
        title = ""
        if korus_subj:
            title = re.sub(r"^[\[\(]?(공지|안내|필독|긴급|알림|재안내)[\]\)]?\s*", "", korus_subj).strip()
        if not title:
            for ln in body_lines:
                cand = re.sub(r"^[\[\(]?(공지|안내|필독|긴급|알림|재안내)[\]\)]?\s*", "", ln).strip()
                cand = re.sub(r"^(?:[\-\*\•]\s*|\d+[\.\)]\s*)", "", cand).strip()
                if not cand or _ACK_ONLY_RE.match(cand) or re.match(r"^\d{1,4}$", cand):
                    continue
                cleaned = _clean_colloquial_title(cand)
                if cleaned and len(cleaned) >= 3 and not _ACK_ONLY_RE.match(cleaned):
                    title = cleaned
                    break
        if not title:
            title = _clean_colloquial_title(body_lines[0]) or body_lines[0]

        title = title[:55].rstrip(" .:-") or body_lines[0][:55]
        return [
            {
                "title": title,
                "date": dt_iso,
                "time": tm_str,
                "memo": "\n".join(body_lines).strip(),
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


def _call_gemini(model: str, key: str, payload: dict[str, Any], read_timeout: float) -> Any:
    resp = net.request(
        "POST",
        f"https://generativelanguage.googleapis.com/v1beta/models/{urllib.parse.quote(model)}:generateContent",
        headers={"x-goog-api-key": key},
        json=payload,
        timeout=(net.CONNECT_TIMEOUT, read_timeout),
    )
    if resp.status_code != 200:
        detail = net.error_detail(resp)
        raise net.ApiError(f"HTTP {resp.status_code}" + (f" · {detail}" if detail else ""), resp.status_code)
    return _parse_gemini_json_response(resp.json())


def _parse_gemini_json_response(data: dict[str, Any]) -> Any:
    cands = data.get("candidates") or []
    if not cands:
        raise ValueError("응답 후보가 비어 있습니다.")
    parts = (cands[0].get("content") or {}).get("parts") or []
    txt_chunks = [p.get("text", "") for p in parts if isinstance(p, dict) and not p.get("thought") and p.get("text")]
    txt = "".join(txt_chunks).strip()
    if not txt:
        txt = "".join(p.get("text", "") for p in parts if isinstance(p, dict) and p.get("text")).strip()
    # 마크다운 코드펜스 제거
    txt = re.sub(r"^```(?:json)?\s*", "", txt)
    txt = re.sub(r"\s*```$", "", txt).strip()
    return json.loads(txt)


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
            "1) 교육 안내, 행사 공지, 공문처럼 하나의 주제에 대해 대상·기간·방법·접속링크·유의사항이 개조식으로 길게 적힌 글은 절대 여러 항목으로 쪼개지 말고 **1개의 일정**으로 묶으세요.\n"
            "2) 서로 다른 독립된 업무가 명시된 경우에만 항목별로 분리하세요.\n"
            "3) title은 날짜/시간을 뺀 핵심 업무명(예: '보안교육 이수 마감', '주간회의')으로 35자 이내로 깔끔하게 요약하세요.\n"
            "4) date는 마감일 또는 실시일 기준 YYYY-MM-DD(없으면 null), time은 24시간제 HH:MM(없으면 null). 기간(A~B)이 있으면 마감일 B를 우선합니다.\n"
            "5) memo에는 원문의 접속 URL(링크 원문 그대로!), 처리/이수 방법, 담당자, 유의사항을 빠뜨리지 말고 줄바꿈 개조식으로 정리해 보존하세요.\n"
            "6) 날짜가 있으면 target은 'calendar', 없으면 'task'로 지정하세요.\n"
            '7) 반드시 {"items":[{"title":"","date":null,"time":null,"memo":"","target":"calendar"}]} JSON 형식으로만 응답하세요.\n\n'
            f"[원문]\n{cleaned}"
        )
        gen_cfg: dict[str, Any] = {
            "temperature": 0.1,
            "responseMimeType": "application/json",
        }
        if "2.5" in (model or DEFAULT_GEMINI_MODEL):
            gen_cfg["thinkingConfig"] = {"thinkingBudget": 0}
        payload = (
            {
                "contents": [{"parts": [{"text": prompt}]}],
                "generationConfig": gen_cfg,
            }
        )
        try:
            parsed = _call_gemini(model or DEFAULT_GEMINI_MODEL, key, payload, 25)
            items = _normalize_extracted_items(parsed.get("items") if isinstance(parsed, dict) else parsed)
            if items:
                return {"engine": "gemini", "items": items, "raw": cleaned}
        except Exception as e:
            warn = f"Gemini 호출 실패({e}) → 기본 규칙 추출을 사용했습니다."
            return {"engine": "rule", "items": _extract_rule_based(cleaned, today), "raw": cleaned, "warning": warn}

    return {
        "engine": "rule",
        "items": _extract_rule_based(cleaned, today),
        "raw": cleaned,
    }


# ---------- 파일(PDF·HWPX·DOCX·TXT·EML) 및 이미지(Vision / Windows OCR) 스마트 추출 ----------
def ocr_image_windows(image_bytes: bytes) -> str:
    """Windows 10/11 내장 한국어 OCR(WinRT)을 경량 PowerShell로 호출."""
    if sys.platform != "win32":
        return ""
    tmp_path = ""
    try:
        with tempfile.NamedTemporaryFile(suffix=".png", delete=False) as tf:
            tf.write(image_bytes)
            tmp_path = tf.name
        ps_script = (
            "$ErrorActionPreference='Stop'; "
            "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; "
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime; "
            "$asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]; "
            "Function Await($WinRtTask, $ResultType) { $asTask = $asTaskGeneric.MakeGenericMethod($ResultType); $netTask = $asTask.Invoke($null, @($WinRtTask)); $netTask.Wait(-1) | Out-Null; return $netTask.Result }; "
            "[Windows.Storage.StorageFile,Windows.Storage,ContentType=WindowsRuntime] | Out-Null; "
            "[Windows.Graphics.Imaging.BitmapDecoder,Windows.Graphics.Imaging,ContentType=WindowsRuntime] | Out-Null; "
            "[Windows.Media.Ocr.OcrEngine,Windows.Foundation,ContentType=WindowsRuntime] | Out-Null; "
            "$file = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($env:BC_OCR_IMG)) ([Windows.Storage.StorageFile]); "
            "$stream = Await ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream]); "
            "$decoder = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder]); "
            "$bitmap = Await ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap]); "
            "$engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages(); "
            "if ($null -eq $engine) { $lang = New-Object Windows.Globalization.Language('ko'); $engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($lang); } "
            "$result = Await ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult]); "
            "$lines = $result.Lines | ForEach-Object { $_.Text }; "
            "Write-Output ($lines -join [Environment]::NewLine)"
        )
        env = dict(os.environ)
        env["BC_OCR_IMG"] = tmp_path
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", ps_script],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=20,
            env=env,
            creationflags=flags,
        )
        if proc.returncode == 0:
            return (proc.stdout or "").strip()
        return ""
    except Exception:
        return ""
    finally:
        if tmp_path:
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def extract_schedule_from_image(
    image_bytes: bytes,
    mime_type: str = "image/png",
    gemini_api_key: str = "",
    model: str = DEFAULT_GEMINI_MODEL,
) -> dict[str, Any]:
    """스샷·포스터·스캔 이미지에서 일정 추출 (Gemini 키 있으면 Vision, 없으면 Windows 내장 OCR)."""
    if not image_bytes:
        return {"engine": "ocr", "items": [], "raw": "", "warning": "이미지 데이터가 비어 있습니다."}

    today = datetime.now(KST).date()
    dow_label = DOW_KO[today.weekday()]
    key = (gemini_api_key or "").strip()
    warning = ""

    if key:
        prompt = (
            f"오늘 날짜는 {today.isoformat()} ({dow_label}요일, 한국 시간)입니다.\n"
            "첨부된 화면 캡처, 포스터, 또는 공문 이미지에서 사용자가 처리해야 할 업무 일정·마감일·할 일을 추출하세요.\n"
            "핵심 규칙:\n"
            "1) 하나의 행사·교육·공지 안내 이미지라면 여러 항목으로 쪼개지 말고 1개의 일정으로 묶으세요.\n"
            "2) 서로 다른 독립된 업무 목록이 보이면 항목별로 분리하세요.\n"
            "3) title은 핵심 업무명을 35자 이내로 요약하고, date는 YYYY-MM-DD(기간이면 마감일 우선, 없으면 null), time은 HH:MM(없으면 null)으로 적으세요.\n"
            "4) memo에는 이미지 속 URL, 접속 방법, 장소, 유의사항을 줄바꿈으로 정리하세요.\n"
            "5) 날짜가 있으면 target은 'calendar', 없으면 'task'.\n"
            '6) 반드시 {"items":[{"title":"","date":null,"time":null,"memo":"","target":"calendar"}]} JSON 형식으로만 응답하세요.'
        )
        b64 = base64.b64encode(image_bytes).decode("ascii")
        payload = (
            {
                "contents": [
                    {
                        "parts": [
                            {"text": prompt},
                            {"inline_data": {"mime_type": mime_type or "image/png", "data": b64}},
                        ]
                    }
                ],
                "generationConfig": (
                    {"temperature": 0.1, "responseMimeType": "application/json", "thinkingConfig": {"thinkingBudget": 0}}
                    if "2.5" in (model or DEFAULT_GEMINI_MODEL)
                    else {"temperature": 0.1, "responseMimeType": "application/json"}
                ),
            }
        )
        try:
            parsed = _call_gemini(model or DEFAULT_GEMINI_MODEL, key, payload, 30)
            items = _normalize_extracted_items(parsed.get("items") if isinstance(parsed, dict) else parsed)
            if items:
                return {"engine": "gemini-vision", "items": items, "raw": "(이미지에서 AI 추출 완료)"}
        except Exception as e:
            warning = f"Gemini Vision 호출 실패({e}) → Windows 내장 문자 인식을 사용했습니다."

    ocr_text = ocr_image_windows(image_bytes)
    if not ocr_text:
        return {
            "engine": "ocr",
            "items": [],
            "raw": "",
            "warning": warning or "이미지에서 글자를 읽지 못했습니다. ⚙ 설정에 Gemini API 키를 넣으면 표·포스터도 정확히 인식합니다.",
        }
    items = _extract_rule_based(ocr_text, today)
    res: dict[str, Any] = {"engine": "ocr", "items": items, "raw": ocr_text}
    if warning:
        res["warning"] = warning
    elif not key:
        res["warning"] = "Windows 내장 문자 인식(OCR)으로 읽었습니다. 표·포스터는 ⚙에 Gemini 키 연결 시 더 정확합니다."
    return res


def _extract_docx_text(raw_bytes: bytes) -> str:
    out: list[str] = []
    with zipfile.ZipFile(io.BytesIO(raw_bytes), "r") as zf:
        if "word/document.xml" not in zf.namelist():
            return ""
        root = ET.fromstring(zf.read("word/document.xml"))
        for p in root.iter():
            if p.tag.endswith("}p"):
                chunks = [t.text for t in p.iter() if t.tag.endswith("}t") and t.text]
                line = "".join(chunks).strip()
                if line:
                    out.append(line)
    return "\n".join(out)


def _extract_hwpx_text(raw_bytes: bytes) -> str:
    out: list[str] = []
    with zipfile.ZipFile(io.BytesIO(raw_bytes), "r") as zf:
        sec_names = sorted(
            n for n in zf.namelist()
            if n.lower().startswith("contents/section") and n.lower().endswith(".xml")
        )
        for name in sec_names:
            root = ET.fromstring(zf.read(name))
            for p in root.iter():
                if p.tag.endswith("}p"):
                    chunks = [t.text for t in p.iter() if t.tag.endswith("}t") and t.text]
                    line = "".join(chunks).strip()
                    if line:
                        out.append(line)
    return "\n".join(out)


def _extract_eml_text(raw_bytes: bytes) -> str:
    msg = email.message_from_bytes(raw_bytes, policy=email_policy.default)
    parts: list[str] = []
    subj = str(msg.get("subject") or "").strip()
    if subj:
        parts.append(subj)
    if msg.is_multipart():
        for part in msg.walk():
            if part.get_content_type() == "text/plain":
                try:
                    parts.append(part.get_content())
                except Exception:
                    pass
    else:
        try:
            parts.append(msg.get_content())
        except Exception:
            pass
    return "\n".join(p.strip() for p in parts if str(p or "").strip())


def extract_content_from_file(filename: str, raw_bytes: bytes) -> dict[str, Any]:
    """PDF·HWPX·DOCX·TXT·EML·이미지 파일에서 텍스트 또는 이미지를 추출."""
    ext = Path(filename or "").suffix.lower()
    if ext in (".png", ".jpg", ".jpeg", ".webp", ".bmp"):
        mime = "image/jpeg" if ext in (".jpg", ".jpeg") else ("image/webp" if ext == ".webp" else "image/png")
        return {"kind": "image", "image_bytes": raw_bytes, "mime_type": mime}

    if ext in (".txt", ".md", ".csv"):
        for enc in ("utf-8-sig", "utf-8", "cp949", "euc-kr"):
            try:
                return {"kind": "text", "text": raw_bytes.decode(enc).strip()}
            except UnicodeDecodeError:
                continue
        return {"kind": "text", "text": raw_bytes.decode("utf-8", errors="replace").strip()}

    if ext == ".docx":
        return {"kind": "text", "text": _extract_docx_text(raw_bytes)}

    if ext == ".hwpx":
        return {"kind": "text", "text": _extract_hwpx_text(raw_bytes)}

    if ext == ".eml":
        return {"kind": "text", "text": _extract_eml_text(raw_bytes)}

    if ext == ".pdf":
        from pypdf import PdfReader

        reader = PdfReader(io.BytesIO(raw_bytes))
        pages_text: list[str] = []
        for page in reader.pages[:5]:
            t = (page.extract_text() or "").strip()
            if t:
                pages_text.append(t)
        combined = "\n\n".join(pages_text).strip()
        if len(combined) >= 15:
            return {"kind": "text", "text": combined[:8000]}
        # 스캔 PDF: 첫 페이지에 포함된 이미지를 꺼내 이미지 인식 경로로 전달
        for page in reader.pages[:2]:
            try:
                for img in page.images:
                    if img.data:
                        im_ext = Path(img.name or "").suffix.lower()
                        mime = "image/jpeg" if im_ext in (".jpg", ".jpeg") else "image/png"
                        return {"kind": "image", "image_bytes": img.data, "mime_type": mime}
            except Exception:
                continue
        return {"kind": "text", "text": combined}

    if ext == ".hwp":
        raise ValueError("구형 .hwp 파일은 한글에서 내용을 복사하거나 화면 캡처(PrtSc)로 넣어주세요. (.hwpx는 바로 지원)")

    raise ValueError(f"지원하지 않는 파일 형식입니다: {ext or filename}")


# ---------- Google OAuth 공용 ----------
_CRED_LOCK = threading.RLock()
_AUTH_FLOW_LOCK = threading.Lock()
_DEAD_REFRESH_TOKENS: set[str] = set()
_AUTH_EXPIRED_MSG = "구글 로그인이 만료되었습니다. ⚙ 설정에서 [구글 계정 연결]을 눌러 다시 로그인해 주세요."
_AUTH_NEEDED_MSG = "구글 계정 인증(캘린더 + Google Tasks)이 필요합니다. ⚙ 설정에서 [구글 계정 연결]을 눌러 주세요."


def _read_token_credentials():
    """token.json을 읽어 Credentials로 반환. 없거나 손상되었으면 None."""
    from google.oauth2.credentials import Credentials

    path = get_token_path()
    if not path.exists():
        return None
    try:
        return Credentials.from_authorized_user_file(str(path), GOOGLE_SCOPES)
    except Exception:
        return None


def _google_auth_request(url, method="GET", body=None, headers=None, timeout=None, **kwargs):
    """google-auth의 토큰 갱신 요청도 공용 세션(짧은 연결 대기 + 재시도)으로 보냄."""
    from google.auth.transport.requests import Request

    return Request(session=net.get_session())(
        url, method=method, body=body, headers=headers, timeout=net.DEFAULT_TIMEOUT, **kwargs
    )


def _get_access_token(rejected: str = "") -> str:
    """유효한 액세스 토큰 반환. 동시 요청이 겹쳐도 갱신은 한 번만 수행."""
    from google.auth.exceptions import RefreshError, TransportError

    with _CRED_LOCK:
        creds = _read_token_credentials()
        if creds is None:
            raise net.AuthRequiredError(_AUTH_NEEDED_MSG)
        # rejected: 서버가 401로 거절한 토큰. 그 사이 다른 요청이 이미 갱신했다면 새 토큰을 그대로 사용.
        if creds.valid and creds.token != rejected:
            return creds.token
        if not creds.refresh_token or creds.refresh_token in _DEAD_REFRESH_TOKENS:
            raise net.AuthRequiredError(_AUTH_EXPIRED_MSG)
        try:
            creds.refresh(_google_auth_request)
        except RefreshError as e:
            if "invalid_grant" in str(e):
                _DEAD_REFRESH_TOKENS.add(creds.refresh_token)
                raise net.AuthRequiredError(_AUTH_EXPIRED_MSG) from e
            raise net.NetworkError("구글 로그인 갱신에 실패했습니다. 잠시 후 다시 시도해 주세요.") from e
        except TransportError as e:
            raise net.NetworkError("구글 로그인 서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요.") from e
        atomic_write_text(get_token_path(), creds.to_json())
        return creds.token


def _read_login_info() -> dict[str, Any]:
    try:
        data = json.loads(get_login_info_path().read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def get_connection_status() -> dict[str, Any]:
    cred_path = get_credentials_path()
    creds = _read_token_credentials()
    expired = bool(creds and creds.refresh_token in _DEAD_REFRESH_TOKENS)
    authorized = bool(creds and not expired and (creds.valid or creds.refresh_token))
    return {
        "credentials_exists": cred_path.exists(),
        "google_authorized": authorized,
        "google_expired": expired,
        "login_expires_at": _read_login_info().get("expires_at") if authorized else None,
        "needs_scope_upgrade": False,
        "app_data_dir": str(get_app_data_dir()),
        "credentials_path": str(cred_path),
    }


def authorize_google_interactive() -> None:
    """브라우저 로그인. 기존 토큰이 만료·취소된 상태여도 항상 새로 로그인한다."""
    from google_auth_oauthlib.flow import InstalledAppFlow

    cred_path = get_credentials_path()
    if not cred_path.exists():
        raise net.AppError(f"credentials.json 파일이 없습니다. 아래 폴더에 넣어주세요:\n{cred_path.parent}")
    if not _AUTH_FLOW_LOCK.acquire(blocking=False):
        raise net.AppError("이미 구글 로그인 창이 열려 있습니다. 브라우저에서 로그인을 마쳐 주세요.")
    try:
        flow = InstalledAppFlow.from_client_secrets_file(str(cred_path), GOOGLE_SCOPES)
        flow.oauth2session.mount("https://", net.RetryAdapter())
        try:
            creds = flow.run_local_server(
                port=0,
                timeout_seconds=300,
                prompt="consent",
                success_message="구글 계정 연결이 끝났습니다. 이 창을 닫고 위젯으로 돌아가세요.",
            )
        except (requests.exceptions.ConnectionError, requests.exceptions.Timeout) as e:
            raise net.NetworkError("로그인은 되었지만 구글 서버에 연결하지 못했습니다. 다시 눌러 주세요.") from e
        except Exception as e:
            name = type(e).__name__
            if name in ("WSGITimeoutError", "AttributeError"):
                raise net.AppError("로그인 대기 시간(5분)이 지났습니다. 다시 눌러 주세요.") from e
            if name == "AccessDeniedError":
                raise net.AppError("구글 로그인에서 권한 허용이 취소되었습니다.") from e
            if isinstance(e, Warning):
                raise net.AppError("캘린더와 할 일 권한을 모두 허용해야 합니다. 다시 눌러 두 항목을 모두 체크해 주세요.") from e
            raise
        now = datetime.now(timezone.utc)
        # 구글 앱이 '테스트' 상태면 로그인 자체의 유효기간(보통 7일)이 응답에 함께 온다.
        try:
            ttl = int((flow.oauth2session.token or {}).get("refresh_token_expires_in") or 0)
        except (TypeError, ValueError):
            ttl = 0
        with _CRED_LOCK:
            atomic_write_text(get_token_path(), creds.to_json())
            atomic_write_text(
                get_login_info_path(),
                json.dumps(
                    {
                        "logged_in_at": now.isoformat(),
                        "expires_at": (now + timedelta(seconds=ttl)).isoformat() if ttl else None,
                    }
                ),
            )
    finally:
        _AUTH_FLOW_LOCK.release()


def _google_api(method: str, url: str, params: dict[str, Any] | None = None, body: Any = None) -> dict[str, Any]:
    """Google REST 직접 호출. 401이면 토큰을 한 번 갱신해 다시 시도."""
    token = _get_access_token()
    for attempt in range(2):
        resp = net.request(
            method, url, params=params, json=body, headers={"Authorization": f"Bearer {token}"}
        )
        if resp.status_code != 401:
            break
        if attempt == 0:
            token = _get_access_token(rejected=token)
    if resp.status_code == 401:
        raise net.AuthRequiredError(_AUTH_EXPIRED_MSG)
    if method == "DELETE" and resp.status_code in (404, 410):
        return {}  # 이미 지워진 항목(다른 기기에서 삭제 등)
    if resp.status_code >= 400:
        detail = net.error_detail(resp)
        head = {
            403: "구글이 요청을 거절했습니다(권한 또는 사용량 제한).",
            404: "항목을 찾을 수 없습니다. 다른 기기에서 삭제되었을 수 있습니다.",
        }.get(resp.status_code, f"구글 서버 오류(HTTP {resp.status_code})입니다.")
        raise net.ApiError(head + (f" · {detail}" if detail else ""), resp.status_code)
    if not resp.content:
        return {}
    try:
        return resp.json()
    except ValueError as e:
        raise net.NetworkError("구글 응답을 읽지 못했습니다. 보안 프로그램이나 로그인 페이지가 가로막았을 수 있습니다.") from e


def _q(value: Any) -> str:
    return urllib.parse.quote(str(value), safe="")


def _with_kst(value: Any) -> str:
    """시간대 표기가 없는 날짜시각에 한국 시간대를 붙임."""
    s = str(value or "")
    if s and not re.search(r"(?:Z|[+\-]\d{2}:?\d{2})$", s):
        s += "+09:00"
    return s


# ---------- Google Calendar Client ----------
class GoogleCalendarClient:
    BASE = "https://www.googleapis.com/calendar/v3/calendars"

    def __init__(self, calendar_id: str = DEFAULT_CALENDAR_ID) -> None:
        self.calendar_id = calendar_id or DEFAULT_CALENDAR_ID

    def _url(self, inp: dict[str, Any], event_id: str | None = None) -> str:
        url = f"{self.BASE}/{_q(inp.get('calendarId') or self.calendar_id)}/events"
        return f"{url}/{_q(event_id)}" if event_id is not None else url

    @staticmethod
    def _time_body(inp: dict[str, Any]) -> dict[str, Any]:
        if inp.get("allDay"):
            # patch 시 종일↔시간 전환이 되도록 반대쪽 필드는 비움
            return {
                "start": {"date": str(inp.get("startTime", ""))[:10], "dateTime": None},
                "end": {"date": str(inp.get("endTime", ""))[:10], "dateTime": None},
            }
        return {
            "start": {"dateTime": _with_kst(inp.get("startTime")), "date": None, "timeZone": "Asia/Seoul"},
            "end": {"dateTime": _with_kst(inp.get("endTime")), "date": None, "timeZone": "Asia/Seoul"},
        }

    def list_events_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        params: dict[str, Any] = {
            "singleEvents": "true",
            "orderBy": inp.get("orderBy", "startTime"),
            "maxResults": int(inp.get("pageSize", 250)),
        }
        if inp.get("startTime"):
            params["timeMin"] = inp["startTime"]
        if inp.get("endTime"):
            params["timeMax"] = inp["endTime"]
        events: list[dict[str, Any]] = []
        for _ in range(20):
            resp = _google_api("GET", self._url(inp), params=params)
            events.extend(resp.get("items", []))
            if not resp.get("nextPageToken"):
                break
            params["pageToken"] = resp["nextPageToken"]
        return {"events": events}

    def create_event_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        body: dict[str, Any] = {
            "summary": inp.get("summary", ""),
            "description": inp.get("description", ""),
            **{k: {f: v for f, v in d.items() if v is not None} for k, d in self._time_body(inp).items()},
        }
        rec = inp.get("recurrence")
        if isinstance(rec, list) and rec:
            body["recurrence"] = [str(r) for r in rec if str(r).strip()]
        rems = inp.get("overrideReminders")
        if isinstance(rems, list) and rems:
            body["reminders"] = {"useDefault": False, "overrides": rems}
        return _google_api("POST", self._url(inp), body=body)

    def update_event_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        body: dict[str, Any] = {k: inp[k] for k in ("summary", "description") if k in inp}
        if "startTime" in inp and "endTime" in inp:
            body.update(self._time_body(inp))
        return _google_api("PATCH", self._url(inp, inp["eventId"]), body=body)

    def delete_event_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        _google_api("DELETE", self._url(inp, inp["eventId"]))
        return {"ok": True, "eventId": inp["eventId"]}


# ---------- Google Tasks Client ----------
class GoogleTasksClient:
    BASE = "https://tasks.googleapis.com/tasks/v1/lists"

    def __init__(self, tasklist_id: str = DEFAULT_TASKLIST_ID) -> None:
        self.tasklist_id = tasklist_id or DEFAULT_TASKLIST_ID

    def _url(self, task_id: str | None = None) -> str:
        url = f"{self.BASE}/{_q(self.tasklist_id)}/tasks"
        return f"{url}/{_q(task_id)}" if task_id is not None else url

    def find_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        out: list[dict[str, Any]] = []
        params: dict[str, Any] = {"showCompleted": "false", "showHidden": "false", "maxResults": 100}
        for _ in range(20):
            resp = _google_api("GET", self._url(), params=params)
            for t in resp.get("items", []):
                if t.get("status") == "completed":
                    continue
                out.append(
                    {
                        "id": str(t.get("id", "")),
                        "content": t.get("title", ""),
                        "description": _norm_newlines(t.get("notes")),
                        "priority": "p4",
                        "sectionId": None,
                        "projectId": self.tasklist_id,
                        "addedAt": t.get("updated", ""),
                        "due": t.get("due", ""),
                        "checked": False,
                    }
                )
            if not resp.get("nextPageToken"):
                break
            params["pageToken"] = resp["nextPageToken"]
        return {"tasks": out}

    def add_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        created = []
        for t in inp.get("tasks", []):
            body: dict[str, Any] = {"title": t.get("content", "")}
            if t.get("description"):
                body["notes"] = t["description"]
            created.append(_google_api("POST", self._url(), body=body))
        return {"tasks": created}

    def update_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        updated = []
        for t in inp.get("tasks", []):
            body: dict[str, Any] = {}
            if "content" in t:
                body["title"] = t["content"]
            if "description" in t:
                body["notes"] = _norm_newlines(t["description"])
            updated.append(_google_api("PATCH", self._url(t["id"]), body=body))
        return {"tasks": updated}

    def complete_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        for tid in inp.get("ids", []):
            _google_api("PATCH", self._url(tid), body={"status": "completed"})
        return {"ok": True}

    def uncomplete_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        for tid in inp.get("ids", []):
            _google_api("PATCH", self._url(tid), body={"status": "needsAction", "completed": None})
        return {"ok": True}

    def delete_tasks_mcp(self, inp: dict[str, Any]) -> dict[str, Any]:
        ids = list(inp.get("ids", []))
        for tid in ids:
            _google_api("DELETE", self._url(tid))
        return {"ok": True, "ids": ids}
