# 업무 브리핑 v2 데스크톱 위젯 진입점
from __future__ import annotations

import json
import re
import sys
import time
import traceback
from datetime import datetime
from pathlib import Path

# 프로젝트 루트를 sys.path에 추가
ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from PySide6.QtCore import (
    QAbstractNativeEventFilter,
    QFile,
    QIODevice,
    QObject,
    QPoint,
    QTimer,
    QUrl,
    Qt,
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
from PySide6.QtWebChannel import QWebChannel
from PySide6.QtWebEngineCore import QWebEnginePage, QWebEngineScript
from PySide6.QtWebEngineWidgets import QWebEngineView
from PySide6.QtWidgets import (
    QApplication,
    QGraphicsDropShadowEffect,
    QHBoxLayout,
    QMenu,
    QPushButton,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)

from src.briefing_server import ensure_briefing_server
from src.config import get_app_data_dir, load_config, save_config


MODE_SIZES = {
    "bar": (520, 58),
    "quick": (520, 600),
    "full": (820, 760),
}

HOTKEY_ID = 1001
WM_HOTKEY = 0x0312
MOD_ALT = 0x0001
MOD_CONTROL = 0x0002
MOD_SHIFT = 0x0004
MOD_NOREPEAT = 0x4000
VK_Q = 0x51

_DATE_HINT_RE = re.compile(
    r"(오늘|내일|모레|글피|이번\s*주|다음\s*주|담주|[월화수목금토일](?:요일|욜)|"
    r"\d{1,2}\s*월\s*\d{1,2}\s*일|\d{1,2}/\d{1,2}|\d{1,2}\s*시|~)"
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
    font.setPointSize(24)
    p.setFont(font)
    font.setPointSize(20)
    p.setFont(font)
    p.drawText(pix.rect(), Qt.AlignmentFlag.AlignCenter, "BC")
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


def _send_ctrl_c_windows() -> None:
    if sys.platform != "win32":
        return
    try:
        import ctypes

        user32 = ctypes.windll.user32
        KEYEVENTF_KEYUP = 0x0002
        VK_CONTROL = 0x11
        VK_MENU = 0x12
        VK_SHIFT = 0x10
        VK_C = 0x43
        user32.keybd_event(VK_MENU, 0, KEYEVENTF_KEYUP, 0)
        user32.keybd_event(VK_SHIFT, 0, KEYEVENTF_KEYUP, 0)
        user32.keybd_event(VK_CONTROL, 0, 0, 0)
        user32.keybd_event(VK_C, 0, 0, 0)
        user32.keybd_event(VK_C, 0, KEYEVENTF_KEYUP, 0)
        user32.keybd_event(VK_CONTROL, 0, KEYEVENTF_KEYUP, 0)
    except Exception:
        pass


class _ExternalLinkPage(QWebEnginePage):
    """위젯 내부의 외부 URL(http/https) 클릭 시 기본 브라우저로 열도록 처리."""

    def acceptNavigationRequest(self, url: QUrl, nav_type, is_main_frame: bool) -> bool:  # type: ignore[override]
        if url.scheme() in ("http", "https") and url.host() not in ("127.0.0.1", "localhost"):
            QDesktopServices.openUrl(url)
            return False
        return super().acceptNavigationRequest(url, nav_type, is_main_frame)

    def createWindow(self, win_type):  # type: ignore[override]
        # target="_blank" 링크 클릭 시 외부 브라우저로 바로 열기 위한 임시 페이지
        temp = _ExternalLinkPage(self.profile(), self)
        temp.urlChanged.connect(lambda u: (QDesktopServices.openUrl(u), temp.deleteLater()))
        return temp


def _make_popup_icon() -> QIcon:
    pix = QPixmap(32, 32)
    pix.fill(Qt.GlobalColor.transparent)
    p = QPainter(pix)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    # 밝은 원형 배지 + 반짝이/캘린더 심볼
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


class FloatingClipPopup(QWidget):
    """업무 텍스트 복사 시 마우스 커서 옆에 눈에 띄게 뜨는 주력 기능 플로팅 버튼."""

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


class _WinHotkeyFilter(QAbstractNativeEventFilter):
    """Windows 전역 단축키(WM_HOTKEY) 수신 필터."""

    def __init__(self, on_trigger) -> None:
        super().__init__()
        self._on_trigger = on_trigger

    def nativeEventFilter(self, eventType, message):  # type: ignore[override]
        if sys.platform != "win32":
            return False, 0
        try:
            if eventType in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
                import ctypes
                from ctypes import wintypes

                msg = ctypes.cast(int(message), ctypes.POINTER(wintypes.MSG)).contents
                if msg.message == WM_HOTKEY and msg.wParam == HOTKEY_ID:
                    self._on_trigger()
                    return True, 0
        except Exception:
            pass
        return False, 0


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
    def setMode(self, mode: str) -> None:
        self._win.apply_mode(mode)

    @Slot(int)
    def setBarHeight(self, height: int) -> None:
        if self._win.current_mode == "bar":
            w, _ = MODE_SIZES["bar"]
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

    @Slot()
    def hideToTray(self) -> None:
        self._win.hide()

    @Slot()
    def quitApp(self) -> None:
        app = QApplication.instance()
        if app is not None:
            app.quit()


class BriefingWidgetWindow(QWidget):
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
        self._clip_popup_enabled = bool(w_cfg.get("clip_popup_enabled", True))
        self.current_mode = "bar"
        self.hotkey_label = "Alt+Shift+Q"

        # Ctrl+C 두 번 따닥 & 미니 팝업 상태
        self._last_clip_text = ""
        self._last_clip_ts = 0.0
        self._suppress_clip_until = 0.0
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
        self.web.setPage(_ExternalLinkPage(self.web))
        self.web.page().setBackgroundColor(Qt.GlobalColor.transparent)
        self.web.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.web.setContextMenuPolicy(Qt.ContextMenuPolicy.CustomContextMenu)
        self.web.customContextMenuRequested.connect(self._show_context_menu)

        self.channel = QWebChannel(self.web.page())
        self.bridge = DesktopBridge(self)
        self.channel.registerObject("desktopBridge", self.bridge)
        self.web.page().setWebChannel(self.channel)
        _inject_qwebchannel_script(self.web)
        self.web.load(QUrl(url))

        layout.addWidget(self.web)

        w, h = MODE_SIZES["bar"]
        self.resize(w, h)
        self._restore_position()
        self.setWindowOpacity(self._opacity_idle)

        cb = QApplication.clipboard()
        if cb is not None:
            cb.dataChanged.connect(self._on_clipboard_changed)

    def set_clip_popup_enabled(self, enabled: bool) -> None:
        self._clip_popup_enabled = bool(enabled)
        if not self._clip_popup_enabled:
            self._clip_popup.hide()

    def _on_clipboard_changed(self) -> None:
        now = time.monotonic()
        if now < self._suppress_clip_until:
            return
        cb = QApplication.clipboard()
        if cb is None:
            return
        text = (cb.text() or "").strip()
        if not text:
            return

        # 위젯 창 안에서 직접 복사한 경우는 팝업을 띄우지 않음
        if self.isActiveWindow():
            self._last_clip_text = text
            self._last_clip_ts = now
            return

        # 1) Ctrl+C 두 번 따닥 (0.7초 이내 같은 텍스트 재복사) -> 즉시 분석 창 열기
        if text == self._last_clip_text and (now - self._last_clip_ts) <= 0.7:
            self._clip_popup.hide()
            self._last_clip_ts = 0.0
            self.send_text_to_ui(text)
            return

        self._last_clip_text = text
        self._last_clip_ts = now

        # 2) 업무 메시지처럼 보이면 마우스 옆에 [✨ 업무로 정리] 미니 버튼 잠깐 표시
        if self._clip_popup_enabled and _looks_like_work_text(text):
            self._clip_popup.popup_near_cursor(text)

    def _show_context_menu(self, pos: QPoint) -> None:
        menu = QMenu(self)

        act_clip = QAction("복사한 글 업무로 정리 (Ctrl+C 두 번)", menu)
        act_clip.triggered.connect(self.send_clipboard_to_ui)

        act_toggle = QAction("브리핑 펼치기 / 접기", menu)
        act_toggle.triggered.connect(
            lambda: self.web.page().runJavaScript("setMode(MODE === 'bar' ? 'quick' : 'bar');")
        )

        act_popup = QAction("복사 시 [✨ 업무로 정리] 팝업 켜기", menu)
        act_popup.setCheckable(True)
        act_popup.setChecked(self._clip_popup_enabled)
        def _toggle_popup(checked: bool) -> None:
            self.set_clip_popup_enabled(checked)
            self._config.setdefault("widget", {})["clip_popup_enabled"] = checked
            save_config(self._config)
        act_popup.triggered.connect(_toggle_popup)

        act_hide = QAction("트레이로 숨기기", menu)
        act_hide.triggered.connect(self.hide)

        act_reset = QAction("화면 우측 상단으로 위치 초기화", menu)
        act_reset.triggered.connect(self.reset_position)

        act_quit = QAction("위젯 종료", menu)
        act_quit.triggered.connect(lambda: QApplication.instance().quit())

        menu.addAction(act_clip)
        menu.addAction(act_toggle)
        menu.addAction(act_popup)
        menu.addSeparator()
        menu.addAction(act_hide)
        menu.addAction(act_reset)
        menu.addSeparator()
        menu.addAction(act_quit)
        menu.exec(self.web.mapToGlobal(pos))

    def trigger_hotkey_capture(self) -> None:
        self._suppress_clip_until = time.monotonic() + 0.5
        self._clip_popup.hide()
        _send_ctrl_c_windows()
        QTimer.singleShot(180, self.send_clipboard_to_ui)

    def send_clipboard_to_ui(self) -> None:
        cb = QApplication.clipboard()
        text = (cb.text() if cb else "").strip()
        self.send_text_to_ui(text)

    def send_text_to_ui(self, text: str) -> None:
        self._clip_popup.hide()
        self.show()
        self.raise_()
        self.activateWindow()
        if self.current_mode == "bar":
            self.apply_mode("quick")
        js = f"if (window.receiveCapturedText) window.receiveCapturedText({json.dumps(text)});"
        self.web.page().runJavaScript(js)

    def reset_position(self) -> None:
        screen = QGuiApplication.primaryScreen()
        if screen:
            avail = screen.availableGeometry()
            self.move(avail.right() - self.width() - 24, avail.top() + 24)
            self.show()
            self.raise_()

    def _restore_position(self) -> None:
        w_cfg = self._config.get("widget", {})
        x, y = w_cfg.get("x"), w_cfg.get("y")
        if x is not None and y is not None:
            pos = QPoint(int(x), int(y))
            if QGuiApplication.screenAt(pos) is not None:
                self.move(pos)
                self.clamp_to_screen()
                return
        screen = QGuiApplication.primaryScreen()
        if screen:
            avail = screen.availableGeometry()
            self.move(avail.right() - self.width() - 24, avail.top() + 24)

    def clamp_to_screen(self) -> None:
        screen = QGuiApplication.screenAt(self.frameGeometry().center()) or QGuiApplication.primaryScreen()
        if not screen:
            return
        avail = screen.availableGeometry()
        x = min(max(self.x(), avail.left() + 8), avail.right() - self.width() - 8)
        y = min(max(self.y(), avail.top() + 8), avail.bottom() - self.height() - 8)
        self.move(x, y)

    def apply_mode(self, mode: str) -> None:
        if mode not in MODE_SIZES:
            return
        self.current_mode = mode
        w, h = MODE_SIZES[mode]
        screen = QGuiApplication.screenAt(self.frameGeometry().center()) or QGuiApplication.primaryScreen()
        if screen:
            avail = screen.availableGeometry()
            w = min(w, avail.width() - 32)
            h = min(h, avail.height() - 32)
        right_edge = self.x() + self.width()
        top_edge = self.y()
        self.resize(w, h)
        self.move(right_edge - w, top_edge)
        self.clamp_to_screen()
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
        self._save_pos_timer.start()

    def _flush_position(self) -> None:
        w_cfg = self._config.setdefault("widget", {})
        w_cfg["x"] = self.x()
        w_cfg["y"] = self.y()
        save_config(self._config)


def _register_windows_hotkey(app: QApplication, win: BriefingWidgetWindow) -> _WinHotkeyFilter | None:
    if sys.platform != "win32":
        return None
    try:
        import ctypes

        user32 = ctypes.windll.user32
        registered = False
        if user32.RegisterHotKey(None, HOTKEY_ID, MOD_ALT | MOD_SHIFT | MOD_NOREPEAT, VK_Q):
            win.hotkey_label = "Alt+Shift+Q"
            registered = True
        elif user32.RegisterHotKey(None, HOTKEY_ID, MOD_CONTROL | MOD_SHIFT | MOD_NOREPEAT, VK_Q):
            win.hotkey_label = "Ctrl+Shift+Q"
            registered = True

        if not registered:
            return None

        flt = _WinHotkeyFilter(win.trigger_hotkey_capture)
        app.installNativeEventFilter(flt)
        app.aboutToQuit.connect(lambda: user32.UnregisterHotKey(None, HOTKEY_ID))
        return flt
    except Exception:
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

    url = ensure_briefing_server()
    win = BriefingWidgetWindow(url)
    hotkey_filter = _register_windows_hotkey(app, win)
    win.show()

    tray = QSystemTrayIcon(_make_tray_icon(), app)
    tray.setToolTip("BC 브리핑 · Made by 김병철 (Ctrl+C 두 번으로 일정 정리)")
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
    tray.show()

    app._hotkey_filter = hotkey_filter  # type: ignore[attr-defined]
    sys.exit(app.exec())


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        _report_fatal_error(e)
        sys.exit(1)
