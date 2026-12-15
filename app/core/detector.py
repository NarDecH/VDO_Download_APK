"""In-page video detection, replicating the techniques of the reference
"Video Download Helper" extension (see docs/research.md):

  1. DOM scan        - <video>/<source>/<audio>, og:video meta, JSON-LD VideoObject,
                       <a> links pointing at media files (extension: content scripts)
  2. Network hooks   - wrap window.fetch / XMLHttpRequest so manifest & media
                       requests (m3u8/mpd/mp4...) surface even when no <video>
                       tag exists (extension: *_untrusted.js MAIN-world scripts)
  3. Resource timing - performance entries catch requests made before we hooked
                       (extension: webRequest observer in the service worker)

The script is injected into every page load and re-armed by a watchdog.
Results are reported to Python via window.pywebview.api.report_media(json).
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import tempfile

# v1.9.35: a /vid/avc1/<start>/<end>/ URL is one stream fragment, not a clip
_TWIMG_SEG_RE = re.compile(r"/vid/avc1/\d+/\d+/", re.I)

# Unique globals so re-injection after navigation is idempotent.
DETECT_JS = r"""
(function () {
  if (window.__vgDetect) { window.__vgDetect.scan(); return; }

  const MEDIA_RE = /\.(mp4|m3u8|mpd|webm|mkv|flv|mov|avi|mp3|m4a|aac|ts|3gp)(\?|#|$)/i;
  // v1.9.35: a DASH piece is no clip - never list one
  const M4S_RE = /\.m4s(\?|#|$)/i;
  // v1.9.31 (field log 2026-12-10): an audio-only rendition is not a video -
  // X serves them as /aud/mp4a/0/0/<bitrate>/x.mp4 and /pl/mp4a/...m3u8, and
  // downloading one gave a 781-byte stub. Never list them.
  const AUDIO_ONLY_RE = /\/aud\/|\/mp4a\/|\/audio\/|\.(m4a|mp3|aac|ogg|opus|wav)(\?|#|$)/i;
  // v1.9.35 (field log 2026-12-14): X also exposes single fragments
  // (/vid/avc1/<start>/<end>/... name.mp4 and .m4s). yt-dlp saved one and
  // verify rejected it every time - a range URL is a 3-second piece, and the
  // 0/0 rows are 820-byte init stubs with no picture at all. Drop the range
  // and .m4s shapes, but keep a whole-file .mp4 (and the /pl/ playlist).
  const TWIMG_RE = /^https?:\/\/video\.twimg\.com\//i;
  const TWIMG_SEG_RE = /\/vid\/avc1\/\d+\/\d+\//i;
  function isMediaUrl(u) {
    const s = String(u);
    if (M4S_RE.test(s) || TWIMG_SEG_RE.test(s)) return false;
    return MEDIA_RE.test(s) || TWIMG_RE.test(s);
  }
  const found = new Map();          // url -> report object
  let apiReady = false, pending = [];

  function send(report) {
    if (!report || !report.url) return;
    const key = report.url.slice(0, 400);
    const prev = found.get(key);
    if (prev && JSON.stringify(prev) === JSON.stringify(report)) return;
    found.set(key, report);
    const payload = JSON.stringify({ page: location.href, title: document.title, item: report });
    if (apiReady && window.pywebview && window.pywebview.api) {
      try { window.pywebview.api.report_media(payload); } catch (e) { pending.push(payload); }
    } else pending.push(payload);
    try { window.__vgOnMedia && window.__vgOnMedia(report); } catch (e) {}
  }

  function flush() {
    if (!apiReady && window.pywebview && window.pywebview.api) apiReady = true;
    if (!apiReady) return;
    while (pending.length) { const p = pending.shift(); try { window.pywebview.api.report_media(p); } catch (e) { pending.unshift(p); break; } }
  }
  window.addEventListener('pywebviewready', flush);

  function classify(url, kind) {
    let k = kind;
    if (!k || k === 'media') {
      const ext = (url.match(/\.(mp4|m3u8|mpd|webm|mkv|flv|mov|avi|mp3|m4a|aac|ts|3gp)(\?|#|$)/i) || [])[1];
      k = ext ? ext.toLowerCase() : 'media';
    }
    return k;
  }

  function report(url, kind, extra) {
    if (!url || url.startsWith('javascript:') || url.startsWith('about:')) return;
    if (AUDIO_ONLY_RE.test(url)) return;
    // v1.9.34: a blob: URL exists only inside the page, the engine can never
    // fetch it - keep it out of the list entirely (an unusable row was worse
    // than no row: on X it hid the real streams)
    if (url.startsWith('blob:')) return;
    // v1.9.35: a fragment cannot be downloaded as a clip - drop it here too,
    // because <video src> call sites reach report() without isMediaUrl()
    if (M4S_RE.test(url) || TWIMG_SEG_RE.test(url)) return;
    send(Object.assign({ url: url, kind: classify(url, kind) }, extra || {}));
  }

  // ---- 1. DOM scan ----------------------------------------------------
  function scanDom() {
    try {
      document.querySelectorAll('video, audio').forEach(function (v) {
        const src = v.currentSrc || v.src || (v.querySelector('source') && v.querySelector('source').src);
        if (src) report(src, null, { label: v.tagName.toLowerCase() + ' element', width: v.videoWidth, height: v.videoHeight,
                                     duration: v.duration, poster: findPoster(v) || pagePoster() || '', live: !!v.duration });
      });
      document.querySelectorAll('video source, audio source').forEach(function (s) {
        if (s.src) report(s.src, null, { label: '<source>' });
      });
      ['og:video', 'og:video:url', 'og:video:secure_url', 'twitter:player:stream'].forEach(function (p) {
        const m = document.querySelector('meta[property="' + p + '"], meta[name="' + p + '"]');
        if (m && m.content) report(m.content, null, { label: 'meta ' + p });
      });
      document.querySelectorAll('script[type="application/ld+json"]').forEach(function (s) {
        try {
          const data = JSON.parse(s.textContent);
          (Array.isArray(data) ? data : [data]).forEach(function (d) {
            if (d && d['@type'] === 'VideoObject' && d.contentUrl) report(d.contentUrl, null, { label: 'JSON-LD VideoObject' });
          });
        } catch (e) {}
      });
      document.querySelectorAll('a[href]').forEach(function (a) {
        if (isMediaUrl(a.href)) report(a.href, null, { label: 'link: ' + (a.textContent || '').trim().slice(0, 60) });
      });
    } catch (e) {}
  }

  // ---- 2. fetch / XHR hooks (MAIN-world interception) -------------------
  function installHooks() {
    try {
      if (!window.__vgFetchOrig) {
        window.__vgFetchOrig = window.fetch;
        window.fetch = function (input, init) {
          try {
            const u = (typeof input === 'string') ? input : (input && input.url) || '';
            if (isMediaUrl(u) || /\/(manifest|playlist|master|index)\.(m3u8|mpd)/i.test(u)) {
              report(new URL(u, location.href).href, null, { label: 'network (fetch)', via: 'fetch' });
            }
          } catch (e) {}
          return window.__vgFetchOrig.apply(this, arguments);
        };
      }
      if (!window.XMLHttpRequest.prototype.__vgOpen) {
        const orig = window.XMLHttpRequest.prototype.open;
        window.XMLHttpRequest.prototype.__vgOpen = true;
        window.XMLHttpRequest.prototype.open = function (method, u) {
          try {
            if (isMediaUrl(String(u)) || /\/(manifest|playlist|master|index)\.(m3u8|mpd)/i.test(String(u))) {
              report(new URL(u, location.href).href, null, { label: 'network (xhr)', via: 'xhr' });
            }
          } catch (e) {}
          return orig.apply(this, arguments);
        };
      }
    } catch (e) {}
  }

  // ---- 3. performance resource entries (catch pre-hook requests) --------
  function scanResources() {
    try {
      performance.getEntriesByType('resource').forEach(function (r) {
        if (isMediaUrl(r.name)) {
          // same-origin (or CORS-exposed) responses carry real byte counts
          const size = r.transferSize > 0 ? r.transferSize + r.encodedBodySize : 0;
          report(r.name, null, { label: 'network (timing)', byte_hint: size || '' });
        }
      });
    } catch (e) {}
  }

  // ---- iframe scan ------------------------------------------------------
  // - same-origin / srcdoc frames: reachable -> deep scan their DOM + timing
  // - cross-origin frames (typical embed players): same-origin policy blocks
  //   the inside, so report the embed URL itself - yt-dlp extracts those.
  const EMBED_RE = /embed|player|video|watch|stream|play|media|vod|\/v\/|\/e\//i;
  function scanIframes() {
    try {
      document.querySelectorAll("iframe").forEach(function (f) {
        const src = f.src || "";
        if (src && !/^about:/i.test(src) && EMBED_RE.test(src)) {
          report(src, "embed", { label: "iframe player (yt-dlp สกัดให้)", via: "iframe scan" });
        }
        let doc = null, win = null;
        try {
          win = f.contentWindow;
          doc = f.contentDocument || (win && win.document);
        } catch (e) { doc = null; }
        if (doc) {
          try {
            doc.querySelectorAll("video, audio").forEach(function (v) {
              const s = v.currentSrc || v.src || (v.querySelector("source") && v.querySelector("source").src);
              if (s) report(s, null, { label: "iframe: video element" + (v.videoWidth ? " — " + v.videoWidth + "×" + v.videoHeight : ""),
                                       via: "iframe scan", poster: findPoster(v) || "", width: v.videoWidth || '', height: v.videoHeight || '', duration: v.duration || '' });
            });
            doc.querySelectorAll("video source, audio source").forEach(function (s) {
              if (s.src) report(s.src, null, { label: "iframe: <source>", via: "iframe scan" });
            });
            doc.querySelectorAll("a[href]").forEach(function (a) {
              if (isMediaUrl(a.href)) report(a.href, null, { label: "iframe: link", via: "iframe scan" });
            });
            if (win && win.performance) {
              win.performance.getEntriesByType("resource").forEach(function (r) {
                if (isMediaUrl(r.name)) {
                  const size = r.transferSize > 0 ? r.transferSize + r.encodedBodySize : 0;
                  report(r.name, null, { label: "iframe: network", via: "iframe scan", byte_hint: size || "" });
                }
              });
            }
          } catch (e) {}
        }
      });
      document.querySelectorAll("embed[src], object[data]").forEach(function (o) {
        const u = o.src || o.data;
        if (u && EMBED_RE.test(u)) report(u, "embed", { label: "<" + o.tagName.toLowerCase() + "> player", via: "iframe scan" });
      });
    } catch (e) {}
  }

  // ---- video thumbnails -------------------------------------------------
  // 1. <video poster> (JS property) and <video poster> attributes
  // 2. <img> inside the nearest player container (site thumbnail next to
  //    the player, common on episode pages)
  // 3. og:image / twitter:image / JSON-LD thumbnailUrl metas (site-wide)
  // The posters are usually static CDN images with open CORS (crossorigin
  // not needed - we only use them as an <img src>), so they render in the
  // media panel/sheet without any server-side fetch.
  function findPoster(videoEl) {
    try {
      if (videoEl.getAttribute && videoEl.getAttribute('poster')) return videoEl.getAttribute('poster');
      if (videoEl.poster) return videoEl.poster;
      let node = videoEl, hop = 0;
      while (node && node !== document.body && hop++ < 4) {
        const img = node.querySelector && node.querySelector('img[src]');
        if (img && img.src && img.naturalWidth >= 100) return img.src;
        node = node.parentElement; hop++;
      }
    } catch (e) {}
    return null;
  }
  function pagePoster() {
    try {
      const m = document.querySelector('meta[property="og:image"], meta[name="og:image"],'
        + ' meta[property="twitter:image"], meta[name="twitter:image"]');
      if (m && m.content) return m.content;
      const ld = document.querySelector('script[type="application/ld+json"]');
      if (ld) {
        const d = JSON.parse(ld.textContent);
        const arr = Array.isArray(d) ? d : [d];
        for (const x of arr) if (x && (x.thumbnailUrl || x.image)) return x.thumbnailUrl || x.image;
      }
    } catch (e) {}
    return null;
  }

  // ---- floating download button over the playing video (v1.9.31) --------
  // Twin of the Android Detector.INJECT_JS button: the media panel lists
  // every URL the page hides, and this button puts the download action on the
  // video the user is watching. Only a real http(s) source gets a button a
  // blob:/MSE player has no URL the engine can reach. Same-origin iframes get
  // their own button (position:fixed is relative to the frame's viewport).
  const BTN_ID = '__vg_dl_btn';
  // v1.9.36: X plays through blob:/MSE, so the <video> has no URL the engine
  // can fetch. Fall back to the post URL there - yt-dlp extracts the clip
  // itself, the same way it does for an embed page.
  // Only a single-post page is safe: a feed or profile URL would make the
  // engine grab some other clip, so those pages keep the old behaviour.
  const PAGE_FALLBACK_RE = /^https?:\/\/(?:www\.)?(?:x|twitter)\.com\/(?:[A-Za-z0-9_]+|i)\/status\/\d+/i;
  function pageUrlFor() {
    try {
      return location.href.split('#')[0].replace(/\/(video|photo|analytics)\/\d+\/?$/, '');
    } catch (e) { return ''; }
  }
  // v1.9.36: the manifest the player itself fetched. X hides some posts
  // (NSFW / age-gated) from yt-dlp's guest extraction, so the button sends
  // this stream along and Python retries with it when the page URL fails.
  function mediaIdOf(v) {
    try {
      const poster = (v && (v.poster || v.getAttribute('poster'))) || '';
      const m = poster.match(/\/(?:amplify_video|ext_tw_video)_thumb\/(\d+)\//);
      return m ? m[1] : '';
    } catch (e) { return ''; }
  }
  // v1.9.37: a post can hold several clips. The poster names the clip's media
  // id, so the master with that id is the clip that is playing. A resolution
  // match comes second; otherwise the caller keeps the post URL.
  function playedStream(v) {
    try {
      const pid = mediaIdOf(v);
      const w = (v && v.videoWidth) || 0, h = (v && v.videoHeight) || 0;
      let master = '', exact = '', newest = '', pidMaster = '', pidAny = '', exactId = '';
      const masters = {};
      found.forEach(function (rep) {
        const u = (rep && rep.url) || '';
        if (!/\.m3u8(\?|#|$)/i.test(u)) return;
        newest = u;                       // Map keeps insertion order
        const mid = (u.match(/\/(?:amplify_video|ext_tw_video)\/(\d+)\//) || [])[1] || '';
        const isMaster = !/\/avc1\/\d+x\d+\//i.test(u);
        if (isMaster) {
          master = u;                     // master playlist = video + audio
          if (mid) masters[mid] = u;
        }
        if (pid && mid === pid) { if (isMaster) pidMaster = u; else if (!pidAny) pidAny = u; }
        if (!isMaster && w && h && u.indexOf('/avc1/' + w + 'x' + h + '/') >= 0) {
          exact = u;
          if (mid) exactId = mid;
        }
      });
      if (pidMaster) return { url: pidMaster, matched: true };
      if (pidAny) return { url: pidAny, matched: false };
      if (exact && exactId && masters[exactId]) return { url: masters[exactId], matched: true };
      return { url: master || exact || newest, matched: false };
    } catch (e) { return { url: '', matched: false }; }
  }
  function ovKind(u) {
    const m = String(u).match(/\.(m3u8|mpd)(\?|#|$)/i);
    return m ? m[1].toLowerCase() : 'media';
  }
  function pickVideo(doc, win) {
    let best = null, bestArea = 0, play = null, playArea = 0;
    try {
      doc.querySelectorAll('video').forEach(function (v) {
        const r = v.getBoundingClientRect();
        if (r.width < 120 || r.height < 90) return;
        const vh = (win && win.innerHeight) || 0;
        if (vh > 0 && (r.bottom <= 0 || r.top >= vh)) return;
        let hidden = false;
        try { hidden = win.getComputedStyle(v).display === 'none' || win.getComputedStyle(v).visibility === 'hidden'; } catch (e) {}
        if (hidden) return;
        const area = r.width * r.height;
        if (area > bestArea) { best = v; bestArea = area; }
        // v1.9.37: stacked players (multi-clip post) share one box - the playing one wins
        if (!v.paused && area > playArea) { play = v; playArea = area; }
      });
    } catch (e) {}
    if (play && playArea * 2 >= bestArea) return play;
    return best;
  }
  function positionOverlay(doc, win) {
    const btn = doc.getElementById(BTN_ID);
    if (!btn) return;
    const v = pickVideo(doc, win);
    const src = v ? (v.currentSrc || v.src || '') : '';
    let target = src, kind = '', stream = '';
    if (v && /^blob:/i.test(src) && PAGE_FALLBACK_RE.test(location.href)) {
      const page = pageUrlFor();
      const ps = playedStream(v);
      // v1.9.37: the clip that is playing wins over the whole post - a post
      // with several clips must not download its other videos
      if (ps.matched) { target = ps.url; kind = 'hls'; stream = ps.url; }
      else if (page) { target = page; kind = 'embed'; stream = ps.url; }
    }
    if (!v || !target || !/^https?:/i.test(target) || M4S_RE.test(target) || TWIMG_SEG_RE.test(target)) {
      btn.style.display = 'none';
      btn.__vgUrl = '';
      btn.__vgKind = '';
      btn.__vgStream = '';
      return;
    }
    const r = v.getBoundingClientRect();
    const vw = (win && win.innerWidth) || 0;
    btn.__vgUrl = target;
    btn.__vgKind = kind;
    btn.__vgStream = stream;
    btn.style.left = Math.max(8, Math.min(vw - 62, r.left + 8)) + 'px';
    // 52px clears the injected toolbar (44px) when the player sits at the top
    btn.style.top = Math.max(52, r.top + 8) + 'px';
    btn.style.display = 'flex';
  }
  // one bridge call for every frame; the top page owns the pywebview api
  window.__vgOverlayTap = function (u, page, title, kind, stream) {
    if (!u) return;
    window.__vgOverlayClick = u;
    const api = window.pywebview && window.pywebview.api;
    if (!api || !api.download_start) return;
    try {
      api.download_start({ url: u, kind: kind || ovKind(u), page_url: page || location.href,
        referrer: '', title: title || document.title, page_title: document.title,
        fallback_url: stream || '' });
    } catch (e) {}
  };
  function ovInstall(doc, win) {
    if (!doc || !doc.body) return;
    let btn = doc.getElementById(BTN_ID);
    if (!btn) {
      btn = doc.createElement('div');
      btn.id = BTN_ID;
      // v1.9.36: round icon button (was a text pill) - one tap target that sits
      // on the playing video and hides as little of the picture as possible
      btn.innerHTML = '<svg width="22" height="22" viewBox="0 0 24 24" fill="none"' +
        ' stroke="#fff" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"' +
        ' aria-hidden="true"><path d="M12 4v11"/><path d="M7 10l5 5 5-5"/><path d="M4 20h16"/></svg>';
      btn.setAttribute('role', 'button');
      btn.setAttribute('aria-label', 'ดาวน์โหลดวิดีโอ');
      btn.title = '⬇ ดาวน์โหลดวิดีโอที่กำลังเล่น';
      btn.style.cssText = 'position:fixed;z-index:2147483647;display:none;' +
        'align-items:center;justify-content:center;width:46px;height:46px;padding:0;border-radius:50%;' +
        'background:rgba(22,163,74,.92);color:#fff;font:bold 13px/1.2 sans-serif;' +
        'box-shadow:0 3px 10px rgba(0,0,0,.45);border:1px solid rgba(255,255,255,.35);' +
        'cursor:pointer;user-select:none;transition:transform .15s,background .15s;';
      btn.addEventListener('click', function (e) {
        e.preventDefault();
        e.stopPropagation();
        const u = btn.__vgUrl || '';
        if (!u) return;
        try { window.top.__vgOverlayTap(u, window.top.location.href, window.top.document.title, btn.__vgKind || '', btn.__vgStream || ''); }
        catch (err) { window.__vgOverlayTap(u, location.href, document.title, btn.__vgKind || '', btn.__vgStream || ''); }
      }, true);
      try { doc.body.appendChild(btn); } catch (e) { return; }
    }
    positionOverlay(doc, win);
  }
  function installOverlay() {
    ovInstall(document, window);
    try {
      document.querySelectorAll('iframe').forEach(function (f) {
        let doc = null, win = null;
        try { win = f.contentWindow; doc = f.contentDocument || (win && win.document); } catch (e) { doc = null; }
        if (doc && win) ovInstall(doc, win);
      });
    } catch (e) {}
  }

  // ---- orchestrator -----------------------------------------------------
  let scanCount = 0;
  window.__vgDetect = {
    scan: function (reason) {
      scanCount++;
      installHooks(); scanDom(); scanResources(); scanIframes(); installOverlay(); flush();
      // deep scan can be requested from the toolbar button
      return scanCount;
    }
  };

  installHooks();
  window.__vgDetect.scan('initial');
  setInterval(function () { window.__vgDetect.scan('periodic'); }, 3000);
})();
"""

# Floating toolbar + panel UI injected into every page (Shadow DOM isolated).
TOOLBAR_JS = r"""
(function () {
  if (window.__vgToolbar) { window.__vgToolbar.sync(); return; }

  const host = document.createElement('div');
  host.id = 'vg-toolbar-host';
  host.style.cssText = 'position:fixed;top:0;left:0;right:0;z-index:2147483646;pointer-events:none;';
  const shadow = host.attachShadow({ mode: 'open' });
  shadow.innerHTML = `
  <style>
    .bar{pointer-events:auto;display:flex;align-items:center;gap:6px;height:44px;padding:0 10px;
         background:linear-gradient(90deg,#0f1729,#16213e);color:#e8ecf4;font:13px/1 'Segoe UI',system-ui,sans-serif;
         box-shadow:0 2px 10px rgba(0,0,0,.35);border-bottom:1px solid #2a3a5c}
    .logo{width:22px;height:22px;border-radius:6px;background:linear-gradient(135deg,#ff5f6d,#ffc371);
          display:flex;align-items:center;justify-content:center;font-size:12px}
    button{all:unset;cursor:pointer;padding:5px 9px;border-radius:7px;font:inherit;color:#cdd6e6}
    button:hover{background:#243354;color:#fff}
    .urlbox{flex:1;display:flex;align-items:center;gap:4px;background:#0b1120;border:1px solid #2a3a5c;border-radius:8px;padding:4px 8px}
    input{all:unset;flex:1;color:#e8ecf4;font:inherit;font-size:12.5px}
    .badge{background:#ef4444;color:#fff;border-radius:9px;padding:1px 7px;font-size:11px;font-weight:700;display:none}
    .btn-dl{background:#16a34a!important;color:#fff!important;font-weight:600}
    .btn-dl:hover{background:#15803d!important}
    .panel{pointer-events:auto;display:none;position:absolute;top:46px;right:10px;width:400px;max-height:60vh;overflow:auto;
           background:#0f1729;border:1px solid #2a3a5c;border-radius:12px;box-shadow:0 12px 40px rgba(0,0,0,.5);color:#e8ecf4;
           font:13px/1.45 'Segoe UI',system-ui,sans-serif;padding:10px}
    .panel h4{margin:4px 6px 8px;font-size:13px;color:#93a4c3}
    .item{border:1px solid #233152;border-radius:9px;padding:8px;margin-bottom:7px;background:#131c33;display:flex;gap:8px;align-items:flex-start}
    .item .thumb{width:74px;height:44px;flex:0 0 74px;border-radius:6px;overflow:hidden;background:#0b1120;
                 display:flex;align-items:center;justify-content:center;font-size:20px;color:#33477a}
    .item .thumb img{width:100%;height:44px;object-fit:cover;display:block}
    .item .body{flex:1;min-width:0}
    .item b{display:block;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;color:#f1f5f9}
    .item small{color:#7d8db1;word-break:break-all}
    .row{display:flex;gap:6px;margin-top:6px;align-items:center;flex-wrap:wrap}
    .dlbtn{background:#16a34a;color:#fff;border-radius:7px;padding:4px 10px;font-weight:600;cursor:pointer;border:0;font-size:12px}
    .dlbtn.again{background:#2563eb}
    .fmtbtn{background:#243354;color:#cdd6e6;border-radius:6px;padding:3px 8px;cursor:pointer;border:0;font-size:11.5px}
    .fmtbtn:hover{background:#33477a}
    .fmts{display:none;margin-top:6px}
    .empty{color:#5c6b8c;text-align:center;padding:14px 0}
    .spin{display:inline-block;width:12px;height:12px;border:2px solid #64748b;border-top-color:#e2e8f0;border-radius:50%;
          animation:s .7s linear infinite;vertical-align:-2px;margin-right:5px}
    @keyframes s{to{transform:rotate(360deg)}}
  </style>
  <div class="bar">
    <span class="logo">▼</span>
    <button data-act="back"  title="Back">←</button>
    <button data-act="fwd"   title="Forward">→</button>
    <button data-act="reload" title="Reload">⟳</button>
    <div class="urlbox"><input spellcheck="false" placeholder="ป้อน URL แล้วกด Enter"></div>
    <button data-act="clip" title="Go straight to the URL on the clipboard">📋</button>
    <button data-act="fav" title="บันทึกหน้านี้เป็นเว็บโปรด (คลิกซ้ำเพื่ออัปเดตชื่อ) — กดค้างเพื่อดูรายการ">★ บันทึกเว็บ</button>
    <button data-act="detect" title="Scan this page for videos">🔍 ตรวจหาวิดีโอ</button>
    <button data-act="panel"  title="Videos found">🎬 วิดีโอ <span class="badge">0</span></button>
    <button data-act="ctrl"   title="Downloads / Logs / Settings">⚙️</button>
  </div>
  <div class="panel" id="vgp">
    <h4>🎬 วิดีโอที่ตรวจพบในหน้านี้</h4>
    <div id="vgl"><div class="empty">ยังไม่พบวิดีโอ — กด "ตรวจหาวิดีโอ" หรือเล่นวิดีโอก่อนสักครู่</div></div>
  </div>
  <!-- v1.9.21: favorites panel - opened by LONG-PRESS on ★ (click still saves) -->
  <div class="panel" id="vgf">
    <h4>★ เว็บโปรด</h4>
    <div id="vgfl"><div class="empty">กำลังโหลด...</div></div>
  </div>`;

  document.documentElement.appendChild(host);
  const $ = (s) => shadow.querySelector(s);
  const badge = $('.badge'), panel = $('#vgp'), list = $('#vgl'), urlbox = $('input');
  const favPanel = $('#vgf'), favBox = $('#vgfl');
  const pyapi = () => window.pywebview && window.pywebview.api;

  // v1.9.21: long-press the ★ button -> open the favorites panel; a plain
  // click still saves/refreshes. pointerdown+timer (450ms) so touch and
  // mouse behave the same; the follow-up click event is swallowed.
  const favBtn = $('button[data-act=fav]');
  let favHold = false, favTimer = null;
  const favReset = () => { if (favTimer) { window.clearTimeout(favTimer); favTimer = null; } };
  favBtn.addEventListener('pointerdown', function () {
    favHold = false;
    favTimer = window.setTimeout(function () {
      favHold = true;
      panel.style.display = 'none';
      favPanel.style.display = 'block';
      renderFavs();
    }, 450);
  });
  ['pointerup', 'pointerleave', 'pointercancel'].forEach(function (ev) { favBtn.addEventListener(ev, favReset); });

  // v1.9.21: render the favorites list in-page (เปิด web / ลบ); data comes
  // from the Python store so remove() keeps Control Center in sync via
  // favorites_changed pushes
  function renderFavs() {
    const api = pyapi(); if (!api || !favBox) return;
    api.favorite_list().then(function (res) {
      const items = res || [];
      if (!items.length) {
        favBox.innerHTML = '<div class="empty">ยังไม่มีรายการ — เปิดเว็บที่ชอบแล้วกด ★ บันทึกเว็บ</div>';
        return;
      }
      favBox.innerHTML = '';
      items.slice(0, 50).forEach(function (f) {
        const it = document.createElement('div'); it.className = 'item';
        it.innerHTML = '<div class="body"><b></b><small></small><div class="row"></div></div>';
        it.querySelector('b').textContent = f.title || f.url;
        it.querySelector('small').textContent = f.url;
        const row = it.querySelector('.row');
        const open = document.createElement('button'); open.className = 'dlbtn'; open.textContent = '🌐 เปิด';
        open.onclick = function () { favPanel.style.display = 'none'; location.href = f.url; };
        const copy = document.createElement('button'); copy.className = 'fmtbtn'; copy.textContent = '📋 คัดลอก';
        copy.onclick = function () { try { navigator.clipboard.writeText(f.url); } catch (e) {} };
        const rm = document.createElement('button'); rm.className = 'fmtbtn'; rm.textContent = '🗑 ลบ';
        rm.onclick = function () {
          pyapi().favorite_remove(f.url).then(function () { renderFavs(); });
        };
        row.appendChild(open); row.appendChild(copy); row.appendChild(rm);
        it.appendChild(row);
        favBox.appendChild(it);
      });
    });
  }

  shadow.addEventListener('click', function (e) {
    const b = e.target.closest('button'); if (!b) return;
    const act = b.getAttribute('data-act');
    // navigation stays INSIDE the page on purpose: calling pywebview.api for
    // something that navigates races the return-value callback (the page is
    // gone before Python delivers the result) and throws TypeErrors.
    if (act === 'back') { history.back(); return; }
    if (act === 'fwd') { history.forward(); return; }
    if (act === 'reload') { location.reload(); return; }
    if (act === 'detect') { pyapi() && pyapi().detect_now(); badge.textContent = '...'; return; }
    // v1.9.4: 📋 clipboard - read the URL on the Python side (WebView2's own
    // navigator.clipboard needs an unreliable permission prompt) and ONLY
    // put it into the urlbox; navigation stays an in-page action (Enter) so
    // it never races the pywebview return-value callback like back/fwd/reload
    if (act === 'clip') {
      if (!pyapi()) return;
      // v1.9.4.1 (user request): go IMMEDIATELY, no Enter needed. Navigation
      // happens in-page after the peek result returns (same location.href
      // pattern as data-open), never inside the pywebview callback itself.
      badge.textContent = '...';
      pyapi().open_clipboard('peek').then(function (r) {
        if (r && r.ok) { urlbox.value = r.url; location.href = r.url; return; }
        badge.textContent = '📋 ' + ((r && r.error) || 'ไม่ทราบสาเหตุ').slice(0, 16);
        window.setTimeout(function () { badge.textContent = ''; }, 2500);
      });
      return;
    }
    if (act === 'panel') { panel.style.display = panel.style.display === 'block' ? 'none' : 'block'; return; }
    // v1.9.21: save this page as a favorite - url/title come from the page
    // (location.href already carries any in-page#nav change), the Python
    // side only stores/refreshes the entry; navigation-free action so it
    // never races a pywebview return-value callback
    if (act === 'fav') {
      if (favHold) { favHold = false; return; }   // long-press already opened the panel
      if (!pyapi()) return;
      pyapi().favorite_add({ url: location.href, title: document.title || '' }).then(function (r) {
        if (r && r.ok) {
          badge.textContent = '★ ' + (r.total != null ? r.total : '');
          window.setTimeout(function () { badge.textContent = window.__vgCount ? String(window.__vgCount) : ''; }, 2500);
        } else {
          badge.textContent = '★ ' + ((r && r.error) || 'ไม่สำเร็จ').slice(0, 14);
        }
      });
      return;
    }
    if (act === 'ctrl') { pyapi() && pyapi().show_control(); return; }
    // open an iframe embed page as the top-level page (in-page navigation)
    if (b.hasAttribute('data-open')) {
      try { location.href = decodeURIComponent(b.getAttribute('data-open')); } catch (e) {}
      return;
    }
    if (b.classList.contains('dlbtn')) {
      var dlurl = decodeURIComponent(b.getAttribute('data-url'));
      // v1.3.6 (Android parity): blob: URLs live only inside the page - the
      // engine cannot fetch them; tell the user to pick a real link instead
      if (dlurl.toLowerCase().indexOf('blob:') === 0) {
        badge.textContent = 'blob: ใช้ไม่ได้';
        window.setTimeout(function () { badge.textContent = ''; }, 2500);
        panel.style.display = 'none'; return;
      }
      pyapi() && pyapi().download_start({ url: dlurl,
        kind: classifyKind(dlurl), page_url: decodeURIComponent(b.getAttribute('data-ref') || ''), referrer: '',
        title: document.title || '', page_title: document.title || '' });
      panel.style.display = 'none'; return;
    }
    if (b.classList.contains('fmtbtn')) {
      const box = b.parentElement.parentElement.querySelector('.fmts');
      if (!box) return;
      if (box.dataset.loaded === '1') { box.style.display = box.style.display === 'block' ? 'none' : 'block'; return; }
      box.innerHTML = '<span class="spin"></span> กำลังค้นหารูปแบบ/คุณภาพ...'; box.style.display = 'block';
      const url = decodeURIComponent(b.getAttribute('data-url'));
      pyapi().get_formats(url, '').then(function (r) {
        box.dataset.loaded = '1'; box.innerHTML = '';
        if (!r.ok) { box.innerHTML = '<small style="color:#f87171">ค้นหาไม่สำเร็จ: ' + (r.error || '').slice(0, 120) + '</small>'; return; }
        (r.formats || []).slice(0, 14).forEach(function (f) {
          const btn = document.createElement('button'); btn.className = 'fmtbtn';
          btn.textContent = [f.id, f.ext, f.res, f.tbr ? Math.round(f.tbr) + 'k' : '', f.size ? (f.size / 1048576).toFixed(1) + 'MB' : ''].filter(Boolean).join(' · ');
          btn.onclick = function () { pyapi().download_start({ url: url, format_id: f.id, title: r.title || '', kind: 'media', referrer: '',
            page_title: document.title || '' }); panel.style.display = 'none'; };
          box.appendChild(btn);
        });
        if (!(r.formats || []).length) box.innerHTML = '<small style="color:#fbbf24">ไม่พบรูปแบบรายการ — ใช้ปุ่มดาวน์โหลดอัตโนมัติแทน</small>';
      });
      return;
    }
  });
  function classifyKind(u) { const m = decodeURIComponent(u).match(/\.(m3u8|mpd)(\?|#|$)/i); return m ? m[1].toLowerCase() : 'media'; }
  urlbox.addEventListener('keydown', function (e) {
    if (e.key !== 'Enter' || !urlbox.value.trim()) return;
    const v = urlbox.value.trim();
    let u;
    if (/^https?:\/\//i.test(v) || /^file:\/\//i.test(v)) u = v;
    else if (/^(localhost|127\.)/i.test(v) || (v.includes('.') && !v.includes(' '))) u = 'https://' + v;
    else u = 'https://duckduckgo.com/?q=' + encodeURIComponent(v);
    location.href = u;   // in-page navigation, no pywebview callback involved
    urlbox.blur();
  });
  document.addEventListener('click', function (e) {
    if (!host.contains(e.target) && e.target !== host && !host.shadowRoot.contains(e.target)) {
      /* allow panel to stay open while interacting with it; close on page clicks */ if (panel.style.display === 'block' && !e.target.closest('#vg-toolbar-host')) panel.style.display = 'none';
    }
  }, true);

  window.__vgToolbar = {
    sync: function () { urlbox.value = location.href; },
    media: function (rep) { __vgToolbar.render(rep); window.__vgCount = (window.__vgCount || 0) + 1;
      badge.style.display = 'inline-block'; badge.textContent = String(window.__vgCount); },
    // v1.9.35: Python marked this URL as downloaded -> repaint its button
    markDone: function (url) {
      try {
        const key = String(url || '').slice(0, 200);
        if (!key) return;
        const it = list.querySelector('[data-key="' + CSS.escape(key) + '"]');
        if (!it) return;
        const b = it.querySelector('.dlbtn');
        if (!b) return;
        b.classList.add('again'); b.textContent = '🔁 โหลดอีกครั้ง';
      } catch (e) {}
    },
    render: function (rep) {
      const empty = list.querySelector('.empty'); if (empty) empty.remove();
      const existing = list.querySelector('[data-key="' + CSS.escape(rep.url.slice(0, 200)) + '"]');
      const div = existing || document.createElement('div');
      div.className = 'item'; div.dataset.key = rep.url.slice(0, 200);
      const label = (rep.label || rep.kind || 'video');
      const q = rep.width && rep.height ? rep.width + '×' + rep.height : '';
      const sizeTxt = rep.size ? ' · ~' + fmtMB(rep.size) : '';
      const thumb = rep.poster
        ? '<img src="' + escAttr(rep.poster.replace(/"/g, '%22')) + '" onerror="this.parentElement.textContent=\'🎬\'" alt="" referrerpolicy="no-referrer">'
        : '🎬';
      // v1.9.35: a link that was downloaded before gets a blue button that
      // says "โหลดอีกครั้ง" so the user knows the file is already on disk
      const done = rep.downloaded === true;
      div.innerHTML = '<div class="thumb">' + thumb + '</div><div class="body">' +
        '<b>' + label + (q ? ' — ' + q : '') + '</b><small>' + sizeTxt + (sizeTxt ? ' · ' : '') + rep.url.slice(0, 160) + '</small>' +
        '<div class="row">' +
        '<button class="dlbtn' + (done ? ' again' : '') + '" data-url="' + encodeURIComponent(rep.url) + '" data-ref="' + encodeURIComponent(location.href) + '">' + (done ? '🔁 โหลดอีกครั้ง' : '⬇ ดาวน์โหลด') + '</button>' +
        '<button class="fmtbtn" data-url="' + encodeURIComponent(rep.url) + '">รูปแบบ/คุณภาพ</button>' +
        (rep.kind === 'embed' ? '<button class="fmtbtn" data-open="' + encodeURIComponent(rep.url) + '" title="เปิดหน้า embed นี้เป็นหน้าหลัก แล้วสแกนวิดีโอต่อ">🌐 เปิดหน้า embed</button>' : '') +
        '</div>' +
        '<div class="fmts"></div></div>';
      list.prepend(div);
    }
  };
  function fmtMB(b) {
    b = Number(b) || 0;
    if (b >= 1073741824) return (b / 1073741824).toFixed(2) + ' GB';
    if (b >= 1048576) return (b / 1048576).toFixed(1) + ' MB';
    if (b >= 1024) return Math.round(b / 1024) + ' KB';
    return b + ' B';
  }
  function escAttr(s) { return String(s).replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c])); }
  window.__vgToolbar.sync();
})();
"""

def _js_is_valid(js: str) -> tuple[bool, str]:
    """Best-effort JS syntax validation of an injected script.

    Uses `node --check` when Node.js is available; otherwise falls back to
    cheap structural checks (balanced braces + IIFE wrapper present) which
    catch the most common breakage from hand-editing these big strings.
    """
    node = shutil.which("node")
    if node:
        fd, path = tempfile.mkstemp(suffix=".js")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(js)
            out = subprocess.run(
                [node, "--check", path],
                capture_output=True, text=True, timeout=30,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if out.returncode != 0:
                return False, (out.stderr or "node --check failed").strip()[-500:]
            return True, ""
        except Exception as e:
            return False, repr(e)
        finally:
            try:
                os.remove(path)
            except OSError:
                pass
    # No Node.js: cheap structural sanity checks (brace balance + IIFE head).
    if js.count("{") != js.count("}"):
        return False, "unbalanced braces"
    if "(function ()" not in js:
        return False, "missing IIFE wrapper"
    return True, "node not available - structural checks only"


_ANDROID_DETECTOR_KT = os.path.join(
    os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    "android", "app", "src", "main", "java", "com", "vdograbber", "app", "Detector.kt",
)


def _android_inject_js() -> str:
    """Extract the INJECT_JS raw string from the Kotlin source.

    The Android detector lives in a .kt file, so it cannot be imported as a
    Python module - parse the triple-quoted raw string out of the text and
    unescape the Kotlin `${'$'}` dollar-sign escape.
    """
    with open(_ANDROID_DETECTOR_KT, "r", encoding="utf-8") as f:
        src = f.read()
    m = re.search(r'val INJECT_JS: String = """(.*?)"""\.trimIndent', src, re.S)
    if not m:
        raise ValueError("INJECT_JS not found in Detector.kt")
    return m.group(1).replace("${'$'}", "$")


def check_pair_sync() -> dict:
    """Guard that keeps the detector twins in lockstep (AGENTS.md rule).

    Both sides must (a) synthesize syntactically valid JS and (b) declare the
    same feature markers, so a one-sided feature change fails fast in the
    selftest instead of silently degrading the Android app.
    """
    if not os.path.exists(_ANDROID_DETECTOR_KT):
        # Frozen exe bundles only app/ - the pair guard is a dev-time check.
        return {"ok": True, "checks": {}, "markers": {}, "skipped": "source tree not bundled (frozen run)"}

    ANDROID_INJECT_JS = _android_inject_js()

    checks: dict[str, bool] = {}
    ok_desktop, err_desktop = _js_is_valid(DETECT_JS)
    checks["desktop_js_valid"] = ok_desktop

    ok_android, err_android = _js_is_valid(ANDROID_INJECT_JS)
    checks["android_js_valid"] = ok_android

    # v1.9.31: the floating download button must exist on both sides too
    markers = ["scanIframes", "EMBED_RE", "MEDIA_RE", "contentDocument",
               "__vg_dl_btn", "ovInstall", "__vgOverlayTap", "PAGE_FALLBACK_RE",
               "playedStream", "fallback_url", "__vgKind", "AUDIO_ONLY_RE",
               "TWIMG_RE", "TWIMG_SEG_RE", "M4S_RE", "isMediaUrl"]
    dm = {m: (m in DETECT_JS) for m in markers}
    am = {m: (m in ANDROID_INJECT_JS) for m in markers}
    checks["marker_parity"] = dm == am

    ok = all(checks.values())
    return {
        "ok": ok,
        "checks": checks,
        "markers": {m: {"desktop": dm[m], "android": am[m]} for m in markers},
        "error": "" if ok else "; ".join(filter(None, [err_desktop, err_android])),
    }


def build_report(payload_json: str, page_url: str = "") -> dict | None:
    """Validate + normalize a report coming from the page. Returns dict or None."""
    try:
        data = json.loads(payload_json)
        item = data.get("item") or {}
        url = str(item.get("url") or "").strip()
        # v1.9.34: blob: lives only inside the page - never list what the
        # engine cannot fetch (X listed an MSE player instead of its streams)
        if not url or not url.startswith("http"):
            return None
        # v1.9.35: a /vid/avc1/<n>/<m>/ fragment or a .m4s file is a 3-second
        # piece (or an 820-byte init stub) - the engine cannot use it. A whole
        # clip .mp4 and the /pl/ .m3u8 playlist stay.
        head = url.split("?", 1)[0].split("#", 1)[0]
        if head.lower().endswith(".m4s") or _TWIMG_SEG_RE.search(head):
            return None
        # v1.9.31/v1.9.35: X's audio-only rendition (/aud/, /mp4a/) is no video
        if "/aud/" in head or "/mp4a/" in head:
            return None
        # poster/byte_hint are optional metadata for the thumbnail + size
        # display (v1.9.19); absent on every legacy report path
        poster = str(item.get("poster") or "").strip()
        try:
            byte_hint = int(item.get("byte_hint") or 0)
        except (TypeError, ValueError):
            byte_hint = 0
        return {
            "url": url,
            "kind": str(item.get("kind") or "media"),
            "label": str(item.get("label") or "")[:120],
            "width": item.get("width"), "height": item.get("height"),
            "duration": item.get("duration"),
            "poster": poster[:600],
            "byte_hint": byte_hint,
            "via": str(item.get("via") or item.get("label") or ""),
            "page_url": str(data.get("page") or page_url),
            "page_title": str(data.get("title") or "")[:200],
            "first_seen": None,  # stamped by caller
        }
    except (json.JSONDecodeError, TypeError, AttributeError):
        return None
