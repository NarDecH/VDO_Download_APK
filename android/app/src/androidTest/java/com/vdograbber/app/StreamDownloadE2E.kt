package com.vdograbber.app

import android.app.Instrumentation
import android.content.ContentUris
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * v1.9.30: the real download path, not a unit test.
 *
 * A tiny HTTP server inside the test process serves an MPEG-TS clip, the app
 * starts [StreamDownloadService] against that URL, and yt-dlp downloads it the
 * way a real user download runs: engine -> integrity check -> publish into
 * Downloads/VDOGrabber. The test then reads the app's own events.jsonl and the
 * published MediaStore row, so a silent skip of the verify step fails here.
 *
 * The service is not exported, so a shell `am start-service` cannot reach it;
 * an instrumentation test runs inside the app process and can.
 */
@RunWith(AndroidJUnit4::class)
class StreamDownloadE2E {

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val events: File get() = File(ctx.filesDir, "logs/events.jsonl")

    @Test
    fun tsUrlIsDownloadedVerifiedAndPublished() {
        assumeTrue("ffmpeg must be packaged", MediaRepair.ffmpegUsable(ctx))

        val dir = File(ctx.cacheDir, "stream-e2e").apply {
            deleteRecursively()
            mkdirs()
        }
        val ts = File(dir, "clip.ts")
        val (genCode, genOut) = MediaRepair.runFfmpeg(
            ctx,
            listOf(
                "-hide_banner", "-nostdin", "-y",
                "-f", "lavfi", "-i", "testsrc=duration=2:size=160x120:rate=10",
                "-c:v", "mpeg4", "-f", "mpegts", ts.absolutePath,
            ),
        )
        assertTrue("fixture generation must work ($genCode: ${MediaCheck.errorSummary(genOut)})", genCode == 0)
        assertTrue("fixture must exist", ts.exists() && ts.length() > 0)

        val title = "e2e-dl-" + System.currentTimeMillis()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}/clip.ts"
        val hits = AtomicInteger(0)
        Thread({ serve(server, ts, hits) }, "e2e-http").apply {
            isDaemon = true
            start()
        }

        // a visible activity makes the foreground-service start allowed
        val instr: Instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instr.startActivitySync(
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        try {
            // MainActivity installs the engine on a background thread at
            // startup; starting the service before it lands kills the job
            // with IllegalStateException("instance not initialized"), so wait
            // for the app's own readiness event first (only lines written by
            // THIS process count - the log survives reinstalls).
            val from = rawEvents().length
            val ready = waitFor(180_000) {
                val text = rawEvents().let { if (it.length > from) it.substring(from) else "" }
                text.contains("\"engine_ready\"") || text.contains("\"engine_init_error\"")
            }
            assertTrue(
                "the engine must finish initialising\n--- events ---\n${eventsText().takeLast(2000)}",
                ready,
            )
            ctx.startForegroundService(
                Intent(ctx, StreamDownloadService::class.java)
                    .putExtra(StreamDownloadService.EXTRA_URL, url)
                    .putExtra(StreamDownloadService.EXTRA_TITLE, title)
                    .putExtra(StreamDownloadService.EXTRA_PAGE_URL, url),
            )
            val done = waitFor(300_000) {
                val text = eventsText()
                text.contains(url) && text.contains("\"download_done\"")
            }
            val log = eventsText()
            assertTrue("the server must have served the clip (hits=${hits.get()})", hits.get() > 0)
            assertTrue(
                "the download must reach download_done\n--- events ---\n${log.takeLast(4000)}",
                done,
            )
            assertTrue(
                "the finished file must pass download_verify\n--- events ---\n${log.takeLast(4000)}",
                log.contains("\"download_verify\""),
            )
            assertFalse(
                "a good file must not need a repair\n--- events ---\n${log.takeLast(4000)}",
                log.contains("\"download_repair_failed\""),
            )

            val published = waitForUri(title)
            assertNotNull("the finished file must be published into Downloads/VDOGrabber", published)
            val uri = requireNotNull(published)
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(ctx, uri)
                assertNotNull(
                    "the published file must hold a video stream",
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO),
                )
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }
            ctx.contentResolver.delete(uri, null, null)
        } finally {
            activity.finish()
            try { server.close() } catch (_: Exception) {}
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun rawEvents(): String = try {
        if (events.exists()) events.readText() else ""
    } catch (e: Exception) {
        ""
    }

    /** events.jsonl with JSON's `\/` escapes undone, so URL matching works. */
    private fun eventsText(): String = rawEvents().replace("\\/", "/")

    private fun waitFor(timeoutMs: Long, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            Thread.sleep(1000)
        }
        return check()
    }

    /** Published row under Downloads/VDOGrabber whose name starts with [title]. */
    private fun waitForUri(title: String): Uri? {
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("$title%")
        var found: Uri? = null
        waitFor(30_000) {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                selection, args, null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    found = ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0),
                    )
                }
            }
            found != null
        }
        return found
    }

    /** Minimal HTTP/1.1 server: answers every request with the whole clip. */
    private fun serve(server: ServerSocket, file: File, hits: AtomicInteger) {
        while (!server.isClosed) {
            val s = try {
                server.accept()
            } catch (e: Exception) {
                return
            }
            try {
                s.soTimeout = 10_000
                val input = s.getInputStream().bufferedReader()
                input.readLine() // request line
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val body = file.readBytes()
                val head = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n" +
                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().apply {
                    write(head.toByteArray())
                    write(body)
                    flush()
                }
                hits.incrementAndGet()
            } catch (_: Exception) {
            } finally {
                try { s.close() } catch (_: Exception) {}
            }
        }
    }
}
