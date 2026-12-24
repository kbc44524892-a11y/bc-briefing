# 클로드 앱 왼쪽 목록에서 프로젝트 이름과 '읽지 않음·입력 필요' 표시를 읽는다.
# 화면 읽기 프로그램용으로 공개된 정보(윈도우 UI 자동화)를 보기만 하고, 누르거나 바꾸지 않는다.
from __future__ import annotations

import re
import sys
import threading
import time
from typing import Any

_HREF = re.compile(r"claude\.ai/epitaxy/project/(chan_\w{6,120})")
# 설명 칸은 "준비된 항목 1개 프로젝트. 카드 안에서는 ..." 모양이고, 표시가 없으면 "프로젝트."로 시작한다.
_TAIL = re.compile(r"(?:^|\s)(?:프로젝트|Project)\.(?:\s|$)")
_WORKING = re.compile(r"작업 중|실행 중|진행 중|working|running", re.I)
_WAITING = re.compile(r"준비|읽지|입력|주의|확인|승인|실패|오류|ready|unread|input|attention|fail|error", re.I)
POLL_SEC = 3.0
IDLE_STOP_SEC = 60.0


def classify(description: str) -> tuple[str, str] | None:
    """설명 칸 → (상태, 앱이 쓴 말). 상태는 '' | working | check. 모르는 모양이면 None."""
    m = _TAIL.search(description or "")
    if not m:
        return None
    text = description[: m.start()].strip(" .,·")
    if not text:
        return "", ""
    if _WORKING.search(text) and not _WAITING.search(text):
        return "working", text
    return "check", text


class _Reader(threading.Thread):
    def __init__(self) -> None:
        super().__init__(daemon=True, name="claude-sidebar")
        self.result: dict[str, dict[str, str]] = {}
        self.at = 0.0
        self.wanted = time.monotonic()
        self.first = threading.Event()

    def run(self) -> None:
        try:
            sys.coinit_flags = 0  # type: ignore[attr-defined]
            import comtypes
            import comtypes.client

            comtypes.CoInitializeEx(0)
            try:
                from comtypes.gen import UIAutomationClient as uia
            except ImportError:
                comtypes.client.GetModule("UIAutomationCore.dll")
                from comtypes.gen import UIAutomationClient as uia
            auto = comtypes.CoCreateInstance(
                uia.CUIAutomation8._reg_clsid_, interface=uia.IUIAutomation, clsctx=comtypes.CLSCTX_INPROC_SERVER
            )
        except Exception:
            self.first.set()
            return
        while time.monotonic() - self.wanted < IDLE_STOP_SEC:
            try:
                got = _scan(auto)
            except Exception:
                got = {}
            if got:  # 목록이 접혀 있거나 앱이 꺼져 있으면 지난 값을 그대로 둔다
                self.result, self.at = got, time.time()
            self.first.set()
            time.sleep(POLL_SEC)


def _scan(auto: Any) -> dict[str, dict[str, str]]:
    from src.ai_work import claude_windows

    out: dict[str, dict[str, str]] = {}
    cache = auto.CreateCacheRequest()
    for prop in (30005, 30045, 30159):  # 이름, 주소, 설명
        cache.AddProperty(prop)
    links = auto.CreatePropertyCondition(30003, 50005)
    for hwnd, _title in claude_windows():
        found = auto.ElementFromHandle(hwnd).FindAllBuildCache(4, links, cache)
        for i in range(found.Length):
            e = found.GetElement(i)
            m = _HREF.search(str(e.GetCachedPropertyValue(30045) or ""))
            if not m:
                continue
            state = classify(str(e.GetCachedPropertyValue(30159) or ""))
            # 본문 속 링크는 설명 칸이 달라 여기서 걸러진다
            if state is not None:
                out[m.group(1)] = {"name": str(e.GetCachedPropertyValue(30005) or ""), "state": state[0], "text": state[1]}
    return out


_lock = threading.Lock()
_reader: _Reader | None = None


def read(wait: float = 0.0) -> dict[str, dict[str, str]]:
    """프로젝트 번호 → 이름·상태. 아직 못 읽었으면 빈 값."""
    global _reader
    if sys.platform != "win32":
        return {}
    with _lock:
        if _reader is None or not _reader.is_alive():
            old = _reader
            _reader = _Reader()
            if old is not None:
                _reader.result = old.result
            _reader.start()
        r = _reader
    r.wanted = time.monotonic()
    if wait:
        r.first.wait(wait)
    return dict(r.result)
