# 업무 브리핑(BC 브리핑) 데스크톱 위젯 진입점
from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import sys
import threading
import time
import traceback
from datetime import date, datetime
from pathlib import Path

# 프로젝트 루트를 sys.path에 추가
ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from PySide6.QtCore import (
    QBuffer,
    QByteArray,
    QFile,
    QIODevice,
    QLockFile,
    QObject,
    QPoint,
    QTimer,
    QUrl,
    Qt,
    Signal,
    Slot,
)
from PySide6.QtGui import (
    QAction,
    QColor,
    QCursor,
    QDesktopServices,
    QGuiApplication,
    QIcon,
    QPainter,
    QPixmap,
)
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWebChannel import QWebChannel
from PySide6.QtWebEngineCore import QWebEnginePage, QWebEngineProfile, QWebEngineScript
from PySide6.QtWebEngineWidgets import QWebEngineView
from PySide6.QtWidgets import (
    QApplication,
    QFileDialog,
    QGraphicsDropShadowEffect,
    QHBoxLayout,
    QMenu,
    QPushButton,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)

from src.briefing_server import ensure_briefing_server
from src.config import (
    DEFAULT_CALENDAR_ID,
    DEFAULT_TASKLIST_ID,
    get_app_data_dir,
    load_config,
    update_config,
)
from src.integrations import (
    export_backup_bundle,
    format_backup_summary_txt,
    restore_local_backup,
)


MODE_SIZES = {
    "bar": (520, 58),
    "quick": (520, 600),
    "full": (820, 760),
}

_DATE_HINT_RE = re.compile(
    r"(오늘|금일|당일|내일|익일|명일|모레|글피|이번\s*주|금주|다음\s*주|담주|차주|내주|다다음\s*주|차차주|주말|"
    r"이번\s*달|이달|금월|당월|다음\s*달|내달|익월|말일|월말|월초|연말|연초|상반기|하반기|[1-4]분기|"
    r"[월화수목금토일](?:요일|욜)|\d{1,2}\s*월\s*(?:\d{1,2}\s*일|초|중순|하순|말)|\d{1,2}/\d{1,2}|\d{1,2}\s*시|~)"
)
_WORK_KW_RE = re.compile(
    r"(마감|기한|보고|회의|교육|제출|공문|안내|이수|수강|취합|발송|점검|필독|대상|기간|일시|접속|링크|http://|https://)"
)


def _looks_like_work_text(text: str) -> bool:
    """일상적인 단순 복사에는 뜨지 않고, 날짜/시간+업무 키워드가 함께 있는 공지·일정일 때만 팝업 표시."""
    s = text.strip()
    if len(s) < 10:
        return False
    has_date = bool(_DATE_HINT_RE.search(s))
    has_work = bool(_WORK_KW_RE.search(s))
    if has_date and has_work:
        return True
    if "\n" in s and len(s.splitlines()) >= 3 and (has_date or has_work):
        return True
    return False


def _make_tray_icon() -> QIcon:
    pix = QPixmap(64, 64)
    pix.fill(Qt.GlobalColor.transparent)
    p = QPainter(pix)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setBrush(QColor("#1f5a8a"))
    p.setPen(Qt.PenStyle.NoPen)
    p.drawRoundedRect(4, 4, 56, 56, 14, 14)
    p.setPen(QColor("#ffffff"))
    font = p.font()
    font.setBold(True)
    font.setPointSize(20)
    p.setFont(font)
    p.drawText(pix.rect(), Qt.AlignmentFlag.AlignCenter, "BC")
    p.end()
    return QIcon(pix)


def _make_popup_icon() -> QIcon:
    pix = QPixmap(32, 32)
    pix.fill(Qt.GlobalColor.transparent)
    p = QPainter(pix)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setBrush(QColor("#ffffff"))
    p.setPen(Qt.PenStyle.NoPen)
    p.drawEllipse(2, 2, 28, 28)
    p.setPen(QColor("#1d4ed8"))
    font = p.font()
    font.setBold(True)
    font.setPointSize(13)
    p.setFont(font)
    p.drawText(pix.rect(), Qt.AlignmentFlag.AlignCenter, "✦")
    p.end()
    return QIcon(pix)


