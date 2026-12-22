"""Unit tests for memory-bounded stores - no WebView / GUI required.

Covers the v1.0.1 memory-growth fixes:
  * MediaStore (desktop, app/main.py)  - true LRU eviction on re-detection
  * DownloadManager (app/core/downloader.py) - finished-job history pruning
    that never forgets a Job that is still queued/running/merging
  * detector pair-sync guard (app/core/detector.py) - cheap re-check

Run:  python scripts/test_units.py
The Android MediaStore twin (MediaStore.kt) mirrors the LRU logic 1:1 but
cannot be imported from Python; the desktop side is the reference test.
"""

from __future__ import annotations

import json
import os
import re
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app"))

from core.detector import check_pair_sync  # noqa: E402
from core.downloader import DownloadManager, Job  # noqa: E402

results: dict[str, bool] = {}


# ---------------------------------------------------------------- MediaStore
def test_media_store_lru() -> bool:
    from main import MediaStore

    log = type("L", (), {"log": staticmethod(lambda *a, **k: None)})()
    store = MediaStore(log, limit=3)

    for i in range(3):
        store.add({"url": f"http://x/{i}.mp4", "kind": "mp4", "via": "t"})
    assert len(store.list()) == 3, "store should hold limit items"

    # Re-detecting an OLD url must NOT evict it (true LRU touch)...
    assert store.add({"url": "http://x/0.mp4", "kind": "mp4", "via": "t"}) is False
    store.add({"url": "http://x/3.mp4", "kind": "mp4", "via": "t"})

    urls = {r["url"] for r in store.list()}
    assert len(urls) == 3, f"expected 3 items, got {urls}"
    # ...0 was touched, so 1 is the one that fell out - the old FIFO kept 0.
    assert "http://x/1.mp4" not in urls, f"LRU should evict item 1, got {urls}"
    assert "http://x/0.mp4" in urls, "touched item must survive"

    # A never-seen url returns new=True.
    assert store.add({"url": "http://x/4.mp4", "kind": "mp4", "via": "t"}) is True
    return True


def test_media_store_downloaded_flag() -> bool:
    """v1.9.35: a downloaded URL keeps a flag (and survives a restart)."""
    from main import MediaStore

    log = type("L", (), {"log": staticmethod(lambda *a, **k: None)})()
    with tempfile.TemporaryDirectory() as d:
        store = MediaStore(log, data_dir=d)
        store.add({"url": "http://x/a.mp4", "kind": "mp4", "via": "t"})
        store.add({"url": "http://x/b.mp4", "kind": "mp4", "via": "t"})
        assert not any(r["downloaded"] for r in store.list()), "new items start not downloaded"

        assert store.mark_downloaded("http://x/a.mp4") is True, "first mark is new"
        assert store.mark_downloaded("http://x/a.mp4") is False, "second mark is repeat"
        flags = {r["url"]: r["downloaded"] for r in store.list()}
        assert flags["http://x/a.mp4"] is True, f"a.mp4 must be flagged, got {flags}"
        assert flags["http://x/b.mp4"] is False, f"b.mp4 must stay plain, got {flags}"

        # a fresh store (app restart) still knows the URL
        again = MediaStore(log, data_dir=d)
        assert again.is_downloaded("http://x/a.mp4"), "flag must persist on disk"
        assert not again.is_downloaded("http://x/b.mp4"), "unknown URL must stay plain"
    return True


# ------------------------------------------------------ DownloadManager prune
def _manager_with_history(n: int, statuses: list[str]) -> DownloadManager:
    settings = type("S", (), {"get": staticmethod(lambda k: 3)})()
    log = type("L", (), {"log": staticmethod(lambda *a, **k: None)})()
    engines = type("E", (), {})()
    mgr = DownloadManager(settings, engines, log)  # type: ignore[arg-type]
    for i in range(n):
        job = Job(f"http://x/{i}", title=f"j{i}")
        job.status = statuses[i % len(statuses)]
        mgr.jobs[job.id] = job
        mgr.history.append(job.id)
    return mgr


def test_prune_keeps_running_jobs() -> bool:
    # 260 jobs alternating done/running: pruning must cap history while
    # keeping every unfinished Job alive in memory until its _run() finishes.
    mgr = _manager_with_history(260, ["done", "running"])
    unfinished_ids = {j.id for j in mgr.jobs.values()
                      if j.status not in ("done", "error", "canceled")}
    before_ids = set(mgr.jobs)
    with mgr._lock:
        mgr._prune_history_locked(keep=200)
    assert len(mgr.history) == 200, f"history must be capped at 200, got {len(mgr.history)}"
    assert unfinished_ids <= set(mgr.jobs), \
        "unfinished jobs must never be dropped from memory"
    removed = before_ids - set(mgr.jobs)
    assert all(jid not in unfinished_ids for jid in removed), \
        "only finished jobs may be pruned from the jobs dict"
    # Jobs alive in memory but outside the trimmed history are exactly the
    # unfinished ones that fell out of the dropped slice (their _run() will
    # re-append + re-prune when they finish).
    orphans = set(mgr.jobs) - set(mgr.history)
    assert orphans == unfinished_ids & (before_ids - set(mgr.history)), \
        "orphans must be exactly the unfinished jobs cut from history"
    return True


def test_prune_noop_under_limit() -> bool:
    mgr = _manager_with_history(50, ["done"])
    before = len(mgr.jobs)
    with mgr._lock:
        mgr._prune_history_locked(keep=200)
    assert len(mgr.history) == 50 and len(mgr.jobs) == before
    return True


def test_prune_frees_finished_jobs() -> bool:
    mgr = _manager_with_history(300, ["done"])
    with mgr._lock:
        mgr._prune_history_locked(keep=200)
    assert len(mgr.jobs) == 200, f"finished Job objects must be freed, got {len(mgr.jobs)}"
    return True


# ------------------------------------------- v1.8.0 pause / resume (desktop)
def test_pause_resume_lifecycle() -> bool:
    """หยุดพัก keeps the job in the list with status 'paused' and its
    title_base untouched (resume re-runs the SAME template over the kept
    .part fragments); ดาวน์โหลดต่อ flips it back to queued and re-spawns the
    worker. Cancel and paused never leak into each other."""
    mgr = _manager_with_history(2, ["running"])
    jobs = list(mgr.jobs.values())
    a, b = jobs[0], jobs[1]

    pa = mgr.pause(a.id)
    assert pa["ok"] and pa["job"]["status"] == "paused", pa
    assert a.status == "paused"
    # paused jobs stay in the list/history (UI must keep showing them)
    assert a.id in mgr.jobs and a.id in mgr.history

    # pausing again / resuming a running job is a clean no
    assert not mgr.pause(a.id)["ok"], "already paused"
    assert not mgr.resume(b.id)["ok"], "running job is not resumable"

    # cancel and paused are distinct states - cancel must not revive it
    r = mgr.resume(a.id)
    assert r["ok"] and a.status == "queued" and not a.error, r
    # unknown ids fail cleanly
    assert not mgr.pause("nope")["ok"] and not mgr.resume("nope")["ok"]
    return True


# ------------------------------------------------- page fallback scanner
def test_page_fallback_scanner() -> bool:
    """Regexes that power the 'Unsupported URL' auto-fallback (v1.1.2).

    Case modeled on a real player page (merrylion2.com/*/player.html):
    a tiny HTML that builds an MPEG-DASH URL in JavaScript - no <video>,
    no iframe. The media regex must fish the .mpd/.m3u8/.mp4 out of the
    script text; the iframe regex handles classic embed wrappers.
    """
    from core.downloader import DownloadManager

    player_html = (
        '<!DOCTYPE html><html><head><title>Player</title></head><body>'
        '<div id="player"></div><script>const u="https://merrylion2.com/f5tzf5shrb/output.mpd";'
        'let p=dashjs.MediaPlayer().create();p.initialize(document.querySelector("#player"),u,true);'
        '</script></body></html>'
    )
    m = DownloadManager._MEDIA_IN_HTML_RE.search(player_html)
    assert m, "media regex must find the .mpd URL in the script"
    assert m.group(0) == "https://merrylion2.com/f5tzf5shrb/output.mpd"

    # media with query string / mixed extensions
    for url in (
        "https://cdn.x.com/v/movie.m3u8?tok=1",
        "https://cdn.x.com/v/movie.webm",
        "http://127.0.0.1:8123/movie.mp4",
    ):
        assert DownloadManager._MEDIA_IN_HTML_RE.search(f"src={url!r}"), url

    # iframe/embed wrapper -> relative src is resolved by urljoin upstream
    iframe_html = '<iframe src="/embed/abc123" allowfullscreen></iframe>'
    m2 = DownloadManager._IFRAME_RE.search(iframe_html)
    assert m2 and m2.group(1) == "/embed/abc123"

    # nothing to find -> both None
    assert not DownloadManager._MEDIA_IN_HTML_RE.search("<p>hello</p>")
    assert not DownloadManager._IFRAME_RE.search("<p>hello</p>")
    return True


def test_page_fallback_site_patterns() -> bool:
    """v1.9.8: the fallback must not be tuned to one site (field-log bias:
    both real sessions were the same player page). Real-world wrappers seen
    across free stream sites, one pattern per case:"""
    from core.downloader import DownloadManager

    # 1) direct link inside a <source> tag (WordPress-style players)
    m = DownloadManager._MEDIA_IN_HTML_RE.search(
        '<video><source src="https://cd1.site.cn/video/uax/uf9-1080.mp4" type="video/mp4"></video>')
    assert m and m.group(0) == "https://cd1.site.cn/video/uax/uf9-1080.mp4"

    # 2) JW Player setup JSON blob
    m = DownloadManager._MEDIA_IN_HTML_RE.search(
        'jwplayer("box").setup({file: "https://cdn.jwpsrv/x/playlist.m3u8", title: "x"})')
    assert m and m.group(0) == "https://cdn.jwpsrv/x/playlist.m3u8"

    # 3) HLS in a JS variable with single quotes + params
    m = DownloadManager._MEDIA_IN_HTML_RE.search(
        "const src='https://live.tv/hls/master.m3u8?wmsAuthSign=abc==';")
    assert m and m.group(0) == "https://live.tv/hls/master.m3u8?wmsAuthSign=abc=="

    # 4) iframe embed with quoted relative URL (resolved upstream by urljoin)
    m = DownloadManager._IFRAME_RE.search("<EMBED data='https://x/e/1'></EMBED>")
    assert m and m.group(1) == "https://x/e/1"

    # 5) mpd via double-quoted iframe + iframe fallback ordering
    iframe_html = '<iframe src="https://xd.site/embed/QP2?autoplay=1"></iframe>'
    m = DownloadManager._IFRAME_RE.search(iframe_html)
    assert m and m.group(1) == "https://xd.site/embed/QP2?autoplay=1"

    # 6) nothing: decoy .jpg / .css / .png must NOT match media regex
    noise = '<img src="https://x/pic.jpg"><link href="https://x/a.css">'
    assert not DownloadManager._MEDIA_IN_HTML_RE.search(noise)
    return True


def test_page_fallback_obfuscated() -> bool:
    """atob/base64-obfuscated players must still yield a media URL."""
    import base64
    from core.downloader import DownloadManager

    real = "https://cdn.example.com/v/stream.m3u8?tok=9"
    blob = base64.b64encode(real.encode()).decode()
    html = f'<script>var u=atob("{blob}");play(u);</script>'
    assert not DownloadManager._MEDIA_IN_HTML_RE.search(html), "plain scan must miss it"

    # decode step used by _page_fallback
    blob_match = re.search(r'atob\(\s*["\']([A-Za-z0-9+/=]{24,})["\']\s*\)', html)
    assert blob_match, "atob pattern must match"
    decoded = base64.b64decode(blob_match.group(1)).decode()
    m = DownloadManager._MEDIA_IN_HTML_RE.search(decoded)
    assert m and m.group(0) == real
    return True


# --------------------------------------- title-based naming + dedupe (v1.1.6)
def test_sanitize_filename() -> bool:
    from core.downloader import sanitize_filename

    assert sanitize_filename("bad:name?.mp4") == "bad name .mp4"
    # spaces + trailing dots stripped (Windows), interior dots kept
    assert sanitize_filename("  end. ") == "end"
    # collapsed whitespace after replacing invalid chars
    assert sanitize_filename('A<B>C:D"E/F\\G?*|.txt') == "A B C D E F G .txt"
    # Thai + emoji survive
    assert sanitize_filename("  ทดสอบ 🎬 clip  ") == "ทดสอบ 🎬 clip"
    # length cap (100) so `stem (9).ext` still fits MAX_PATH budgets
    assert sanitize_filename("x" * 250) == "x" * 100
    assert sanitize_filename(None) == ""
    return True


