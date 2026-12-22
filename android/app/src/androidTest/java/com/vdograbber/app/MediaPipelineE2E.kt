package com.vdograbber.app

import android.app.Activity
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * v1.9.42: loopback E2E for BOTH download pipelines, driven through the same
 * entry point the UI uses ([Downloader.enqueue]) - docs/plan-android-hls.md
 * step 5. Everything is served from 127.0.0.1, no external network:
 *
 *  1. [mp4ThroughDownloadManagerPublishesFileAndEvents] - a real .mp4 goes to
 *     the platform DownloadManager (route DIRECT_FILE), lands byte-exact, and
 *     the app logs download_queued + download_done (engine=downloadmanager).
 *  2. [m3u8ThroughEngineReportsProgressVerifiesAndPublishes] - a manifest URL
 *     is rerouted to [StreamDownloadService] (route STREAM), yt-dlp downloads
 *     the HLS fragments, and the test watches the running job (active percent
 *     + progress notification), the download_progress event, then the
 *     download_verify + publish into Downloads/VDOGrabber and download_done.
 *  3. [m3u8DownloadCanBeCancelled] - a slow HLS job is cancelled with the
 *     service's own cancel() path: download_cancel is logged, the progress
 *     notification goes away and nothing is verified/published.
 *
 * The fixtures are generated at runtime with the bundled ffmpeg, so the test
 * does not depend on host-generated assets or the network.
 */
@RunWith(AndroidJUnit4::class)
class MediaPipelineE2E {

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context get() = instr.targetContext
    private val eventsFile: File get() = File(ctx.filesDir, "logs/events.jsonl")

    // ------------------------------------------- 1. mp4 -> DownloadManager

