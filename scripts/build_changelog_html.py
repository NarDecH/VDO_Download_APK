#!/usr/bin/env python3
"""Rebuild the release timeline in docs/changelog.html from docs/changelog.md.

docs/changelog.md is the source of truth. The hand-written timeline in
docs/changelog.html drifted (it stopped at v1.2.2 while the md went on to
v1.9.34), so the page is now generated between the two markers:

    <!-- timeline:start -->  ... generated ...  <!-- timeline:end -->

Everything outside the markers (head, nav, hero, footer, live banner script)
stays hand-written.

Usage:
    python scripts/build_changelog_html.py            # rewrite the page
    python scripts/build_changelog_html.py --check     # exit 1 if out of date
"""

from __future__ import annotations

import datetime
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MD = os.path.join(ROOT, "docs", "changelog.md")
HTML = os.path.join(ROOT, "docs", "changelog.html")

START = "<!-- timeline:start -->"
END = "<!-- timeline:end -->"

MONTHS = ["มกราคม", "กุมภาพันธ์", "มีนาคม", "เมษายน", "พฤษภาคม", "มิถุนายน",
          "กรกฎาคม", "สิงหาคม", "กันยายน", "ตุลาคม", "พฤศจิกายน", "ธันวาคม"]

ENGLISH = {
    "การเปลี่ยนแปลง": "Changes",
    "เพิ่มใหม่": "Added",
    "แก้ไข": "Fixed",
    "บำรุงรักษา": "Maintenance",
    "เปลี่ยน": "Changed",
    "ลบ": "Removed",
    "ความปลอดภัย": "Security",
    "เอกสาร": "Docs",
}

HEADER = re.compile(r"^## \[(?P<ver>[^\]]+)\]\s*—\s*(?P<date>\d{4}-\d{2}-\d{2})\s*$")


def thai_date(iso: str) -> str:
    d = datetime.date.fromisoformat(iso)
    return "%d %s %d" % (d.day, MONTHS[d.month - 1], d.year)


def inline(text: str) -> str:
    """Markdown inline bits used in the changelog: bold, code, links."""
    out = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    out = re.sub(r"`([^`]+)`", r"<code>\1</code>", out)
    out = re.sub(r"\*\*([^*]+)\*\*", r"<b>\1</b>", out)
    out = re.sub(r"\[([^\]]+)\]\((https?://[^)]+)\)", r'<a href="\2">\1</a>', out)
    return out


def parse(md: str) -> list[dict]:
    """Return [{ver, date, sections: [(heading, [items])]}] newest first."""
    entries: list[dict] = []
    section = None
    item = None
    for raw in md.splitlines():
        line = raw.rstrip()
        m = HEADER.match(line)
        if m:
            entries.append({"ver": m.group("ver"), "date": m.group("date"), "sections": []})
            section = None
            item = None
            continue
        if not entries:
            continue
        if line.startswith("### "):
            section = (line[4:].strip(), [])
            entries[-1]["sections"].append(section)
            item = None
            continue
        if section is None:
            continue
        stripped = line.strip()
        if stripped.startswith("- "):
            indent = len(line) - len(line.lstrip())
            item = [stripped[2:].strip(), indent]
            section[1].append(item)
        elif stripped and not stripped.startswith("#") and item is not None:
            item[0] = (item[0] + " " + stripped).strip()
    return entries


def render(entries: list[dict]) -> str:
    out: list[str] = []
    for idx, e in enumerate(entries):
        out.append('<div class="release">')
        out.append('  <div class="vhead">')
        out.append('    <span class="vtag">v%s</span>' % e["ver"])
        if idx == 0:
            out.append('    <span class="vtag-latest">LATEST</span>')
        out.append('    <span class="vdate">%s</span>' % thai_date(e["date"]))
        if idx == 0:
            out.append('    <span style="flex:1"></span>')
            out.append('    <a class="vtag" style="background:var(--grn);font-size:13px;'
                       'text-decoration:none" href="index.html">⬇ ดาวน์โหลด</a>')
        out.append('  </div>')
        for heading, items in e["sections"]:
            en = ENGLISH.get(heading)
            label = heading + (' <span class="en">%s</span>' % en if en else "")
            out.append('  <h3>%s</h3>' % label)
            out.append('  <ul>')
            nested = False
            for text, indent in items:
                if indent >= 2 and not nested:
                    out.append('    <ul>')
                    nested = True
                elif indent < 2 and nested:
                    out.append('    </ul>')
                    nested = False
                out.append('    <li>%s</li>' % inline(text))
            if nested:
                out.append('    </ul>')
            out.append('  </ul>')
        out.append('</div>')
    return "\n".join(out)


def main() -> int:
    check = "--check" in sys.argv[1:]
    with open(MD, "r", encoding="utf-8") as fh:
        entries = parse(fh.read())
    if not entries:
        print("FAIL  no release sections found in docs/changelog.md")
        return 1
    with open(HTML, "r", encoding="utf-8", newline="") as fh:
        page = fh.read()
    if START not in page or END not in page:
        print("FAIL  docs/changelog.html has no %s / %s markers" % (START, END))
        return 1
    head, rest = page.split(START, 1)
    _, tail = rest.split(END, 1)
    new_page = head + START + "\n" + render(entries) + "\n" + END + tail
    latest = entries[0]["ver"]
    new_page = re.sub(r"VDO Grabber v\d+\.\d+\.\d+", "VDO Grabber v" + latest, new_page)
    # v1.9.35: compare without line endings - a Windows checkout (autocrlf)
    # turns the committed LF file into CRLF and the check failed in CI while
    # the content was identical
    if new_page.replace("\r\n", "\n") == page.replace("\r\n", "\n"):
        print("up to date: %d releases, latest v%s" % (len(entries), latest))
        return 0
    if check:
        print("FAIL  docs/changelog.html is out of date - run scripts/build_changelog_html.py")
        return 1
    with open(HTML, "w", encoding="utf-8", newline="") as fh:
        fh.write(new_page)
    print("wrote docs/changelog.html: %d releases, latest v%s" % (len(entries), latest))
    return 0


if __name__ == "__main__":
    sys.exit(main())
