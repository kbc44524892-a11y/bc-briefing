# 실행: .venv\Scripts\python.exe -m unittest discover -s tests
# 실제 구글 계정·사용자 데이터를 쓰지 않는다(임시 폴더 + 가짜 응답).
from __future__ import annotations

import http.client
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from src import briefing_server, config, integrations, net, updater  # noqa: E402


class FakeResponse:
    def __init__(self, status=200, data=None, content=b""):
        self.status_code = status
        self._data = data
        self.text = json.dumps(data) if data is not None else ""
        self.content = content or self.text.encode()

    def json(self):
        return self._data


class TempDataCase(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="bc_test_"))
        p = mock.patch.dict(os.environ, {"LOCALAPPDATA": str(self.tmp)})
        p.start()
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.addCleanup(p.stop)
        integrations._DEAD_REFRESH_TOKENS.clear()

    def write_token(self, minutes: int, token="tok-old"):
        exp = (datetime.now(timezone.utc) + timedelta(minutes=minutes)).replace(tzinfo=None)
        config.get_token_path().write_text(
            json.dumps(
                {
                    "token": token,
                    "refresh_token": "refresh",
                    "token_uri": "https://oauth2.googleapis.com/token",
                    "client_id": "c",
                    "client_secret": "s",
                    "scopes": integrations.GOOGLE_SCOPES,
                    "expiry": exp.isoformat() + "Z",
                }
            ),
            encoding="utf-8",
        )


class NetTest(unittest.TestCase):
    def test_dropped_connections_are_retried(self):
        """새 연결이 버려져도(10060) 새 연결로 다시 시도해 성공해야 한다."""

        class H(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"ok")

            def log_message(self, *a):
                pass

        srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        import urllib3.util.connection as uc

        real, calls = uc.create_connection, []

        def flaky(addr, timeout=None, **kw):
            calls.append(timeout)
            if len(calls) <= 4:
                raise TimeoutError(10060, "dropped")
            return real(addr, timeout, **kw)

        s = net.new_session()
        s.mount("http://", net.RetryAdapter())
        with mock.patch.object(uc, "create_connection", flaky):
            r = s.get(f"http://127.0.0.1:{srv.server_address[1]}/")
        self.assertEqual((r.text, len(calls)), ("ok", 5))
        self.assertLessEqual(max(calls), 5)

    def test_post_is_not_resent_after_connection_was_made(self):
        r = net.RetryAdapter().max_retries
        self.assertFalse(r._is_method_retryable("POST"))
        self.assertTrue(r._is_method_retryable("GET"))