    @Test
    fun mp4ThroughDownloadManagerPublishesFileAndEvents() {
        assumeTrue("ffmpeg must be packaged", MediaRepair.ffmpegUsable(ctx))
        val token = "e2e-dm-" + System.currentTimeMillis()
        val dir = File(ctx.cacheDir, "pipe-e2e-dm").apply {
            deleteRecursively()
            mkdirs()
        }
        val clip = makeMp4(dir)
        val server = E2eHttpServer(dir).start()
        val url = "http://127.0.0.1:${server.port}/clip.mp4?t=$token"
        val title = token
        val from = rawEvents().length
        val activity = launchMain()
        var id = -1L
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        try {
            id = Downloader.enqueue(ctx, url, title)
            assertTrue("a direct .mp4 must go to DownloadManager (id=$id)", id > 0)
            assertTrue("DownloadManager job must finish\n${logTail()}", waitDm(id, 120_000))

            assertTrue(
                "the receiver must log download_done for the direct file\n${logTail()}",
                waitFor(30_000) { eventsFor(from, url, "download_done").isNotEmpty() },
            )
            val queued = eventsFor(from, url, "download_queued")
            assertTrue("enqueue must log download_queued\n${logTail()}", queued.isNotEmpty())
            val fileName = queued.first().optString("file")
            assertEquals("queued file name must be the mp4", "$title.mp4", fileName)

            val done = eventsFor(from, url, "download_done").first()
            assertEquals(
                "download_done must name the DownloadManager engine",
                "downloadmanager", done.optString("engine"),
            )
            assertEquals("download_done must name the file", fileName, done.optString("file"))
            assertEquals(
                "download_done must report the served byte count",
                clip.length(), done.optLong("bytes"),
            )
            assertTrue(
                "the local server must have served the mp4",
                (server.hits["clip.mp4"]?.get() ?: 0) > 0,
            )

            val res = Downloader.resultOf(ctx, id)
            assertNotNull("DownloadManager result must be readable", res)
            assertTrue("DownloadManager job must be successful", res!!.ok)
            assertTrue("a finished job must report a terminal state", res.terminal)
            assertEquals("all bytes must be downloaded", clip.length(), res.bytes)
            assertEquals("DownloadManager title must be the file name", fileName, res.name)

            val head = ByteArray(64)
            dm.openDownloadedFile(id).use { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.read(head) }
            }
            assertTrue(
                "the downloaded file must be the served mp4 (not HTML)",
                String(head, Charsets.US_ASCII).contains("ftyp"),
            )
            assertTrue(
                "the file must appear in the app's download list\n${logTail()}",
                waitFor(30_000, 500) {
                    DownloadCleaner.systemList(ctx).any { it.name == fileName }
                },
            )
        } finally {
            if (id > 0) try { dm.remove(id) } catch (_: Exception) {}
            activity.finish()
            server.stop()
            dir.deleteRecursively()
            cleanupMediaRows(title)
        }
    }

    // ------------------------------------ 2. m3u8 -> engine (progress + done)

    @Test
    fun m3u8ThroughEngineReportsProgressVerifiesAndPublishes() {
        assumeTrue("ffmpeg must be packaged", MediaRepair.ffmpegUsable(ctx))
        val token = "e2e-hls-" + System.currentTimeMillis()
        val dir = File(ctx.cacheDir, "pipe-e2e-hls").apply {
            deleteRecursively()
            mkdirs()
        }
        makeHls(dir, seconds = 8)
        val server = E2eHttpServer(dir, delayMs = 250).start()
        val url = "http://127.0.0.1:${server.port}/index.m3u8?t=$token"
        val title = token
        val from = rawEvents().length
        val activity = launchMain()
        try {
            val routed = Downloader.enqueue(ctx, url, title)
            assertEquals("a manifest URL must be rerouted to the engine (-1)", -1L, routed)
            assertTrue(
                "enqueue must log download_rerouted route=STREAM\n${logTail()}",
                waitFor(10_000) {
                    eventsFor(from, url, "download_rerouted").any { it.optString("route") == "STREAM" }
                },
            )

            val notifOn = notificationsEnabled()
            var sawJob = false
            var sawPercent = -1
            var sawNotif = false
            val finished = waitFor(300_000, 100) {
                val job = StreamDownloadService.activeJobs().firstOrNull { it.url == url }
                if (job != null) {
                    sawJob = true
                    if (job.percent >= 0) sawPercent = maxOf(sawPercent, job.percent)
                }
                if (notifProgress() != null) sawNotif = true
                eventsSince(from).any {
                    it.optString("url") == url && (it.optString("event") == "download_done" ||
                        it.optString("event") == "download_error" ||
                        it.optString("event") == "download_no_file")
                }
            }
            assertTrue("the HLS job must finish\n${logTail()}", finished)
            assertTrue(
                "the engine must end in download_done\n${logTail()}",
                eventsFor(from, url, "download_done").isNotEmpty(),
            )

            // progress: event + live state while the job was running
            val progress = eventsFor(from, url, "download_progress")
            assertTrue("a running HLS job must log download_progress\n${logTail()}", progress.isNotEmpty())
            val pct = progress.first().optInt("percent", -1)
            assertTrue("progress percent must be 0..99 (got $pct)", pct in 0..99)
            assertTrue("the test must observe the active job", sawJob)
            assertTrue(
                "progress must be observable while running (percent=$sawPercent notif=$sawNotif)",
                sawPercent >= 0 || sawNotif,
            )
            if (notifOn) {
                assertTrue("the progress notification must show while running", sawNotif)
            }

            // verify + publish + done
            assertTrue(
                "the finished file must pass download_verify\n${logTail()}",
                eventsFor(from, url, "download_verify").isNotEmpty(),
            )
            val done = eventsFor(from, url, "download_done").first()
            assertEquals("download_done must name the yt-dlp engine", "ytdl-android", done.optString("engine"))
            val fileName = done.optString("file")
            assertTrue("published name must start with the title ($fileName)", fileName.startsWith(title))
            assertTrue(
                "the local server must have served playlist + segments",
                (server.hits["index.m3u8"]?.get() ?: 0) > 0 &&
                    server.hits.keys.any { it.endsWith(".ts") && (server.hits[it]?.get() ?: 0) > 0 },
            )
            assertTrue(
                "download_published must be logged\n${logTail()}",
                eventsSince(from).any {
                    it.optString("event") == "download_published" && it.optString("file") == fileName
                },
            )

            val uri = waitForMediaRow(title)
            assertNotNull(
                "the finished HLS file must be published into Downloads/VDOGrabber\n${logTail()}",
                uri,
            )
            val published = uri!!
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(ctx, published)
                assertNotNull(
                    "the published file must hold a video stream",
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO),
                )
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }
            ctx.contentResolver.delete(published, null, null)
        } finally {
            StreamDownloadService.activeJobs()
                .filter { it.url == url }
                .forEach { StreamDownloadService.cancel(ctx, it.pid) }
            activity.finish()
            server.stop()
            dir.deleteRecursively()
            cleanupMediaRows(title)
        }
    }

    // ------------------------------------------- 3. m3u8 -> cancel mid-job

    @Test
    fun m3u8DownloadCanBeCancelled() {
        assumeTrue("ffmpeg must be packaged", MediaRepair.ffmpegUsable(ctx))
        val token = "e2e-cancel-" + System.currentTimeMillis()
        val dir = File(ctx.cacheDir, "pipe-e2e-cancel").apply {
            deleteRecursively()
            mkdirs()
        }
        makeHls(dir, seconds = 8)
        val server = E2eHttpServer(dir, delayMs = 700).start()
        val url = "http://127.0.0.1:${server.port}/index.m3u8?t=$token"
        val title = token
        val from = rawEvents().length
        val activity = launchMain()
        var pid = ""
        try {
            assertEquals("a manifest URL must be rerouted to the engine (-1)", -1L,
                Downloader.enqueue(ctx, url, title))
            assertTrue(
                "the service must start the job\n${logTail()}",
                waitFor(120_000) {
                    eventsFor(from, url, "download_start").isNotEmpty() &&
                        StreamDownloadService.activeJobs().any { it.url == url }
                },
            )
            pid = StreamDownloadService.activeJobs().first { it.url == url }.pid
            // CI TCG emulators take ~80s from download_start to the first
            // progress event, so wait well past that.
            assertTrue(
                "the job must report progress before the cancel\n${logTail()}",
                waitFor(240_000) {
                    eventsFor(from, url, "download_progress").isNotEmpty() ||
                        StreamDownloadService.activeJobs().any { it.url == url && it.percent >= 0 }
                },
            )

            StreamDownloadService.cancel(ctx, pid)
            assertTrue(
                "cancel must log download_cancel($pid)\n${logTail()}",
                waitFor(120_000) { eventsFor(from, url, "download_cancel").isNotEmpty() },
            )
            assertEquals(
                "download_cancel must name the cancelled pid",
                pid, eventsFor(from, url, "download_cancel").first().optString("pid"),
            )

            // a cancelled job must never verify, publish or report a fake done
            Thread.sleep(2000)
            assertTrue(
                "no download_verify/download_done/download_published may follow a cancel\n${logTail()}",
                eventsFor(from, url, "download_verify").isEmpty() &&
                    eventsFor(from, url, "download_done").isEmpty() &&
                    eventsFor(from, url, "download_published").isEmpty(),
            )
            assertTrue(
                "the cancelled job must leave the active list",
                StreamDownloadService.activeJobs().none { it.pid == pid },
            )
            assertTrue("no file may be published for a cancelled job", mediaRows(title).isEmpty())
            if (notificationsEnabled()) {
                assertTrue(
                    "the progress notification must go away after cancel",
                    waitFor(15_000) { progressNotification() == null },
                )
            }
        } finally {
            if (pid.isNotEmpty() && StreamDownloadService.activeJobs().any { it.pid == pid }) {
                StreamDownloadService.cancel(ctx, pid)
            }
            activity.finish()
            server.stop()
            dir.deleteRecursively()
            cleanupMediaRows(title)
        }
    }

    // -------------------------------------------------------------- fixtures

    /** Real .mp4 (ftyp+moov+mdat, mpeg4 video) generated with bundled ffmpeg. */
    private fun makeMp4(dir: File): File {
        val out = File(dir, "clip.mp4")
        val (code, log) = MediaRepair.runFfmpeg(
            ctx,
            listOf(
                "-hide_banner", "-nostdin", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=3:size=160x120:rate=10",
                "-c:v", "mpeg4", "-q:v", "4", "-pix_fmt", "yuv420p",
                "-movflags", "+faststart", "-f", "mp4", out.absolutePath,
            ),
        )
        assertTrue("mp4 fixture generation must work ($code: ${MediaCheck.errorSummary(log)})", code == 0)
        assertTrue(
            "mp4 fixture must exist and be a real clip (${out.length()}B)",
            out.exists() && out.length() >= MediaCheck.MIN_MEDIA_BYTES,
        )
        return out
    }

    /** HLS playlist + MPEG-TS segments (H.264 + AAC, like the CI asset
     *  fixture). mpeg4 video-only segments fail yt-dlp's FixupM3u8 remux
     *  (`-bsf:a aac_adtstoasc` needs an audio stream), so keep both streams. */
    private fun makeHls(dir: File, seconds: Int): File {
        val m3u8 = File(dir, "index.m3u8")
        val (code, log) = MediaRepair.runFfmpeg(
            ctx,
            listOf(
                "-hide_banner", "-nostdin", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=$seconds:size=160x120:rate=10",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=$seconds",
                "-c:v", "libx264", "-preset", "ultrafast", "-g", "20", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "64k",
                "-f", "hls", "-hls_time", "2", "-hls_list_size", "0",
                "-hls_segment_filename", File(dir, "seg%d.ts").absolutePath,
                m3u8.absolutePath,
            ),
        )
        assertTrue("HLS fixture generation must work ($code: ${MediaCheck.errorSummary(log)})", code == 0)
        val segments = dir.listFiles()?.filter { it.name.endsWith(".ts") }.orEmpty()
        assertTrue(
            "HLS fixture must list at least 2 segments (${segments.map { it.name }})",
            m3u8.exists() && m3u8.readText().contains(".ts") && segments.size >= 2,
        )
        return m3u8
    }

    // --------------------------------------------------------------- helpers

    private fun rawEvents(): String = try {
        if (eventsFile.exists()) eventsFile.readText() else ""
    } catch (_: Exception) {
        ""
    }

    /** Parsed events.jsonl records appended at or after [offset]. */
    private fun eventsSince(offset: Int): List<JSONObject> {
        val raw = rawEvents()
        if (raw.length <= offset) return emptyList()
        return raw.substring(offset).lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                try {
                    JSONObject(line)
                } catch (_: Exception) {
                    null
                }
            }
            .toList()
    }

    private fun eventsFor(offset: Int, url: String, event: String): List<JSONObject> =
        eventsSince(offset).filter {
            it.optString("event") == event && it.optString("url") == url
        }

    private fun logTail(): String = try {
        rawEvents().takeLast(3000)
    } catch (_: Exception) {
        ""
    }

    /**
     * Start MainActivity (installs the DM-complete receiver and runs the
     * engine init) and wait for THIS launch's engine_ready event - same
     * contract as StreamDownloadE2E.
     */
    private fun launchMain(): Activity {
        val before = rawEvents().length
        val act = instr.startActivitySync(
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val ready = waitFor(180_000, 500) {
            eventsSince(before).any {
                val e = it.optString("event")
                e == "engine_ready" || e == "engine_init_error"
            }
        }
        val ev = eventsSince(before)
        assertTrue("the engine must finish initialising\n${logTail()}", ready)
        assertTrue(
            "engine init failed: " +
                ev.firstOrNull { it.optString("event") == "engine_init_error" } + "\n${logTail()}",
            ev.any { it.optString("event") == "engine_ready" },
        )
        return act
    }

    private fun waitFor(timeoutMs: Long, stepMs: Long = 150, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            Thread.sleep(stepMs)
        }
        return check()
    }

    private fun waitDm(id: Long, timeoutMs: Long): Boolean {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (c.moveToFirst()) {
                    val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    if (st == DownloadManager.STATUS_SUCCESSFUL) return true
                    if (st == DownloadManager.STATUS_FAILED) {
                        throw AssertionError(
                            "DownloadManager job failed (reason=" +
                                c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)) + ")",
                        )
                    }
                }
            }
            Thread.sleep(250)
        }
        return false
    }

    /** MediaStore Downloads rows in Downloads/VDOGrabber whose name starts with [title]. */
    private fun mediaRows(title: String): List<Uri> {
        val out = mutableListOf<Uri>()
        try {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                arrayOf("$title%"),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    out.add(
                        ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0),
                        ),
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun waitForMediaRow(title: String): Uri? {
        waitFor(30_000, 500) { mediaRows(title).isNotEmpty() }
        return mediaRows(title).firstOrNull()
    }

    private fun cleanupMediaRows(title: String) {
        mediaRows(title).forEach {
            try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) {}
        }
    }

    private fun notificationsEnabled(): Boolean = try {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .areNotificationsEnabled()
    } catch (_: Exception) {
        false
    }

    /**
     * The progress notification posted by StreamDownloadService (its private
     * NOTIF_ID = 41 - pin it here so an id drift fails the test).
     */
    private fun progressNotification(): Notification? = try {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.activeNotifications.firstOrNull { it.id == 41 }?.notification
    } catch (_: Exception) {
        null
    }

    /** Determinate progress (0..100) from the progress notification, or null. */
    private fun notifProgress(): Int? {
        val n = progressNotification() ?: return null
        if (n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1) != 100) return null
        return n.extras.getInt(Notification.EXTRA_PROGRESS, -1).takeIf { it in 0..100 }
    }
}

