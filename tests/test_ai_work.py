# AI 업무관리 시험. 임시 폴더만 쓰고 실제 앱은 열지 않는다.
from __future__ import annotations

import json
import os
import shutil
import sqlite3
import sys
import tempfile
import time
import unittest
from datetime import datetime, timezone
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from src import ai_work, claude_sidebar  # noqa: E402
from src.net import AppError  # noqa: E402

CHAN = "chan_01AbCdEfGhIjKlMnOpQrStUv"
LOCAL = "local_11111111-2222-3333-4444-555555555555"
STAMP = "%Y-%m-%d %H:%M:%S"


REAL_ANSWER_AT = ai_work.gemini_answer_at


class AiCase(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="bc_ai_"))
        self.opened = []
        for p in (
            mock.patch.dict(os.environ, {"LOCALAPPDATA": str(self.tmp)}),
            mock.patch.object(Path, "home", return_value=self.tmp),
            mock.patch.object(ai_work, "launch", self.opened.append),
            mock.patch.object(ai_work, "claude_window_title", return_value="회의 준비"),
            mock.patch.object(ai_work, "_wait_claude_title", return_value="회의 준비"),
        ):
            p.start()
            self.addCleanup(p.stop)
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.side = {}
        p = mock.patch.object(claude_sidebar, "read", lambda wait=0: self.side)
        p.start()
        self.addCleanup(p.stop)
        ai_work._MARKS.clear()
        self.answer = 0.0
        for name, fn in (("gemini_answer_at", lambda: self.answer), ("gemini_app", lambda: None)):
            p = mock.patch.object(ai_work, name, fn)
            p.start()
            self.addCleanup(p.stop)
        ai_work.set_options({"enabled": True})

    def add(self, **kw):
        return ai_work.add_target(kw)

    def send(self, t, title="예산 회의 자료", **kw):
        return ai_work.send({"key": "ev:1", "title": title, "target": t["id"], **kw})

    def job(self):
        return ai_work.snapshot()["jobs"][0]


class TargetTest(AiCase):
    def test_full_address_is_accepted_and_named(self):
        t = self.add(kind="claude", address=f" https://claude.ai/code/project/{CHAN}?thread=x ", keywords="회의, 예산")
        self.assertEqual((t["ref"], t["name"], t["keywords"]), (CHAN, "회의 준비", ["회의", "예산"]))
        self.assertEqual(self.opened, [f"claude://claude.ai/epitaxy/project/{CHAN}"])

    def test_bad_or_duplicate_address_is_refused(self):
        with self.assertRaises(AppError):
            self.add(kind="claude", address="https://example.com/project/1")
        self.add(kind="gemini")
        with self.assertRaises(AppError):
            self.add(kind="gemini")

    def test_tampered_ref_never_opens(self):
        for kind in ("claude_project", "claude_session", "antigravity"):
            with self.assertRaises(AppError):
                ai_work.target_url({"kind": kind, "ref": "x&calc.exe"})

    def test_keyword_then_learned_choice(self):
        a = self.add(kind="antigravity", ref="proj-aaaa", name="가", keywords="회의")
        b = self.add(kind="antigravity", ref="proj-bbbb", name="나", keywords="예산 회의")
        data = lambda: ai_work._load()  # noqa: E731
        self.assertEqual(ai_work.suggest("예산회의 (12/24 목)", data()), b["id"])
        ai_work.assign("예산회의 (12/24 목)", a["id"])
        self.assertEqual(ai_work.suggest("예산회의 (12/31 목)", data()), a["id"])
        ai_work.remove_target(a["id"])
        self.assertEqual(ai_work.suggest("예산회의", data()), b["id"])
        self.assertEqual(ai_work.suggest("점심", data()), "")


