# 폰 화면이 PC 화면과 어긋난 채 배포되지 않게 막는다.
from __future__ import annotations

import importlib.util
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
_spec = importlib.util.spec_from_file_location("phone_build", ROOT / "phone/build.py")
phone_build = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(phone_build)


class PhonePageTest(unittest.TestCase):
    def test_built_pages_are_current(self):
        page = phone_build.build()
        for out in phone_build.OUTPUTS:
            self.assertTrue(
                out.read_text(encoding="utf-8") == page,
                f"{out.name}이 옛 화면입니다. python phone/build.py를 실행해 주세요.",
            )

    def test_native_ops_exist_in_app(self):
        js = (ROOT / "phone/phone.js").read_text(encoding="utf-8")
        kt = (ROOT / "android/app/src/main/java/com/bcbriefing/android/web/WebShell.kt").read_text(encoding="utf-8")
        for op in set(re.findall(r'native\("(\w+)"', js)):
            self.assertIn(f'"{op}" ->', kt, f"앱에 없는 명령: {op}")


if __name__ == "__main__":
    unittest.main()