class GoogleTest(TempDataCase):
    def test_concurrent_calls_refresh_once(self):
        self.write_token(-5)
        n = []

        def refresh(creds, _req):
            n.append(1)
            creds.token = "tok-new"
            creds.expiry = datetime.now(timezone.utc).replace(tzinfo=None) + timedelta(hours=1)

        with mock.patch("google.oauth2.credentials.Credentials.refresh", refresh), ThreadPoolExecutor(8) as ex:
            got = list(ex.map(lambda _: integrations._get_access_token(), range(8)))
        self.assertEqual((set(got), len(n)), ({"tok-new"}, 1))

    def test_revoked_login_is_reported_as_expired(self):
        from google.auth.exceptions import RefreshError

        self.write_token(-5)
        self.assertTrue(integrations.get_connection_status()["google_authorized"])
        with mock.patch("google.oauth2.credentials.Credentials.refresh", side_effect=RefreshError("invalid_grant: x")):
            with self.assertRaises(net.AuthRequiredError):
                integrations.GoogleTasksClient().find_tasks_mcp({})
        st = integrations.get_connection_status()
        self.assertEqual((st["google_authorized"], st["google_expired"]), (False, True))

    def test_login_works_even_if_old_token_is_revoked(self):
        self.write_token(-5)
        config.get_app_data_dir().joinpath("credentials.json").write_text("{}", encoding="utf-8")
        flow = mock.MagicMock()
        flow.oauth2session.token = {"refresh_token_expires_in": 604799}
        flow.run_local_server.return_value.to_json.return_value = json.dumps(
            {"token": "n", "refresh_token": "r2", "client_id": "c", "client_secret": "s"}
        )
        with mock.patch("google_auth_oauthlib.flow.InstalledAppFlow.from_client_secrets_file", return_value=flow):
            integrations.authorize_google_interactive()
        st = integrations.get_connection_status()
        self.assertTrue(st["google_authorized"])
        left = datetime.fromisoformat(st["login_expires_at"]) - datetime.now(timezone.utc)
        self.assertAlmostEqual(left.total_seconds() / 86400, 7, places=1)

    def test_401_refreshes_and_retries(self):
        self.write_token(30)
        seen = []

        def req(method, url, **kw):
            seen.append(kw["headers"]["Authorization"])
            return FakeResponse(401, {}) if len(seen) == 1 else FakeResponse(200, {"items": []})

        def refresh(creds, _req):
            creds.token = "tok-new"

        with mock.patch.object(net, "request", req), mock.patch(
            "google.oauth2.credentials.Credentials.refresh", refresh
        ):
            integrations.GoogleCalendarClient().list_events_mcp({})
        self.assertEqual(seen, ["Bearer tok-old", "Bearer tok-new"])

    def test_events_over_one_page_are_all_loaded(self):
        self.write_token(30)
        pages = [{"items": [{"id": "a"}], "nextPageToken": "p2"}, {"items": [{"id": "b"}]}]
        with mock.patch.object(net, "request", side_effect=[FakeResponse(200, p) for p in pages]):
            r = integrations.GoogleCalendarClient().list_events_mcp({})
        self.assertEqual([e["id"] for e in r["events"]], ["a", "b"])

    def test_request_shapes(self):
        self.write_token(30)
        calls = []

        def req(method, url, **kw):
            calls.append((method, url, kw["json"]))
            return FakeResponse(410, {}) if method == "DELETE" else FakeResponse(200, {"id": "x"})

        gc, gt = integrations.GoogleCalendarClient("a@b.c"), integrations.GoogleTasksClient()
        with mock.patch.object(net, "request", req):
            gc.create_event_mcp({"summary": "s", "startTime": "2026-12-28T09:00:00", "endTime": "2026-12-28T10:00:00"})
            gc.create_event_mcp({"summary": "s", "allDay": True, "startTime": "2026-12-28T12:00:00+09:00", "endTime": "2026-12-29"})
            gc.delete_event_mcp({"eventId": "e1"})  # 이미 지워진 항목이어도 성공 처리
            gt.uncomplete_tasks_mcp({"ids": ["t/1"]})
        self.assertEqual(calls[0][2]["start"], {"dateTime": "2026-12-28T09:00:00+09:00", "timeZone": "Asia/Seoul"})
        self.assertEqual(calls[1][2]["end"], {"date": "2026-12-29"})
        self.assertIn("/calendars/a%40b.c/events/e1", calls[2][1])
        self.assertTrue(calls[3][1].endswith("/lists/%40default/tasks/t%2F1"))
        self.assertEqual(calls[3][2], {"status": "needsAction", "completed": None})


class StorageTest(TempDataCase):
    def test_window_move_does_not_revert_settings(self):
        config.load_config()
        config.update_config(lambda c: c["ai"].update(gemini_api_key="K"))
        config.update_config(lambda c: c["widget"].update(x=1))
        self.assertEqual(config.load_config()["ai"]["gemini_api_key"], "K")
        self.assertEqual(config.DEFAULT_CONFIG["ai"]["gemini_api_key"], "")

    def test_corrupt_db_is_kept(self):
        config.get_db_path().write_text('{"notes": [', encoding="utf-8")
        integrations.db_add("notes", {"text": "new"})
        kept = list(config.get_app_data_dir().glob("briefing_db.corrupt-*.json"))
        self.assertEqual(len(kept), 1)
        self.assertEqual(kept[0].read_text(encoding="utf-8"), '{"notes": [')

    def test_restore_keeps_previous_data(self):
        integrations.db_add("notes", {"text": "before"})
        integrations.restore_local_backup({"notes": [{"id": "1", "text": "after"}]})
        saved = list((config.get_app_data_dir() / "backups").glob("*.json"))
        self.assertIn("before", saved[0].read_text(encoding="utf-8"))

    def test_parallel_writes(self):
        with ThreadPoolExecutor(8) as ex:
            list(ex.map(lambda i: integrations.db_add("notes", {"text": str(i)}), range(40)))
        self.assertEqual(len(integrations.db_list("notes")), 40)