def _inject_qwebchannel_script(view: QWebEngineView) -> None:
    """Chromium의 qrc:// 차단 정책을 우회해 qwebchannel.js를 페이지 생성 시점에 직접 주입."""
    qwc_file = QFile(":/qtwebchannel/qwebchannel.js")
    if not qwc_file.open(QIODevice.OpenModeFlag.ReadOnly):
        return
    try:
        qwc_js = bytes(qwc_file.readAll()).decode("utf-8")
    finally:
        qwc_file.close()

    script = QWebEngineScript()
    script.setName("qwebchannel")
    script.setSourceCode(qwc_js)
    script.setInjectionPoint(QWebEngineScript.InjectionPoint.DocumentCreation)
    script.setWorldId(QWebEngineScript.ScriptWorldId.MainWorld)
    script.setRunsOnSubFrames(False)
    view.page().scripts().insert(script)


class _ExternalLinkPage(QWebEnginePage):
    """위젯 내부의 외부 URL(http/https) 클릭 시 기본 브라우저로 열도록 처리."""

    def acceptNavigationRequest(self, url: QUrl, nav_type, is_main_frame: bool) -> bool:  # type: ignore[override]
        if url.scheme() in ("http", "https") and url.host() not in ("127.0.0.1", "localhost"):
            QDesktopServices.openUrl(url)
            return False
        return super().acceptNavigationRequest(url, nav_type, is_main_frame)

    def createWindow(self, win_type):  # type: ignore[override]
        temp = _ExternalLinkPage(self.profile(), self)
        temp.urlChanged.connect(lambda u: (QDesktopServices.openUrl(u), temp.deleteLater()))
        return temp


class FloatingClipPopup(QWidget):
    """업무 공지 복사 시 마우스 커서 옆에 눈에 띄게 뜨는 플로팅 버튼."""

    def __init__(self, on_click_callback) -> None:
        super().__init__(
            None,
            Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.WindowStaysOnTopHint
            | Qt.WindowType.Tool
            | Qt.WindowType.WindowDoesNotAcceptFocus,
        )
        self._on_click = on_click_callback
        self._pending_text = ""
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)

        layout = QHBoxLayout(self)
        layout.setContentsMargins(10, 8, 10, 12)

        self.btn = QPushButton(" 스마트 일정 정리", self)
        self.btn.setIcon(_make_popup_icon())
        self.btn.setCursor(Qt.CursorShape.PointingHandCursor)
        self.btn.setStyleSheet(
            """
            QPushButton {
                background: qlineargradient(x1:0, y1:0, x2:1, y2:0, stop:0 #1d4ed8, stop:1 #2563eb);
                color: #ffffff;
                border: 2px solid #ffffff;
                border-radius: 18px;
                padding: 7px 15px 7px 10px;
                font-family: "Malgun Gothic", "Noto Sans KR", sans-serif;
                font-size: 12.5px;
                font-weight: 700;
            }
            QPushButton:hover {
                background: qlineargradient(x1:0, y1:0, x2:1, y2:0, stop:0 #1e40af, stop:1 #1d4ed8);
            }
            """
        )
        shadow = QGraphicsDropShadowEffect(self.btn)
        shadow.setBlurRadius(18)
        shadow.setOffset(0, 4)
        shadow.setColor(QColor(15, 23, 42, 110))
        self.btn.setGraphicsEffect(shadow)
        self.btn.clicked.connect(self._handle_click)
        layout.addWidget(self.btn)
        self.adjustSize()

        self._hide_timer = QTimer(self)
        self._hide_timer.setSingleShot(True)
        self._hide_timer.setInterval(3200)
        self._hide_timer.timeout.connect(self.hide)

    def popup_near_cursor(self, text: str) -> None:
        self._pending_text = text
        pos = QCursor.pos() + QPoint(14, 18)
        screen = QGuiApplication.screenAt(pos) or QGuiApplication.primaryScreen()
        self.adjustSize()
        if screen:
            avail = screen.availableGeometry()
            x = min(max(pos.x(), avail.left() + 8), avail.right() - self.width() - 8)
            y = min(max(pos.y(), avail.top() + 8), avail.bottom() - self.height() - 8)
            pos = QPoint(x, y)
        self.move(pos)
        self.show()
        self.raise_()
        self._hide_timer.start()

    def enterEvent(self, event) -> None:  # type: ignore[override]
        self._hide_timer.stop()
        super().enterEvent(event)

    def leaveEvent(self, event) -> None:  # type: ignore[override]
        self._hide_timer.start(1400)
        super().leaveEvent(event)

    def _handle_click(self) -> None:
        self._hide_timer.stop()
        self.hide()
        if self._pending_text:
            self._on_click(self._pending_text)