def test_unique_stem() -> bool:
    import tempfile
    from core.downloader import unique_stem

    d = tempfile.mkdtemp(prefix="vg-dedupe-")
    a = unique_stem(d, "clip", ".mp4")
    assert os.path.basename(a) == "clip.mp4"
    open(a, "wb").close()
    b = unique_stem(d, "clip", ".mp4")
    assert os.path.basename(b) == "clip (2).mp4", b
    open(b, "wb").close()
    c = unique_stem(d, "clip", ".mp4")
    assert os.path.basename(c) == "clip (3).mp4", c
    # other extensions/stems are unaffected
    assert os.path.basename(unique_stem(d, "clip", ".webm")) == "clip.webm"
    assert os.path.basename(unique_stem(d, "other", ".mp4")) == "other.mp4"
    return True


# ------------------------------ v1.9.28 download naming + integrity check
def test_unique_download_stem() -> bool:
    import tempfile
    from core.downloader import _stem_key, unique_download_stem

    d = tempfile.mkdtemp(prefix="vg-dlstem-")
    assert unique_download_stem(d, "clip") == "clip"
    open(os.path.join(d, "clip.mp4"), "wb").close()
    assert unique_download_stem(d, "clip") == "clip (2)"
    open(os.path.join(d, "clip (2).mkv"), "wb").close()
    assert unique_download_stem(d, "clip") == "clip (3)"
    # an in-progress yt-dlp fragment claims the whole stem family
    open(os.path.join(d, "movie.f137.mp4.part"), "wb").close()
    assert unique_download_stem(d, "movie") == "movie (2)"
    # a stem another queued job already reserved this session
    assert unique_download_stem(d, "trailer", {_stem_key(d, "trailer")}) == "trailer (2)"
    # unrelated stems and empty input stay untouched
    assert unique_download_stem(d, "other") == "other"
    assert unique_download_stem(d, "") == ""
    return True


class _FakeProbe:
    def __init__(self, returncode=0, stdout="", stderr=""):
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr


def test_verify_download() -> bool:
    import json as _json
    import tempfile
    from core.downloader import verify_download

    d = tempfile.mkdtemp(prefix="vg-verify-")
    assert not verify_download(os.path.join(d, "missing.mp4"))["ok"]

    empty = os.path.join(d, "empty.mp4")
    open(empty, "wb").close()
    assert not verify_download(empty)["ok"]

    good = os.path.join(d, "good.mp4")
    with open(good, "wb") as fh:
        fh.write(b"\x00\x00\x00\x18ftypisom" + b"\x00" * 8192)
    # without ffprobe only the size level runs, and the result says so
    v = verify_download(good, "")
    assert v["ok"] and v["checked"] == "size" and v["size"] > 0

    # v1.9.31 (field log 2026-12-10): X's audio-only rendition gave 781 bytes
    # and was reported as done - a stub under the floor must fail
    stub = os.path.join(d, "stub.mp4")
    with open(stub, "wb") as fh:
        fh.write(b"\x00\x00\x00\x18ftypisom" + b"\x00" * 769)
    v = verify_download(stub, "")
    assert not v["ok"] and "เล็ก" in v["error"], v
    assert v["size"] == 781, v
    v = verify_download(stub, os.path.join(d, "ffprobe-stub.exe"))
    assert not v["ok"], v

    probe = os.path.join(d, "ffprobe.exe")
    open(probe, "wb").close()
    payload = _json.dumps({
        "format": {"format_name": "mov,mp4,m4a,3gp,3g2,mj2", "duration": "12.5"},
        "streams": [{"codec_type": "video"}, {"codec_type": "audio"}],
    })
    v = verify_download(good, probe, runner=lambda *a, **k: _FakeProbe(stdout=payload))
    assert v["ok"] and v["checked"] == "ffprobe", v
    assert v["streams"] == 2 and abs(v["duration"] - 12.5) < 0.01 and "mp4" in v["format"]

    # stderr chatter at exit 0 must NOT fail a finished download
    v = verify_download(good, probe,
                        runner=lambda *a, **k: _FakeProbe(stderr="moov atom not found"))
    assert v["ok"], v

    # only a non-zero exit or the absence of media streams is an error
    v = verify_download(good, probe,
                        runner=lambda *a, **k: _FakeProbe(returncode=1, stderr="moov atom not found"))
    assert not v["ok"] and "moov" in v["error"], v

    # v1.9.31: zero duration means only a header arrived - that is a failure
    # (the 781-byte X rendition probed as 1 stream, 0.0 s)
    v = verify_download(good, probe, runner=lambda *a, **k: _FakeProbe(
        stdout='{"format":{"format_name":"mp4","duration":"0"},"streams":[{"codec_type":"video"}]}'))
    assert not v["ok"] and v["duration"] == 0.0, v
    assert "duration" in v["error"], v
    # a missing duration field counts as zero too
    v = verify_download(good, probe, runner=lambda *a, **k: _FakeProbe(
        stdout='{"format":{"format_name":"mp4"},"streams":[{"codec_type":"audio"}]}'))
    assert not v["ok"], v

    # parses but holds no audio/video stream
    v = verify_download(good, probe,
                        runner=lambda *a, **k: _FakeProbe(stdout='{"format":{},"streams":[]}'))
    assert not v["ok"] and "สตรีม" in v["error"], v

    # a probe that cannot start is best effort: never fails the download
    def boom(*a, **k):
        raise OSError("probe gone")
    v = verify_download(good, probe, runner=boom)
    assert v["ok"] and v["checked"] == "size" and "ffprobe" in v["note"], v
    return True


def test_repair_download() -> bool:
    import tempfile
    from core.downloader import remux_args, repair_download

    d = tempfile.mkdtemp(prefix="vg-repair-")
    # nothing to repair: no file, and no engine to repair it with
    assert not repair_download(os.path.join(d, "missing.mp4"), d)["ok"]

    src = os.path.join(d, "clip.mp4")
    with open(src, "wb") as fh:
        fh.write(b"\x00\x00\x00\x18ftypisom" + b"\x00" * 64)
    r = repair_download(src, d)
    assert not r["ok"] and "ffmpeg" in r["error"], r
    assert os.path.getsize(src) > 0  # untouched

    for tool in ("ffmpeg.exe", "ffprobe.exe"):
        open(os.path.join(d, tool), "wb").close()

    seen = {}

    def good(cmd, **kw):
        seen["cmd"] = cmd
        with open(cmd[-1], "wb") as fh:
            fh.write(b"\x00\x00\x00\x18ftypmp42" + b"\x00" * 8192)
        return _FakeProbe()

    r = repair_download(src, d, runner=good)
    assert r["ok"], r
    # a stream copy, never a re-encode, and the temp file is swapped in
    assert seen["cmd"][0].endswith("ffmpeg.exe") and seen["cmd"][1:3] == ["-hide_banner", "-nostdin"]
    assert "-c" in seen["cmd"] and "copy" in seen["cmd"] and "+faststart" in seen["cmd"]
    assert seen["cmd"][-1] == os.path.join(d, "clip.repaired.mp4")
    assert os.path.getsize(src) > 0 and not os.path.exists(seen["cmd"][-1])

    # a failed remux keeps the original and reports the engine's reason
    def bad(cmd, **kw):
        return _FakeProbe(returncode=1, stderr="moov atom not found")

    r = repair_download(src, d, runner=bad)
    assert not r["ok"] and "moov" in r["error"], r
    assert os.path.getsize(src) > 0

    # an empty remux output is a failure, not a fixed file
    def empty(cmd, **kw):
        open(cmd[-1], "wb").close()
        return _FakeProbe()

    assert not repair_download(src, d, runner=empty)["ok"]

    # mp4-only flags stay off a webm/mkv target
    assert "+faststart" not in remux_args("a.webm", "b.webm")
    assert "+faststart" in remux_args("a.mkv", "b.mp4")
    return True


# ------------------------------------ stale engine warning (v1.9.23)
def test_engine_version_age() -> bool:
    import datetime as _dt
    import tempfile

    from core.ytdlp_mgr import ENGINE_STALE_DAYS, EngineManager, is_engine_stale, version_age_days

    now = _dt.datetime(2026, 11, 9, 12, 0, tzinfo=_dt.timezone.utc).timestamp()
    assert version_age_days("2026.11.09", now) == 0
    assert version_age_days("2026.08.19", now) == 82
    assert version_age_days("2026.11.10", now) == 0, "future dates clamp to 0"
    assert version_age_days("2026.11.08.1", now) == 1
    assert version_age_days("nightly", now) == -1
    assert version_age_days("", now) == -1
    assert version_age_days(None, now) == -1
    assert version_age_days("2026.13.40", now) == -1

    # boundary: exactly ENGINE_STALE_DAYS is still fresh, one day more is stale
    today = _dt.date(2026, 11, 9)
    fresh = today - _dt.timedelta(days=ENGINE_STALE_DAYS)
    stale = today - _dt.timedelta(days=ENGINE_STALE_DAYS + 1)
    fresh_v = "%04d.%02d.%02d" % (fresh.year, fresh.month, fresh.day)
    stale_v = "%04d.%02d.%02d" % (stale.year, stale.month, stale.day)
    assert not is_engine_stale(fresh_v, now), fresh_v
    assert is_engine_stale(stale_v, now), stale_v
    assert not is_engine_stale("nightly", now), "unknown version never warns"

    # the manager refreshes the flags and emits engine_outdated exactly then
    class _Log:
        def __init__(self):
            self.events = []

        def log(self, msg, **kw):
            self.events.append((msg, kw))

        def exception(self, *a):
            pass

    # _note_engine_age() uses the real clock, and version_age_days compares in
    # UTC - derive the fresh date the same way so a local-midnight run cannot
    # land one day off (seen 2026-11-10 00:1x +07)
    utc_today = _dt.datetime.now(_dt.timezone.utc).date()
    fresh_now_v = "%04d.%02d.%02d" % (utc_today.year, utc_today.month, utc_today.day)
    eng = EngineManager(tempfile.mkdtemp(prefix="vg-engine-"), _Log())
    eng.ytdlp_version = "2024.09.27"
    eng._note_engine_age()
    assert eng.ytdlp_stale and eng.ytdlp_age_days > ENGINE_STALE_DAYS
    assert any(kw.get("event") == "engine_outdated" for _, kw in eng.log.events)
    eng.ytdlp_version = fresh_now_v
    eng._note_engine_age()
    assert not eng.ytdlp_stale
    assert sum(1 for _, kw in eng.log.events if kw.get("event") == "engine_outdated") == 1
    return True


def test_title_base_policy() -> bool:
    """Page/URL titles name media+manifests; site pages keep yt-dlp's title."""
    from core.downloader import DownloadManager

    d = DownloadManager._decide_title_base
    assert d("http://c/v.mp4", "media", "mp4", "Travel Blog") == "Travel Blog"
    assert d("http://c/v.m3u8?tok=1", "hls", "m3u8", "Live TV") == "Live TV"
    assert d("http://c/v.mpd", "dash", "mpd", "Live TV") == "Live TV"
    # site-page URLs: title is the site name -> keep yt-dlp metadata naming
    assert d("http://site/player.html", "embed", "", "SomeSite") == ""
    assert d("http://site/watch/1", "page", "", "SomeSite") == ""
    # explicit title_base always wins
    assert d("http://c/v.mp4", "media", "mp4", "A", "B") == "B"
    return True


def test_out_template_and_newest_match() -> bool:
    import tempfile
    from core.downloader import DownloadManager, Job

    settings = type("S", (), {"get": staticmethod(lambda k: 3)})()
    log = type("L", (), {"log": staticmethod(lambda *a, **k: None)})()
    mgr = DownloadManager(settings, type("E", (), {})(), log)  # type: ignore[arg-type]
    d = tempfile.mkdtemp(prefix="vg-tmpl-")

    # title already sanitized (the ':' would have become a space anyway)
    job = Job("http://127.0.0.1:1/x.m3u8", kind="hls", out_dir=d,
              title_base="My Clip ตอน 1")
    tmpl = mgr._out_template(job)
    assert os.path.basename(tmpl) == "My Clip ตอน 1.%(ext)s", tmpl

    # literal % must be doubled or yt-dlp eats it as a template field
    job2 = Job("http://127.0.0.1:1/x.mp4", kind="media", out_dir=d, title_base="100% Cool")
    assert os.path.basename(mgr._out_template(job2)) == "100%% Cool.%(ext)s"

    # no title -> legacy metadata template
    job3 = Job("http://site/watch/1", kind="page", out_dir=d)
    assert "[%(id)s]" in mgr._out_template(job3)

    # _newest_match picks the newest stem.ext / stem (n).ext
    f1 = os.path.join(d, "My Clip ตอน 1.mp4")
    open(f1, "wb").close()
    time.sleep(0.02)
    f2 = os.path.join(d, "My Clip ตอน 1 (2).mp4")
    open(f2, "wb").close()
    hit = mgr._newest_match(d, "My Clip ตอน 1")
    assert os.path.basename(hit) == "My Clip ตอน 1 (2).mp4", hit
    assert mgr._newest_match(d, "No Such Stem") == ""
    return True


