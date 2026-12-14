package com.vdograbber.app

import org.json.JSONObject

/**
 * In-page video detection JS - the Android twin of app/core/detector.py.
 * 1) DOM scan (video/source/audio tags, og:video meta, JSON-LD, media links)
 * 2) fetch/XHR hooks for m3u8/mpd/mp4 requests (MAIN world)
 * 3) performance resource-timing entries
 * 4) iframe scan - same-origin/srcdoc frames are scanned deep; cross-origin
 *    embed players are reported as kind "embed" so the UI can offer "open
 *    embed page" (navigating there surfaces the real video URLs).
 * Keep this in sync with DETECT_JS whenever either side changes - including
 * the floating download button over the playing <video> (v1.9.31), which the
 * desktop twin also draws and which reaches videos inside same-origin frames.
 * Results go to the AndroidBridge.reportMedia JSON interface.
 */
object Detector {

    val INJECT_JS: String = """
    (function () {
      if (window.__vgDetect) { window.__vgDetect.scan(); return; }
      const MEDIA_RE = /\.(mp4|m3u8|mpd|webm|mkv|flv|mov|avi|mp3|m4a|aac|ts|3gp)(\?|#|${'$'})/i;
      // v1.9.35: a DASH piece is no clip - never list one
      const M4S_RE = /\.m4s(\?|#|${'$'})/i;
      // v1.9.31 (field log 2026-12-10): an audio-only rendition is not a video -
      // X serves them as /aud/mp4a/0/0/<bitrate>/x.mp4 and /pl/mp4a/...m3u8, and
      // downloading one gave a 781-byte stub. Never list them.
      const AUDIO_ONLY_RE = /\/aud\/|\/mp4a\/|\/audio\/|\.(m4a|mp3|aac|ogg|opus|wav)(\?|#|${'$'})/i;
      // v1.9.35 (twin of the desktop rule): X also exposes single fragments
      // (/vid/avc1/<start>/<end>/... name.mp4 and .m4s). A range URL is a
      // 3-second piece and the 0/0 rows are init stubs, so a download of one
      // always fails verify. Drop those shapes, keep a whole-file .mp4.
      const TWIMG_RE = /^https?:\/\/video\.twimg\.com\//i;
      const TWIMG_SEG_RE = /\/vid\/avc1\/\d+\/\d+\//i;
      function isMediaUrl(u) {
        const s = String(u);
        if (M4S_RE.test(s) || TWIMG_SEG_RE.test(s)) return false;
        return MEDIA_RE.test(s) || TWIMG_RE.test(s);
      }
      const EMBED_RE = /embed|player|video|watch|stream|play|media|vod|\/v\/|\/e\//i;
      const seen = new Set();

      function report(url, kind, label, extra) {
        try {
          if (!url || url.startsWith('javascript:') || url.startsWith('about:')) return;
          const abs = new URL(url, location.href).href;
          if (seen.has(abs)) return;
          if (AUDIO_ONLY_RE.test(abs)) return;
          // v1.9.34: blob: exists only inside the page - the engine cannot
          // fetch it, so it must not take a row in the sheet (on X it hid
          // the real streams)
          if (abs.startsWith('blob:')) return;
          if (!isMediaUrl(abs) && kind !== 'embed') return;
          seen.add(abs);
          const ext = kind || (abs.match(MEDIA_RE) || [])[1] || 'media';
          const o = {
            url: abs, kind: ext.toLowerCase(), label: label || '',
            page: location.href, title: document.title
          };
          // v1.9.19: thumbnail + size estimate for the media sheet (keys kept
          // OPTIONAL so all other call sites stay unchanged)
          if (extra) { if (extra.poster) o.poster = extra.poster; if (extra.byte_hint) o.byte_hint = extra.byte_hint;
            if (extra.width) o.width = extra.width; if (extra.height) o.height = extra.height; }
          AndroidBridge.reportMedia(JSON.stringify(o));
        } catch (e) {}
      }

      function scanDom() {
        try {
          document.querySelectorAll('video, audio').forEach(function (v) {
            const src = v.currentSrc || v.src || (v.querySelector('source') && v.querySelector('source').src);
            if (src) report(src, null, v.tagName.toLowerCase() + ' element ' +
              (v.videoWidth ? (v.videoWidth + 'x' + v.videoHeight) : ''), {
                poster: findPoster(v) || pagePoster() || '',
                width: v.videoWidth || '', height: v.videoHeight || ''
              });
          });
          document.querySelectorAll('video source, audio source').forEach(function (s) {
            if (s.src) report(s.src, null, '<source>');
          });
          ['og:video', 'og:video:url', 'og:video:secure_url', 'twitter:player:stream'].forEach(function (p) {
            const m = document.querySelector('meta[property="' + p + '"], meta[name="' + p + '"]');
            if (m && m.content) report(m.content, null, 'meta ' + p);
          });
          document.querySelectorAll('script[type="application/ld+json"]').forEach(function (s) {
            try {
              const data = JSON.parse(s.textContent);
              (Array.isArray(data) ? data : [data]).forEach(function (d) {
                if (d && d['@type'] === 'VideoObject' && d.contentUrl) report(d.contentUrl, null, 'JSON-LD');
              });
            } catch (e) {}
          });
          document.querySelectorAll('a[href]').forEach(function (a) {
            if (isMediaUrl(a.href)) report(a.href, null, 'link');
          });
        } catch (e) {}
      }

      function installHooks() {
        try {
          if (!window.__vgFetchOrig) {
            window.__vgFetchOrig = window.fetch;
            window.fetch = function (input) {
              try {
                const u = (typeof input === 'string') ? input : (input && input.url) || '';
                if (isMediaUrl(u)) report(u, null, 'network (fetch)');
              } catch (e) {}
              return window.__vgFetchOrig.apply(this, arguments);
            };
          }
          if (!window.XMLHttpRequest.prototype.__vgOpen) {
            const orig = window.XMLHttpRequest.prototype.open;
            window.XMLHttpRequest.prototype.__vgOpen = true;
            window.XMLHttpRequest.prototype.open = function (method, u) {
              try { if (isMediaUrl(String(u))) report(u, null, 'network (xhr)'); } catch (e) {}
              return orig.apply(this, arguments);
            };
          }
        } catch (e) {}
      }

      function scanResources() {
        try {
          performance.getEntriesByType('resource').forEach(function (r) {
            if (isMediaUrl(r.name)) {
              // CORS-exposed/same-origin responses carry real byte counts
              const size = r.transferSize > 0 ? r.transferSize + r.encodedBodySize : 0;
              report(r.name, null, 'network (timing)', size ? { byte_hint: size } : null);
            }
          });
        } catch (e) {}
      }

      // v1.9.19: video thumbnails (twin of app/core/detector.py findPoster):
      // 1) video[poster] 2) <img> near the player 3) og:image / twitter:image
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
            + 'meta[property="twitter:image"], meta[name="twitter:image"]');
          if (m && m.content) return m.content;
        } catch (e) {}
        return null;
      }

      // ---- iframe scan (same policy as desktop DETECT_JS) ------------------
      // - same-origin / srcdoc frames: reachable -> deep scan their DOM + timing
      // - cross-origin frames (embed players): report the embed URL itself so
      //   the user can open that page directly and scan it as the top page.
      function scanIframes() {
        try {
          document.querySelectorAll('iframe').forEach(function (f) {
            const src = f.src || '';
            if (src && !/^about:/i.test(src) && EMBED_RE.test(src)) {
              report(src, 'embed', 'iframe player — ลองเปิดหน้า embed');
            }
            let doc = null, win = null;
            try {
              win = f.contentWindow;
              doc = f.contentDocument || (win && win.document);
            } catch (e) { doc = null; }
            if (doc) {
              try {
            doc.querySelectorAll('video, audio').forEach(function (v) {
              const s = v.currentSrc || v.src || (v.querySelector('source') && v.querySelector('source').src);
              if (s) report(s, null, 'iframe: video element' + (v.videoWidth ? ' — ' + v.videoWidth + 'x' + v.videoHeight : ''), {
                poster: findPoster(v) || '', width: v.videoWidth || '', height: v.videoHeight || ''
              });
            });
                doc.querySelectorAll('video source, audio source').forEach(function (s) {
                  if (s.src) report(s.src, null, 'iframe: <source>');
                });
                doc.querySelectorAll('a[href]').forEach(function (a) {
                  if (isMediaUrl(a.href)) report(a.href, null, 'iframe: link');
                });
                if (win && win.performance) {
              win.performance.getEntriesByType('resource').forEach(function (r) {
                if (isMediaUrl(r.name)) {
                  const size = r.transferSize > 0 ? r.transferSize + r.encodedBodySize : 0;
                  report(r.name, null, 'iframe: network', size ? { byte_hint: size } : null);
                }
              });
                }
              } catch (e) {}
            }
          });
          document.querySelectorAll('embed[src], object[data]').forEach(function (o) {
            const u = o.src || o.data;
            if (u && EMBED_RE.test(u)) report(u, 'embed', '<' + o.tagName.toLowerCase() + '> player');
          });
        } catch (e) {}
      }

      // ---- floating download button over the playing video (v1.9.31) -----
      // The sheet lists every URL a page hides; this button puts the download
      // action right on the video the user is watching. It only appears for a
      // real http(s) source: a blob:/MSE player has no URL the engine can
      // reach, and a button that always fails is worse than no button.
      // The same button is drawn inside same-origin iframes (embed players),
      // where position:fixed is relative to that frame's own viewport.
      const BTN_ID = '__vg_dl_btn';
      function pickVideo(doc, win) {
        let best = null, bestArea = 0;
        try {
          doc.querySelectorAll('video').forEach(function (v) {
            const r = v.getBoundingClientRect();
            if (r.width < 120 || r.height < 90) return;
            // off screen? (a zero-height viewport cannot answer that question)
            const vh = (win && win.innerHeight) || 0;
            if (vh > 0 && (r.bottom <= 0 || r.top >= vh)) return;
            let hidden = false;
            try { hidden = win.getComputedStyle(v).display === 'none' || win.getComputedStyle(v).visibility === 'hidden'; } catch (e) {}
            if (hidden) return;
            const area = r.width * r.height;
            if (area > bestArea) { best = v; bestArea = area; }
          });
        } catch (e) {}
        return best;
      }
      function positionOverlay(doc, win) {
        const btn = doc.getElementById(BTN_ID);
        if (!btn) return;
        const v = pickVideo(doc, win);
        const src = v ? (v.currentSrc || v.src || '') : '';
        if (!v || !/^https?:/i.test(src)) {
          btn.style.display = 'none';
          btn.__vgUrl = '';
          return;
        }
        const r = v.getBoundingClientRect();
        const vw = (win && win.innerWidth) || 0;
        btn.__vgUrl = src;
        btn.style.left = Math.max(8, Math.min(vw - 150, r.left + 8)) + 'px';
        btn.style.top = Math.max(8, r.top + 8) + 'px';
        btn.style.display = 'flex';
      }
      // One bridge call for every frame: the top page owns the interface, so
      // an iframe button reports the iframe video but the top page's URL.
      window.__vgOverlayTap = function (u, page, title) {
        if (!u) return;
        window.__vgOverlayClick = u;
        try {
          AndroidBridge.downloadOverlay(JSON.stringify({
            url: u, page: page || location.href, title: title || document.title
          }));
        } catch (err) {}
      };
      function ovInstall(doc, win) {
        if (!doc || !doc.body) return;
        let btn = doc.getElementById(BTN_ID);
        if (!btn) {
          btn = doc.createElement('div');
          btn.id = BTN_ID;
          btn.textContent = '⬇ ดาวน์โหลด';
          btn.setAttribute('role', 'button');
          btn.style.cssText = 'position:fixed;z-index:2147483647;display:none;' +
            'align-items:center;padding:8px 14px;border-radius:20px;' +
            'background:rgba(17,22,41,.88);color:#fff;font:bold 13px/1.2 sans-serif;' +
            'box-shadow:0 2px 8px rgba(0,0,0,.45);border:1px solid rgba(255,255,255,.25);' +
            'cursor:pointer;user-select:none;-webkit-tap-highlight-color:transparent;';
          btn.addEventListener('click', function (e) {
            e.preventDefault();
            e.stopPropagation();
            const u = btn.__vgUrl || '';
            if (!u) return;
            // same-origin frames may reach the top page; a cross-origin frame
            // never gets here (no contentDocument), so the catch is a guard.
            try { window.top.__vgOverlayTap(u, window.top.location.href, window.top.document.title); }
            catch (err) { window.__vgOverlayTap(u, location.href, document.title); }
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

      window.__vgDetect = { scan: function () { installHooks(); scanDom(); scanResources(); scanIframes(); installOverlay(); } };
      window.__vgDetect.scan();
      setInterval(function () { window.__vgDetect.scan(); }, 3000);
    })();
    """.trimIndent()