class DesktopBridge(QObject):
    """HTML UI와 PySide6 데스크톱 창을 연결하는 브리지."""

    def __init__(self, window: "BriefingWidgetWindow") -> None:
        super().__init__(window)
        self._win = window

    @Slot()
    def startDrag(self) -> None:
        wh = self._win.windowHandle()
        if wh is not None:
            wh.startSystemMove()

    @Slot(str)
    def startResize(self, edge: str) -> None:
        self._win.start_system_resize(edge)

    @Slot(str)
    def setMode(self, mode: str) -> None:
        self._win.apply_mode(mode)

    @Slot(int)
    def setBarHeight(self, height: int) -> None:
        if self._win.current_mode == "bar":
            w = self._win.width()
            self._win.resize(w, max(54, min(140, int(height))))
            self._win.clamp_to_screen()

    @Slot(float)
    def setOpacity(self, opacity: float) -> None:
        self._win.set_idle_opacity(opacity)

    @Slot(bool)
    def setClipPopup(self, enabled: bool) -> None:
        self._win.set_clip_popup_enabled(enabled)

    @Slot()
    def captureClipboard(self) -> None:
        self._win.send_clipboard_to_ui()

    @Slot(str)
    def copyText(self, text: str) -> None:
        self._win.copy_text(text)

    @Slot(str, str)
    def notify(self, title: str, message: str) -> None:
        self._win.notify(title, message)

    @Slot()
    def openSmartFileDialog(self) -> None:
        self._win.open_smart_file_dialog()

    @Slot()
    def saveBackupWithDialog(self) -> None:
        self._win.save_backup_dialog()

    @Slot()
    def restoreBackupWithDialog(self) -> None:
        self._win.restore_backup_dialog()

    @Slot()
    def reloadPage(self) -> None:
        self._win.web.reload()

    @Slot()
    def hideToTray(self) -> None:
        self._win.hide()

    @Slot()
    def quitApp(self) -> None:
        app = QApplication.instance()
        if app is not None:
            app.quit()


