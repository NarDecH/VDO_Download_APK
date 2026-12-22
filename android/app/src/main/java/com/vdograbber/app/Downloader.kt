package com.vdograbber.app

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import java.io.File

/**
 * Queue direct-file downloads through the platform DownloadManager (writes
 * into Downloads/VDOGrabber and shows a notification with progress).
 * Direct files (mp4/webm/mp3...) download fully; m3u8/mpd manifests go to
 * StreamDownloadService instead (MainActivity.tryDownload routes by isStream).
 *
 * v1.1.7: the name helpers are pure JVM functions (unit-tested like
 * StreamArgs) and files are named after the page title - same parity as the
 * on-device engine and the desktop app.
 *
 * v1.3.4 (".mp4 that is really an HTML page" bug): URL routing is decided by
 * [routeOf] - a URL without a media extension is a PAGE (player/embed), not a
 * file, so it goes to the yt-dlp engine which can open the page and extract
 * the real stream. As a second safety net the finished DownloadManager job is
 * sniffed for HTML magic bytes; a faked .mp4 is deleted and re-routed
 * (event download_not_media).
 */
object Downloader {

    val STREAM_EXT = setOf("m3u8", "mpd")

    /** v1.9.22: enqueue() answer when this exact URL is already queued. */
    const val DUPLICATE_ID = -2L

    private val EXT_RE = Regex(
        """\.(mp4|webm|mkv|m3u8|mpd|flv|mov|avi|mp3|m4a|aac|ts|3gp)([?#].*)?${'$'}""",
        RegexOption.IGNORE_CASE,
    )

    fun extOf(url: String): String =
        EXT_RE.find(url)?.groupValues?.get(1)?.lowercase() ?: ""

    /** v1.9.31 (field log 2026-12-10): an audio-only rendition is not a video
     *  - X serves them as `/aud/mp4a/0/0/<bitrate>/x.mp4` and
     *  `/pl/mp4a/...m3u8`, and downloading one gave a 781-byte stub. Never
     *  list them. Twin of AUDIO_ONLY_RE in Detector.INJECT_JS and in the
     *  desktop DETECT_JS. */
    private val AUDIO_ONLY_RE = Regex(
        """/aud/|/mp4a/|/audio/|\.(m4a|mp3|aac|ogg|opus|wav)([?#].*)?${'$'}""",
        RegexOption.IGNORE_CASE,
    )

    fun isAudioOnly(url: String): Boolean = AUDIO_ONLY_RE.containsMatchIn(url)

    fun isStream(url: String): Boolean = extOf(url) in STREAM_EXT

    /** v1.3.5: blob: URLs exist only inside the browser page - neither
     *  DownloadManager nor the yt-dlp engine can fetch them. */
    fun isUsableDownloadUrl(url: String): Boolean = !url.startsWith("blob:")

    /** Where a URL must be downloaded from (v1.3.4). */
    enum class Route { DIRECT_FILE, STREAM, PAGE }

    /**
     * v1.3.4 routing: manifest URLs to the on-device engine, everything with
     * a known media extension straight through DownloadManager, and every
     * other URL (player/embed/watch pages) to the engine as well - those are
     * web pages, not files, and DownloadManager would just save the HTML of
     * the player page as "title.mp4".
     *
     * v1.3.5: null for unusable URLs (blob: lives only inside the page) -
     * callers must not download them at all.
     */
    fun routeOf(url: String): Route? = when {
        !isUsableDownloadUrl(url) -> null
        isStream(url) -> Route.STREAM
        extOf(url).isNotEmpty() -> Route.DIRECT_FILE
        else -> Route.PAGE
    }