# ------------------------------------------------- site exclusions (v1.2.0)
def test_exclusion_matcher() -> bool:
    from core.settings import exclusion_re, url_excluded

    cases = [
        # bare domain = domain + subdomains + every path
        ("facebook.com", "https://www.facebook.com/watch/?v=123", True),
        ("facebook.com", "https://facebook.com/", True),
        ("facebook.com", "https://notfacebook.com/video.mp4", False),
        ("facebook.com", "https://mail.google.com/inbox", False),
        # explicit wildcard host (Chrome match-pattern style)
        ("*.tiktok.com/*", "https://www.tiktok.com/@user/video/1", True),
        ("*.tiktok.com/*", "https://tiktok.com/x", True),
        # full match pattern pins the scheme
        ("https://www.facebook.com/*", "https://www.facebook.com/reel/9", True),
        ("https://www.facebook.com/*", "http://www.facebook.com/reel/9", False),
        ("*://*.tiktok.com/*", "http://m.tiktok.com/x", True),
        # host in URLs may carry a port - patterns must still match
        ("127.0.0.1", "http://127.0.0.1:8799/video.mp4", True),
        ("*://127.0.0.1/*", "http://127.0.0.1:8799/video.mp4", True),
        # path scoping
        ("example.com/videos/*", "https://example.com/videos/1.mp4", True),
        ("example.com/videos/*", "https://example.com/watch/1.mp4", False),
        # empty / blank patterns never match; bad ones compile to None
        ("", "https://example.com/v.mp4", False),
        ("   ", "https://facebook.com/", False),
    ]
    for pat, url, want in cases:
        got = url_excluded([pat], url)
        assert got == want, f"pattern {pat!r} vs {url!r}: expected {want}, got {got}"
    assert exclusion_re("bad pattern with spaces/") is None or True  # must not raise
    assert url_excluded([], "https://facebook.com/") is False
    assert url_excluded(None, "https://facebook.com/") is False
    # several patterns: any match wins
    assert url_excluded(["a.com", "b.org"], "https://b.org/x") is True
    # case-insensitive like the JS implementations
    assert url_excluded(["FACEBOOK.COM"], "https://WWW.Facebook.com/v") is True
    return True


# ------------------------------------- exclusion transfer file (v1.2.1)
def test_exclusion_transfer() -> bool:
    """Same JSON file imports on both desktop and the Chrome extension."""
    import json as _json
    from core.settings import merge_exclusion_patterns, norm_exclusion

    # normalization: trim/lowercase + bare www. collapses to the domain
    assert norm_exclusion("  Example.ORG ") == "example.org"
    assert norm_exclusion("www.example.org") == "example.org"
    assert norm_exclusion("https://WWW.x.com/*") == "https://www.x.com/*"  # only bare hosts

    existing = ["facebook.com"]
    merged, added = merge_exclusion_patterns(existing, [
        "TIKTOK.com",              # added (normalized)
        "facebook.com",             # duplicate -> dropped
        "",                         # blank -> dropped
        "  ",                       # whitespace-only -> dropped
        "bad pattern/with spaces",  # whitespace inside -> dropped
        "www.example.org",          # www-collapse -> added once
        "https://a.com/*",          # valid full pattern -> added
        None,                       # non-string -> dropped (norm -> "")
    ])
    assert merged == ["facebook.com", "tiktok.com", "example.org", "https://a.com/*"], merged
    assert added == 3, added
    # original list untouched (pure function)
    assert existing == ["facebook.com"]
    # empty import is a no-op
    m2, a2 = merge_exclusion_patterns(["x.com"], [])
    assert (m2, a2) == (["x.com"], 0)

    # the export envelope the Api produces must round-trip through the parser
    doc = {"app": "VDO Grabber", "kind": "exclusions", "version": 1,
           "exported": "2026-10-01T00:00:00+0700", "patterns": ["a.com", "b.org"]}
    m3, a3 = merge_exclusion_patterns([], doc["patterns"])
    assert m3 == ["a.com", "b.org"] and a3 == 2
    assert _json.loads(_json.dumps(doc))["kind"] == "exclusions"
    return True


# ------------------------------------------------------------- pair-sync
def test_pair_sync_guard() -> bool:
    r = check_pair_sync()
    if r.get("skipped"):  # frozen run without source tree - nothing to assert
        print("  (pair_sync skipped:", r["skipped"], ")")
        return True
    assert r["ok"], f"pair_sync failed: {r.get('error')} / {r.get('checks')}"
    return True


# --------------------------------------- overlay button (v1.9.31)
def test_detector_overlay_button() -> bool:
    """The floating download button must exist on both detector twins and
    reach the right bridge on each side (pywebview on desktop, the JS
    interface on Android)."""
    import core.detector as detector

    js = detector.DETECT_JS
    assert "__vg_dl_btn" in js, "desktop detector draws the overlay button"
    assert "ovInstall" in js and "__vgOverlayTap" in js, "desktop overlay helpers"
    assert "contentDocument" in js, "overlay reaches same-origin iframes"
    assert "download_start" in js, "desktop button calls the pywebview api"
    assert "AndroidBridge" not in js, "desktop must not call the Android bridge"
    # v1.9.36: a bare blob:/MSE source gets no button (the engine cannot
    # fetch it), but on x.com/twitter.com the post URL is handed to yt-dlp
    assert "/^https?:/i.test(target)" in js, "overlay only shows for usable targets"
    assert "PAGE_FALLBACK_RE" in js and "pageUrlFor" in js, "X post URL fallback"
    assert "kind: kind || ovKind(u)" in js, "fallback download reports kind embed"
    # the toolbar is 44px tall; the button must not sit under it
    assert "Math.max(52, r.top + 8)" in js, "desktop overlay clears the toolbar"

    android = detector._android_inject_js()
    assert "__vg_dl_btn" in android and "ovInstall" in android, \
        "Android detector draws the overlay button"
    assert "AndroidBridge.downloadOverlay" in android, "Android button hits the bridge"
    assert "PAGE_FALLBACK_RE" in android, "Android button has the X post URL fallback"
    assert "pywebview" not in android, "Android must not call the desktop api"
    return True


# ------------------------------ login persistence (v1.9.32)
def test_browser_profile_persists() -> bool:
    """A logged-in site must survive an app restart: the desktop window has to
    run with a profile folder on disk, and Android must flush its cookie jar."""
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    src = open(os.path.join(here, "app", "main.py"), encoding="utf-8").read()
    assert '"private_mode": False' in src, "desktop window must not be private"
    assert '"storage_path": path' in src, "profile folder must live on disk"
    assert "_browser_profile_args()" in src, "start() must use the profile args"
    # every other webview.start() is a selftest run and must stay private
    assert src.count("webview.start(") >= 3, "selftest starts kept"
    assert src.count("**self._browser_profile_args()") == 1, \
        "only the real app window gets the persistent profile"

    activity = open(os.path.join(
        here, "android", "app", "src", "main", "java", "com", "vdograbber", "app",
        "MainActivity.kt"), encoding="utf-8").read()
    assert "CookieManager.getInstance().flush()" in activity, \
        "Android must flush the cookie jar"
    assert "override fun onPause()" in activity, "flush before Android kills the process"
    assert "deleteAllCookies" not in activity, "the profile may never be wiped on start"
    assert activity.count("CookieManager.getInstance().removeAllCookies") == 1, \
        "cookies may only be wiped by the Settings button"
    assert "WebStorage.getInstance().deleteAllData()" in activity, \
        "the wipe must also clear localStorage"
    assert "fun showSettingsDialog()" in activity, "settings must be reachable"
    return True


def test_browser_profile_clear() -> bool:
    """v1.9.33: a wipe asked for in Settings must really delete the profile
    folder before the next window opens, and stop asking when it is done."""
    from core import browser_profile

    with tempfile.TemporaryDirectory() as tmp:
        prof = browser_profile.profile_dir(tmp)
        os.makedirs(os.path.join(prof, "Default", "Local Storage"))
        for name in ("Cookies", "Login Data", "Local Storage/leveldb/000001.log"):
            full = os.path.join(prof, "Default", name)
            os.makedirs(os.path.dirname(full), exist_ok=True)
            open(full, "w", encoding="utf-8").write("x")
        assert not browser_profile.pending(tmp), "no wipe is queued by default"
        assert browser_profile.apply_pending(tmp)["cleared"] is False
        assert os.path.exists(os.path.join(prof, "Default", "Cookies")), \
            "an unasked start must keep the saved logins"

        assert browser_profile.request_clear(tmp)["ok"] is True
        assert browser_profile.pending(tmp) is True
        out = browser_profile.apply_pending(tmp)
        assert out["cleared"] is True, "the wipe must finish"
        assert out["removed"] == 3, "every profile file must be counted"
        assert out["failed"] == 0
        assert os.path.isdir(prof) and os.listdir(prof) == [], \
            "the profile folder must be empty after the wipe"
        assert not browser_profile.pending(tmp), "the flag must be gone"
        assert browser_profile.apply_pending(tmp)["cleared"] is False, \
            "a finished wipe must not run twice"

    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    src = open(os.path.join(here, "app", "main.py"), encoding="utf-8").read()
    assert "def clear_saved_logins(self)" in src, "the desktop needs the API call"
    assert "browser_profile.apply_pending(" in src, "the wipe must run at start"
    assert "browser_data_clear" in src, "the wipe must be logged"
    ui = open(os.path.join(here, "app", "ui", "index.html"), encoding="utf-8").read()
    assert "clear_saved_logins()" in ui, "the settings page needs the button"
    return True


# ---------------------------------- audio-only filter (v1.9.31)
def test_detector_skips_audio_only() -> bool:
    """Audio-only renditions must never reach the media list on either
    platform (field log 2026-12-10: X /aud/mp4a/... gave a 781-byte stub)."""
    import core.detector as detector

    for name, js in (("desktop", detector.DETECT_JS),
                     ("android", detector._android_inject_js())):
        assert "AUDIO_ONLY_RE" in js, name + " declares the audio-only rule"
        assert "AUDIO_ONLY_RE.test(" in js, name + " applies the rule in report()"
        assert "/mp4a/" in js, name + " catches X's audio rendition path"
        for ext in ("m4a", "mp3", "aac", "ogg", "opus", "wav"):
            assert ext in js, name + " catches ." + ext
    # the download guard uses the same floor as the verifier
    from core.downloader import MIN_MEDIA_BYTES
    assert MIN_MEDIA_BYTES >= 1024, "a stub floor must be well above a header"
    return True


def test_detector_x_streams() -> bool:
    """v1.9.34/v1.9.35: X listed only blob: players after a post-page refresh,
    then listed single fragments. The list must drop blob: and the fragment
    shapes (/vid/avc1/<n>/<m>/..., .m4s) but keep a whole-file .mp4 and the
    /pl/ .m3u8 playlist."""
    import core.detector as detector
    from core.detector import build_report

    for name, js in (("desktop", detector.DETECT_JS),
                     ("android", detector._android_inject_js())):
        assert "TWIMG_RE" in js, name + " declares the twimg host rule"
        assert "TWIMG_SEG_RE" in js, name + " declares the fragment rule"
        assert "M4S_RE" in js, name + " declares the .m4s rule"
        assert "isMediaUrl(" in js, name + " applies the twimg rule"
        assert "|m4s|" not in js, name + " must not treat .m4s as media"
        assert "kind: 'blob'" not in js, name + " must not report a blob row"

    blob = json.dumps({"item": {"url": "blob:https://x.com/abc", "kind": "blob"}})
    assert build_report(blob) is None, "a blob: report must be dropped"

    # field log 2026-12-14: these four shapes all downloaded unplayable files
    dropped = [
        "https://video.twimg.com/amplify_video/1/vid/avc1/33000/36000/480x848/a.mp4?tag=12",
        "https://video.twimg.com/amplify_video/1/vid/avc1/0/0/480x848/a.mp4?tag=12",
        "https://video.twimg.com/amplify_video/1/vid/avc1/640x360/seg-1.m4s?tag=1",
        "https://video.twimg.com/amplify_video/1/pl/mp4a/32000/a.m3u8?tag=1",
    ]
    whole = "https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/abc.mp4?tag=12"
    for u in dropped:
        assert build_report(json.dumps({"item": {"url": u, "kind": "media"}})) is None, \
            "fragment must be dropped: " + u

    good = "https://video.twimg.com/amplify_video/1/pl/zOfSlfmWJdd-4_p0.m3u8?tag=29"
    for keep in (good, whole):
        rep = build_report(json.dumps({"item": {"url": keep, "kind": "media"}}))
        assert rep and rep["url"] == keep, "a whole clip must be kept: " + keep

    media = re.compile(r"\.(mp4|m3u8|mpd|webm|mkv|flv|mov|avi|mp3|m4a|aac|ts|3gp)(\?|#|$)", re.I)
    twimg = re.compile(r"^https?://video\.twimg\.com/", re.I)
    seg = re.compile(r"/vid/avc1/\d+/\d+/", re.I)
    m4s = re.compile(r"\.m4s(\?|#|$)", re.I)
    audio = re.compile(r"/aud/|/mp4a/|/audio/|\.(m4a|mp3|aac|ogg|opus|wav)(\?|#|$)", re.I)

    def is_media(u):
        if m4s.search(u) or seg.search(u) or audio.search(u):
            return False
        return bool(media.search(u) or twimg.search(u))

    assert is_media(good), "the /pl/ .m3u8 playlist must be detected"
    assert is_media(whole), "a whole-file .mp4 must be detected"
    for u in dropped:
        assert not is_media(u), "a twimg fragment must be ignored: " + u
    assert audio.search("https://video.twimg.com/amplify_video/1/aud/mp4a/32000/x.m4s?tag=1"), \
        "the audio-only guard still catches X's audio path"
    assert is_media("https://example.com/clip.mp4"), "a plain media URL stays detectable"
    assert not is_media("https://example.com/index.html"), "an ordinary page must be ignored"
    return True