class SendTest(AiCase):
    def test_prompt_has_text_as_written(self):
        t = self.add(kind="claude", address=CHAN)
        r = self.send(t, due="12/24 (목)", detail="작년 것 참고")
        self.assertTrue(r["prompt"].startswith("예산 회의 자료\n기한: 12/24 (목)\n\n메모:\n작년 것 참고"))
        self.assertIn(r["job"]["id"] + ".txt", r["prompt"])
        ai_work.set_options({"ask_report": False})
        self.assertNotIn(".txt", self.send(t)["prompt"])
        self.assertEqual(len(ai_work.snapshot()["jobs"]), 1)

    def test_web_gets_no_memo(self):
        self.assertEqual(self.send(self.add(kind="gemini"), detail="내부 메모")["prompt"], "예산 회의 자료")

    def test_wrong_project_is_reported(self):
        t = self.add(kind="claude", address=CHAN)
        self.assertEqual(ai_work.verify_opened(t["id"])["result"], "ok")
        with mock.patch.object(ai_work, "_wait_claude_title", return_value="다른 일"):
            self.assertEqual(ai_work.verify_opened(t["id"]), {"result": "other", "opened": "다른 일"})


class StateTest(AiCase):
    def test_report_file_alerts_once_and_manual_change_stays(self):
        r = self.send(self.add(kind="claude", address=CHAN))
        (ai_work.report_dir() / f"{r['job']['id']}.txt").write_text("양식을 골라 주세요\n", encoding="utf-8")
        self.assertEqual(len(ai_work.snapshot()["alerts"]), 1)
        self.assertEqual(ai_work.snapshot()["alerts"], [])
        self.assertEqual((self.job()["state"], self.job()["note"]), ("check", "양식을 골라 주세요"))
        ai_work.set_job_state(r["job"]["id"], "working")
        self.assertEqual(self.job()["state"], "working")
        ai_work.remove_job(r["job"]["id"])
        self.assertEqual(list(ai_work.report_dir().iterdir()), [])

    def mark(self, state, text=""):
        self.side = {CHAN: {"name": "회의 준비", "state": state, "text": text}}

    def test_claude_project_mark_flow(self):
        self.send(self.add(kind="claude", address=CHAN))
        for state, text, want, alerts in (("", "", "sent", 0), ("working", "작업 중 1개", "working", 0),
                                          ("check", "준비된 항목 1개", "check", 1), ("check", "준비된 항목 1개", "check", 0),
                                          ("", "", "read", 0), ("check", "준비된 항목 1개", "check", 1)):
            self.mark(state, text)
            s = ai_work.snapshot()
            self.assertEqual((s["jobs"][0]["state"], len(s["alerts"])), (want, alerts), (state, text))

    def write(self, jid, text, at):
        p = ai_work.report_dir() / f"{jid}.txt"
        p.write_text(text, encoding="utf-8")
        os.utime(p, (at, at))

    def step(self):
        s = ai_work.snapshot()
        return s["jobs"][0]["state"], s["jobs"][0]["note"], len(s["alerts"])

    def test_whole_day_of_questions(self):
        jid = self.send(self.add(kind="claude", address=CHAN))["job"]["id"]
        now = time.time()
        self.write(jid, "질문: 하나", now + 1)
        self.mark("check", "준비된 항목 1개")
        self.assertEqual(self.step(), ("check", "질문: 하나", 1))
        self.mark("")  # 열어 보기만 함
        self.assertEqual(self.step(), ("read", "질문: 하나", 0))
        self.mark("working", "작업 중 1개")
        self.assertEqual(self.step(), ("working", "", 0))
        self.mark("check", "준비된 항목 1개")  # 표시가 글보다 먼저 옴: 옛 질문을 다시 보이지 않는다
        self.assertEqual(self.step(), ("check", "준비된 항목 1개", 1))
        self.write(jid, "질문: 둘", now + 2)
        self.assertEqual(self.step(), ("check", "질문: 둘", 0))
        self.write(jid, "질문: 셋", now + 3)  # 안 본 사이에 또 물어봄
        self.assertEqual(self.step(), ("check", "질문: 셋", 1))
        self.assertEqual(self.step(), ("check", "질문: 셋", 0))

    def test_two_jobs_in_one_project(self):
        t = self.add(kind="claude", address=CHAN)
        a = ai_work.send({"key": "ev:1", "title": "가", "target": t["id"]})["job"]["id"]
        ai_work.send({"key": "ev:2", "title": "나", "target": t["id"]})
        self.write(a, "질문: 가?", time.time() + 1)
        self.mark("check", "준비된 항목 1개")
        s = ai_work.snapshot()
        self.assertEqual(([j["state"] for j in s["jobs"]], len(s["alerts"])), (["check", "sent"], 1))
        self.mark("check", "준비된 항목 2개")  # 적지 않은 다른 일도 답이 옴
        self.assertEqual([j["state"] for j in ai_work.snapshot()["jobs"]], ["check", "check"])

    def test_finished_job_does_not_come_back(self):
        jid = self.send(self.add(kind="claude", address=CHAN))["job"]["id"]
        self.mark("check", "준비된 항목 1개")
        ai_work.snapshot()
        ai_work.remove_job(jid)
        s = ai_work.snapshot()
        self.assertEqual((s["attention"], s["alerts"]), ([], []))
        self.mark("")
        ai_work.snapshot()
        self.mark("check", "준비된 항목 1개")
        self.assertEqual(len(ai_work.snapshot()["attention"]), 1)

    def test_session_question_text(self):
        self.send(self.add(kind="claude_session", ref=LOCAL, name="대화"))
        d = self.tmp / ".claude" / "sessions"
        d.mkdir(parents=True)
        (d / "1.json").write_text(json.dumps(
            {"hostSessionId": LOCAL, "status": "idle", "promptedAt": (time.time() + 5) * 1000}), encoding="utf-8")
        self.assertEqual((self.job()["state"], self.job()["note"]), ("check", ""))
        c = self.tmp / "Claude-Data" / "x"
        c.mkdir(parents=True)
        ai_work._SESSION_FILES.clear()
        self.addCleanup(ai_work._SESSION_FILES.clear)
        (c / f"{LOCAL}.json").write_text(json.dumps({"lastTurnEdgeAt": (time.time() + 9) * 1000,
            "postTurnSummary": {"needs_action": "색을 골라 주세요", "status_detail": "x"}}), encoding="utf-8")
        s = ai_work.snapshot()
        self.assertEqual((s["jobs"][0]["note"], len(s["alerts"])), ("질문: 색을 골라 주세요", 0))

    def test_mark_older_than_send_is_not_this_jobs_answer(self):
        t = self.add(kind="claude", address=CHAN)
        self.mark("check", "준비된 항목 1개")
        ai_work.snapshot()
        self.send(t)
        self.assertEqual(self.job()["state"], "sent")
        self.mark("check", "준비된 항목 2개")
        self.assertEqual(self.job()["state"], "check")

    def test_old_mark_cleared_then_same_mark_is_new_answer(self):
        t = self.add(kind="claude", address=CHAN)
        self.mark("check", "준비된 항목 1개")
        self.send(t)
        self.mark("")
        ai_work.snapshot()
        self.mark("check", "준비된 항목 1개")
        self.assertEqual(self.job()["state"], "check")

    def test_same_mark_after_manual_working_alerts_again(self):
        self.send(self.add(kind="claude", address=CHAN))
        self.mark("check", "준비된 항목 1개")
        ai_work.set_job_state(self.job()["id"], "working")
        self.assertEqual(self.job()["state"], "working")
        self.mark("")
        ai_work.snapshot()
        self.mark("check", "준비된 항목 1개")
        s = ai_work.snapshot()
        self.assertEqual((s["jobs"][0]["state"], len(s["alerts"])), ("check", 1))

    def test_first_read_long_after_send_counts(self):
        self.send(self.add(kind="claude", address=CHAN))
        with ai_work._LOCK:
            d = ai_work._load()
            d["jobs"][0]["sent_at"] -= 600
            ai_work._save(d)
        self.mark("check", "준비된 항목 1개")
        self.assertEqual(self.job()["state"], "check")

    def test_registered_project_alerts_without_job(self):
        self.add(kind="claude", address=CHAN)
        self.mark("check", "준비된 항목 1개")
        s = ai_work.snapshot()
        self.assertEqual((len(s["attention"]), len(s["alerts"])), (1, 1))
        s = ai_work.snapshot()
        self.assertEqual((len(s["attention"]), len(s["alerts"])), (1, 0))
        self.mark("")  # 열어 보기만 해도 남는다
        self.assertEqual([a["seen"] for a in ai_work.snapshot()["attention"]], [True])
        self.mark("check", "준비된 항목 1개")  # 새 답
        s = ai_work.snapshot()
        self.assertEqual(([a["seen"] for a in s["attention"]], len(s["alerts"])), ([False], 1))
        s = ai_work.handle("ack-target", {"id": s["targets"][0]["id"]})
        self.assertEqual((s["attention"], s["alerts"]), ([], []))
        self.mark("")
        ai_work.snapshot()
        self.mark("check", "준비된 항목 1개")
        ai_work.snapshot()
        self.mark("working", "작업 중 1개")  # 대답해서 다시 일함
        self.assertEqual(ai_work.snapshot()["attention"], [])

    def age(self, sec):
        with ai_work._LOCK:
            d = ai_work._load()
            for x in d["jobs"] + list(d.get("pending", {}).values()):
                for k in ("wait_at", "at"):
                    if k in x:
                        x[k] -= sec
            d["remind_at"] = d.get("remind_at", 0) - sec
            ai_work._save(d)

    def test_reminds_once_when_left_alone(self):
        jid = self.send(self.add(kind="claude", address=CHAN))["job"]["id"]
        kinds = lambda: [a["kind"] for a in ai_work.snapshot()["alerts"]]  # noqa: E731
        self.mark("check", "준비된 항목 1개")
        self.assertEqual(kinds(), ["claude_project"])
        self.mark("")
        self.assertEqual(kinds(), [])
        self.age(3500)
        self.assertEqual(kinds(), [])
        self.age(200)
        self.assertEqual(kinds(), ["remind"])
        self.age(9000)
        self.assertEqual(kinds(), [])
        self.mark("check", "준비된 항목 1개")  # 새로 물어보면 다시 센다
        self.assertEqual(kinds(), ["claude_project"])
        self.age(4000)
        self.assertEqual(kinds(), ["remind"])
        ai_work.remove_job(jid)
        self.age(9000)
        self.assertEqual(kinds(), [])

    def test_gemini_answer_flow(self):
        t = self.add(kind="gemini")
        self.answer = time.time() - 50  # 보내기 전 알림
        self.send(t)
        self.assertEqual(self.job()["state"], "sent")
        time.sleep(0.02)
        self.answer = time.time()
        time.sleep(0.02)
        s = ai_work.snapshot()
        self.assertEqual((s["jobs"][0]["state"], len(s["alerts"]), s["attention"]), ("check", 1, []))
        self.assertEqual(len(ai_work.snapshot()["alerts"]), 0)
        ai_work.open_job(self.job()["id"])
        s = ai_work.snapshot()
        self.assertEqual((s["jobs"][0]["state"], s["attention"]), ("read", []))
        ai_work.remove_job(s["jobs"][0]["id"])
        self.assertEqual(ai_work.snapshot()["attention"], [])

    def test_gemini_answer_without_job(self):
        t = self.add(kind="gemini")
        self.answer = time.time() - 1
        s = ai_work.snapshot()
        self.assertEqual((len(s["attention"]), len(s["alerts"])), (1, 1))
        self.answer = 0.0  # 윈도우가 알림을 지워도 남아 있어야 한다
        s = ai_work.snapshot()
        self.assertEqual((len(s["attention"]), len(s["alerts"])), (1, 0))
        s = ai_work.handle("open-target", {"id": t["id"]})
        self.assertEqual([a["seen"] for a in s["attention"]], [True])
        self.assertEqual(ai_work.handle("ack-target", {"id": t["id"]})["attention"], [])

    def test_gemini_toast_reading(self):
        d = self.tmp / "Microsoft" / "Windows" / "Notifications"
        d.mkdir(parents=True)
        con = sqlite3.connect(d / "wpndatabase.db")
        con.execute("create table NotificationHandler(RecordId, PrimaryId)")
        con.execute("create table Notification(HandlerId, ArrivalTime, Payload)")
        con.executemany("insert into NotificationHandler values(?,?)", [(1, "com.google.gemini.windows"), (2, "other")])
        ft = lambda sec: int((sec + 11644473600) * 1e7)  # noqa: E731
        toast = '<toast><text id="1">{}</text><text id="2">x</text></toast>'
        con.executemany("insert into Notification values(?,?,?)", [
            (1, ft(1000), toast.format("Gemini").encode()), (1, ft(2000), toast.format("일정").encode()),
            (2, ft(3000), toast.format("Gemini").encode())])
        con.commit()
        con.close()
        with mock.patch.dict(os.environ, {"LOCALAPPDATA": str(self.tmp)}):
            self.assertAlmostEqual(REAL_ANSWER_AT(), 1000, places=3)

    def test_sidebar_words(self):
        c = claude_sidebar.classify
        self.assertEqual(c("프로젝트. 카드 안에서는"), ("", ""))
        self.assertEqual(c("준비된 항목 1개 프로젝트. 카드"), ("check", "준비된 항목 1개"))
        self.assertEqual(c("작업 중 1개 프로젝트. 카드")[0], "working")
        self.assertEqual(c("작업 중 1개, 입력 필요 1개 프로젝트.")[0], "check")
        self.assertEqual(c("1 ready Project. Within the card")[0], "check")
        self.assertIsNone(c("다른 링크"))

    def test_claude_session_flow(self):
        self.send(self.add(kind="claude_session", ref=LOCAL, name="대화"))
        d = self.tmp / ".claude" / "sessions"
        d.mkdir(parents=True)
        for status, prompted, want in (("idle", -60, "sent"), ("busy", 5, "working"), ("waiting", 5, "check"),
                                       ("busy", 5, "working"), ("idle", 5, "check")):
            (d / "1.json").write_text(json.dumps(
                {"hostSessionId": LOCAL, "status": status, "promptedAt": (time.time() + prompted) * 1000}), encoding="utf-8")
            self.assertEqual(self.job()["state"], want, status)

    def test_antigravity_flow_ignores_older_conversations(self):
        self.send(self.add(kind="antigravity", ref="proj-aaaa", name="가"))
        d = self.tmp / ".gemini" / "antigravity"
        d.mkdir(parents=True)
        con = sqlite3.connect(d / "conversation_summaries.db")
        self.addCleanup(con.close)
        con.execute("create table conversation_summaries(project_id, status, last_user_input_time, parent_conversation_id)")

        def put(status, offset):
            at = datetime.fromtimestamp(time.time() + offset, timezone.utc).strftime(STAMP) + ".5+00:00"
            con.execute("insert into conversation_summaries values('proj-aaaa',?,?,'')", (status, at))
            con.commit()

        put("CASCADE_RUN_STATUS_IDLE", -3600)
        self.assertEqual(self.job()["state"], "sent")
        put("CASCADE_RUN_STATUS_RUNNING", 5)
        self.assertEqual(self.job()["state"], "working")
        con.execute("update conversation_summaries set status='CASCADE_RUN_STATUS_IDLE'")
        con.commit()
        self.assertEqual(self.job()["state"], "check")

    def test_off_reads_nothing(self):
        self.send(self.add(kind="claude_session", ref=LOCAL, name="대화"))
        ai_work.set_options({"enabled": False})
        with mock.patch.object(ai_work, "_claude_sessions_raw", side_effect=AssertionError):
            ai_work.snapshot()


if __name__ == "__main__":
    unittest.main()