class BriefingWidgetWindow(QWidget):
    # 작업 스레드에서 화면(JS)을 갱신할 때 사용
    _run_js = Signal(str)

    def __init__(self, url: str) -> None:
        super().__init__(
            None,
            Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.WindowStaysOnTopHint
            | Qt.WindowType.Tool,
        )
        self._config = load_config()
        w_cfg = self._config.get("widget", {})
        self._opacity_idle = float(w_cfg.get("opacity_idle", 0.88))
        self._opacity_hover = float(w_cfg.get("opacity_hover", 1.0))
        self._clip_popup_enabled = bool(w_cfg.get("clip_popup_enabled", False))
        self.current_mode = "bar"
        self._h_anchor: str | None = w_cfg.get("h_anchor") if w_cfg.get("h_anchor") in ("left", "right") else None
        cw = w_cfg.get("custom_width")
        ch = w_cfg.get("custom_height")
        self._custom_width: int | None = max(420, int(cw)) if cw is not None else None
        self._custom_height: int | None = max(320, int(ch)) if ch is not None else None
        self._in_mode_switch = False
        self.tray: QSystemTrayIcon | None = None

        self._last_clip_text = ""
        self._last_clip_ts = 0.0
        self._clip_popup = FloatingClipPopup(self.send_text_to_ui)

        self._save_pos_timer = QTimer(self)
        self._save_pos_timer.setSingleShot(True)
        self._save_pos_timer.setInterval(400)
        self._save_pos_timer.timeout.connect(self._flush_position)

        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setWindowTitle("BC 브리핑")

        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)

        self.web = QWebEngineView(self)
        # 접어 둔 섹션 같은 화면 상태가 재시작 후에도 유지되도록 저장되는 프로필 사용
        web_dir = get_app_data_dir() / "webdata"
        self._profile = QWebEngineProfile("bc_briefing", QApplication.instance())
        self._profile.setPersistentStoragePath(str(web_dir))
        self._profile.setCachePath(str(web_dir / "cache"))
        self._profile.setHttpCacheType(QWebEngineProfile.HttpCacheType.NoCache)
        self.web.setPage(_ExternalLinkPage(self._profile, self.web))
        self.web.page().setBackgroundColor(Qt.GlobalColor.transparent)
        self.web.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.web.setContextMenuPolicy(Qt.ContextMenuPolicy.CustomContextMenu)
        self.web.customContextMenuRequested.connect(self._show_context_menu)

        self.channel = QWebChannel(self.web.page())
        self.bridge = DesktopBridge(self)
        self.channel.registerObject("desktopBridge", self.bridge)
        self.web.page().setWebChannel(self.channel)
        _inject_qwebchannel_script(self.web)
        self._run_js.connect(lambda js: self.web.page().runJavaScript(js))
        self._backup_running = False
        self.web.load(QUrl(url))

        layout.addWidget(self.web)

        w0, h = MODE_SIZES["bar"]
        self.setMinimumSize(420, 54)
        self.setMaximumSize(1600, 140)
        self.resize(self._custom_width or w0, h)
        self._restore_position()
        self.setWindowOpacity(self._opacity_idle)

        cb = QApplication.clipboard()
        if cb is not None:
            cb.dataChanged.connect(self._on_clipboard_changed)

    def copy_text(self, text: str) -> None:
        cb = QApplication.clipboard()
        if cb is not None:
            cb.setText(text)

    def notify(self, title: str, message: str) -> None:
        if self.tray is not None:
            self.tray.showMessage(title, message, QSystemTrayIcon.MessageIcon.Information, 8000)

    def show_ai_view(self) -> None:
        self.show()
        self.raise_()
        self.web.page().runJavaScript("if (window.showAiView) window.showAiView();")

    def save_backup_dialog(self) -> None:
        """윈도우 저장 창으로 JSON 백업 + 읽기용 요약 TXT를 함께 저장하고 폴더 열기."""
        default_dir = Path.home() / "Documents"
        if not default_dir.exists():
            default_dir = Path.home()
        default_name = f"BC_브리핑_백업_{date.today().strftime('%Y%m%d')}.json"
        file_path, _ = QFileDialog.getSaveFileName(
            self,
            "BC 브리핑 백업 저장",
            str(default_dir / default_name),
            "JSON 백업 파일 (*.json)",
        )
        if not file_path or self._backup_running:
            return
        # 구글 자료를 받는 동안 창이 멈추지 않도록 별도 스레드에서 저장
        self._backup_running = True
        threading.Thread(target=self._save_backup, args=(Path(file_path),), daemon=True).start()

    def _save_backup(self, p: Path) -> None:
        try:
            cfg = load_config()
            cal_id = cfg.get("calendar", {}).get("calendar_id") or DEFAULT_CALENDAR_ID
            tasklist_id = cfg.get("tasks", {}).get("tasklist_id") or DEFAULT_TASKLIST_ID
            bundle = export_backup_bundle(cal_id, tasklist_id)
            if p.suffix.lower() != ".json":
                p = p.with_name(p.name + ".json")
            p.write_text(json.dumps(bundle, ensure_ascii=False, indent=2), encoding="utf-8")

            # 일반 사용자가 메모장으로 바로 열어볼 수 있는 요약 TXT도 나란히 저장
            txt_path = p.with_name(p.stem + "_요약.txt")
            txt_path.write_text(format_backup_summary_txt(bundle), encoding="utf-8")

            if sys.platform == "win32":
                os.startfile(str(p.parent))  # type: ignore[attr-defined]
            msg = f"백업 완료: {p.name} (+ 요약.txt)"
            if bundle.get("google_snapshot_error"):
                msg = "메모·기록만 백업했습니다. 구글 일정·할 일은 연결 문제로 빠졌습니다."
            self._run_js.emit(f"if (window.showToast) window.showToast({json.dumps(msg)});")
        except Exception as e:
            err = f"백업 저장 실패: {e}"
            self._run_js.emit(f"if (window.showErr) window.showErr({json.dumps(err)});")
        finally:
            self._backup_running = False

    def restore_backup_dialog(self) -> None:
        default_dir = Path.home() / "Documents"
        if not default_dir.exists():
            default_dir = Path.home()
        file_path, _ = QFileDialog.getOpenFileName(
            self,
            "BC 브리핑 백업 복원",
            str(default_dir),
            "JSON 백업 파일 (*.json)",
        )
        if not file_path:
            return
        try:
            payload = json.loads(Path(file_path).read_text(encoding="utf-8"))
            counts = restore_local_backup(payload)
            msg = f"복원 완료 (메모 {counts['notes']}건 · 기록 {counts['history']}건)"
            self.web.page().runJavaScript(
                f"if (window.loadAll) window.loadAll(); if (window.showToast) window.showToast({json.dumps(msg)});"
            )
        except Exception as e:
            err = f"백업 복원 실패: {e}"
            self.web.page().runJavaScript(f"if (window.showErr) window.showErr({json.dumps(err)});")

    def set_clip_popup_enabled(self, enabled: bool) -> None:
        self._clip_popup_enabled = bool(enabled)
        if not self._clip_popup_enabled:
            self._clip_popup.hide()

    def _on_clipboard_changed(self) -> None:
        # 일상 복사(Ctrl+C) 시 창을 절대 펼치거나 포커스를 뺏지 않고,
        # 업무·일정 느낌의 글/캡처일 때만 위젯 ✨ 버튼을 조용히 반짝여 알림
        now = time.monotonic()
        cb = QApplication.clipboard()
        if cb is None or self.isActiveWindow():
            return

        img = cb.image()
        if not img.isNull():
            sig = f"__IMG__:{img.width()}x{img.height()}"
            if sig == self._last_clip_text and (now - self._last_clip_ts) <= 1.5:
                return
            self._last_clip_text = sig
            self._last_clip_ts = now
            self.web.page().runJavaScript("if (window.pulseSmartBtn) window.pulseSmartBtn();")
            return

        text = (cb.text() or "").strip()
        if not text:
            return
        if text == self._last_clip_text and (now - self._last_clip_ts) <= 1.5:
            return

        self._last_clip_text = text
        self._last_clip_ts = now

        if _looks_like_work_text(text):
            self.web.page().runJavaScript("if (window.pulseSmartBtn) window.pulseSmartBtn();")

    def _show_context_menu(self, pos: QPoint) -> None:
        menu = QMenu(self)

        act_clip = QAction("복사한 글·캡처 일정으로 정리", menu)
        act_clip.triggered.connect(self.send_clipboard_to_ui)

        act_toggle = QAction("브리핑 펼치기 / 접기", menu)
        act_toggle.triggered.connect(
            lambda: self.web.page().runJavaScript("setMode(MODE === 'bar' ? 'quick' : 'bar');")
        )

        act_hide = QAction("트레이로 숨기기", menu)
        act_hide.triggered.connect(self.hide)

        act_reset = QAction("화면 우측 상단으로 위치 초기화", menu)
        act_reset.triggered.connect(self.reset_position)

        act_quit = QAction("위젯 종료", menu)
        act_quit.triggered.connect(lambda: QApplication.instance().quit())

        menu.addAction(act_clip)
        menu.addAction(act_toggle)
        menu.addSeparator()
        menu.addAction(act_hide)
        menu.addAction(act_reset)
        menu.addSeparator()
        menu.addAction(act_quit)
        menu.exec(self.web.mapToGlobal(pos))

    def send_clipboard_to_ui(self) -> None:
        cb = QApplication.clipboard()
        if cb is not None:
            img = cb.image()
            if not img.isNull():
                ba = QByteArray()
                buf = QBuffer(ba)
                buf.open(QIODevice.OpenModeFlag.WriteOnly)
                img.save(buf, "PNG")
                buf.close()
                b64 = base64.b64encode(bytes(ba)).decode("ascii")
                data_url = f"data:image/png;base64,{b64}"
                self._clip_popup.hide()
                self.show()
                self.raise_()
                self.activateWindow()
                if self.current_mode == "bar":
                    self.apply_mode("quick")
                self.web.page().runJavaScript(
                    f"if (window.receiveCapturedImage) window.receiveCapturedImage({json.dumps(data_url)});"
                )
                return
        text = (cb.text() if cb else "").strip()
        self.send_text_to_ui(text)

    def open_smart_file_dialog(self) -> None:
        default_dir = Path.home() / "Desktop"
        if not default_dir.exists():
            default_dir = Path.home()
        file_path, _ = QFileDialog.getOpenFileName(
            self,
            "스마트 입력 — 문서 또는 이미지 선택",
            str(default_dir),
            "지원 파일 (*.pdf *.png *.jpg *.jpeg *.webp *.hwpx *.docx *.txt *.eml);;모든 파일 (*.*)",
        )
        if not file_path:
            return
        try:
            p = Path(file_path)
            raw = p.read_bytes()
            if len(raw) > 15 * 1024 * 1024:
                self.web.page().runJavaScript(
                    f"if (window.showErr) window.showErr({json.dumps('파일 크기는 15MB 이하만 지원합니다.')});"
                )
                return
            b64 = base64.b64encode(raw).decode("ascii")
            self.show()
            self.raise_()
            self.activateWindow()
            if self.current_mode == "bar":
                self.apply_mode("quick")
            self.web.page().runJavaScript(
                f"if (window.receiveSmartFile) window.receiveSmartFile({json.dumps(p.name)}, {json.dumps(b64)});"
            )
        except Exception as e:
            err = f"파일을 열지 못했습니다: {e}"
            self.web.page().runJavaScript(f"if (window.showErr) window.showErr({json.dumps(err)});")

    def send_text_to_ui(self, text: str) -> None:
        self._clip_popup.hide()
        self.show()
        self.raise_()
        self.activateWindow()
        if self.current_mode == "bar":
            self.apply_mode("quick")
        js = f"if (window.receiveCapturedText) window.receiveCapturedText({json.dumps(text)});"
        self.web.page().runJavaScript(js)

    def _current_screen(self):
        """현재 위젯이 가장 넓게 걸쳐 있는 모니터를 반환 (멀티모니터 경계 안전)."""
        fg = self.frameGeometry()
        best = None
        best_area = -1
        for sc in QGuiApplication.screens():
            inter = fg.intersected(sc.geometry())
            area = inter.width() * inter.height() if not inter.isEmpty() else 0
            if area > best_area:
                best_area = area
                best = sc
        if best is not None and best_area > 0:
            return best
        return (
            QGuiApplication.screenAt(fg.topLeft())
            or QGuiApplication.screenAt(fg.center())
            or QGuiApplication.primaryScreen()
        )

    def _detect_h_anchor(self, screen=None) -> str:
        sc = screen or self._current_screen()
        if not sc:
            return "right"
        avail = sc.availableGeometry()
        dist_left = abs(self.x() - avail.x())
        dist_right = abs((avail.x() + avail.width()) - (self.x() + self.width()))
        return "left" if dist_left <= dist_right else "right"

    def start_system_resize(self, edge: str) -> None:
        if self.current_mode == "bar" and edge not in ("right", "left"):
            return
        wh = self.windowHandle()
        if wh is None:
            return
        edge_map = {
            "bottom": Qt.Edge.BottomEdge,
            "right": Qt.Edge.RightEdge,
            "left": Qt.Edge.LeftEdge,
            "bottom-right": Qt.Edge.BottomEdge | Qt.Edge.RightEdge,
            "bottom-left": Qt.Edge.BottomEdge | Qt.Edge.LeftEdge,
        }
        qt_edge = edge_map.get(edge)
        if qt_edge is not None:
            wh.startSystemResize(qt_edge)

    def reset_position(self) -> None:
        screen = QGuiApplication.primaryScreen()
        if screen:
            avail = screen.availableGeometry()
            self._h_anchor = "right"
            self.move(avail.x() + avail.width() - self.width() - 24, avail.y() + 24)
            self._flush_position()
            self.show()
            self.raise_()

    def _restore_position(self) -> None:
        w_cfg = self._config.get("widget", {})
        x, y = w_cfg.get("x"), w_cfg.get("y")
        if x is not None and y is not None:
            ix, iy = int(x), int(y)
            target_screen = (
                QGuiApplication.screenAt(QPoint(ix + 20, iy + 20))
                or QGuiApplication.screenAt(QPoint(ix, iy))
            )
            if target_screen is not None:
                self.move(ix, iy)
                self.clamp_to_screen(target_screen)
                if self._h_anchor is None:
                    self._h_anchor = self._detect_h_anchor(target_screen)
                return
        screen = QGuiApplication.primaryScreen()
        if screen:
            avail = screen.availableGeometry()
            self._h_anchor = "right"
            self.move(avail.x() + avail.width() - self.width() - 24, avail.y() + 24)

    def clamp_to_screen(self, screen=None) -> None:
        sc = screen or self._current_screen()
        if not sc:
            return
        avail = sc.availableGeometry()
        max_x = avail.x() + max(0, avail.width() - self.width())
        max_y = avail.y() + max(0, avail.height() - self.height())
        x = min(max(self.x(), avail.x()), max_x)
        y = min(max(self.y(), avail.y()), max_y)
        if x != self.x() or y != self.y():
            self.move(x, y)

    def apply_mode(self, mode: str) -> None:
        if mode not in MODE_SIZES:
            return
        # 모드 전환 전에 현재 모니터와 좌/우 기준점을 먼저 고정 (멀티모니터/좌측 구석 밀림 방지)
        screen = self._current_screen()
        anchor = self._h_anchor or self._detect_h_anchor(screen)
        self._h_anchor = anchor

        old_left = self.x()
        old_right = self.x() + self.width()
        top_edge = self.y()

        self.current_mode = mode
        def_w, def_h = MODE_SIZES[mode]
        w = self._custom_width if self._custom_width is not None else def_w
        h = def_h if mode == "bar" else (self._custom_height if self._custom_height is not None else def_h)

        if screen:
            avail = screen.availableGeometry()
            w = min(w, avail.width())
            h = min(h, avail.height())

        self._in_mode_switch = True
        try:
            if mode == "bar":
                self.setMinimumSize(420, 54)
                self.setMaximumSize(1600, 140)
            else:
                self.setMinimumSize(420, 320)
                self.setMaximumSize(16777215, 16777215)

            self.resize(w, h)
            new_x = old_left if anchor == "left" else (old_right - w)
            self.move(new_x, top_edge)
            self.clamp_to_screen(screen)
        finally:
            self._in_mode_switch = False

        if mode != "bar":
            self.setWindowOpacity(max(self._opacity_idle, 0.94))
        else:
            self.setWindowOpacity(self._opacity_idle)

    def set_idle_opacity(self, val: float) -> None:
        self._opacity_idle = max(0.45, min(1.0, float(val)))
        self.setWindowOpacity(self._opacity_idle)

    def enterEvent(self, event) -> None:  # type: ignore[override]
        self.setWindowOpacity(self._opacity_hover)
        super().enterEvent(event)

    def leaveEvent(self, event) -> None:  # type: ignore[override]
        if self.current_mode == "bar":
            self.setWindowOpacity(self._opacity_idle)
        else:
            self.setWindowOpacity(max(self._opacity_idle, 0.94))
        super().leaveEvent(event)

    def moveEvent(self, event) -> None:  # type: ignore[override]
        super().moveEvent(event)
        if not self._in_mode_switch:
            self._h_anchor = self._detect_h_anchor()
            self._save_pos_timer.start()

    def resizeEvent(self, event) -> None:  # type: ignore[override]
        super().resizeEvent(event)
        if self._in_mode_switch:
            return
        self._custom_width = max(420, self.width())
        if self.current_mode in ("quick", "full"):
            self._custom_height = max(320, self.height())
        self._save_pos_timer.start()

    def _flush_position(self) -> None:
        values: dict[str, object] = {"x": self.x(), "y": self.y()}
        if self._h_anchor in ("left", "right"):
            values["h_anchor"] = self._h_anchor
        if self._custom_width is not None:
            values["custom_width"] = self._custom_width
        if self._custom_height is not None:
            values["custom_height"] = self._custom_height
        # 창 위치 값만 갱신한다. 시작할 때 읽은 설정을 통째로 쓰면 그 사이 바뀐 설정이 되돌아간다.
        try:
            update_config(lambda cfg: cfg.setdefault("widget", {}).update(values))
        except OSError:
            pass