# ------------------------------------------- sieve scrape API (v1.3.0)
def _sieve_fake_transport(script):
    """Record requests; return (calls, transport). `script` entries are either
    (status, headers, body) tuples or an Exception to raise, consumed in order.
    A 400 body must be bytes; HTTP is the only faked boundary."""
    calls = []

    def transport(method, url, headers, data, timeout):
        calls.append({"method": method, "url": url, "headers": dict(headers), "data": data, "timeout": timeout})
        item = script[min(len(calls) - 1, len(script) - 1)]
        if isinstance(item, Exception):
            raise item
        return item

    return calls, transport


def _sieve_settings(**over):
    d = {"sieve_api_key": "dc_sk_test", "download_dir": tempfile.mkdtemp(prefix="vg-sieve-")}
    d.update(over)
    return type("S", (), {"get": staticmethod(lambda k, d=d: d.get(k)),
                          "set": staticmethod(lambda k, v, d=d: d.__setitem__(k, v))})()


def _sieve_log():
    events = type("L", (), {"log": staticmethod(lambda *a, **k: None),
                            "exception": staticmethod(lambda *a, **k: None)})()
    return events


def test_sieve_request_building() -> bool:
    import json
    from core.sieve import SIEVE_BASE_URL, SieveClient

    calls, transport = _sieve_fake_transport([(202, {}, json.dumps(
        {"status": "queued", "session_id": "sc_1", "poll": "/api/scrapes/sc_1"}).encode())])
    c = SieveClient(api_key="dc_sk_test", transport=transport)
    out = c.start_scrape("Extract the text and author of each quote",
                         target_urls=["https://quotes.toscrape.com"], fields=["text", "author"],
                         output_schema={"type": "object"}, table_shape="long")
    assert out["session_id"] == "sc_1"
    req = calls[0]
    assert req["method"] == "POST" and req["url"] == SIEVE_BASE_URL + "/api/scrapes", req["url"]
    assert req["headers"]["Authorization"] == "Bearer dc_sk_test"
    assert req["headers"]["Content-Type"] == "application/json"
    body = json.loads(req["data"].decode())
    assert body["instruction"].startswith("Extract")
    assert body["compliance_mode"] == "regular"          # default unless user chooses
    assert body["target_urls"] == ["https://quotes.toscrape.com"]
    assert body["output_schema"] == {"type": "object"} and body["table_shape"] == "long"
    # relative file links get the base URL prefixed
    assert c.url_for("/api/x") == SIEVE_BASE_URL + "/api/x"
    assert c.url_for("http://other/y") == "http://other/y"
    return True


def test_sieve_status_handling() -> bool:
    from core.sieve import SieveError, followup_ready, parse_scrape_status, turn_count

    assert parse_scrape_status({"status": "running"}) == "running"
    assert parse_scrape_status({"status": "done"}) == "done"
    assert parse_scrape_status({"status": "refused"}) == "refused"
    for bad in ({}, {"status": "finished"}, {"status": None}):
        try:
            parse_scrape_status(bad)
            raise AssertionError("unknown status must raise")
        except SieveError as e:
            assert e.kind == "unknown_status"
    # follow-up turn check: done AND turns advanced, else the previous answer
    assert turn_count({"turns": [1, 2]}) == 2
    assert turn_count({"turn_count": 4}) == 4
    assert followup_ready({"status": "done", "turns": [1, 2, 3]}, 2) is True
    assert followup_ready({"status": "done", "turns": [1, 2]}, 2) is False
    assert followup_ready({"status": "running", "turns": [1, 2, 3]}, 2) is False
    return True


def test_sieve_error_mapping() -> bool:
    from core.sieve import map_http_error

    cases = {
        400: ("client", False), 401: ("auth", False), 402: ("credits", False),
        404: ("not_found", False), 409: ("in_flight", True), 429: ("rate_limit", True),
        500: ("server", True), 503: ("server", True),
    }
    for status, (kind, retryable) in cases.items():
        e = map_http_error(status, '{"error":"boom"}')
        assert (e.kind, e.retryable) == (kind, retryable), (status, e.kind, e.retryable)
    # the human detail survives mapping
    assert "boom" in map_http_error(400, '{"error":"boom"}').message
    assert map_http_error(401, "").kind == "auth"
    return True


def test_sieve_secret_never_reaches_logs() -> bool:
    import json
    from core.logger import EventLog

    path = os.path.join(tempfile.mkdtemp(prefix="vg-events-"), "events.jsonl")
    ev = EventLog(path)
    ev.write("credential", sieve_api_key="dc_sk_secret", api_key="dc_sk_secret",
             token="ghp_secret", authorization="Bearer dc_sk_secret", note="ok")
    with open(path, "r", encoding="utf-8") as f:
        line = f.read()
    assert "dc_sk_secret" not in line, "the sieve key must never reach events.jsonl"
    assert "ghp_secret" not in line
    assert json.loads(line)["note"] == "ok"
    assert line.count("[redacted]") >= 4
    return True


def test_sieve_retry_after() -> bool:
    from core.sieve import SieveClient, SieveError, retry_after_seconds

    assert retry_after_seconds({"Retry-After": "12"}) == 12.0
    assert retry_after_seconds({}) is None
    # a 429 must carry the server's Retry-After so the poll loop waits it out
    _, transport = _sieve_fake_transport([(429, {"Retry-After": "7"}, b'{"error":"slow down"}')])
    c = SieveClient(api_key="dc_sk_test", transport=transport)
    try:
        c.get_scrape("sc_1")
        raise AssertionError("429 must raise")
    except SieveError as e:
        assert e.kind == "rate_limit" and e.retryable is True and e.retry_after == 7.0
    return True


def test_sieve_never_retries_post_on_timeout() -> bool:
    from core.sieve import SieveClient, SieveError

    calls, transport = _sieve_fake_transport([SieveError("timed out", kind="timeout", retryable=True)])
    c = SieveClient(api_key="dc_sk_test", transport=transport)
    try:
        c.start_scrape("anything")
        raise AssertionError("timeout must surface")
    except SieveError as e:
        assert e.kind == "timeout"
    assert len(calls) == 1, "POST /api/scrapes must be sent exactly once (no auto-retry)"
    return True


def test_sieve_device_token_mapping() -> bool:
    import json
    from core.sieve import SieveClient

    def body(payload):
        return (400, {}, json.dumps(payload).encode())

    for code, want in (("authorization_pending", "pending"), ("slow_down", "slow_down"),
                       ("access_denied", "denied"), ("expired_token", "expired")):
        _, transport = _sieve_fake_transport([body({"error": code})])
        c = SieveClient(transport=transport)
        assert c.device_token("d1")["status"] == want, code
    _, transport = _sieve_fake_transport([(200, {}, json.dumps(
        {"api_key": "dc_sk_new", "token_type": "Bearer", "key_name": "laptop"}).encode())])
    c = SieveClient(transport=transport)
    out = c.device_token("d1")
    assert out["status"] == "ok" and out["api_key"] == "dc_sk_new"
    return True


def test_sieve_unconfigured_is_noop() -> bool:
    from core.sieve import SieveClient, SieveError, SieveManager

    calls, transport = _sieve_fake_transport([(202, {}, b'{"session_id":"x"}')])
    client = SieveClient(api_key="", transport=transport)
    mgr = SieveManager(_sieve_settings(sieve_api_key=""), _sieve_log(),
                       tempfile.mkdtemp(prefix="vg-sieve-"), client=client)
    assert mgr.configured is False
    res = mgr.start("do something")
    assert res["ok"] is False and not len(calls), "unconfigured app must not call the API"
    assert mgr.download_files("nope")["ok"] is False
    assert mgr.credits()["ok"] is False
    try:
        client.start_scrape("x")
        raise AssertionError("no key must raise auth")
    except SieveError as e:
        assert e.kind == "auth"
    return True


def test_sieve_persists_before_polling() -> bool:
    import json
    from core.sieve import SieveClient, SieveManager

    _, transport = _sieve_fake_transport([(202, {}, json.dumps(
        {"status": "queued", "session_id": "sc_persist", "poll": "/api/scrapes/sc_persist"}).encode())])
    client = SieveClient(api_key="dc_sk_test", transport=transport)
    data_dir = tempfile.mkdtemp(prefix="vg-sieve-")
    mgr = SieveManager(_sieve_settings(), _sieve_log(), data_dir, client=client)
    seen = {}

    def fake_poll(run_id):
        # at this point the run MUST already be durable (crash-safe resume)
        with open(os.path.join(data_dir, "sieve_runs.json"), "r", encoding="utf-8") as f:
            seen["store"] = json.load(f)

    mgr._start_poll = fake_poll
    res = mgr.start("Extract quotes", target_urls=["https://quotes.toscrape.com"])
    assert res["ok"]
    sid = res["run"]["session_id"]
    run_id = res["run"]["id"]
    assert seen["store"][run_id]["session_id"] == sid == "sc_persist"
    # a restart loads the pending run back
    mgr2 = SieveManager(_sieve_settings(), _sieve_log(), data_dir, client=client)
    assert mgr2.get_run(run_id)["session_id"] == sid
    return True


def test_sieve_file_download_uses_bearer_and_relative_url() -> bool:
    from core.sieve import SIEVE_BASE_URL, SieveClient

    calls, transport = _sieve_fake_transport([(200, {}, b"col1,col2\n1,2\n")])
    c = SieveClient(api_key="dc_sk_test", transport=transport)
    data = c.download_file("/api/scrapes/sc_1/files/quotes.csv")
    assert data == b"col1,col2\n1,2\n"
    assert calls[0]["url"] == SIEVE_BASE_URL + "/api/scrapes/sc_1/files/quotes.csv"
    assert calls[0]["headers"]["Authorization"] == "Bearer dc_sk_test"
    return True


def test_sieve_poll_backoff() -> bool:
    from core.sieve import POLL_MAX, POLL_START, next_poll_delay

    assert next_poll_delay(0) == POLL_START          # first poll: 5s
    assert next_poll_delay(POLL_START) > POLL_START  # then back off
    assert next_poll_delay(1000) == POLL_MAX         # capped at ~30s, never shorter
    return True


# --------------------------------------------------- events.jsonl analyzer
def test_analyze_events_parsing_and_diagnosis() -> bool:
    import analyze_events

    sample = [
        '{"ts":1759120327.1,"event":"page_loaded","url":"https://example.com/v"}',
        '{"ts":1759120328.0,"event":"media_found","url":"https://cdn.example.com/a.mp4"}',
        'not json at all',
        '{"ts":1759120330.0,"event":"download_skipped_blob","url":"blob:https://x/1"}',
        '{"ts":1759120331.0,"event":"download_no_file","url":"https://x/v"}',
        '[1,2,3]',
    ]
    records, bad = analyze_events.parse_events(sample)
    assert len(records) == 4, "4 valid records expected"
    assert bad == 2, "junk lines must be counted, got %d" % bad

    s = analyze_events.summarize(records)
    assert s["total"] == 4 and s["counts"]["media_found"] == 1
    assert s["blob_urls"] == ["blob:https://x/1"], "blob URLs collected"
    assert s["first_ts"] == 1759120327.1 and s["last_ts"] == 1759120331.0
    assert s["engine_ready_seen"] is False

    findings = analyze_events.diagnose(s, records)
    text = "\n".join(findings)
    assert "blob" in text and "exit 0" in text, "blob + no-file findings present"
    return True