/**
 * Loopback HTTP/1.1 server for one fixture directory. Requests are served by
 * file name (the query string is ignored); every non-playlist file waits
 * [delayMs] before it is written, so a multi-segment HLS job lasts long
 * enough to observe progress and to cancel it. [hits] counts served files.
 */
private class E2eHttpServer(private val root: File, private val delayMs: Long = 0) {
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort
    val hits = ConcurrentHashMap<String, AtomicInteger>()
    @Volatile private var running = true

    fun start(): E2eHttpServer {
        Thread({
            while (running) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                Thread({ handle(client) }, "e2e-http-client").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "e2e-http").apply {
            isDaemon = true
            start()
        }
        return this
    }

    private fun handle(client: Socket) {
        try {
            client.use { c ->
                c.soTimeout = 10_000
                val reader = c.getInputStream().bufferedReader()
                val requestLine = reader.readLine() ?: return
                var line: String?
                do {
                    line = reader.readLine()
                } while (!line.isNullOrEmpty())
                val rel = requestLine.split(" ").getOrNull(1)
                    ?.substringBefore('?')?.trimStart('/') ?: return
                val out = c.getOutputStream()
                val path = File(root, rel)
                if (!rel.contains("..") && path.isFile) {
                    if (delayMs > 0 && !rel.endsWith(".m3u8")) Thread.sleep(delayMs)
                    val bytes = path.readBytes()
                    val type = when {
                        rel.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
                        rel.endsWith(".ts") -> "video/mp2t"
                        else -> "video/mp4"
                    }
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: $type\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray(),
                    )
                    out.write(bytes)
                    hits.computeIfAbsent(rel) { AtomicInteger() }.incrementAndGet()
                } else {
                    out.write(
                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(),
                    )
                }
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    fun stop() {
        running = false
        try { socket.close() } catch (_: Exception) {}
    }
}