def _claim_single_instance() -> tuple[QLockFile, str] | None:
    """이미 켜져 있으면 기존 창을 앞으로 부르고 None 반환."""
    data_dir = str(get_app_data_dir())
    name = "bc_briefing_" + hashlib.sha1(data_dir.lower().encode("utf-8")).hexdigest()[:12]
    lock = QLockFile(str(get_app_data_dir() / "app.lock"))
    lock.setStaleLockTime(0)
    if lock.tryLock(300):
        return lock, name
    if lock.error() != QLockFile.LockError.LockFailedError:
        return lock, name  # 잠금 파일을 만들 수 없는 환경이면 실행은 막지 않음
    sock = QLocalSocket()
    sock.connectToServer(name)
    if sock.waitForConnected(1500):
        sock.write(b"show")
        sock.waitForBytesWritten(500)
        sock.disconnectFromServer()
    return None


def _report_fatal_error(exc: BaseException) -> None:
    tb = "".join(traceback.format_exception(type(exc), exc, exc.__traceback__))
    log_path = get_app_data_dir() / "error.log"
    try:
        stamp = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
        with log_path.open("a", encoding="utf-8") as f:
            f.write(f"\n[{stamp}]\n{tb}\n")
    except Exception:
        pass
    if sys.platform == "win32":
        try:
            import ctypes

            msg = f"BC 브리핑 실행 중 오류가 발생했습니다.\n\n{exc}\n\n로그 파일:\n{log_path}"
            ctypes.windll.user32.MessageBoxW(None, msg, "BC 브리핑 오류", 0x10)
        except Exception:
            pass
    else:
        print(tb, file=sys.stderr)