def test_analyze_events_clean_log_has_no_known_problem() -> bool:
    import analyze_events

    records, bad = analyze_events.parse_events(
        ['{"ts":1,"event":"app_start"}', '{"ts":2,"event":"download_done","url":"https://x/a.mp4"}'])
    assert bad == 0
    s = analyze_events.summarize(records)
    findings = analyze_events.diagnose(s, records)
    assert len(findings) == 1 and "ไม่พบสัญญาณปัญหา" in findings[0]
    out = analyze_events.render_text(s, records, findings, records)
    assert "download_done" in out and "app_start" in out, "funnel table lists both"
    return True


def test_analyze_events_engine_age() -> bool:
    """v1.9.23: the analyzer flags a stale engine both from the engine_outdated
    event and - for logs from v1.9.22 and older - from the calver itself."""
    import datetime as _dt

    import analyze_events
    from core.ytdlp_mgr import ENGINE_STALE_DAYS as DESKTOP_STALE

    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    assert analyze_events.ENGINE_STALE_DAYS == DESKTOP_STALE, "analyzer threshold drifted"
    kotlin = open(os.path.join(
        root, "android/app/src/main/java/com/vdograbber/app/StreamArgs.kt"),
        encoding="utf-8").read()
    assert ("ENGINE_STALE_DAYS = %d" % DESKTOP_STALE) in kotlin, "Android copy drifted"

    today = _dt.date.today()
    old_v = "%04d.%02d.%02d" % (today.year - 1, today.month, today.day)
    fresh_v = "%04d.%02d.%02d" % (today.year, today.month, today.day)

    def run(records):
        s = analyze_events.summarize(records)
        return s, "\n".join(analyze_events.diagnose(s, records))

    s, text = run([{"ts": 1, "event": "engine_ready", "version": old_v}])
    assert s["engine_age_days"] >= 365 and s["engine_stale"] is True, s
    assert "เก่า" in text and "อัปเดต" in text, text

    s, text = run([{"ts": 1, "event": "engine_ready", "version": fresh_v}])
    assert s["engine_age_days"] == 0 and s["engine_stale"] is False, s
    assert "เก่า" not in text, text

    # engine_outdated alone (no engine_ready to read a version from)
    s, text = run([{"ts": 1, "event": "engine_outdated", "version": "2024.09.27",
                    "age_days": DESKTOP_STALE + 5}])
    assert s["engine_stale"] is True and s["engine_age_days"] == DESKTOP_STALE + 5, s
    assert "2024.09.27" in text, text
    out = analyze_events.render_text(s, [], ["x"], [])
    assert "(เก่า %d วัน)" % (DESKTOP_STALE + 5) in out, out
    return True


def test_analyze_events_login_required_cookie_triage() -> bool:
    """v1.9.26: a login wall with no cookie source is a setup problem; the
    same wall with a cookie attached means an expired/unauthorised session."""
    import analyze_events

    assert "download_login_required" in analyze_events.KNOWN_EVENTS
    assert "cookie_source" in analyze_events.KNOWN_EVENTS
    assert "download_login_required" in analyze_events.PROBLEM_EVENTS

    def run(records):
        s = analyze_events.summarize(records)
        return s, "\n".join(analyze_events.diagnose(s, records))

    # 1) never configured: desktop row without a cookie source
    s, text = run([{"ts": 1, "event": "download_login_required",
                    "url": "https://x.com/a/status/1", "cookie_source": "none",
                    "reason": "Sign in to confirm you're not a bot"}])
    assert s["login_required_count"] == 1, s
    assert s["login_required_no_cookie"] == 1 and s["login_required_with_cookie"] == 0, s
    assert "ยังไม่ได้ตั้ง cookie" in text and "ตั้งค่า" in text, text
    assert "หมดอายุ" not in text, text

    # 2) cookie was attached (Android-shaped field) -> expired session advice
    s, text = run([
        {"ts": 1, "event": "cookie_source", "mode": "webview", "host": "x.com"},
        {"ts": 2, "event": "download_login_required", "url": "https://x.com/a/status/2",
         "cookie": "webview", "reason": "login required"},
    ])
    assert s["cookie_sources"] == {"webview": 1}, s
    assert s["login_required_with_cookie"] == 1 and s["login_required_no_cookie"] == 0, s
    assert s["login_required_modes"] == ["webview"], s
    assert "หมดอายุ" in text and "export" in text, text
    assert "ยังไม่ได้ตั้ง cookie" not in text, text

    # 3) mixed log: both findings appear, row counter is complete
    s, text = run([
        {"ts": 1, "event": "download_login_required", "cookie_source": ""},
        {"ts": 2, "event": "download_login_required", "cookie_source": "file"},
    ])
    assert s["login_required_count"] == 2, s
    assert "ยังไม่ได้ตั้ง cookie" in text and "หมดอายุ" in text, text

    out = analyze_events.render_text(s, [], ["x"], [])
    assert "login-required: 2 (no cookie 1, with cookie 1)" in out, out
    return True


def test_analyze_events_origin_split_and_filter() -> bool:
    """v1.9.8: selftest vs real-user split - origin tag on events + the
    --origin CLI filter (legacy rows without the field count as app)."""
    import analyze_events

    records, bad = analyze_events.parse_events(
        ['{"ts":1,"event":"media_found","origin":"selftest","url":"http://127.0.0.1/x.mp4"}',
         '{"ts":2,"event":"media_found","origin":"app","url":"https://x/a.mp4"}',
         '{"ts":3,"event":"download_done","url":"https://x/a.mp4"}'])
    assert bad == 0
    s = analyze_events.summarize(records)
    assert s["origins"] == {"selftest": 1, "app": 1, "app (legacy)": 1}, s["origins"]

    # --origin app also keeps legacy rows; --origin selftest keeps only tagged
    import contextlib
    import io
    import os
    import tempfile
    fd, path = tempfile.mkstemp(suffix=".jsonl")
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        fh.write("\n".join(json.dumps(r) for r in records) + "\n")
    try:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = analyze_events.main([path, "--origin", "app", "--json"])
        assert rc == 0
        got = json.loads(buf.getvalue())
        assert got["summary"]["counts"]["media_found"] == 1
        assert got["summary"]["counts"].get("download_done") == 1
        assert "selftest" not in got["summary"]["origins"], "--origin app excludes selftest"
    finally:
        os.remove(path)
    return True


def test_eventlog_origin_tagging() -> bool:
    """v1.9.8: EventLog stamps every record with the global origin and
    set_event_origin() flips it (selftest path)."""
    import core.logger as lg

    assert lg._event_origin == "app"
    fd, path = tempfile.mkstemp(suffix=".jsonl")
    os.close(fd)
    try:
        ev = lg.EventLog(path)
        ev.write("media_found", url="https://x/a.mp4")
        lg.set_event_origin("selftest")
        ev.write("media_found", url="http://127.0.0.1:1/a.mp4")
        rows = [json.loads(l) for l in open(path, encoding="utf-8") if l.strip()]
        assert len(rows) == 2
        assert rows[0]["origin"] == "app" and rows[1]["origin"] == "selftest"
        assert rows[1]["event"] == "media_found"
    finally:
        os.remove(path)
    return True



def test_analyze_events_cli_missing_file_and_filter() -> bool:
    import contextlib
    import io
    import os
    import tempfile

    import analyze_events

    # stdout must be captured: findings are Thai and a cp1252 console would
    # raise UnicodeEncodeError inside the CLI print (Windows runner lesson)
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        rc = analyze_events.main(["Z:/definitely/missing/events.jsonl"])
    assert rc == 2, "missing log exits 2"

    fd, path = tempfile.mkstemp(suffix=".jsonl")
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        fh.write('{"ts":1,"event":"download_queued","url":"https://x/a.mp4"}\n')
        fh.write('{"ts":2,"event":"download_done","url":"https://x/a.mp4"}\n')
        fh.write('{"ts":3,"event":"download_no_file","url":"https://x/b.mpd"}\n')
    try:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = analyze_events.main([path, "--event", "download_no_file", "--json"])
        assert rc == 0
        out = buf.getvalue()
        assert "download_no_file" in out and "download_queued" not in out, \
            "--event filter keeps only matching events"
    finally:
        os.remove(path)
    return True


def test_analyze_events_zip_input() -> bool:
    """v1.9.2: the "share logs"/FileLog diagnostics ZIP (events.jsonl +
    app.log + downloads.log as the real user attachment on 2026-10-09)
    must load straight into the analyzer - no manual unzip step."""
    import contextlib
    import io
    import os
    import tempfile
    import zipfile as zf

    import analyze_events

    fd, jsonl_path = tempfile.mkstemp(suffix=".jsonl")
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        fh.write('{"ts":1,"event":"download_queued","url":"https://x/a.mp4"}\n')
        fh.write('{"ts":2,"event":"download_stuck","url":"https://x/a.mp4","age_s":125}\n')
    fdz, zip_path = tempfile.mkstemp(suffix=".zip")
    os.close(fdz)
    try:
        with zf.ZipFile(zip_path, "w") as z:
            z.write(jsonl_path, "events.jsonl")
            z.writestr("app.log", "x\n" * 10)
            z.writestr("downloads.log", "y\n" * 20)
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = analyze_events.main([zip_path])
        assert rc == 0, "zip input must analyze cleanly"
        out = buf.getvalue()
        assert "download_stuck" in out, "stuck event must appear in the funnel table"
        assert "app.log: 10 lines" in out and "downloads.log: 20 lines" in out, \
            "sibling log line counts reported"
        assert "crash.log: (missing)" in out
        # findings: the stuck-event lesson must surface
        assert "download_stuck" in "\n".join(analyze_events.diagnose(
            analyze_events.summarize(analyze_events.parse_events(
                open(jsonl_path, encoding="utf-8").readlines())[0]), []))
    finally:
        os.remove(jsonl_path)
        os.remove(zip_path)
    return True


def test_analyze_events_zip_without_events() -> bool:
    import contextlib
    import io
    import zipfile as zf
    import tempfile
    import os

    import analyze_events

    fdz, zip_path = tempfile.mkstemp(suffix=".zip")
    os.close(fdz)
    try:
        with zf.ZipFile(zip_path, "w") as z:
            z.writestr("app.log", "x\n")
        buf_err = io.StringIO()
        with contextlib.redirect_stdout(buf_err), contextlib.redirect_stderr(buf_err):
            rc = analyze_events.main([zip_path])
        assert rc == 2, "a zip without events.jsonl must exit 2 with a clear reason"
        assert "no events.jsonl" in buf_err.getvalue()
    finally:
        os.remove(zip_path)
    return True


# --------------------------------------------------------- clipboard helpers
def test_clipboard_url_rules() -> bool:
    """clipboard_url() turns clipboard text into a loadable http(s) URL -
    scheme kept as-is, bare domain gets https://, non-URL text rejected.
    (v1.9.4: the toolbar 📋 button reuses this same function for mode=peek.)"""
    sys.path.insert(0, os.path.join(ROOT, "app"))
    import main as app_main

    assert app_main.clipboard_url("https://merrylion2.com/ou2myn7f92/output.mpd") == \
        "https://merrylion2.com/ou2myn7f92/output.mpd"
    assert app_main.clipboard_url("http://insecure.example") == "http://insecure.example"
    assert app_main.clipboard_url("merrylion2.com") == "https://merrylion2.com"
    # multi-line clipboard: first URL-looking line wins
    assert app_main.clipboard_url("title line\nmerrylion2.com/abc") == "https://merrylion2.com/abc"
    # non-URL content rejected
    assert app_main.clipboard_url("") == ""
    assert app_main.clipboard_url("hello world") == ""
    assert app_main.clipboard_url("mail@example.com") == ""
    return True


def test_toolbar_has_clipboard_button_parity() -> bool:
    """v1.9.4.1: the toolbar 📋 button goes STRAIGHT to the clipboard URL
    (user request: no Enter needed). Navigation still happens in-page
    (location.href after the peek result - the data-open race rule), never
    from inside the pywebview callback; the Control Center 📋 keeps its go
    behavior."""
    sys.path.insert(0, os.path.join(ROOT, "app", "core"))
    import detector
    assert 'data-act="clip"' in detector.TOOLBAR_JS, "clipboard button rendered"
    assert "open_clipboard('peek')" in detector.TOOLBAR_JS, "calls peek mode"
    # immediate navigation: urlbox filled then location.href, no Enter needed
    assert "urlbox.value = r.url; location.href = r.url" in detector.TOOLBAR_JS, \
        "goes immediately - no Enter"
    # navigation is NOT in the same statement as the pywebview call (race rule)
    line = next(l for l in detector.TOOLBAR_JS.splitlines() if "location.href = r.url" in l)
    assert "pyapi().open_clipboard" not in line
    # open_clipboard('go') still navigates for the Control Center
    import main as app_main
    import inspect
    src = inspect.getsource(app_main.Api.open_clipboard)
    assert 'threading.Timer(0.08, _APP.navigate' in src, "go mode navigates"
    assert 'if mode == "peek"' in src, "peek mode returns without navigating"
    return True


