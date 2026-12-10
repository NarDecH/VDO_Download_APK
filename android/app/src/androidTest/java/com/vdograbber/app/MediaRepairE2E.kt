package com.vdograbber.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * v1.9.30: real-engine E2E for the download health check + repair.
 *
 * No fixture is shipped: ffmpeg itself generates a small MPEG-TS clip, the
 * test remuxes it into MP4 with the SAME args the app uses, and checks with
 * the real parser that the result opens. A garbage file must be reported as
 * unreadable and its repair must fail without throwing.
 */
@RunWith(AndroidJUnit4::class)
class MediaRepairE2E {

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun bundledFfmpegRuns() {
        assumeTrue("ffmpeg must be packaged", MediaRepair.ffmpegUsable(ctx))
        val (code, out) = MediaRepair.runFfmpeg(ctx, listOf("-hide_banner", "-version"))
        assertTrue("ffmpeg -version must exit 0 (got $code: ${MediaCheck.errorSummary(out)})", code == 0)
        assertTrue("ffmpeg must print its version", out.contains("ffmpeg version", true))
    }

    @Test
    fun tsClipIsRemuxedIntoPlayableMp4() {
        assumeTrue("ffmpeg must be packaged", MediaRepair.ffmpegUsable(ctx))
        val dir = File(ctx.cacheDir, "repair-e2e").apply {
            deleteRecursively(); mkdirs()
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

        val mp4 = File(dir, "clip.mp4")
        val (ok, err) = MediaRepair.repairTo(ctx, ts, mp4)
        assertTrue("remux must succeed ($err)", ok)
        assertTrue("remuxed file must be a real mp4", mp4.length() > 0)
        assertTrue("remuxed file must open with a video stream", MediaRepair.inspect(mp4).ok)

        dir.deleteRecursively()
    }

    @Test
    fun garbageFileIsReportedAndRepairFailsCleanly() {
        assumeTrue("ffmpeg must be packaged", MediaRepair.ffmpegUsable(ctx))
        val dir = File(ctx.cacheDir, "repair-e2e-bad").apply {
            deleteRecursively(); mkdirs()
        }
        val bad = File(dir, "bad.mp4").apply { writeBytes(ByteArray(8192) { 0x41 }) }
        val verdict = MediaRepair.inspect(bad)
        assertFalse("a text file named .mp4 must not pass the check", verdict.ok)

        val out = File(dir, "bad-fixed.mp4")
        val (ok, err) = MediaRepair.repairTo(ctx, bad, out)
        assertFalse("garbage cannot be repaired", ok)
        assertTrue("the failure must come with a reason", err.isNotEmpty())
        assertFalse("no broken output may be left behind", out.exists())

        dir.deleteRecursively()
    }
}