def main() -> None:
    app = QApplication(sys.argv)
    app.setQuitOnLastWindowClosed(False)

    claimed = _claim_single_instance()
    if claimed is None:
        return
    instance_lock, instance_name = claimed

    url = ensure_briefing_server()
    win = BriefingWidgetWindow(url)
    win.show()

    def show_existing() -> None:
        conn = instance_server.nextPendingConnection()
        if conn is not None:
            conn.disconnected.connect(conn.deleteLater)
        win.show()
        win.raise_()
        win.activateWindow()

    QLocalServer.removeServer(instance_name)
    instance_server = QLocalServer(app)
    instance_server.newConnection.connect(show_existing)
    instance_server.listen(instance_name)

    tray = QSystemTrayIcon(_make_tray_icon(), app)
    tray.setToolTip("BC 브리핑 · Made by 김병철")
    menu = QMenu()

    act_show = QAction("위젯 보이기 / 숨기기", menu)
    act_show.triggered.connect(lambda: win.hide() if win.isVisible() else (win.show(), win.raise_()))

    act_clip = QAction("복사한 글 업무로 정리", menu)
    act_clip.triggered.connect(win.send_clipboard_to_ui)

    act_reset = QAction("화면 우측 상단으로 위치 초기화", menu)
    act_reset.triggered.connect(win.reset_position)

    act_quit = QAction("종료", menu)
    act_quit.triggered.connect(app.quit)

    menu.addAction(act_show)
    menu.addAction(act_clip)
    menu.addAction(act_reset)
    menu.addSeparator()
    menu.addAction(act_quit)
    tray.setContextMenu(menu)
    tray.activated.connect(lambda r: (win.show(), win.raise_()) if r == QSystemTrayIcon.ActivationReason.Trigger else None)
    tray.messageClicked.connect(win.show_ai_view)
    tray.show()
    win.tray = tray

    code = app.exec()
    if win._save_pos_timer.isActive():
        win._save_pos_timer.stop()
        win._flush_position()
    # 페이지를 프로필보다 먼저 정리(화면 상태가 저장되도록)
    win.web.setPage(None)
    tray.hide()
    instance_lock.unlock()
    sys.exit(code)


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        _report_fatal_error(e)
        sys.exit(1)