def test_toolbar_has_favorites_button() -> bool:
    """v1.9.21: the toolbar ★ button saves/refreshes a favorite on click and
    opens the in-page favorites panel on LONG-POINTER (pointerdown timer);
    the panel lists entries from Api.favorite_list and removes through
    Api.favorite_remove."""
    sys.path.insert(0, os.path.join(ROOT, "app", "core"))
    import detector
    assert 'data-act="fav"' in detector.TOOLBAR_JS, "favorites button rendered"
    assert "favorite_add({ url: location.href" in detector.TOOLBAR_JS, "click saves the page"
    assert "favorite_list()" in detector.TOOLBAR_JS, "panel reads the store"
    assert "favorite_remove(f.url)" in detector.TOOLBAR_JS, "panel can remove"
    assert 'id="vgf"' in detector.TOOLBAR_JS and 'id="vgfl"' in detector.TOOLBAR_JS, "favorites panel ids"
    assert "pointerdown" in detector.TOOLBAR_JS and "450" in detector.TOOLBAR_JS, "long-press timer"
    # the follow-up click after a long-press must be swallowed - it must not
    # also ADD the current page as a new favorite
    line = next(l for l in detector.TOOLBAR_JS.splitlines() if "favHold" in l and "return" in l)
    assert "favHold = false" in line
    return True


# ------------------------------------------------- self-update (v1.9.12)
def test_updater_version_compare() -> bool:
    """Component-wise version compare powering the desktop self-update"""
    import sys as _s
    _s.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app"))
    from core.updater import compare_versions, parse_version
    cases = [
        ("1.9.12", "v1.9.13", -1),   # remote newer
        ("1.9.12", "1.9.12", 0),
        ("1.9.12", "1.9.11", 1),     # local newer
        ("v1.9.9", "1.10.0", -1),    # numeric not lexicographic (2 < 10)
        ("1.9.12.0", "1.9.12", 0),   # trailing .0 ==
        ("1.10", "1.9.9", 1),
    ]
    for local, remote, want in cases:
        got = compare_versions(local, remote)
        assert got == want, f"compare_versions({local!r}, {remote!r}) = {got}, want {want}"
    assert parse_version("v2.1") == (2, 1)
    assert parse_version("junk") in ((0,), (0, 0))
    return True


# ------------------------------------------- release metadata (v1.9.24)
def test_version_info_matches_app_version() -> bool:
    """Windows resource tuples must equal APP_VERSION.

    1.9.17-1.9.23 shipped exes whose numeric File/Product version stayed at
    1.9.16 while the strings tracked the release: release.py replaced the old
    tuple by literal text, which became a silent no-op once they diverged.
    """
    from core.logger import APP_VERSION

    text = open(os.path.join(ROOT, "scripts", "version_info.txt"), encoding="utf-8").read()
    trio = ", ".join(APP_VERSION.split(".") + ["0"])
    assert f"filevers=({trio})" in text, f"filevers tuple is not ({trio})"
    assert f"prodvers=({trio})" in text, f"prodvers tuple is not ({trio})"
    assert f"'FileVersion', '{APP_VERSION}.0'" in text
    assert f"'ProductVersion', '{APP_VERSION}.0'" in text
    return True


def test_cookie_args_and_login_required() -> bool:
    """v1.9.26: cookie source selection + the login-wall classifier."""
    from core.downloader import COOKIE_BROWSERS, cookie_args, is_login_required

    with tempfile.TemporaryDirectory() as d:
        jar = os.path.join(d, "cookies.txt")
        with open(jar, "w", encoding="utf-8") as fh:
            fh.write("# Netscape HTTP Cookie File\n")
        # an explicit file wins over the browser mode
        assert cookie_args(jar, "chrome") == ["--cookies", jar], "file did not win"
        # a missing file falls through to the browser mode
        assert cookie_args(os.path.join(d, "gone.txt"), "edge") == ["--cookies-from-browser", "edge"]
        # unknown/blank sources produce no flag at all
        assert cookie_args("", "netscape") == []
        assert cookie_args("", "") == []
    assert "chrome" in COOKIE_BROWSERS

    for good in ("ERROR: Sign in to confirm you're not a bot",
                 "Private video",
                 "[twitter] Login required",
                 "This video is only available to registered users",
                 "HTTP Error 401: Unauthorized"):
        assert is_login_required(good), good
    for bad in ("Unsupported URL: https://x.com/",
                "ERROR: Video unavailable",
                "HTTP Error 404"):
        assert not is_login_required(bad), bad
    return True


def test_probe_json_and_blob_guard() -> bool:
    """v1.9.27: a failed `-J` probe prints `null` or nothing, which used to
    reach info.get() and raise AttributeError. get_formats must answer with
    an error dict (blob: URLs never even reach the engine)."""
    import core.downloader as dl
    from core.downloader import DownloadManager, parse_probe_json

    assert parse_probe_json("null") is None
    assert parse_probe_json("") is None and parse_probe_json("  \n") is None
    assert parse_probe_json("[1, 2]") is None
    assert parse_probe_json('{"formats": []}') == {"formats": []}

    class _Settings:
        def get(self, key, default=None):
            return default

    class _Log:
        def __init__(self):
            self.events = []

        def log(self, msg, **kw):
            self.events.append(kw.get("event"))

    class _Engines:
        def ensure_ytdlp(self):
            return "yt-dlp.exe"

    dm = DownloadManager(_Settings(), None, _Log())
    blob = dm.get_formats("blob:https://x.com/1234")
    assert blob["ok"] is False and blob["formats"] == [], blob
    assert "blob:" in blob["error"], blob

    class _Out:
        returncode = 1
        stdout = "null\n"
        stderr = "ERROR: [twitter] 1234: Sign in to confirm you're not a bot\n"

    logm = _Log()
    real = dl.subprocess.run
    try:
        dl.subprocess.run = lambda *a, **k: _Out()
        r = DownloadManager(_Settings(), _Engines(), logm).get_formats("https://x.com/a/status/1")
    finally:
        dl.subprocess.run = real
    assert r["ok"] is False and "ล็อกอิน" in r["error"], r
    assert "probe_error" in logm.events, logm.events

    class _Out2(_Out):
        stdout = ""
        stderr = "ERROR: Unsupported URL: https://x.com/\n"

    real = dl.subprocess.run
    try:
        dl.subprocess.run = lambda *a, **k: _Out2()
        r2 = DownloadManager(_Settings(), _Engines(), _Log()).get_formats("https://x.com/")
    finally:
        dl.subprocess.run = real
    assert r2["ok"] is False and "ค้นหาไม่สำเร็จ" in r2["error"], r2
    return True


def test_download_stream_fallback_and_dedupe() -> bool:
    """v1.9.36: X plays through blob:/MSE, so the overlay sends the played
    manifest along. A job must keep that URL, and one tap must not queue a
    second engine run for the same URL (two yt-dlp runs fight over .part)."""
    from core.downloader import DownloadManager, Job

    with tempfile.TemporaryDirectory() as d:
        # the merged file lives under the job stem, while yt-dlp's last
        # Destination line pointed at the audio part
        stem = "9g0i0aeWEKvUiwvR [9g0i0aeWEKvUiwvR]"
        old = os.path.join(d, stem + " old.mp4")
        with open(old, "wb") as fh:
            fh.write(b"o")
        time.sleep(0.02)
        merged = os.path.join(d, stem + ".mp4")
        with open(merged, "wb") as fh:
            fh.write(b"x" * 64)
        with open(os.path.join(d, stem + ".fhls-128000-Audio.mp4.part"), "wb") as fh:
            fh.write(b"p")
        with open(os.path.join(d, stem + ".mp4.ytdl"), "wb") as fh:
            fh.write(b"y")
        # no media file matches yet -> the strict helpers stay empty
        assert DownloadManager._newest_media_with_prefix(d, "No Such Stem", 0) == ""
        assert DownloadManager._newest_media_with_prefix(d, stem, 0) == merged

        # a job created AFTER a stale file must not take that stale file
        assert DownloadManager._newest_media_with_prefix(d, stem, time.time() + 60) == ""

    class _Settings:
        def get(self, k, d=None):
            return d
    class _Log:
        def log(self, *a, **k): pass
        def exception(self, *a, **k): pass

    mgr = DownloadManager(_Settings(), object(), _Log())
    running = Job("https://x.com/a/status/1", kind="embed",
                  fallback_url="https://video.twimg.com/x/pl/y.m3u8")
    assert running.fallback_url.endswith("y.m3u8"), "job keeps the played stream"
    running.status = "running"
    mgr.jobs[running.id] = running
    again = mgr.start("https://x.com/a/status/1", kind="embed")
    assert again.id == running.id, "one tap must reuse the active job"
    assert len(mgr.jobs) == 1, "no duplicate job for the same URL"
    return True


def test_download_path_skeleton_match() -> bool:
    """v1.9.26: yt-dlp drops non-ASCII glyphs from its Destination line, so a
    finished download must still be found by the printable-ASCII skeleton."""
    from core.downloader import DownloadManager

    with tempfile.TemporaryDirectory() as d:
        real = os.path.join(d, "NASA - soon! ✈️  MAX POWER [123].mp4")
        with open(real, "wb") as fh:
            fh.write(b"x")
        parsed = os.path.join(d, "NASA - soon!   MAX POWER [123].mp4")
        assert DownloadManager._match_by_ascii_skeleton(d, parsed) == real
        # two candidates with the same skeleton -> refuse to guess
        with open(os.path.join(d, "NASA - soon! 🚀  MAX POWER [123].mp4"), "wb") as fh:
            fh.write(b"y")
        assert DownloadManager._match_by_ascii_skeleton(d, parsed) == ""
        # a missing directory must not raise
        assert DownloadManager._match_by_ascii_skeleton(os.path.join(d, "nope"), parsed) == ""
    return True


def test_download_merge_path_and_shared_folder_guard() -> bool:
    """v1.9.39: a merged HLS job (video+audio) prints `[Merger] Merging
    formats into "..."` - the quoted path must land on the job. And the
    shared-folder fallback must never pick a file another concurrent job owns
    (field log: three X clips all reported as the same mp4)."""
    from core.downloader import DownloadManager, Job

    class _Settings:
        def get(self, k, d=None):
            return d
    class _Log:
        def log(self, *a, **k): pass
        def exception(self, *a, **k): pass
    class _Engines:
        ytdlp_path = "vg-no-such-ytdlp-binary"

    mgr = DownloadManager(_Settings(), _Engines(), _Log())
    j = Job("https://video.twimg.com/amplify_video/1/pl/a.m3u8", kind="hls", out_dir=".")
    mgr._parse_line(j, r'[Merger] Merging formats into "C:\dl\clip [abc].mp4"')
    assert j.status == "merging" and j.filepath == r"C:\dl\clip [abc].mp4", j.filepath

    with tempfile.TemporaryDirectory() as d:
        neighbor = os.path.join(d, "neighbor [aaa].mp4")
        with open(neighbor, "wb") as fh:
            fh.write(b"a")
        time.sleep(0.02)
        mine = os.path.join(d, "mine [bbb].mp4")
        with open(mine, "wb") as fh:
            fh.write(b"b")
        other = Job("https://video.twimg.com/amplify_video/2/pl/b.m3u8", kind="hls", out_dir=d)
        other.filepath = neighbor
        other.stem = "neighbor [aaa]"
        me = Job("https://video.twimg.com/amplify_video/3/pl/c.m3u8", kind="hls", out_dir=d)
        me.created = time.time() - 5
        mgr.jobs = {other.id: other, me.id: me}
        # only the neighbour exists -> the fallback must refuse to guess
        os.remove(mine)
        assert mgr._guess_output_file(me) != neighbor, "must not steal a neighbour's file"
        # a file nobody owns is still accepted
        with open(mine, "wb") as fh:
            fh.write(b"c")
        assert mgr._guess_output_file(me) == mine, mgr._guess_output_file(me)
    return True


