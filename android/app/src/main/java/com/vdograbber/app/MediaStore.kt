package com.vdograbber.app

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Deduplicated store of videos detected in this session (all tabs/pages).
 *
 * v1.4.0 (user request): the 🎬 list follows the page - a MAIN-FRAME
 * navigation to a different ORIGIN (scheme+host+port) clears it, same-origin
 * navigations keep detections (multi-page players/series sites). Duplicate
 * media of the previous page then stops re-filling the list.
 */
object MediaStore {
    class Item(
        val url: String, val kind: String, val label: String, val page: String, val title: String,
        val poster: String = "",        // v1.9.19: thumbnail URL for the sheet row
        val byteHint: Long = 0L,        // v1.9.19: observed transfer size (0 = unknown)
    ) {
        /** v1.9.35: true when this URL already ran through a download. */
        var downloaded: Boolean = false

        override fun toString(): String = label.ifEmpty { kind }
    }

    private val items = LinkedHashMap<String, Item>()
    private var origin = ""

    @Synchronized
    fun add(url: String, kind: String, label: String, page: String, title: String,
            poster: String = "", byteHint: Long = 0L): Boolean {
        if (items.containsKey(url)) {
            // touch -> re-insert at the end so eviction is true LRU; a later
            // report may carry the poster/hint the first one lacked
            val existing = items.remove(url) ?: return false
            items[url] = if (poster.isNotEmpty() || byteHint > 0) Item(
                existing.url, existing.kind, existing.label, existing.page, existing.title,
                poster.ifEmpty { existing.poster },
                if (byteHint > 0) byteHint else existing.byteHint,
            ) else existing
            return false
        }
        items[url] = Item(url, kind, label, page, title, poster, byteHint)
        if (items.size > 200) {
            val it = items.entries.iterator()
            it.next(); it.remove()
        }
        return true
    }

    /** v1.9.35: rows carry the downloaded flag so the button can say
     *  "โหลดอีกครั้ง" instead of "ดาวน์โหลด" (desktop parity). */
    @Synchronized
    fun list(): List<Item> = items.values.toList().reversed().onEach {
        it.downloaded = DownloadedUrls.contains(it.url)
    }

    @Synchronized
    fun clear() = items.clear()

    /**
     * v1.4.0: track page changes. A main-frame navigation whose origin
     * differs from the stored one clears the list and re-arms the origin;
     * same-origin navigations (and repeated loads of the same page) keep it.
     * Returns the removed count (0 when kept) - logged by the caller.
     */
    @Synchronized
    fun onMainFrameNavigate(url: String): Int {
        val next = originOf(url)
        // non-http frames (about:blank, error pages) are not real page
        // changes - they must not silently wipe the detections
        if (next.isEmpty() || next == origin) return 0
        val n = items.size
        items.clear()
        origin = next
        return n
    }

    /**
     * scheme://host[:port] of [url] (host kept lowercase, default ports
     * normalized away) - "" for non-http(s) input. Pure JVM, unit-tested.
     */
    fun originOf(url: String): String {
        val m = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]+)").find(url) ?: return ""
        val auth = m.groupValues[1].lowercase().substringBefore('@')
        val host = auth.substringBefore(':')
        val port = auth.substringAfter(':', "")
        val scheme = url.substringBefore("://").lowercase()
        val default = (scheme == "https" && port == "443") || (scheme == "http" && port == "80")
        return if (port.isEmpty() || default) "$scheme://$host" else "$scheme://$host:$port"
    }

    // -------------------------------------- v1.9.22 media sheet ordering

    private val MASTER_RE = Regex("master", RegexOption.IGNORE_CASE)
    private val LOWQ_RE = Regex("""(^|[-_/.])(sd|360p?|480p?)([-_./]|${'$'})""", RegexOption.IGNORE_CASE)

    private fun sortRank(item: Item): Int = when {
        item.kind == "embed" -> 90                        // a page to open, not a file
        item.kind == "m3u8" || item.kind == "mpd" -> when {
            MASTER_RE.containsMatchIn(item.url) -> 0      // master resolves the best variant
            LOWQ_RE.containsMatchIn(item.url) -> 2        // explicit SD/360p/480p variant
            else -> 1
        }
        else -> 10                                        // direct file
    }

    /**
     * v1.9.22 (field log 2026-11-03): the sheet listed `-SD.m3u8` next to the
     * master playlist and the user downloaded the 9-minute SD file while HD
     * was already detected. Master playlists first, low-quality variants last
     * among the streams, embed player pages after every real file. Stable
     * inside each group, so discovery order still decides ties.
     */
    fun ordered(list: List<Item>): List<Item> = list.sortedBy { sortRank(it) }

    // ------------------------------ v1.9.39 download-all: one job per clip

    private val CLIP_ID_RE = Regex("""/(?:amplify_video|ext_tw_video)/(\d+)/""", RegexOption.IGNORE_CASE)
    private val AVC1_RE = Regex("""/avc1/(\d+)x(\d+)/""", RegexOption.IGNORE_CASE)

    /** Key shared by every rendition of one clip (X master + 480p..2160p). */
    fun clipKeyOf(url: String): String {
        val m = CLIP_ID_RE.find(url) ?: return url
        return "xtw:" + m.groupValues[1]
    }

    private fun renditionRank(item: Item): Long {
        val r = AVC1_RE.find(item.url)
        if (r != null) {
            val area = (r.groupValues[1].toLongOrNull() ?: 0L) * (r.groupValues[2].toLongOrNull() ?: 0L)
            return 1_000_000_000_000L - area          // larger rendition first
        }
        val isHls = MASTER_RE.containsMatchIn(item.url) ||
            item.url.contains(".m3u8") || item.url.contains(".mpd")
        return if (isHls) 0L else 3L                   // master playlist wins
    }

    /** v1.9.39: one item per clip - the master playlist (or the largest
     *  rendition) wins, so download-all does not save one clip 4-5 times.
     *  v1.9.40: built on clipGroups (same order, best rendition first). */
    fun onePerClip(items: List<Item>): List<Item> = clipGroups(items).map { it.first() }

    /** v1.9.40: every rendition of each clip, grouped in first-seen order and
     *  sorted best-first inside each group (master playlist / largest first). */
    fun clipGroups(items: List<Item>): List<List<Item>> {
        val groups = LinkedHashMap<String, MutableList<Item>>()
        for (m in items) groups.getOrPut(clipKeyOf(m.url)) { ArrayList() }.add(m)
        return groups.values.map { g -> g.sortedBy { renditionRank(it) } }
    }

    /** Short tag of one rendition for the clip summary: "3840×2160" / "master". */
    fun renditionTag(item: Item): String {
        val r = AVC1_RE.find(item.url)
        if (r != null) return "${r.groupValues[1]}×${r.groupValues[2]}"
        // any playlist that is not an /avc1/WxH/ variant is the clip's master
        if (item.url.contains(".m3u8") || item.url.contains(".mpd")) return "master"
        return item.kind.ifEmpty { "media" }
    }

    // ------------------------------ v1.9.40 current-page match for download-all

    private fun pageKeyOf(url: String): String {
        val s = url.trim().substringBefore('#').substringBefore('?').trimEnd('/')
        if (s.isEmpty()) return ""
        val o = originOf(s)
        if (o.isEmpty()) return s
        val path = s.substringAfter("://", "").substringAfter('/', "")
        return if (path.isEmpty()) o else "$o/$path"
    }

    /** True when a link detected on `itemPage` belongs to the page at
     *  `currentUrl` (query, fragment and trailing slash ignored). Empty or
     *  unknown URLs match, so the button keeps working when the page is unknown. */
    fun onPage(itemPage: String, currentUrl: String): Boolean {
        val a = pageKeyOf(itemPage)
        val b = pageKeyOf(currentUrl)
        return a.isEmpty() || b.isEmpty() || a == b
    }
}

