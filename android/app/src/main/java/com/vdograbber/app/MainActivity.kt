package com.vdograbber.app

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.snackbar.Snackbar
import kotlin.concurrent.thread

/**
 * VDO Grabber for Android: a WebView browser that opens any site, detects the
 * video currently displayed (DOM scan + fetch/XHR hooks + native request
 * sniffing) and offers a Download button for it. All activity is logged in
 * detail (FileLog) exactly like the desktop build.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var urlBox: EditText
    private lateinit var chipMedia: TextView
    private lateinit var progressBar: View

    private val bridge = Bridge()

    /** renderer deaths since the last successful page load (crash-loop guard) */
    private var renderGoneCount = 0

    /** v1.4.0: ticks the 🎬 chip with the live stream-download percent - the
     *  notification alone was easy to miss (hidden by some launchers/DMI). */
    private var progressTicker: java.util.Timer? = null

    // v1.5.0: the open media sheet's state - the same 500ms ticker re-renders
    // its active tab so downloading rows show live progress without any extra
    // timer (views are dropped on dismiss to avoid leaks)
    private var sheetDialog: AlertDialog? = null
    private var sheetContainer: LinearLayout? = null
    private var sheetButtons: Map<Int, TextView> = emptyMap()
    private var sheetTab = TAB_FOUND
    private var sheetFoundCount = 0
    private var sheetLastActive = 0
    private var sheetShown: MutableMap<String, View> = mutableMapOf()
    private var sheetShownPids: List<String> = emptyList()

    // v1.6.0: last in-app download notice (debounce) - the sheet tab refresh
    // is only re-armed after this window so a fast burst of events does not
    // fight the user's taps (renderSheet rebuilds views)
    private var lastDlNoticeMs = 0L
    private var lastDlNoticeOk = false
    // v1.9.3: one-tap retry offer for stuck direct downloads (debounce)
    private var lastStuckOfferMs = 0L
    private var lastStuckOfferUrl = ""

    inner class Bridge {
        @JavascriptInterface
        fun reportMedia(json: String) {
            // an uncaught exception on the WebView JS-bridge thread closes the app
            try {
                val o = Detector.parse(json) ?: return
                val url = o.optString("url")
                val added = MediaStore.add(
                    url = url,
                    kind = o.optString("kind", "media"),
                    label = o.optString("label", ""),
                    page = o.optString("page", ""),
                    title = o.optString("title", ""),
                    poster = Detector.posterOf(o),
                    byteHint = Detector.byteHint(o),
                )
                if (added) {
                    FileLog.event("media_found", mapOf("url" to url, "kind" to o.optString("kind"), "via" to "js"))
                    FileLog.app("DEBUG", "detect", "media found: $url")
                    runOnUiThread { updateChip() }
                }
            } catch (t: Throwable) {
                FileLog.app("ERROR", "detect", "reportMedia failed: $t")
                FileLog.event("bridge_error", mapOf("error" to t.toString().take(300)))
            }
        }

        /**
         * v1.9.31: the floating button the detector draws over the playing
         * <video>. It sends the video's own URL, so the download takes the
         * exact same route (direct file / yt-dlp stream) as the sheet row.
         */
        @JavascriptInterface
        fun downloadOverlay(json: String) {
            try {
                val o = org.json.JSONObject(json)
                val url = o.optString("url")
                if (url.isEmpty()) return
                // v1.9.36: X posts play through blob:/MSE, so the detector
                // sends the post URL plus the manifest the player fetched.
                // The engine cannot extract such a post as a guest
                // ("No video could be found in this tweet"), so download the
                // played stream directly instead - desktop retries the same
                // stream when its page-URL attempt fails.
                val fallback = o.optString("fallback_url")
                val pageUrl = o.optString("page")
                val target = if (fallback.isNotEmpty()) fallback else url
                FileLog.event("overlay_download_tap", mapOf(
                    "url" to target.take(200), "page" to pageUrl.take(200),
                    "fallback" to fallback.isNotEmpty(),
                ))
                FileLog.app("INFO", "dl", "overlay download tapped: $target")
                runOnUiThread { tryDownload(target, o.optString("title")) }
            } catch (t: Throwable) {
                FileLog.app("ERROR", "detect", "downloadOverlay failed: $t")
                FileLog.event("bridge_error", mapOf("error" to t.toString().take(300)))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLog.init(applicationContext)
        PausedJobs.init(filesDir) // v1.7.0: หยุดพักไว้ registry (paused_jobs.tsv)
        FavoritesStore.init(filesDir) // v1.9.21: เว็บโปรด (favorites.tsv)
        DownloadedUrls.init(filesDir) // v1.9.35: ลิงก์ที่เคยโหลด (downloaded_media.tsv)
        FileLog.app("INFO", "app", "VDO Grabber 1.9.41 starting (Android ${Build.VERSION.RELEASE}, ${Build.MODEL})")
        FileLog.event("app_start", mapOf("device" to Build.MODEL, "api" to Build.VERSION.SDK_INT))
        setContentView(R.layout.activity_main)
        applySystemBarInsets()

        // Stream service reports "Unsupported URL" pages so the user can
        // open them in this WebView and let the detector catch the stream
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                val u = intent?.getStringExtra("url") ?: return
                FileLog.app("INFO", "dl", "unsupported URL -> opening in browser: $u")
                Toast.makeText(this@MainActivity, R.string.open_in_browser_hint, Toast.LENGTH_LONG).show()
                navigate(u)
            }
        }, android.content.IntentFilter("com.vdograbber.app.OPEN_IN_BROWSER"),
            Context.RECEIVER_NOT_EXPORTED)

        // v1.6.0: the stream service announces finished/failed downloads so
        // the user sees the outcome in the app (Snackbar + temporary chip),
        // not only in the notification drawer
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                if (intent?.action != StreamDownloadService.ACTION_DL_STATE) return
                val ok = intent.getBooleanExtra(StreamDownloadService.EXTRA_DL_OK, false)
                val file = intent.getStringExtra(StreamDownloadService.EXTRA_DL_FILE).orEmpty()
                // v1.9.26: a login wall comes with Thai guidance from the
                // service (cookie is attached automatically on the next try)
                val hint = intent.getStringExtra(StreamDownloadService.EXTRA_DL_HINT).orEmpty()
                if (hint.isNotBlank()) {
                    Toast.makeText(this@MainActivity, hint, Toast.LENGTH_LONG).show()
                }
                onDlState(ok, file)
            }
        }, android.content.IntentFilter(StreamDownloadService.ACTION_DL_STATE),
            Context.RECEIVER_NOT_EXPORTED)

        // v1.3.4: a finished direct download whose payload is really an HTML
        // page (the server answered with the player page) is deleted and the
        // URL is re-routed to the yt-dlp engine automatically
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) ?: return
                val pending = Downloader.pendingFor(id) ?: return
                try {
                    if (Downloader.verifyNotHtmlAndClean(this@MainActivity, id)) {
                        FileLog.app("INFO", "dl", "re-routing page URL to the yt-dlp engine: $pending")
                        Toast.makeText(
                            this@MainActivity,
                            R.string.not_media_rerouted,
                            Toast.LENGTH_LONG,
                        ).show()
                        Downloader.forget(id)
                        StreamDownloadService.start(this@MainActivity, pending.first, pending.second)
                        return@onReceive
                    }
                    // v1.9.22: every queued direct download now reports its
                    // outcome (the 2026-10-23 field log had six download_queued
                    // events and zero follow-ups)
                    logDirectOutcome(id, pending.first)
                } catch (t: Throwable) {
                    FileLog.app("ERROR", "dl", "download-complete check failed: $t")
                }
            }
        }, android.content.IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            // v1.9.42: DownloadManager's completion broadcast comes from the
            // downloads provider (its own app UID, not system uid), so a
            // RECEIVER_NOT_EXPORTED receiver never gets it on Android 14+
            // (MediaPipelineE2E: direct .mp4 finished, no download_done was
            // logged). Exported is safe: logDirectOutcome ignores any id that
            // is not ours or not in a terminal state.
            Context.RECEIVER_EXPORTED)

        // yt-dlp + ffmpeg init for on-device stream downloads (async, engine
        // is installed into files/ on first launch - docs/plan-android-hls.md)
        thread(name = "engine-init") {
            try {
                com.yausername.youtubedl_android.YoutubeDL.getInstance().init(applicationContext)
                com.yausername.ffmpeg.FFmpeg.getInstance().init(applicationContext)
                // v1.6.1: YoutubeDL.version() reads a SharedPreferences value
                // that only updateYoutubeDL() writes - bundled installs report
                // null forever (field log 2026-10-07). Ask the engine itself;
                // the stored value is kept only as the fallback.
                val v = com.yausername.youtubedl_android.YoutubeDL.getInstance()
                    .version(applicationContext) ?: runEngineVersionProbe()
                FileLog.event("engine_ready", mapOf("engine" to "yt-dlp", "version" to v))
                FileLog.app("INFO", "engine", "yt-dlp ready (v$v)")
                // v1.9.23: the bundled engine ages with the APK - flag a stale
                // extractor so an "Unsupported URL" session has a cause
                val age = StreamArgs.versionAgeDays(v, System.currentTimeMillis())
                if (StreamArgs.isEngineStale(v, System.currentTimeMillis())) {
                    FileLog.event("engine_outdated",
                        mapOf("engine" to "yt-dlp", "version" to v, "age_days" to age))
                    FileLog.app("WARN", "engine", "yt-dlp is $age days old (v$v) - update recommended")
                }
            } catch (e: Exception) {
                FileLog.app("ERROR", "engine", "init failed: $e")
                FileLog.event("engine_init_error", mapOf("error" to (e.message ?: "unknown")))
            }
        }

        web = findViewById(R.id.web)
        urlBox = findViewById(R.id.urlBox)
        chipMedia = findViewById(R.id.chipMedia)
        progressBar = findViewById(R.id.progress)

        setupWebView()
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { if (web.canGoBack()) web.goBack() }
        findViewById<ImageButton>(R.id.btnFwd).setOnClickListener { if (web.canGoForward()) web.goForward() }
        findViewById<ImageButton>(R.id.btnReload).setOnClickListener { web.reload() }
        findViewById<ImageButton>(R.id.btnLogs).setOnClickListener { startActivity(Intent(this, LogsActivity::class.java)) }
        findViewById<ImageButton>(R.id.btnSettings).setOnClickListener { showSettingsDialog() }
        startProgressTicker() // v1.4.0: live download percent on the chip
        findViewById<ImageButton>(R.id.btnPaste).setOnClickListener { openFromClipboard() }
        findViewById<ImageButton>(R.id.btnFav).apply { // v1.9.21: ★ บันทึกหน้าปัจจุบันเป็นเว็บโปรด
            setOnClickListener { saveFavorite() }
            setOnLongClickListener { showFavoritesSheet(); true }
        }
        chipMedia.setOnClickListener { showMediaSheet() }

        // v1.9.30: targetSdk 36 turns predictive back on by default on Android
        // 16, where onBackPressed() is no longer called - the dispatcher keeps
        // "back goes through WebView history" working on every API level.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) {
                    web.goBack()
                } else {
                    // nothing left in the WebView: let the system close the app
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
        urlBox.setOnEditorActionListener { _, _, event ->
            if (event == null || event.action == KeyEvent.ACTION_DOWN) {
                navigate(urlBox.text.toString()); true
            } else false
        }

        val start = intent?.dataString
            ?: "https://duckduckgo.com/?q=sample+video+mp4"
        navigate(start)
    }

    /** v1.6.1: run `yt-dlp --version` through the same env execute() uses and
     *  return the printed version, or null when anything goes wrong. Called
     *  once on the engine-init thread only - never while a download runs. */
    private fun runEngineVersionProbe(): String? = try {
        val req = com.yausername.youtubedl_android.YoutubeDLRequest(emptyList<String>())
            .apply { addCommands(StreamArgs.versionProbeArgs()) }
        val res = com.yausername.youtubedl_android.YoutubeDL.getInstance().execute(req)
        StreamArgs.parseVersionLine(res.out.lineSequence().firstOrNull { it.isNotBlank() })
    } catch (t: Throwable) {
        android.util.Log.w("engine", "version probe failed", t)
        null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = userAgentString.replace("; wv", "")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.addJavascriptInterface(bridge, "AndroidBridge")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                return when (url.scheme) {
                    "http", "https" -> false // keep navigation in-app
                    // ad overlay buttons often link with javascript: - run in-page
                    "javascript" -> false
                    else -> {
                        // intent://, market://, tel:, ... -> hand to an external app
                        FileLog.event("external_link", mapOf("scheme" to (url.scheme ?: "?"), "url" to url.toString().take(300)))
                        try { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                        catch (t: Throwable) { FileLog.app("INFO", "nav", "no external app for '${url.scheme}': $t") }
                        true
                    }
                }
            }

            // v1.3.2: without this override a dead WebView render process (heavy
            // ad pages are the classic trigger) terminates the whole app process -
            // the user saw the app close itself when tapping an ad button.
            // Rebuild the WebView instead and keep the app alive.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val why = if (detail.didCrash()) "crash" else "killed"
                val lastUrl = web.url ?: ""
                FileLog.event("render_gone", mapOf("reason" to why, "url" to lastUrl.take(300)))
                FileLog.app("ERROR", "webview", "render process gone ($why): $lastUrl")
                renderGoneCount++
                rebuildWebView(lastUrl)
                return true // we handled it - do not terminate the process
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    FileLog.event("page_error", mapOf("url" to request.url.toString().take(300), "error" to error.description?.toString()))
                    FileLog.app("WARN", "nav", "page error: ${error.description} (${request.url})")
                }
            }

            // Native network sniffing (the extension's webRequest role):
            // every request that looks like media surfaces as a candidate.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                // never throw out of this callback - on ad-heavy pages an
                // exception here takes the whole app down
                val url = request.url.toString()
                val ext = try { Downloader.extOf(url) } catch (_: Throwable) { "" }
                if (ext.isEmpty()) return null
                // v1.9.31: audio-only renditions are not videos - never list
                // them (the JS detector applies the same rule)
                if (Downloader.isAudioOnly(url)) return null
                // v1.9.19: the exact Content-Length of the RESPONSE is not
                // visible in shouldInterceptRequest (we only see the request
                // and must return null to let the response stream through),
                // so no byte hint from this path - the JS detector's resource
                // timing carries it when the page itself downloaded a chunk.
                val contentLength = -1L
                // v1.3.5: WebView getters (web.url/web.title) must run on the
                // main thread - this callback fires on a WebView thread-pool
                // thread ("A WebView method was called on thread
                // 'ThreadPoolForeg'" spam killed every sniff in the field).
                // Read the page facts there, then record like the JS bridge.
                runOnUiThread {
                    try {
                        val page = web.url ?: ""
                        val title = web.title ?: ""
                        // v1.9.40: keep the full page URL (not its parent folder) so
                        // download-all can tell this page's clips from other pages
                        if (MediaStore.add(url, ext, "network request", page, title,
                                           byteHint = contentLength)) {
                            FileLog.event("media_found", mapOf("url" to url, "kind" to ext, "via" to "shouldInterceptRequest"))
                            updateChip()
                        }
                    } catch (t: Throwable) {
                        FileLog.app("ERROR", "sniff", "intercept (main) failed: $t")
                        FileLog.event("intercept_error", mapOf("error" to t.toString().take(300)))
                    }
                }
                return null
            }

            override fun onPageFinished(view: WebView, url: String) {
                renderGoneCount = 0 // successful load -> crash-loop guard reset
                // v1.9.22: one navigation fires onPageFinished 3-5x (redirect
                // chains / SPA commits) - log it once per short window
                if (FileLog.eventOnce("page_loaded", url)) {
                    FileLog.app("INFO", "nav", "page loaded: $url")
                }
                view.evaluateJavascript(Detector.INJECT_JS, null)
                urlBox.setText(url)
                // v1.4.0: the injected detector re-scans the NEW page here -
                // clear the list first when the main frame changed origin so
                // stale entries (and re-reports of the previous page) vanish
                val removed = MediaStore.onMainFrameNavigate(url)
                if (removed > 0) {
                    FileLog.event("media_cleared", mapOf("reason" to "origin_change", "url" to url.take(300), "removed" to removed))
                    FileLog.app("INFO", "detect", "media list reset on new origin ($removed items)")
                }
                updateChip()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }
    }

    /** Replace the WebView whose renderer died with a fresh one (same
     * settings/clients), then reload the page - or show a notice when the
     * same page kills the renderer over and over (crash-loop guard). */
    private fun rebuildWebView(lastUrl: String) {
        val parent = web.parent as? ViewGroup
        val stale = web
        if (parent != null) parent.removeView(stale)
        try { stale.stopLoading(); stale.destroy() } catch (_: Exception) {}
        web = WebView(this).apply { id = R.id.web }
        parent?.addView(
            web,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        setupWebView()
        if (renderGoneCount <= 1 && lastUrl.startsWith("http")) {
            navigate(lastUrl) // usually a transient renderer OOM - just reload
        } else {
            web.loadDataWithBaseURL(null, ERROR_PAGE_HTML, "text/html", "utf-8", null)
            Toast.makeText(this, R.string.render_gone, Toast.LENGTH_LONG).show()
        }
    }

    private fun navigate(raw: String) {
        var url = raw.trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = if (url.contains('.') && !url.contains(' ')) "https://$url"
            else "https://duckduckgo.com/?q=" + Uri.encode(url)
        }
        FileLog.app("INFO", "nav", "navigate -> $url")
        FileLog.event("navigate", mapOf("url" to url))
        // v1.4.0: reset the detected list when leaving the current origin -
        // do it at navigate() time so the chip updates instantly (failures
        // keep stale media visible instead of silently wiping it)
        val removed = MediaStore.onMainFrameNavigate(url)
        if (removed > 0) {
            FileLog.event("media_cleared", mapOf("reason" to "origin_change_navigate", "url" to url.take(300), "removed" to removed))
            FileLog.app("INFO", "nav", "media list reset on new origin ($removed items)")
            updateChip()
        }
        web.loadUrl(url)
    }

    /** Open the URL currently in the clipboard (same rules as the desktop
     * Api.open_clipboard: take the first URL-looking line, scheme kept,
     * bare domains get https:// prefixed, the rest is rejected with a toast). */
    private fun openFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        val url = text.lines()
            .map { it.trim().trim('\'', '"') }
            .firstOrNull { line ->
                line.isNotEmpty() && (
                    line.startsWith("http://") || line.startsWith("https://") ||
                        (!line.contains('@') && !line.contains(' ') && line.contains('.'))
                    )
            }
            ?.let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        if (url == null) {
            val reason = if (text.isEmpty()) "empty" else "no url"
            FileLog.event("clipboard_open_error", mapOf("reason" to reason))
            FileLog.app("INFO", "ui", "clipboard open skipped: $reason")
            Toast.makeText(this, if (text.isEmpty()) R.string.clipboard_empty else R.string.clipboard_no_url, Toast.LENGTH_SHORT).show()
            return
        }
        FileLog.event("clipboard_open", mapOf("url" to url.take(200)))
        FileLog.app("INFO", "nav", "open URL from clipboard: $url")
        Toast.makeText(this, R.string.clipboard_opened, Toast.LENGTH_SHORT).show()
        navigate(url)
    }

    private fun updateChip() {
        // v1.9.40: the chip counts clips, not renditions (one clip = one card)
        val n = MediaStore.clipGroups(MediaStore.list()).size
        chipMedia.text = getString(R.string.found_chip, n)
        chipMedia.visibility = if (n > 0) View.VISIBLE else View.GONE
    }

    // -------------------------------------------------- favorite websites (v1.9.21)
    /** ★ tap: บันทึกหน้าปัจจุบันเป็นเว็บโปรด (url + title จาก WebView). Repeat
     *  taps refresh the title/no-op duplicate; long-press opens the list. */
    private fun saveFavorite() {
        //setOnClickListener always fires on the main thread - WebView getters
        // are safe here (see the v1.3.5 note in shouldInterceptRequest)
        val url = web.url ?: ""
        if (url.isBlank()) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val title = web.title ?: ""
        val isNew = try {
            FavoritesStore.add(url, title)
        } catch (t: Throwable) {
            FileLog.app("ERROR", "ui", "favorite add failed: $t")
            false
        }
        FileLog.event(if (isNew) "favorite_added" else "favorite_used",
            mapOf("url" to url.take(300), "total" to FavoritesStore.count()))
        FileLog.app("INFO", "ui",
            if (isNew) "favorite added: $url" else "favorite already saved (refreshed): $url")
        Toast.makeText(this, getString(R.string.fav_saved_toast, FavoritesStore.count()), Toast.LENGTH_SHORT).show()
    }

    /** ★ long-press: open the media sheet directly on the เว็บโปรด tab. */
    private fun showFavoritesSheet() {
        if (FavoritesStore.count() == 0) {
            Toast.makeText(this, R.string.empty_fav, Toast.LENGTH_SHORT).show()
            return
        }
        showMediaSheet()
        if (sheetDialog?.isShowing == true) {
            sheetTab = TAB_FAV
            renderSheet()
        }
    }

    /** v1.9.21: the เว็บโปรด tab inside the media sheet - tap ไปยังหน้านี้
     *  navigates the WebView (dismisses the sheet), 📋 copies the URL and
     *  ลบ forgets the bookmark. Long empty lists collapse to 15 rows. */

    /** v1.4.0: 500ms ticker - while the stream engine reports a percent the
     *  chip shows "⬇ กำลังดาวน์โหลด 42%"; otherwise it falls back to updateChip. */
    private fun startProgressTicker() {
        progressTicker?.cancel()
        progressTicker = java.util.Timer("dl-progress-ui").apply {
            schedule(object : java.util.TimerTask() {
                override fun run() {
                    runOnUiThread {
                        val p = StreamDownloadService.currentPercent()
                        if (p in 0..99) {
                            chipMedia.text = getString(R.string.downloading_chip, p)
                            chipMedia.visibility = View.VISIBLE
                        } else {
                            updateChip()
                        }
                        // v1.9.2: direct-download jobs that were enqueued but never
                        // started/completed (the field-log "queued and vanished" fd)
                        // are named in the logs once, then forgotten...
                        val stuck = Downloader.watchStaleJobs()
                        // v1.9.3: ...and the UI offers a one-tap retry per stuck job
                        for (job in stuck) offerStuckRetry(job.second)
                        updateOpenSheet() // v1.5.0: live rows inside the open sheet
                    }
                }
            }, 500, 500)
        }
    }

    /**
     * v1.9.3: one-tap retry for a direct download that was enqueued but never
     * started (v1.9.2 watchdog). Shows the Snackbar with a ลองใหม่ action that
     * re-enqueues through the same guarded path as a normal tap
     * (tryDownload -> Downloader.enqueue), so a retry respects every routing
     * rule. Debounced per URL so a Toast burst does not spam the user.
     */
    private fun offerStuckRetry(url: String) {
        val now = System.currentTimeMillis()
        if (now - lastStuckOfferMs < 5_000 && url == lastStuckOfferUrl) return
        lastStuckOfferMs = now
        lastStuckOfferUrl = url
        FileLog.event("download_retry_offer", mapOf("url" to url.take(300)))
        val root = window.decorView as? ViewGroup ?: return
        Snackbar.make(
            root,
            getString(R.string.stuck_retry_prompt, Downloader.urlStem(url).take(28)),
            Snackbar.LENGTH_LONG,
        )
            .setAction(R.string.stuck_retry_action) {
                FileLog.event("download_retry", mapOf("url" to url.take(300)))
                tryDownload(url, "")
                Toast.makeText(this, R.string.stuck_requeued, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ------------------------------------------------------------------ media sheet
    // v1.5.0: tabbed sheet (user request) - the detected media, the ACTIVE
    // stream jobs and the finished files no longer share one mixed list.
    private fun showMediaSheet() {
        val items = MediaStore.list()
        val dls = DownloadCleaner.systemList(this)
        val active = StreamDownloadService.activeJobs()
        val favs = FavoritesStore.all() // v1.9.21
        if (items.isEmpty() && dls.isEmpty() && active.isEmpty() && favs.isEmpty()) {
            Toast.makeText(this, R.string.no_media, Toast.LENGTH_SHORT).show()
            return
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 32)
        }
        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        val tabButtons = linkedMapOf<Int, TextView>()
        for (tab in intArrayOf(TAB_FOUND, TAB_DL, TAB_DONE, TAB_FAV)) {
            val b = TextView(this).apply {
                textSize = 13f
                setPadding(26, 12, 26, 12)
                setOnClickListener {
                    sheetTab = tab
                    renderSheet()
                }
            }
            tabsRow.addView(b)
            tabButtons[tab] = b
        }
        container.addView(tabsRow)
        val sheet = AlertDialog.Builder(this)
            .setTitle(R.string.sheet_title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.clear_list) { _, _ ->
                MediaStore.clear()
                updateChip()
                FileLog.event("media_cleared", mapOf("removed" to items.size))
                FileLog.app("INFO", "ui", "media list cleared (${items.size} items)")
                Toast.makeText(this, R.string.cleared, Toast.LENGTH_SHORT).show()
            }
            .show()
        sheetDialog = sheet
        sheetContainer = container
        sheetButtons = tabButtons
        // land on the downloading tab while a job runs (the usual "where is my
        // download?" case), else on พบวิดีโอ, else on เสร็จแล้ว
        sheetTab = when {
            active.isNotEmpty() -> TAB_DL
            items.isNotEmpty() -> TAB_FOUND
            else -> TAB_DONE
        }
        renderSheet()
        // the main 500ms ticker keeps the open sheet live; drop the views on dismiss
        sheet.setOnDismissListener {
            sheetDialog = null
            sheetContainer = null
            sheetButtons = emptyMap()
            sheetShown.clear()
            sheetShownPids = emptyList()
        }
    }

    /** Rebuild the open sheet's current tab (also refreshes the tab counts). */
    private fun renderSheet() {
        val container = sheetContainer ?: return
        while (container.childCount > 1) container.removeViewAt(1) // keep the tab strip
        // v1.9.22: master playlist first, SD last, embed players after files
        val items = MediaStore.ordered(MediaStore.list())
        // v1.9.40: one row per clip (X lists a master playlist plus every quality)
        val clips = MediaStore.clipGroups(items)
        val dls = DownloadCleaner.systemList(this)
        val active = StreamDownloadService.activeJobs()
        val paused = PausedJobs.all() // v1.7.0: หยุดพักไว้ (persisted)
        val favs = FavoritesStore.all() // v1.9.21: เว็บโปรด
        sheetFoundCount = clips.size
        sheetLastActive = active.size
        sheetShown.clear()
        sheetShownPids = emptyList()
        fun tabLabel(tab: Int, n: Int): String = getString(
            when (tab) {
                TAB_FOUND -> R.string.tab_found
                TAB_DL -> R.string.tab_downloading
                TAB_FAV -> R.string.tab_fav
                else -> R.string.tab_done
            },
            n,
        )
        sheetButtons.forEach { (tab, b) ->
            val n = when (tab) {
                TAB_FOUND -> clips.size
                TAB_DL -> active.size + paused.size
                TAB_FAV -> favs.size
                else -> dls.size
            }
            b.text = tabLabel(tab, n)
            val selected = tab == sheetTab
            b.background = if (selected) ContextCompat.getDrawable(this@MainActivity, R.drawable.chip_bg) else null
            b.setTextColor(if (selected) 0xFF111629.toInt() else 0xFF93A4C3.toInt())
            b.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        // v1.6.0: one-shot chips above the list (kept out of item rows so
        // they cannot scroll away with the list)
        for (t in arrayOf(TAG_CLEAR_ALL, TAG_CHECK_ALL, TAG_DOWNLOAD_ALL)) {
            container.findViewWithTag<View>(t)?.let { container.removeView(it) }
        }
        // v1.9.38: one tap downloads every clip listed on the พบวิดีโอ tab
        if (sheetTab == TAB_FOUND && downloadableFound(items).isNotEmpty()) {
            container.addView(sheetChip(TAG_DOWNLOAD_ALL, getString(R.string.download_all)) { downloadAllFound() })
        }
        if (sheetTab == TAB_DONE && dls.isNotEmpty()) {
            // v1.9.30: check every finished file and remux the damaged ones
            container.addView(sheetChip(TAG_CHECK_ALL, getString(R.string.check_all)) { checkAllDownloads() })
            container.addView(sheetChip(TAG_CLEAR_ALL, getString(R.string.clear_all)) { clearAllDownloads() })
        }
        when (sheetTab) {
            TAB_FOUND -> {
                if (items.isEmpty()) container.addView(sheetEmptyBox(getString(R.string.empty_found)))
                for (g in clips.take(15)) container.addView(bindMediaRow(g.first(), g))
            }
            TAB_DL -> {
                sheetShownPids = active.take(15).map { it.pid }
                if (active.isEmpty() && paused.isEmpty())
                    container.addView(sheetEmptyBox(getString(R.string.empty_downloading)))
                for (j in active.take(15)) {
                    val row = bindDownloadingRow(j)
                    sheetShown[j.pid] = row
                    container.addView(row)
                }
                // v1.7.0: หยุดพักไว้ - kept .part files, ดาวน์โหลดต่อ resumes
                for (p in paused.take(10)) container.addView(bindPausedRow(p))
            }
            TAB_FAV -> {
                if (favs.isEmpty()) container.addView(sheetEmptyBox(getString(R.string.empty_fav)))
                for (f in favs.take(15)) container.addView(bindFavoriteRow(f))
            }
            else -> {
                if (dls.isEmpty()) container.addView(sheetEmptyBox(getString(R.string.empty_done)))
                for (d in dls.take(15)) container.addView(bindDoneRow(d))
            }
        }
    }

    /** v1.5.0: one row of the กำลังดาวน์โหลด tab - live percent, determinate
     *  bar and a per-download ยกเลิก button (EXTRA_PID -> engine process kill). */
    private fun bindDownloadingRow(j: DownloadJobs.Job): View {
        val row = layoutInflater.inflate(R.layout.item_download, sheetContainer, false)
        val label = row.findViewById<TextView>(R.id.dLabel)
        val pct = row.findViewById<TextView>(R.id.dPct)
        val bar = row.findViewById<ProgressBar>(R.id.dBar)
        fun paint() {
            label.text = j.title.ifEmpty { Downloader.urlStem(j.url) }
            if (j.percent >= 0) {
                pct.text = "$j.percent%"
                bar.isIndeterminate = false
                bar.progress = j.percent
            } else {
                pct.text = "…"
                bar.isIndeterminate = true
            }
        }
        paint()
        // v1.7.0: หยุดพัก - keep the .part files, resume later from the sheet
        row.findViewById<TextView>(R.id.dPause).setOnClickListener {
            FileLog.event("download_pause_click", mapOf("url" to j.url.take(200), "pid" to j.pid))
            StreamDownloadService.pause(this@MainActivity, j.pid)
            Toast.makeText(this, R.string.download_paused_toast, Toast.LENGTH_SHORT).show()
            renderSheet()
        }
        row.findViewById<TextView>(R.id.dCancel).setOnClickListener {
            FileLog.event("download_cancel_click", mapOf("url" to j.url.take(200), "pid" to j.pid))
            FileLog.app("INFO", "dl", "cancel requested: ${j.url}")
            StreamDownloadService.cancel(this@MainActivity, j.pid)
            Toast.makeText(this, R.string.download_cancelled, Toast.LENGTH_SHORT).show()
            renderSheet()
        }
        return row
    }

    /** v1.7.0: one row of the หยุดพักไว้ section - ดาวน์โหลดต่อ re-runs the
     *  SAME yt-dlp command (engine resumes its kept .part files) or ลบ drops
     *  the entry together with the partial artifacts. */
    private fun bindPausedRow(p: PausedJobs.Entry): View {
        val row = layoutInflater.inflate(R.layout.item_paused, sheetContainer, false)
        row.findViewById<TextView>(R.id.pLabel).text = p.title.ifEmpty { p.titleBase }
        val workDir = StreamArgs.engineWorkDir(getExternalFilesDir(null) ?: filesDir)
        val partials = StreamArgs.partialFilesFor(workDir, p.titleBase)
        val ago = android.text.format.DateUtils.getRelativeTimeSpanString(
            p.savedAt, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS)
        row.findViewById<TextView>(R.id.pMeta).text =
            getString(R.string.paused_meta, ago.toString(), partials.size)
        row.findViewById<TextView>(R.id.pResume).setOnClickListener {
            FileLog.event("download_resume_click", mapOf("url" to p.url.take(200)))
            StreamDownloadService.resume(this@MainActivity, p)
            Toast.makeText(this, R.string.download_resumed_toast, Toast.LENGTH_SHORT).show()
            renderSheet()
        }
        row.findViewById<TextView>(R.id.pDelete).setOnClickListener { deletePaused(p) }
        return row
    }

    /** v1.7.0: forget a paused job and remove its partial artifacts - the
     *  finished file is never matched (partialFilesFor takes only
     *  .part/.part-FragN/.ytdl names). */
    private fun deletePaused(p: PausedJobs.Entry) {
        val workDir = StreamArgs.engineWorkDir(getExternalFilesDir(null) ?: filesDir)
        var n = 0
        for (f in StreamArgs.partialFilesFor(workDir, p.titleBase)) if (f.delete()) n++
        try {
            PausedJobs.remove(p.titleBase)
        } catch (e: Exception) {
            FileLog.app("ERROR", "dl", "paused unbook failed: $e")
        }
        FileLog.event("paused_deleted", mapOf("title_base" to p.titleBase.take(120), "files" to n))
        FileLog.app("INFO", "dl", "paused download deleted: ${p.titleBase} ($n partial files)")
        Toast.makeText(this, getString(R.string.paused_deleted_toast, n), Toast.LENGTH_SHORT).show()
        renderSheet()
    }

    /** One row of the พบวิดีโอ tab (v1.9.19: + thumbnail + size estimate).
     *  v1.9.40: one row per clip - [renditions] names the links it hides. */
    private fun bindMediaRow(m: MediaStore.Item, renditions: List<MediaStore.Item> = listOf(m)): View {
        val row = layoutInflater.inflate(R.layout.item_media, sheetContainer, false)
        row.findViewById<TextView>(R.id.mLabel).text =
            "${m.label.ifEmpty { m.kind }}  ·  ${m.kind}"
        val sizeLine = row.findViewById<TextView>(R.id.mSize)
        val info = ArrayList<String>()
        if (m.byteHint > 0) info.add("📦 ~${Downloader.humanSize(m.byteHint)}")
        if (renditions.size > 1) {
            info.add("🔗 ${renditions.size} รายการ: " + renditions.joinToString(", ") { MediaStore.renditionTag(it) })
        }
        if (info.isNotEmpty()) {
            sizeLine.text = info.joinToString("  ·  ")
            sizeLine.visibility = View.VISIBLE
        }
        loadThumb(row.findViewById<ImageView>(R.id.mThumb), row.findViewById<TextView>(R.id.mPosterLabel), m.poster)
        row.findViewById<TextView>(R.id.mUrl).text = m.url
        // v1.9.22: an embed row is a PLAYER PAGE, not a file - the download
        // button sent it to yt-dlp, which answered "Unsupported URL" before
        // the user opened the page and found the real m3u8 (2/2 clips in the
        // 2026-11-03 field log). Keep เปิด only; no doomed job.
        val isEmbed = m.kind == "embed"
        val dl = row.findViewById<TextView>(R.id.mDl)
        dl.visibility = if (isEmbed) View.GONE else View.VISIBLE
        if (!isEmbed) {
            // v1.9.35: a link that was downloaded before gets a blue chip
            // that says โหลดอีกครั้ง (same label as the desktop toolbar)
            if (m.downloaded) {
                dl.text = getString(R.string.download_again)
                dl.setBackgroundResource(R.drawable.chip_again)
            }
            dl.setOnClickListener { tryDownload(m.url, m.title) }
        }
        row.findViewById<TextView>(R.id.mCopy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("url", m.url))
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }
        // embed players: opening the embed page as the top page lets the
        // detector find the real video URLs inside it (same idea as the
        // desktop toolbar's "เปิดหน้า embed" button)
        row.findViewById<TextView>(R.id.mOpen).visibility = if (isEmbed) View.VISIBLE else View.GONE
        row.findViewById<TextView>(R.id.mOpen).setOnClickListener {
            FileLog.event("embed_open", mapOf("url" to m.url))
            FileLog.app("INFO", "nav", "open embed page: ${m.url}")
            navigate(m.url)
            sheetDialog?.dismiss()
        }
        return row
    }

    /** v1.9.21: one row of the เว็บโปรด tab - ไป navigates the WebView to the
     *  bookmark, 📋 copies and ลบ forgets it (item_media layout reuse - the
     *  media tab's own rows use the same ids with different visibility). */
    private fun bindFavoriteRow(f: FavoritesStore.Entry): View {
        val row = layoutInflater.inflate(R.layout.item_media, sheetContainer, false)
        row.findViewById<TextView>(R.id.mLabel).text = f.title.ifEmpty { Downloader.urlStem(f.url) }
        row.findViewById<TextView>(R.id.mUrl).text = f.url
        row.findViewById<TextView>(R.id.mDl).text = getString(R.string.fav_go)
        row.findViewById<TextView>(R.id.mDl).setOnClickListener {
            FileLog.event("favorite_open", mapOf("url" to f.url.take(300)))
            FileLog.app("INFO", "nav", "open favorite: ${f.url}")
            navigate(f.url)
            sheetDialog?.dismiss()
        }
        row.findViewById<TextView>(R.id.mCopy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("url", f.url))
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }
        row.findViewById<TextView>(R.id.mOpen).visibility = View.GONE
        row.findViewById<ImageView>(R.id.mThumb)?.visibility = View.GONE
        row.findViewById<TextView>(R.id.mPosterLabel)?.visibility = View.VISIBLE
        row.findViewById<TextView>(R.id.mSize).visibility = View.GONE
        val del = row.findViewById<TextView>(R.id.mDel)
        del.visibility = View.VISIBLE
        del.setOnClickListener {
            val removed = try { FavoritesStore.remove(f.url) } catch (_: Throwable) { false }
            FileLog.event("favorite_removed", mapOf("url" to f.url.take(300), "removed" to removed))
            FileLog.app("INFO", "ui", "favorite removed: ${f.url}")
            Toast.makeText(this, R.string.fav_removed_toast, Toast.LENGTH_SHORT).show()
            renderSheet()
        }
        return row
    }

    /** v1.9.19: fill the sheet row's thumbnail from the poster URL the page
     *  reported (og:image / video poster / site thumb). Plain HTTP GET -
     *  poster images are public CDN assets, no auth headers involved. When
     *  anything fails the 🎬 placeholder stays. */
    private fun loadThumb(img: ImageView, placeholder: TextView, posterUrl: String) {
        if (posterUrl.isEmpty()) return
        thread(name = "thumb-load") {
            try {
                val c = java.net.URL(posterUrl).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 6000; c.readTimeout = 6000
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) VDOGrabber")
                c.instanceFollowRedirects = true
                if (c.responseCode !in 200..299) { c.disconnect(); return@thread }
                val bmp = android.graphics.BitmapFactory.decodeStream(c.inputStream)
                c.disconnect()
                if (bmp != null) runOnUiThread {
                    img.setImageBitmap(bmp); img.visibility = View.VISIBLE; placeholder.visibility = View.GONE
                }
            } catch (_: Throwable) { /* placeholder stays */ }
        }
    }

    /** One row of the ดาวน์โหลดเสร็จแล้ว tab: file + ลบไฟล์ (v1.1.8 behaviour). */
    private fun bindDoneRow(d: DownloadCleaner.Candidate): View {
        val row = layoutInflater.inflate(R.layout.item_media, sheetContainer, false)
        row.findViewById<TextView>(R.id.mLabel).text = d.name
        val info = row.findViewById<TextView>(R.id.mUrl)
        info.text = Downloader.humanSize(d.size)
        info.visibility = if (d.size > 0) View.VISIBLE else View.GONE
        row.findViewById<TextView>(R.id.mDl).visibility = View.GONE
        row.findViewById<TextView>(R.id.mCopy).visibility = View.GONE
        row.findViewById<TextView>(R.id.mOpen).visibility = View.GONE
        val del = row.findViewById<TextView>(R.id.mDel)
        del.visibility = View.VISIBLE
        del.setOnClickListener { deleteDownload(d) { renderSheet() } }
        return row
    }

    /**
     * v1.9.30: ตรวจสอบ/ซ่อม - check every file in Downloads/VDOGrabber and
     * remux the damaged ones (stream copy, no re-encode). Runs off the UI
     * thread; MediaStore rows are read into the cache and written back to the
     * same URI, so the gallery entry keeps its name.
     */
    private fun checkAllDownloads() {
        val dls = DownloadCleaner.systemList(this)
        if (dls.isEmpty()) return
        Toast.makeText(this, getString(R.string.check_started, dls.size), Toast.LENGTH_SHORT).show()
        FileLog.event("media_check_start", mapOf("files" to dls.size))
        thread(name = "media-check") {
            var checked = 0
            var damaged = 0
            var fixed = 0
            var failed = 0
            for (d in dls) {
                val out = MediaRepair.checkCandidate(this, d.uri, d.raw, d.name)
                if (!out.readable) continue
                checked++
                if (out.wasDamaged) damaged++
                if (out.repaired) fixed++ else if (out.wasDamaged) failed++
            }
            FileLog.event("media_check_done", mapOf(
                "checked" to checked, "damaged" to damaged,
                "repaired" to fixed, "failed" to failed))
            FileLog.app("INFO", "dl", "media check: $checked files, $damaged damaged, $fixed repaired, $failed failed")
            runOnUiThread {
                val msg = if (damaged == 0) getString(R.string.check_all_ok, checked)
                          else getString(R.string.check_result, checked, damaged, fixed, failed)
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                renderSheet()
            }
        }
    }

    /** v1.9.33: settings sheet - today it holds the saved-login wipe, the
     *  button a shared phone needs. */
    private fun showSettingsDialog() {
        val density = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
        }
        box.addView(TextView(this).apply {
            text = getString(R.string.clear_login_hint)
            setTextColor(0xFF93A4C3.toInt())
            textSize = 13f
        })
        box.addView(Button(this).apply {
            text = getString(R.string.clear_login_btn)
            setOnClickListener { confirmClearSavedLogins() }
        })
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmClearSavedLogins() {
        AlertDialog.Builder(this)
            .setMessage(R.string.clear_login_confirm)
            .setPositiveButton(R.string.clear_login_yes) { _, _ -> clearSavedLogins() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** v1.9.33: drop every cookie and all web storage so the next visitor of
     *  a shared phone has to log in again. Never throws into the UI thread. */
    private fun clearSavedLogins() {
        try {
            CookieManager.getInstance().removeAllCookies { cookiesGone ->
                runOnUiThread {
                    val storageGone = try {
                        WebStorage.getInstance().deleteAllData()
                        true
                    } catch (t: Throwable) {
                        FileLog.event("browser_data_clear_error", mapOf(
                            "where" to "webstorage", "error" to t.toString().take(200)))
                        false
                    }
                    FileLog.event("browser_data_cleared", mapOf(
                        "cookies" to cookiesGone, "storage" to storageGone))
                    FileLog.app("INFO", "app", "saved logins cleared: cookies=$cookiesGone storage=$storageGone")
                    Toast.makeText(
                        this,
                        if (cookiesGone && storageGone) R.string.clear_login_done else R.string.clear_login_failed,
                        Toast.LENGTH_LONG,
                    ).show()
                    web.reload()
                }
            }
            CookieManager.getInstance().flush()
        } catch (t: Throwable) {
            FileLog.event("browser_data_clear_error", mapOf(
                "where" to "removeAllCookies", "error" to t.toString().take(200)))
            Toast.makeText(this, R.string.clear_login_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** v1.6.0: confirm, then delete EVERY finished download (single dialog
     *  covers the whole tab; honest ลบแล้ว N/M toast for ghost rows). */
    private fun clearAllDownloads() {
        val dls = DownloadCleaner.systemList(this)
        if (dls.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.clear_all_confirm, dls.size))
            .setPositiveButton(R.string.delete) { _, _ ->
                val (deleted, total) = DownloadCleaner.deleteAll(this@MainActivity, dls)
                Toast.makeText(
                    this,
                    getString(R.string.clear_all_done, deleted, total),
                    Toast.LENGTH_SHORT,
                ).show()
                renderSheet()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** v1.6.0: a stream download finished (or failed) - surface it in-app:
     *  Snackbar with a เปิด action that opens the media sheet, plus a
     *  temporary status chip for when the toolbar chip is hidden. The open
     *  sheet refreshes too (debounced so taps are not stolen mid-burst). */
    private fun onDlState(ok: Boolean, file: String) {
        val now = System.currentTimeMillis()
        val repeated = now - lastDlNoticeMs < 800 && ok == lastDlNoticeOk
        lastDlNoticeMs = now
        lastDlNoticeOk = ok
        val text = if (ok) getString(R.string.dl_done_inapp, file.ifEmpty { "-" })
                   else getString(R.string.dl_failed_inapp)
        val root = window.decorView as? ViewGroup
        if (root != null) {
            Snackbar.make(root, text, Snackbar.LENGTH_LONG)
                .setAction(R.string.notif_open) { showMediaSheet() }
                .show()
        }
        chipMedia.text = if (ok) text else getString(R.string.dl_failed_inapp)
        chipMedia.visibility = View.VISIBLE
        if (sheetDialog?.isShowing == true && !repeated) renderSheet()
        if (ok) {
            // restore the normal chip (count or live percent) after a beat
            java.util.Timer("dl-notice-reset").schedule(object : java.util.TimerTask() {
                override fun run() {
                    runOnUiThread { updateChip() }
                }
            }, 8000)
        }
    }

    private fun sheetEmptyBox(msg: String): View = TextView(this).apply {
        text = msg
        setTextColor(0xFF93A4C3.toInt())
        textSize = 13f
        setPadding(0, 24, 0, 8)
    }

    /** Refresh the open sheet only when something visible changed. On the
     *  downloading tab the percents update IN PLACE while the job set is
     *  unchanged - re-rendering every tick would steal button presses. */
    private fun updateOpenSheet() {
        val d = sheetDialog ?: return
        if (!d.isShowing) return
        if (sheetTab == TAB_DL) {
            val active = StreamDownloadService.activeJobs()
            if (active.map { it.pid } == sheetShownPids) {
                if (active.isEmpty()) return
                for (j in active) {
                    val row = sheetShown[j.pid] ?: continue
                    if (j.percent >= 0) {
                        row.findViewById<TextView>(R.id.dPct).text = "$j.percent%"
                        val bar = row.findViewById<ProgressBar>(R.id.dBar)
                        bar.isIndeterminate = false
                        bar.progress = j.percent
                    }
                }
                return
            }
            renderSheet() // a job started/finished - rebuild the tab once
            return
        }
        if (StreamDownloadService.activeJobs().size != sheetLastActive ||
            MediaStore.clipGroups(MediaStore.list()).size != sheetFoundCount
        ) renderSheet()
    }

    /** Confirm, then delete one finished download (file + list entry). */
    private fun deleteDownload(d: DownloadCleaner.Candidate, onDeleted: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.delete_confirm, d.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                val ok = DownloadCleaner.systemDelete(this@MainActivity, d)
                FileLog.event(
                    if (ok) "download_deleted" else "download_delete_error",
                    mapOf("file" to d.name.take(120), "dm_id" to d.id),
                )
                FileLog.app(if (ok) "INFO" else "ERROR", "dl", "delete ${d.name}: ok=$ok")
                Toast.makeText(this, if (ok) R.string.deleted else R.string.delete_failed, Toast.LENGTH_SHORT).show()
                onDeleted()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * v1.9.22: close the loop for a DownloadManager job - done with its byte
     * count, or failed with the DM reason code - and drop it from the pending
     * registry so the stuck-jobs watchdog cannot report a finished job.
     */
    private fun logDirectOutcome(id: Long, url: String) {
        val r = Downloader.resultOf(this, id) ?: return
        // v1.9.42: only a finished job may log an outcome + be forgotten - a
        // still-running job (or a spoofed broadcast) must not close it
        if (!r.terminal) return
        if (r.ok && r.bytes <= 0L) {
            // v1.9.28: DownloadManager can report SUCCESSFUL for an empty
            // payload - that is not a usable video, so name it as a failure
            FileLog.event("download_verify_failed", mapOf(
                "url" to url.take(300), "engine" to "downloadmanager",
                "file" to r.name.take(120), "bytes" to 0L,
                "error" to "empty file (0 bytes)",
            ))
            FileLog.app("ERROR", "dl", "direct download is empty: ${r.name}")
        } else if (r.ok) {
            FileLog.event("download_done", mapOf(
                "url" to url.take(300), "engine" to "downloadmanager",
                "file" to r.name.take(120), "bytes" to r.bytes,
            ))
            FileLog.download("done #$id ${r.name} (${r.bytes} bytes)")
            FileLog.app("INFO", "dl", "direct download done: ${r.name}")
        } else {
            FileLog.event("download_failed", mapOf(
                "url" to url.take(300), "engine" to "downloadmanager",
                "reason" to r.reason, "bytes" to r.bytes, "total" to r.total,
            ))
            FileLog.app("WARN", "dl", "direct download failed #$id (reason ${r.reason})")
        }
        Downloader.forget(id)
    }

    private enum class StartResult { STARTED, DUPLICATE, UNUSABLE }

    /** v1.9.38: one-shot chip above the sheet list (shared by the tab actions). */
    private fun sheetChip(tag: String, label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.tag = tag
            text = label
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.chip_bg)
            setTextColor(0xFF111629.toInt())
            textSize = 13f
            setPadding(26, 12, 26, 12)
            setOnClickListener { onClick() }
        }

    /** v1.9.38: the rows of the พบวิดีโอ tab that have a download button
     *  (same slice the list shows; embed pages and blob: URLs have none).
     *  v1.9.40: group renditions first and cap at 15 clips - a 15-link cap
     *  cut off the 4th clip of a multi-clip post. */
    private fun downloadableFound(items: List<MediaStore.Item>): List<MediaStore.Item> =
        MediaStore.onePerClip(items)
            .filter { it.kind != "embed" && !it.url.startsWith("blob:") }
            .take(15)

    private fun ensureStoragePermission() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 42)
        }
    }

    /** v1.9.35: remember the link so its row offers โหลดอีกครั้ง next time. */
    private fun markDownloaded(url: String) {
        if (DownloadedUrls.mark(url)) {
            FileLog.event("media_downloaded", mapOf("url" to url.take(200)))
        }
    }

    /** v1.9.38: route one URL to DownloadManager or the yt-dlp service.
     *  [pageUrl] is the page the media was found on (blank = the current page). */
    private fun startDownloadJob(url: String, title: String, pageUrl: String = ""): StartResult {
        var res = StartResult.UNUSABLE
        try {
            // v1.3.4: PAGE urls (player/embed pages, no media extension in the
            // path) go to the yt-dlp engine too - DownloadManager would just
            // save the HTML of the player page as "title.mp4" (the reported
            // ".mp4 that is really HTML" bug).
            when (Downloader.routeOf(url)) {
                Downloader.Route.DIRECT_FILE ->
                    res = if (Downloader.enqueue(this, url, title) == Downloader.DUPLICATE_ID)
                        StartResult.DUPLICATE else StartResult.STARTED
                // v1.9.26: hand the page URL along so the service can export
                // the WebView cookies for that host before calling yt-dlp
                Downloader.Route.STREAM, Downloader.Route.PAGE -> {
                    StreamDownloadService.start(this, url, title,
                        pageUrl = pageUrl.ifBlank { web.url ?: url })
                    res = StartResult.STARTED
                }
                null -> FileLog.app("INFO", "dl", "unusable URL - not downloaded: $url")
            }
        } catch (e: Exception) {
            FileLog.app("ERROR", "dl", "download failed: $e")
            Toast.makeText(this, getString(R.string.download_failed, e.message), Toast.LENGTH_LONG).show()
        }
        return res
    }

    /** v1.9.38: start every downloadable clip on the พบวิดีโอ tab. A link that
     *  is already running, paused or queued is skipped - the stream service
     *  has no URL dedupe of its own. v1.9.39: one X clip is listed once per
     *  rendition, so start one job per clip (master playlist / largest
     *  rendition); skip the whole clip if any of its links is busy.
     *  v1.9.40: only the clips of the page the user is on, and clips that were
     *  already downloaded are skipped (their row button says โหลดอีกครั้ง). */
    private fun downloadAllFound() {
        val items = downloadableFound(MediaStore.ordered(MediaStore.list()))
        if (items.isEmpty()) {
            Toast.makeText(this, R.string.download_all_none, Toast.LENGTH_SHORT).show()
            return
        }
        ensureStoragePermission()
        val current = try { web.url ?: "" } catch (_: Throwable) { "" }
        val here = items.filter { MediaStore.onPage(it.page, current) }
        // page unknown / no clip recorded for it -> keep the whole list usable
        val scope = if (here.isNotEmpty()) here else items
        val busy = (DownloadJobs.active().map { it.url } + PausedJobs.all().map { it.url }).toSet()
        val busyKeys = scope.filter { it.url in busy }.map { MediaStore.clipKeyOf(it.url) }.toSet()
        val clips = MediaStore.onePerClip(scope.filter { MediaStore.clipKeyOf(it.url) !in busyKeys })
        var started = 0
        var skippedDone = 0
        for (m in clips) {
            if (m.downloaded) { skippedDone++; continue }
            if (startDownloadJob(m.url, m.title, m.page) == StartResult.STARTED) {
                started++
                markDownloaded(m.url)
            }
        }
        val otherPage = items.size - scope.size
        FileLog.event(
            "download_all_click",
            mapOf("found" to items.size, "clips" to clips.size, "started" to started,
                "skipped_downloaded" to skippedDone, "skipped_other_page" to otherPage),
        )
        FileLog.app("INFO", "dl", "download all: started $started of ${clips.size} clips " +
            "(${items.size} links, $skippedDone already downloaded, $otherPage other page)")
        Toast.makeText(
            this,
            when {
                started > 0 -> getString(R.string.download_all_started, started)
                skippedDone > 0 -> getString(R.string.download_all_skipped, skippedDone)
                else -> getString(R.string.download_all_none)
            },
            Toast.LENGTH_SHORT,
        ).show()
        if (sheetDialog?.isShowing == true) renderSheet()
    }

    private fun tryDownload(url: String, title: String) {
        // v1.3.5: blob: URLs exist only inside the page (MSE players) - yt-dlp
        // cannot reach them ("[Blob] A blob URL exists only locally in your
        // browser"); the usable sources are the m3u8/mpd/direct URLs the
        // detector also lists for the same page.
        if (url.startsWith("blob:")) {
            FileLog.event("download_skipped_blob", mapOf("url" to url.take(120)))
            FileLog.app("INFO", "dl", "skip blob URL (browser-local only): $url")
            Toast.makeText(this, R.string.blob_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        FileLog.event("download_click", mapOf("url" to url))
        ensureStoragePermission()
        val res = startDownloadJob(url, title)
        Toast.makeText(
            this,
            if (res == StartResult.DUPLICATE) R.string.download_already_queued else R.string.download_started,
            Toast.LENGTH_SHORT,
        ).show()
        // v1.9.35: remember the link so its row offers โหลดอีกครั้ง next time
        if (res != StartResult.UNUSABLE) markDownloaded(url)
        if (sheetDialog?.isShowing == true) renderSheet()
    }

    /**
     * v1.9.30: apps targeting Android 16 (API 36) are forced edge-to-edge, so
     * the WebView and the two bottom bars would sit under the status bar and
     * the navigation bar. Pad the root by the system bars, and by the keyboard
     * when it is taller (adjustResize alone is not enough once edge-to-edge is
     * enforced).
     */
    private fun applySystemBarInsets() {
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onPause() {
        super.onPause()
        // v1.9.32: the WebView cookie store is written to disk by flush() -
        // call it before Android may kill the process so a site that was
        // logged in stays logged in on the next launch
        flushCookies("onPause")
    }

    /** Persist the WebView cookie jar; never let a flush failure crash the app. */
    private fun flushCookies(where: String) {
        try {
            CookieManager.getInstance().flush()
        } catch (t: Throwable) {
            FileLog.event("cookie_flush_error", mapOf(
                "where" to where, "error" to t.toString().take(200)))
        }
    }

    override fun onDestroy() {
        progressTicker?.cancel()
        FileLog.event("app_exit")
        flushCookies("onDestroy")
        web.destroy()
        super.onDestroy()
    }

    companion object {
        // v1.5.0: media sheet tabs (v1.9.21: +tab favorites / เว็บโปรด)
        private const val TAB_FOUND = 0
        private const val TAB_DL = 1
        private const val TAB_DONE = 2
        private const val TAB_FAV = 3

        /** v1.6.0: tag of the ล้างทั้งหมด chip inside the sheet container. */
        private const val TAG_CLEAR_ALL = "clear_all_chip"

        /** v1.9.30: tag of the ตรวจสอบ/ซ่อม chip inside the sheet container. */
        private const val TAG_CHECK_ALL = "check_all_chip"
        private const val TAG_DOWNLOAD_ALL = "download_all_chip"

        /** Shown after repeated renderer deaths on the same page. */
        private const val ERROR_PAGE_HTML = """<!doctype html>
<html><head><meta charset="utf-8"><style>
body{background:#0B1020;color:#E8ECF4;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;margin:0}
div{text-align:center;max-width:32em;padding:24px;line-height:1.6}
</style></head><body><div>
<h2>⚠️ แสดงผลหน้านี้ไม่สำเร็จ</h2>
<p>หน้าเว็บนี้ทำให้ตัวแสดงผลของแอปล่ม (มักเกิดกับหน้าที่มีโฆษณาหนัก ๆ)<br>ป้อน URL อื่นในช่องด้านล่างได้เลย</p>
</div></body></html>"""
    }
}