def test_download_all_picks_one_per_clip() -> bool:
    """v1.9.39: the download-all button must start one job per clip, not one
    per rendition. The page helpers from index.html run in node when it is
    installed (CI and dev machines); the static guard always runs."""
    import shutil
    import subprocess
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    ui = open(os.path.join(here, "app", "ui", "index.html"), encoding="utf-8").read()
    for marker in ("function clipKeyOf(", "function renditionRank(", "function pickOnePerClip(",
                   "const groups = clipGroups(all)", "const busy = new Set(", "g.best.downloaded"):
        assert marker in ui, "download-all grouping missing: " + marker
    node = shutil.which("node")
    if not node:
        return True
    start = ui.index("function clipKeyOf(")
    end = ui.index("// v1.9.38: one button for every video")
    driver = ui[start:end] + r"""
const urls = [
  'https://video.twimg.com/amplify_video/2081122143115571200/pl/ElnoXHnW7F64W1Zf.m3u8?tag=29&v=f08',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/Wmf52HeYe1-2LwTo.m3u8?tag=29&v=cfc',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/glsgruMeJrL8QQyx.m3u8?tag=29&v=cfc',
  'https://video.twimg.com/ext_tw_video/2130569555047071745/pu/pl/MYpjGBqL_2ZQ9MOU.m3u8?tag=12&v=361',
  'https://video.twimg.com/ext_tw_video/1977915731468603392/pu/pl/decMDfVBrGK6aVMx.m3u8?tag=12&v=345',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/480x270/HE0o_iUXrA7HgeRn.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/480x270/5i2eqKfVVkMkRRP5.m3u8',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/1280x720/FBmQfl6Opf_qw0b1.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/1280x720/QDCQSm2Gdnhna_Ik.m3u8',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/1920x1080/UFJPnLs3xQ1_cLLP.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/1920x1080/BMmecYEwyXxKfSuc.m3u8',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/3840x2160/uKlCAv0mXkY3ASrq.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/3840x2160/_J7BS25KWSqb4ieT.m3u8',
];
const picked = pickOnePerClip(urls.map(url => ({url})));
const variantOnly = pickOnePerClip([
  {url: 'https://video.twimg.com/amplify_video/9/pl/avc1/480x270/a.m3u8'},
  {url: 'https://video.twimg.com/amplify_video/9/pl/avc1/1280x720/b.m3u8'},
]);
console.log(JSON.stringify({
  picked: picked.map(m => m.url),
  variantOnly: variantOnly.map(m => m.url),
  sameKey: clipKeyOf(urls[1]) === clipKeyOf(urls[7]),
  otherKey: clipKeyOf(urls[0]) !== clipKeyOf(urls[1]),
  plain: clipKeyOf('https://cdn.example.com/a.mp4') === 'https://cdn.example.com/a.mp4',
}));
"""
    out = subprocess.run([node], input=driver, capture_output=True, text=True,
                         encoding="utf-8", timeout=30)
    assert out.returncode == 0, out.stderr[-400:]
    data = json.loads(out.stdout.strip().splitlines()[-1])
    assert len(data["picked"]) == 5, data["picked"]
    want = {urls_c.split("?")[0] for urls_c in data["picked"]}
    assert "https://video.twimg.com/amplify_video/2131794233157660672/pl/Wmf52HeYe1-2LwTo.m3u8" in want, want
    assert "https://video.twimg.com/amplify_video/2131794209266892800/pl/glsgruMeJrL8QQyx.m3u8" in want, want
    assert not any("/avc1/" in u for u in want), "a master playlist exists for every clip: " + str(want)
    assert data["variantOnly"] == ["https://video.twimg.com/amplify_video/9/pl/avc1/1280x720/b.m3u8"], data
    assert data["sameKey"] and data["otherKey"] and data["plain"], data
    return True


def test_detected_list_one_card_per_clip() -> bool:
    """v1.9.40: the detected list shows one card per clip (renditions are
    grouped, master first) and download-all looks only at the page the user
    is on. The page helpers from index.html run in node when it is installed."""
    import shutil
    import subprocess
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    ui = open(os.path.join(here, "app", "ui", "index.html"), encoding="utf-8").read()
    main_py = open(os.path.join(here, "app", "main.py"), encoding="utf-8").read()
    for marker in ("function clipGroups(", "function pageKeyOf(", "function onCurrentPage(",
                   "function currentPageClips(", "function updateMediaScope(", "function renditionLabel(",
                   "clipGroups(list.slice().reverse())", "ดูทุกรายการในคลิปนี้", "id=\"mediaScope\"",
                   "state.pageUrl = st.current_url", "state.pageUrl = payload.url || ''",
                   "g.best.downloaded", "คลิปที่โหลดแล้ว"):
        assert marker in ui, "detected-list grouping missing: " + marker
    assert '"current_url": current_url' in main_py, "get_state must report the current page URL"

    ks = open(os.path.join(here, "android", "app", "src", "main", "java", "com", "vdograbber", "app",
                           "MainActivity.kt"), encoding="utf-8").read()
    for marker in ("MediaStore.clipGroups(items)", "bindMediaRow(g.first(), g)",
                   "MediaStore.clipGroups(MediaStore.list()).size",
                   "MediaStore.onPage(it.page, current)", "if (m.downloaded) { skippedDone++; continue }",
                   "R.string.download_all_skipped", "MediaStore.renditionTag"):
        assert marker in ks, "Android detected-list grouping missing: " + marker
    assert "page.substringBeforeLast('/'), title" not in ks, \
        "shouldInterceptRequest must keep the full page URL for the page filter"

    node = shutil.which("node")
    if not node:
        return True
    start = ui.index("function clipKeyOf(")
    end = ui.index("// v1.9.38: one button for every video")
    driver = ui[start:end] + r"""
const urls = [
  'https://video.twimg.com/amplify_video/2081122143115571200/pl/ElnoXHnW7F64W1Zf.m3u8?tag=29&v=f08',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/Wmf52HeYe1-2LwTo.m3u8?tag=29&v=cfc',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/glsgruMeJrL8QQyx.m3u8?tag=29&v=cfc',
  'https://video.twimg.com/ext_tw_video/2130569555047071745/pu/pl/MYpjGBqL_2ZQ9MOU.m3u8?tag=12&v=361',
  'https://video.twimg.com/ext_tw_video/1977915731468603392/pu/pl/decMDfVBrGK6aVMx.m3u8?tag=12&v=345',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/480x270/HE0o_iUXrA7HgeRn.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/480x270/5i2eqKfVVkMkRRP5.m3u8',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/1280x720/FBmQfl6Opf_qw0b1.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/1280x720/QDCQSm2Gdnhna_Ik.m3u8',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/1920x1080/UFJPnLs3xQ1_cLLP.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/1920x1080/BMmecYEwyXxKfSuc.m3u8',
  'https://video.twimg.com/amplify_video/2131794233157660672/pl/avc1/3840x2160/uKlCAv0mXkY3ASrq.m3u8',
  'https://video.twimg.com/amplify_video/2131794209266892800/pl/avc1/3840x2160/_J7BS25KWSqb4ieT.m3u8',
];
// masters on page 1, their variants on page 2 (worst case for the page filter)
const items = urls.map((url, i) => ({url, page_url: i < 5
  ? 'https://x.com/SpaceX/status/1' : 'https://x.com/other/status/2'}));
const groups = clipGroups(items.slice().reverse());
const here = currentPageClips(groups, 'https://x.com/SpaceX/status/1/?s=20');
const other = currentPageClips(groups, 'https://x.com/other/status/2');
const none = currentPageClips(groups, 'https://example.com/nothing');
console.log(JSON.stringify({
  sizes: groups.map(g => g.items.length),
  bests: groups.map(g => g.best.url.split('?')[0]),
  here: here.length,
  hereBest: here.map(g => g.best.url),
  other: other.length,
  none: none.length,
  samePage: onCurrentPage({page_url: 'https://x.com/SpaceX/status/1'}, 'https://x.com/SpaceX/status/1/?s=20'),
  diffPage: onCurrentPage({page_url: 'https://x.com/SpaceX/status/1'}, 'https://x.com/SpaceX/status/9'),
  noPage: onCurrentPage({page_url: ''}, 'https://x.com/SpaceX/status/1'),
}));
"""
    out = subprocess.run([node], input=driver, capture_output=True, text=True,
                         encoding="utf-8", timeout=30)
    assert out.returncode == 0, out.stderr[-400:]
    data = json.loads(out.stdout.strip().splitlines()[-1])
    assert sorted(data["sizes"]) == [1, 1, 1, 5, 5], data["sizes"]
    assert sum(data["sizes"]) == 13, "every detected link must stay in one group: " + str(data["sizes"])
    assert not any("/avc1/" in u for u in data["bests"]), data["bests"]
    assert data["here"] == 5, data
    assert data["other"] == 2, data
    assert data["none"] == 0, data
    assert data["samePage"] and not data["diffPage"] and data["noPage"], data
    return True


def test_job_card_clip_name_and_emulator_preflight() -> bool:
    """v1.9.41: job cards show the page title (clip name) instead of the raw
    playlist URL, and the Android CI E2E attempts wait for a responsive
    emulator shell with a longer ddmlib timeout."""
    from core.downloader import Job
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    j = Job("https://video.twimg.com/amplify_video/1/pl/a.m3u8", kind="hls",
            page_title='SpaceX on X: "clip"')
    pub = j.public()
    assert pub["page_title"] == 'SpaceX on X: "clip"', pub.get("page_title")
    ui = open(os.path.join(here, "app", "ui", "index.html"), encoding="utf-8").read()
    assert "const name = String(j.title || j.page_title || '').replace(" in ui, \
        "job card must fall back to the page title"
    assert "name || j.url.slice(0,80)" in ui, "job card must still fall back to the URL"
    yml = open(os.path.join(here, ".github", "workflows", "android.yml"), encoding="utf-8").read()
    # v1.9.41 fix: android-emulator-runner runs each line of `script:` in its
    # own `sh -c`, so the pre-flight loop must be a repo script called on ONE line
    e2e_call = 'bash "$GITHUB_WORKSPACE/scripts/ci_emulator_e2e.sh"'
    assert yml.count(e2e_call) == 3, "all three E2E attempts must call the pre-flight script"
    assert yml.count("timeout-minutes: 25") == 3, "each E2E attempt gets a time bound"
    import shutil as _shutil
    import subprocess as _sp
    e2e_sh = os.path.join(here, "scripts", "ci_emulator_e2e.sh")
    sh = open(e2e_sh, encoding="utf-8").read()
    assert "waiting for a responsive emulator shell" in sh
    assert "getprop ro.build.version.sdk" in sh and "pm path android" in sh
    assert "connectedDebugAndroidTest" in sh
    bash = _shutil.which("bash") or ""
    # On Windows CI "bash" can be the WSL stub (prints to stdout, exits
    # non-zero) - only trust a real Git/MSYS bash there
    if bash and (os.name != "nt" or "git" in bash.lower()):
        r = _sp.run([bash, "-n", e2e_sh], capture_output=True, text=True)
        assert r.returncode == 0, (r.stderr or r.stdout or "bash -n failed")[-300:]
    gradle = open(os.path.join(here, "android", "app", "build.gradle.kts"), encoding="utf-8").read()
    assert "timeOutInMs = 120_000" in gradle, "ddmlib timeout must fit a TCG emulator"
    try:
        import yaml
    except ImportError:
        return True
    doc = yaml.safe_load(yml)
    steps = doc["jobs"]["build"]["steps"]
    e2e = [s for s in steps if s.get("id") in ("e2e1", "e2e2", "e2e3")]
    assert len(e2e) == 3 and all(s.get("timeout-minutes") == 25 for s in e2e), \
        "E2E steps must be bounded"
    assert all(s["with"]["script"].strip() == e2e_call for s in e2e), \
        "E2E script must be one line (the runner executes each line in its own sh)"

    # run the real renderDownloads() from index.html in node with DOM stubs
    import shutil
    import subprocess
    import json as _json
    node = shutil.which("node")
    if not node:
        return True
    start = ui.index("function renderDownloads(list){")
    end = ui.index("\nfunction ", start + 10)
    driver = r"""
const ids = {};
const mk = () => ({childNodes:[{nodeValue:0}], textContent:'', innerHTML:''});
global.document = { getElementById: id => ids[id] || (ids[id] = mk()) };
global.state = { downloads: [] };
global.fmtBytes = n => (n ? n + ' B' : '');
global.esc = s => String(s == null ? '' : s);
global.friendlyError = e => e;
""" + ui[start:end] + r"""
renderDownloads([
  {id:'a', url:'https://video.twimg.com/amplify_video/1/pl/x.m3u8', status:'running', percent:1, title:'', page_title:'(2) SpaceX on X: "clip" / X'},
  {id:'b', url:'https://cdn.example.com/b.mp4', status:'done', percent:100, title:'My Title', page_title:'ignored'},
  {id:'c', url:'https://cdn.example.com/c.mp4', status:'queued', percent:0, title:'', page_title:''},
]);
console.log(JSON.stringify({ html: ids['dlList'].innerHTML }));
"""
    out = subprocess.run([node], input=driver, capture_output=True, text=True,
                         encoding="utf-8", timeout=30)
    assert out.returncode == 0, out.stderr[-400:]
    html = _json.loads(out.stdout.strip().splitlines()[-1])["html"]
    assert '>SpaceX on X: "clip" / X</b>' in html, "card must show the page title without X's (N) prefix"
    assert ">(2)" not in html, "the unread-count prefix must not reach the card"
    assert ">My Title</b>" in html, "an explicit job title still wins"
    assert ">https://cdn.example.com/c.mp4</b>" in html, "no title -> URL fallback stays"
    return True