/**
 * v1.9.35: URLs that already went through a download job, persisted to
 * <filesDir>/downloaded_media.tsv. Android twin of the desktop store in
 * app/main.py (downloaded_media.json): the point is "ever downloaded", so a
 * link keeps the โหลดอีกครั้ง button after a restart.
 *
 * Pure JVM (no android.*) - each line is `url \t timestamp`, both fields
 * URLEncoder-escaped, so it is unit-testable without the framework.
 */
object DownloadedUrls {
    const val FILE_NAME = "downloaded_media.tsv"
    const val MAX = 500

    @Volatile private var dir: File? = null
    private val lock = Any()
    // one sheet render asks for every row's flag - keep the parsed file in
    // memory and drop it whenever a write or init changes the file
    private var cache: List<Pair<String, Long>>? = null

    /** Point the store at its directory (MainActivity onCreate). */
    fun init(d: File) {
        synchronized(lock) {
            dir = d
            cache = null
        }
    }

    private fun file(): File? = dir?.let { File(it, FILE_NAME) }

    /** Remember a URL. True only the first time. */
    fun mark(url: String): Boolean = synchronized(lock) {
        val u = url.trim().take(400)
        if (u.isEmpty()) return false
        val now = System.currentTimeMillis()
        val old = read()
        val known = old.any { it.first == u }
        val rest = old.filter { it.first != u }
        write((listOf(u to now) + rest).take(MAX))
        !known
    }

    fun contains(url: String): Boolean = synchronized(lock) {
        val u = url.trim().take(400)
        u.isNotEmpty() && read().any { it.first == u }
    }

    fun count(): Int = synchronized(lock) { read().size }

    fun clear() = synchronized(lock) {
        cache = emptyList()
        file()?.delete()
    }

    // ------------------------------------------------- persistence (TSV lines)

    private fun read(): List<Pair<String, Long>> {
        cache?.let { return it }
        val f = file() ?: return emptyList()
        if (!f.exists()) return emptyList()
        val rows = try {
            parse(f.readText())
        } catch (_: Exception) {
            emptyList()
        }
        cache = rows
        return rows
    }

    private fun write(rows: List<Pair<String, Long>>) {
        cache = rows
        val f = file() ?: return
        try {
            f.parentFile?.mkdirs()
            f.writeText(serialize(rows))
        } catch (_: Exception) {
        }
    }

    fun serialize(rows: List<Pair<String, Long>>): String = rows.joinToString("\n") { r ->
        listOf(r.first, r.second.toString())
            .joinToString("\t") { URLEncoder.encode(it, "UTF-8") }
    }

    fun parse(text: String): List<Pair<String, Long>> = text.lineSequence()
        .filter { it.isNotBlank() }
        .mapNotNull { line ->
            val p = line.split("\t")
            if (p.size < 2) return@mapNotNull null
            val ts = p[1].toLongOrNull() ?: return@mapNotNull null
            dec(p[0]) to ts
        }
        .toList()

    private fun dec(s: String): String =
        try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }
}