    /**
     * True when the first bytes look like an HTML/XML page rather than media
     * data (pure JVM, unit-tested): optional UTF-8 BOM, then leading
     * whitespace and HTML comments, then <!doctype html / <html / <?xml.
     * Media files start with binary boxes/sizes, never with a printable tag.
     */
    fun looksLikeHtml(head: ByteArray): Boolean {
        var i = 0
        if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) i = 3
        val s = String(head, i, head.size - i, Charsets.US_ASCII).lowercase()
        var p = 0
        while (true) {
            while (p < s.length && (s[p] == ' ' || s[p] == '\t' || s[p] == '\r' || s[p] == '\n')) p++
            if (s.startsWith("<!--", p)) { // some pages ship a comment before the doctype
                val end = s.indexOf("-->", p + 4)
                if (end < 0) return false // comment fills the sniffed window - undecided
                p = end + 3
                continue
            }
            break
        }
        val rest = s.substring(p)
        return rest.startsWith("<!doctype html") || rest.startsWith("<html") || rest.startsWith("<?xml")
    }

    /**
     * v1.3.4: id -> (url, title) of direct downloads, used by the
     * ACTION_DOWNLOAD_COMPLETE receiver to re-route an HTML payload to the
     * yt-dlp engine (in-process only; capped to avoid unbounded growth).
     *
     * v1.9.2: the second element also tracks enqueue timestamps for the
     * field-log "queued but never started" watchdog (watchStaleJobs).
     */
    /** v1.9.22: one queued direct download. [fileName] is the destination
     *  reserved at enqueue time, so a second tap can be rejected and the log
     *  can name the exact file that was written. */
    private class Pending(val url: String, val title: String, val queuedAt: Long, val fileName: String)

    private val pendingDm = object : LinkedHashMap<Long, Pending>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pending>?): Boolean = size > 32
    }

    fun pendingFor(id: Long): Pair<String, String>? = synchronized(pendingDm) {
        pendingDm[id]?.let { it.url to it.title }
    }

    fun forget(id: Long) { synchronized(pendingDm) { pendingDm.remove(id) } }

    /**
     * v1.9.2 field-log lesson: a DownloadManager job that never fires
     * ACTION_DOWNLOAD_COMPLETE (never starts, silently lost) shows up in
     * the logs ONLY as download_queued with no follow-up event. This
     * "queue-and-vanish" was invisible to the field diagnosis of 2026-10-09
     * (cdend.com panama888.mp4 x4). Called from the periodic tick - stale
     * tracked jobs are selected-and-forgotten by [staleDirectJobs] (v1.9.3:
     * now JVM-testable, and the caller gets URLs back so the UI can offer a
     * one-tap retry), logged here as download_stuck once each.
     */
    fun watchStaleJobs(thresholdMs: Long = 120_000): List<Pair<Long, String>> {
        val stale = staleDirectJobs(thresholdMs)
        for ((_, title) in stale) {
            FileLog.app("WARN", "dl", "download may be stuck (no status after ${thresholdMs / 1000}s): $title")
            FileLog.event("download_stuck", mapOf("title" to title.take(120)))
        }
        return stale
    }

    /**
     * v1.9.3: pure (lock-only, injectable clock) selection+removal of stale
     * entries - the file URL is needed by the retry UI, so return (id,url).
     */
    fun staleDirectJobs(thresholdMs: Long, nowMs: Long = System.currentTimeMillis()): List<Pair<Long, String>> {
        val out = mutableListOf<Pair<Long, String>>()
        synchronized(pendingDm) {
            val it = pendingDm.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (nowMs - e.value.queuedAt > thresholdMs) {
                    out.add(e.key to e.value.url)
                    it.remove()
                }
            }
        }
        return out
    }

    /** Test hook: seed the pending map like enqueue() does (E2E).
     * v1.9.2: an optional timestamp for the stale-jobs watchdog tests. */
    fun putPending(id: Long, pair: Pair<String, String>, queuedAtMs: Long = System.currentTimeMillis()) {
        synchronized(pendingDm) { pendingDm[id] = Pending(pair.first, pair.second, queuedAtMs, displayName(pair.first, pair.second)) }
    }

    /**
     * v1.3.4: check a finished DownloadManager job - when the payload is
     * really an HTML page (the server answered the player page instead
     * of a video), delete the faked file + DM row and report true so the
     * caller can re-route the URL to the yt-dlp engine.
     *
     * v1.3.5: read through dm.openDownloadedFile(id) - COLUMN_LOCAL_FILENAME
     * throws SecurityException for apps targeting N+, which silently disabled
     * this whole safety net (the E2E caught it: assertion "HTML payload must
     * be detected"). dm.remove(id) deletes both the row and the file, so the
     * ParcelFileDescriptor is fully consumed before calling it.
     */
    fun verifyNotHtmlAndClean(ctx: Context, id: Long): Boolean {
        try {
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            var statusOk = false
            var url = ""
            dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (c.moveToFirst()) {
                    statusOk = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) ==
                        DownloadManager.STATUS_SUCCESSFUL
                    url = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_URI)).orEmpty()
                }
            }
            if (!statusOk) return false
            val head = ByteArray(512)
            val n = try {
                dm.openDownloadedFile(id).use { pfd ->
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.read(head) }
                }
            } catch (e: Exception) {
                FileLog.app("ERROR", "dl", "cannot open download #$id: $e")
                return false
            }
            if (n <= 0 || !looksLikeHtml(head.copyOf(n))) return false
            FileLog.event("download_not_media", mapOf("url" to url.take(300)))
            FileLog.app("WARN", "dl", "not a video (HTML page) - deleted download #$id")
            try { dm.remove(id) } catch (_: Exception) {} // removes the row + the file
            return true
        } catch (e: Exception) {
            FileLog.app("ERROR", "dl", "html check failed: $e")
        }
        return false
    }

    /** v1.9.22: what a finished DownloadManager job actually did. The field log
     *  had six download_queued lines and no outcome for any of them, so
     *  neither the user nor a log reader could tell whether a file landed. */
    class DirectResult(
        val ok: Boolean,
        val bytes: Long,
        val total: Long,
        val reason: Int,
        val name: String,
        /** v1.9.42: true only for SUCCESSFUL/FAILED - a still-running job
         *  must not be closed by an early or spoofed completion broadcast. */
        val terminal: Boolean,
    )

    fun resultOf(ctx: Context, id: Long): DirectResult? = try {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (!c.moveToFirst()) null else {
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                DirectResult(
                    ok = status == DownloadManager.STATUS_SUCCESSFUL,
                    bytes = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                    total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                    reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
                    name = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)).orEmpty(),
                    terminal = status == DownloadManager.STATUS_SUCCESSFUL ||
                        status == DownloadManager.STATUS_FAILED,
                )
            }
        }
    } catch (e: Exception) {
        FileLog.app("ERROR", "dl", "download status query failed: $e")
        null
    }

    /** Human-readable size, e.g. 1234567 -> "1.2 MB" (v1.1.8). */
    fun humanSize(b: Long): String = when {
        b >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0)
        b >= 1L shl 10 -> String.format(java.util.Locale.US, "%.1f KB", b / 1024.0)
        else -> "$b B"
    }

    /** URL filename without query/fragment ("https://c/v/clip.mp4?x" -> "clip.mp4"). */
    fun urlStem(url: String): String =
        url.substringBefore('?').substringBefore('#').substringAfterLast('/').trim()

    /**
     * Destination file name (v1.1.6 parity): the page title wins - sanitized
     * like the desktop app - otherwise the URL filename; an extension is
     * appended when missing. "video" is the last-resort name.
     */
    fun displayName(url: String, title: String): String {
        val ext = extOf(url).ifEmpty { "mp4" }
        var name = StreamArgs.sanitizeFilename(title.ifEmpty { urlStem(url) })
        name = name.trimEnd('.')
        if (name.isEmpty()) name = "video"
        return if (name.contains('.')) name else "$name.$ext"
    }

    /**
     * v1.9.22 field log (2026-10-23): six taps on the qualities of ONE page
     * produced six jobs pointing at the SAME destination - DownloadManager
     * then keeps one file and silently drops the rest. v1.9.28: duplicates
     * now get the classic number suffix the user asked for - `Title (2).mp4`,
     * `Title (3).mp4`, ... - instead of a hard-to-read URL hash tag. The
     * captured `taken` set (files on disk + pending jobs) keeps it stable.
     */
    fun uniqueDisplayName(@Suppress("UNUSED_PARAMETER") url: String, title: String, taken: Set<String>): String {
        val base = displayName(url, title)
        if (base !in taken) return base
        val dot = base.lastIndexOf('.')
        val stem = if (dot > 0) base.substring(0, dot) else base
        val ext = if (dot > 0) base.substring(dot) else ""
        var n = 2
        while ("$stem ($n)$ext" in taken) n++
        return "$stem ($n)$ext"
    }

    /**
     * v1.9.22: names already in use - the queued jobs plus (best effort) the
     * files sitting in Downloads/VDOGrabber. Public-dir File access can be
     * denied under scoped storage, and enqueue must never fail because of a
     * name check, so errors simply leave the set incomplete.
     */
    fun takenNames(): MutableSet<String> {
        val out = mutableSetOf<String>()
        try {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "VDOGrabber",
            )
            dir.listFiles()?.forEach { out.add(it.name) }
        } catch (_: Exception) {}
        synchronized(pendingDm) { pendingDm.values.forEach { out.add(it.fileName) } }
        return out
    }

    fun enqueue(ctx: Context, url: String, title: String): Long {
        // v1.3.5 + v1.3.4 guards: blob: URLs are unusable (lives only inside
        // the page) and page URLs would come back as an HTML player saved as
        // .mp4 - both are routed/skipped here so no call site can bypass them
        val route = routeOf(url) ?: run {
            FileLog.event("download_skipped_blob", mapOf("url" to url.take(120)))
            return -1L
        }
        if (route != Route.DIRECT_FILE) {
            FileLog.event("download_rerouted", mapOf("url" to url.take(300), "route" to route.name))
            StreamDownloadService.start(ctx, url, title)
            return -1L
        }
        // v1.9.22: the same URL tapped twice while it is still pending gets no
        // second job (field log: #3175/#3177 and #3174/#3178 were exact
        // repeats of the same two URLs)
        val dupId = synchronized(pendingDm) { pendingDm.entries.firstOrNull { it.value.url == url }?.key }
        if (dupId != null) {
            FileLog.event("download_duplicate", mapOf("url" to url.take(300), "id" to dupId))
            FileLog.app("INFO", "dl", "already queued as #$dupId - duplicate tap ignored: ${url.take(120)}")
            return DUPLICATE_ID
        }
        val fileName = uniqueDisplayName(url, title, takenNames())

        val req = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(fileName)
            setDescription("VDO Grabber")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "VDOGrabber/$fileName")
            CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
            addRequestHeader("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36")
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
        }
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = dm.enqueue(req)
        // HTML-check re-route + v1.9.2 watchdog + v1.9.22 name reservation
        synchronized(pendingDm) { pendingDm[id] = Pending(url, title, System.currentTimeMillis(), fileName) }
        FileLog.download("enqueue #$id url=$url -> Downloads/VDOGrabber/$fileName")
        FileLog.event("download_queued", mapOf("id" to id, "url" to url, "file" to fileName))
        return id
    }
}