def test_updater_asset_selection_and_swap_bat() -> bool:
    """The updater targets the same asset name CI attaches and writes a swap
    .bat that replaces the frozen exe then restarts it."""
    import sys as _s
    import tempfile
    _s.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app"))
    import core.updater as U

    class _Log:
        def log(self, *a, **k): pass
        def exception(self, *a, **k): pass
    class _Set:
        def get(self, k, d=None): return 0   # disable throttle
    class _Settings:
        def get(self, k, d=None): return 0
    tmp = tempfile.mkdtemp(prefix="vgupd-")
    up = U.Updater(tmp, _Set(), _Log())
    up.remote_version = "9.9.9"
    # asset base must point into the release download dir for the right repo
    assert U.ASSET_BASE % "9.9.9" == "https://github.com/%s/releases/download/v9.9.9/" % U.REPO
    # swap .bat: waits, copies staged exe over the running one, restarts
    staged = os.path.join(tmp, "staged.exe")
    open(staged, "wb").write(b"MZ")
    bat = up._spawn_swap(staged)
    text = open(bat, encoding="ascii", errors="replace").read()
    assert "copy /y" in text and "start" in text
    assert "move /y" in text  # v1.9.14 rename-first tombstone swap
    # v1.9.15: PyInstaller env leak - the .bat must clear the markers BEFORE
    # start, otherwise the restarted bootloader skips extraction and dies
    # with "Failed to load Python DLL" (real E2E finding)
    assert "set _MEIPASS2=" in text
    assert "set _PYI_ARCHIVE_FILE=" in text
    # ordering is the actual bug class: every set-marker line must precede
    # the first `start ""` call (v1.9.15 E2E round 3 root cause)
    env_lines = [i for i, ln in enumerate(text.splitlines())
                 if ln.startswith("set _MEIPASS2=") or ln.startswith("set _PYI_")]
    assert env_lines, "no env-clearing lines in swap .bat"
    start_idx = text.index("start \"\"")
    assert max(env_lines) < start_idx, "env markers cleared AFTER start"
    # the settle delay spans the rename, so the dying app releases the file
    # before the copy takes the slot; tombstone swept after the new boot
    assert text.index("ping -n 3") < text.index("move /y"), "no settle delay before rename"
    assert ".old" in text and 'del ' in text, "missing .old tombstone sweep"
    assert os.path.basename(staged) in text.replace('"', "")
    return True


def test_updater_mock_flow() -> bool:
    """Full in-process updater trip against a fake GitHub API: check ->
    download (streams a real temp blob) -> apply. Monkeypatches
    urllib.request.urlopen and os.startfile inside core.updater and asserts
    the full ordered event sequence in the REAL events.jsonl (LogManager).
    No network, no GUI, no process spawn."""
    import io
    import json as _json
    import sys as _s
    import tempfile
    import urllib.request as _ur
    _s.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app"))
    from core.logger import LogManager
    import core.updater as U

    VER = "9.9.9"
    BLOB = b"MZ" + b"x" * (3 << 20)                       # > progress_key
    import hashlib as _hh
    FAKE_SHA = _hh.sha256(BLOB).hexdigest()               # must match the served bytes
    exe_name = f"VDOGrabber-{VER}-windows-x64.exe"

    created_calls = []
    real_urlopen = _ur.urlopen

    class FakeResp(io.BytesIO):
        def __enter__(self): return self
        def __exit__(self, *a): self.close()
        @property
        def headers(self):
            class H:
                def get(self, k, d=None): return str(len(BLOB)) if k == "content-length" else d
            return H()

    def fake_urlopen(req, timeout=None):
        url = req.full_url if hasattr(req, "full_url") else str(req)
        if url.endswith("/releases/latest"):
            created_calls.append("api:releases")
            body = _json.dumps({"tag_name": f"v{VER}", "body": "notes"}).encode()
            return FakeResp(body)
        if url.endswith(exe_name):
            created_calls.append("dl:exe")
            return FakeResp(BLOB)
        if url.endswith(exe_name + ".sha256"):
            created_calls.append("dl:sha")
            return FakeResp((FAKE_SHA + "  " + exe_name + "\n").encode())
        raise AssertionError("unexpected URL " + url)

    startfile_args = []
    real_startfile = __import__("os").startfile

    class _Set:
        def get(self, k, d=None): return 0          # no throttle

    tmp = tempfile.mkdtemp(prefix="vgupdmock-")
    lm = LogManager(tmp)                             # real events.jsonl in tmp
    up = U.Updater(tmp, _Set(), lm)

    _ur.urlopen = fake_urlopen
    os.startfile = lambda p, *a, **k: startfile_args.append(str(p))
    try:
        r1 = up.check(force=True)
        assert r1.get("update_available") and r1.get("version") == VER, r1
        r2 = up.download()
        assert r2.get("ok") and r2.get("verified") is True, r2
        assert r2.get("sha256") == FAKE_SHA, r2
        r3 = up.apply()
        assert r3.get("ok") is True, r3
    finally:
        _ur.urlopen = real_urlopen
        os.startfile = real_startfile

    # the .bat that gets spawned must be the env-clearing tombstone swap
    bat = startfile_args[0]
    bat_text = open(bat, encoding="ascii", errors="replace").read()
    assert "set _MEIPASS2=" in bat_text and ".old" in bat_text and "start" in bat_text

    # event order in the real events.jsonl, filtered to this run's dir
    evs = [_json.loads(l) for l in open(os.path.join(tmp, "logs", "events.jsonl"), encoding="utf-8")]
    seq = [e["event"] for e in evs]
    want = ["update_check", "update_available", "update_downloading",
            "update_downloaded", "update_apply", "update_apply_script"]
    at = [seq.index(w) for w in want] if all(w in seq for w in want) else None
    assert at is not None, seq[-10:]
    assert at == sorted(at), f"update events out of order: {seq}"
    # no update_error anywhere in this run's events
    assert "update_error" not in seq, seq
    return True


def test_updater_swap_choreography_sandbox() -> bool:
    """Execute the real swap .bat under cmd.exe with the launcher stubbed
    (start line -> sentinel file, ping waits erased): proves the actual
    rename -> copy -> error-guard -> tombstone-sweep choreography works on
    Windows without launching anything (needs cmd.exe)."""
    import subprocess
    import sys as _s
    import tempfile
    if not sys.platform.startswith("win"):
        return True  # .bat choreography is Windows-only
    _s.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app"))
    import core.updater as U

    class _Log:
        def log(self, *a, **k): pass
        def exception(self, *a, **k): pass
    class _Set:
        def get(self, k, d=None): return 0

    tmp = tempfile.mkdtemp(prefix="vgswap-")
    running = os.path.join(tmp, "app.exe")   # the "frozen" exe slot
    staged = os.path.join(tmp, "staged.exe")
    open(running, "wb").write(b"OLD-MZ")
    open(staged, "wb").write(b"NEW-MZ")

    argv0 = sys.argv[0]
    sys.argv[0] = running                    # pretend this process IS app.exe
    try:
        up = U.Updater(tmp, _Set(), _Log())
        bat = up._spawn_swap(staged)
    finally:
        sys.argv[0] = argv0

    text = open(bat, encoding="ascii", errors="replace").read()
    sentinel = os.path.join(tmp, "SENTINEL")
    # lambda replacement: os paths contain backslashes that re.sub would eat
    stub = re.sub(r'(?m)^start "".*$', lambda m: 'echo started> "' + sentinel + '"', text)
    stub = stub.replace("ping -n 3 127.0.0.1 >nul", "")   # no live runner -> no settle needed
    stub = stub.replace("ping -n 6 127.0.0.1 >nul", "")
    stub_bat = os.path.join(tmp, "swap_stub.bat")
    open(stub_bat, "w", encoding="ascii", errors="replace").write(stub)
    rc = subprocess.run(["cmd", "/c", stub_bat], capture_output=True, text=True).returncode
    assert rc == 0, f"swap .bat exited rc={rc}"

    assert open(running, "rb").read() == b"NEW-MZ", "staged exe was not copied into the slot"
    assert not os.path.exists(running + ".old"), ".old tombstone was not swept"
    assert os.path.exists(os.path.join(tmp, "SENTINEL")), "copy succeeded but start stub never reached"
    return True


def main() -> int:
    tests = {
        "sieve_request_building": test_sieve_request_building,
        "sieve_status_handling": test_sieve_status_handling,
        "sieve_error_mapping": test_sieve_error_mapping,
        "sieve_retry_after": test_sieve_retry_after,
        "sieve_secret_never_reaches_logs": test_sieve_secret_never_reaches_logs,
        "sieve_no_retry_post_on_timeout": test_sieve_never_retries_post_on_timeout,
        "sieve_device_token_mapping": test_sieve_device_token_mapping,
        "sieve_unconfigured_noop": test_sieve_unconfigured_is_noop,
        "sieve_persist_before_poll": test_sieve_persists_before_polling,
        "sieve_file_download": test_sieve_file_download_uses_bearer_and_relative_url,
        "sieve_poll_backoff": test_sieve_poll_backoff,
        "media_store_lru": test_media_store_lru,
        "media_store_downloaded": test_media_store_downloaded_flag,
        "prune_keeps_running": test_prune_keeps_running_jobs,
        "prune_noop_under_limit": test_prune_noop_under_limit,
        "prune_frees_finished": test_prune_frees_finished_jobs,
        "pause_resume_lifecycle": test_pause_resume_lifecycle,
        "page_fallback_scanner": test_page_fallback_scanner,
        "page_fallback_obfuscated": test_page_fallback_obfuscated,
        "sanitize_filename": test_sanitize_filename,
        "unique_stem": test_unique_stem,
        "unique_download_stem": test_unique_download_stem,
        "verify_download": test_verify_download,
        "repair_download": test_repair_download,
        "engine_version_age": test_engine_version_age,
        "analyze_events_engine_age": test_analyze_events_engine_age,
        "analyze_events_login_cookie": test_analyze_events_login_required_cookie_triage,
        "probe_json_blob_guard": test_probe_json_and_blob_guard,
        "title_base_policy": test_title_base_policy,
        "out_template_and_newest_match": test_out_template_and_newest_match,
        "download_stream_fallback_and_dedupe": test_download_stream_fallback_and_dedupe,
        "exclusion_matcher": test_exclusion_matcher,
        "exclusion_transfer": test_exclusion_transfer,
        "pair_sync_guard": test_pair_sync_guard,
        "detector_overlay_button": test_detector_overlay_button,
        "detector_skips_audio_only": test_detector_skips_audio_only,
        "browser_profile_persists": test_browser_profile_persists,
        "browser_profile_clear": test_browser_profile_clear,
        "detector_x_streams": test_detector_x_streams,
        "analyze_events_parse_and_diagnose": test_analyze_events_parsing_and_diagnosis,
        "analyze_events_clean_log": test_analyze_events_clean_log_has_no_known_problem,
        "analyze_events_cli": test_analyze_events_cli_missing_file_and_filter,
        "page_fallback_site_patterns": test_page_fallback_site_patterns,
        "analyze_events_origin": test_analyze_events_origin_split_and_filter,
        "eventlog_origin_tagging": test_eventlog_origin_tagging,
        "analyze_events_zip_input": test_analyze_events_zip_input,
        "analyze_events_zip_without_events": test_analyze_events_zip_without_events,
        "clipboard_url_rules": test_clipboard_url_rules,
        "toolbar_clip_button": test_toolbar_has_clipboard_button_parity,
        "toolbar_favorites_button": test_toolbar_has_favorites_button,
        "updater_version_compare": test_updater_version_compare,
        "version_info_matches_app": test_version_info_matches_app_version,
        "cookie_args_login_required": test_cookie_args_and_login_required,
        "download_path_skeleton": test_download_path_skeleton_match,
        "download_merge_path_guard": test_download_merge_path_and_shared_folder_guard,
        "download_all_one_per_clip": test_download_all_picks_one_per_clip,
        "detected_list_one_card_per_clip": test_detected_list_one_card_per_clip,
        "job_card_clip_name_and_e2e_preflight": test_job_card_clip_name_and_emulator_preflight,
        "updater_asset_and_swap": test_updater_asset_selection_and_swap_bat,
        "updater_swap_choreography": test_updater_swap_choreography_sandbox,
        "updater_mock_flow": test_updater_mock_flow,
    }
    failed = []
    for name, fn in tests.items():
        try:
            results[name] = bool(fn())
        except AssertionError as e:
            results[name] = False
            failed.append((name, str(e)))
        except Exception as e:  # noqa: BLE001
            results[name] = False
            failed.append((name, repr(e)))
        print(f"{'PASS' if results[name] else 'FAIL'}  {name}")

    if failed:
        print("\nFailures:")
        for name, msg in failed:
            print(f"  - {name}: {msg}")
        return 1
    print(f"\nALL {len(tests)} UNIT TESTS PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