    /** A /vid/avc1/<start>/<end>/ URL is one stream fragment, not a clip. */
    private val SEG_RE = Regex("""/vid/avc1/\d+/\d+/""")

    /** Normalize one report coming from the page. */
    fun parse(json: String): JSONObject? {
        return try {
            val o = JSONObject(json)
            val url = o.optString("url", "")
            // v1.9.34: blob: lives only inside the page - the engine cannot
            // fetch it, so it must never reach the sheet
            // v1.9.35: a /vid/avc1/<n>/<m>/ fragment or .m4s is a piece, not
            // a clip; a whole-file .mp4 stays
            val head = url.substringBefore('?').substringBefore('#')
            if (!url.startsWith("http")) null
            else if (head.endsWith(".m4s") || SEG_RE.containsMatchIn(head)) null
            // v1.9.31/v1.9.35: X's audio-only rendition is no video
            else if (head.contains("/aud/") || head.contains("/mp4a/")) null
            else o
        } catch (e: Exception) {
            null
        }
    }

    /** Size estimate carried by a report (byte_hint from resource timing,
     *  0 when the page could not observe the download). */
    fun byteHint(o: JSONObject): Long = o.optLong("byte_hint", 0L)

    /** Poster URL carried by a report ("" when the page had none). */
    fun posterOf(o: JSONObject): String = o.optString("poster", "").take(600)
}