class ServerTest(TempDataCase):
    def setUp(self):
        super().setUp()
        self.srv = briefing_server._LocalServer(("127.0.0.1", 0), briefing_server.BriefingHandler)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        self.port = self.srv.server_address[1]

    def call(self, method, path, body=None, headers=None):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        h = {"Content-Type": "application/json", **(headers or {})}
        c.request(method, path, json.dumps(body) if body is not None else None, h)
        r = c.getresponse()
        raw = r.read().decode("utf-8")
        c.close()
        return r.status, raw

    def test_deleted_history_stays_deleted(self):
        rec = integrations.db_add("history", {"title": "t"})
        st, raw = self.call("POST", "/api/history/remove", {"id": rec["id"]})
        self.assertEqual((st, json.loads(raw)["history"], integrations.db_list("history")), (200, [], []))

    def test_other_websites_are_blocked(self):
        for headers in (
            {"Origin": "https://evil.example"},
            {"Host": "evil.example"},
            {"Content-Type": "text/plain"},
            {"Sec-Fetch-Site": "cross-site"},
        ):
            self.assertEqual(self.call("POST", "/api/notes", {"text": "x"}, headers)[0], 403, headers)
        self.assertEqual(self.call("GET", "/api/meta", headers={"Host": "evil.example"})[0], 403)
        self.assertEqual(integrations.db_list("notes"), [])

    def test_own_page_works(self):
        origin = {"Origin": f"http://127.0.0.1:{self.port}", "Sec-Fetch-Site": "same-origin"}
        self.assertEqual(self.call("GET", "/")[0], 200)
        self.assertEqual(self.call("POST", "/api/notes", {"text": "x"}, origin)[0], 200)
        self.assertEqual(self.call("POST", "/api/settings", {"opacity_idle": 0.7}, origin)[0], 200)
        self.assertEqual(json.loads(self.call("GET", "/api/meta")[1])["config"]["opacity_idle"], 0.7)

    def test_errors_carry_code(self):
        st, raw = self.call("POST", "/api/tool", {"server": "Google Tasks", "tool": "find-tasks", "input": {}})
        self.assertEqual((st, json.loads(raw)["code"], json.loads(raw)["retryable"]), (500, "auth", False))

    def test_port_is_exclusive(self):
        with self.assertRaises(OSError):
            briefing_server._LocalServer(("127.0.0.1", self.port), briefing_server.BriefingHandler)


