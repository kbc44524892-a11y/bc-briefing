"""PC 화면(src/briefing_ui.html)으로 폰 화면을 만든다. 화면을 고칠 때마다 실행: python phone/build.py

- docs/app/index.html : 폰 앱이 인터넷에서 불러오는 화면(올리면 재설치 없이 폰에 반영)
- android/app/src/main/assets/page.html : 앱에 넣어 두는 기본 화면(인터넷이 안 될 때)
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUTPUTS = (ROOT / "docs/app/index.html", ROOT / "android/app/src/main/assets/page.html")
# 이 화면을 쓰려면 필요한 앱 틀 번호. 앱에 새 기능(phone.js의 native 명령)이 필요해질 때만 올린다.
MIN_SHELL = 1


def build() -> str:
    read = lambda p: (ROOT / p).read_text(encoding="utf-8")
    html = read("src/briefing_ui.html")
    version = re.search(r'^APP_VERSION = "([\d.]+)"', read("src/config.py"), re.M).group(1)
    head = (
        '<meta name="bc-phone-page" content="%s">\n<meta name="bc-min-shell" content="%d">\n'
        '<meta name="robots" content="noindex">\n'
        '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; script-src \'unsafe-inline\'; '
        "style-src 'unsafe-inline'; img-src data: blob:; connect-src 'none'; form-action 'none'; base-uri 'none'\">\n"
        % (version, MIN_SHELL)
    )
    for mark, new in (
        ("<title>", head + "<title>"),
        ("</head>", "<style>\n%s</style>\n<script>\n%s</script>\n</head>" % (read("phone/phone.css"), read("phone/phone.js"))),
    ):
        if html.count(mark) != 1:
            raise SystemExit("PC 화면에서 %s 위치를 찾지 못했습니다." % mark)
        html = html.replace(mark, new)
    return html


if __name__ == "__main__":
    page = build()
    for out in OUTPUTS:
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(page.encode("utf-8"))
    sys.stdout.reconfigure(encoding="utf-8")
    print("폰 화면을 만들었습니다. %d글자" % len(page))