class UpdaterTest(TempDataCase):
    def release(self, tag):
        base = f"https://github.com/{config.GITHUB_REPO}/releases/download/{tag}/"
        return {
            "tag_name": tag,
            "assets": [
                {"name": "patch.zip", "browser_download_url": base + "patch.zip"},
                {"name": "Setup.exe", "browser_download_url": base + "Setup.exe"},
            ],
        }

    def check(self, tag):
        with mock.patch.object(net, "request", return_value=FakeResponse(200, self.release(tag))):
            return updater.check_for_update()

    def test_ui_patch_only_within_same_program_version(self):
        major, minor = config._ver_tuple(config.APP_VERSION)[:2]
        self.assertEqual(self.check(f"v{major}.{minor}.99")["mode"], "hotpatch")
        r = self.check(f"v{major}.{minor + 1}.0")
        self.assertEqual((r["mode"], r["patch_url"], r["has_update"]), ("installer", "", True))

    def test_only_own_release_files(self):
        for bad in ("https://evil.example/a.exe", "https://github.com/other/repo/releases/download/v1/a.exe"):
            with self.assertRaises(net.AppError):
                updater.download_and_launch_installer(bad)
            with self.assertRaises(net.AppError):
                updater.apply_hotpatch(bad, config.APP_VERSION)

    def test_silent_install_and_hash_check(self):
        url = f"https://github.com/{config.GITHUB_REPO}/releases/download/v9/Setup.exe"
        resp = mock.MagicMock(status_code=200)
        resp.__enter__.return_value = resp
        resp.iter_content.return_value = [b"abc"]
        import hashlib

        with mock.patch.object(net, "request", return_value=resp), mock.patch.object(
            updater.subprocess, "Popen"
        ) as popen:
            with mock.patch.dict(updater._ASSET_SHA256, {url: "0" * 64}):
                with self.assertRaises(net.AppError):
                    updater.download_and_launch_installer(url, "Setup.exe")
            popen.assert_not_called()
            with mock.patch.dict(updater._ASSET_SHA256, {url: hashlib.sha256(b"abc").hexdigest()}):
                res = updater.download_and_launch_installer(url, "Setup.exe")
            args = popen.call_args[0][0]
        shutil.rmtree(Path(res["path"]).parent, True)
        for flag in ("/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/CLOSEAPPLICATIONS", "/RESTARTAPPLICATIONS"):
            self.assertIn(flag, args)


CASES = json.loads((ROOT / "shared/tests/parser_test_cases.json").read_text(encoding="utf-8"))
BASE = date.fromisoformat(CASES["base_date"])
EXTRA = [
    # 입력, 날짜, 시각
    ("2시간 보안교육 이수 내일까지", "2026-12-15", None),
    ("예산 20.5만원 내일까지 정산", "2026-12-15", None),
    ("13/45 비율 검토", None, None),
    ("내일 3시 간담회", "2026-12-15", "15:00"),
    ("내일 3시간담회", "2026-12-15", "15:00"),
    ("12월 28일 오후 2시 30분 회의", "2026-12-28", "14:30"),
    ("1/5 자료 제출", "2027-01-05", None),
]


class ParserTest(unittest.TestCase):
    def test_python(self):
        for text, d, t in EXTRA + [(c["input"], c["date"], c["time"]) for c in CASES["cases"] if "rrule" not in c]:
            got = integrations._extract_datetime_from_text(text, BASE)
            self.assertEqual(got[:2], (d, t), text)

    @unittest.skipUnless(shutil.which("node"), "node 없음")
    def test_javascript(self):
        html = (ROOT / "src/briefing_ui.html").read_text(encoding="utf-8")
        js = html[html.index("/* ---------- 날짜 도구"):html.index("/* ---------- 로컬 서버 API 호출")]
        inputs = [c["input"] for c in CASES["cases"]] + [e[0] for e in EXTRA]
        code = (
            'const DOW=["일","월","화","수","목","금","토"];' + js + f'\nT={json.dumps(CASES["base_date"])};'
            f"\nconsole.log(JSON.stringify({json.dumps(inputs)}.map(parseWhen)))"
        )
        out = subprocess.run(["node", "-"], input=code, capture_output=True, text=True, encoding="utf-8", timeout=30)
        self.assertEqual(out.returncode, 0, out.stderr)
        got = json.loads(out.stdout)
        for c, g in zip(CASES["cases"], got):
            for k in ("date", "time", "title", "rrule"):
                if k in c:
                    self.assertEqual(g[k], c[k], c["input"])
        for (text, d, t), g in zip(EXTRA, got[len(CASES["cases"]):]):
            self.assertEqual((g["date"], g["time"]), (d, t), text)


class RepoRulesTest(unittest.TestCase):
    def test_versions_match(self):
        iss = (ROOT / "build/bc_briefing.iss").read_text(encoding="utf-8-sig")
        self.assertEqual(re.search(r'MyAppVersion "([^"]+)"', iss).group(1), config.APP_VERSION)


if __name__ == "__main__":
    unittest.main()
