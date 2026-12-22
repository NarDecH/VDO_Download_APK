package com.vdograbber.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.5.0: JVM unit tests for the active-stream-jobs registry that backs the
 * media sheet's "กำลังดาวน์โหลด" tab and the chip ticker. Pure JVM state -
 * no Android framework types involved.
 */
class DownloadJobsTest {

    @Before
    fun reset() = DownloadJobs.clear()

    @Test
    fun `register adds a job and active returns it oldest-first`() {
        val a = DownloadJobs.register("aaa", "http://x/a.m3u8", "A")
        Thread.sleep(2) // startedAt resolution
        val b = DownloadJobs.register("bbb", "http://x/b.m3u8", "B")
        assertEquals(2, DownloadJobs.count())
        assertEquals(listOf("aaa", "bbb"), DownloadJobs.active().map { it.pid })
        assertEquals("A", a.title)
        assertEquals("B", b.title)
    }

    @Test
    fun `percent is per job and currentPercent takes the max`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A")
        DownloadJobs.register("bbb", "http://x/b.m3u8", "B")
        assertEquals(-1, DownloadJobs.currentPercent()) // no report yet
        DownloadJobs.update("bbb", 42)
        assertEquals(42, DownloadJobs.get("bbb")?.percent)
        assertEquals(-1, DownloadJobs.get("aaa")?.percent) // untouched
        DownloadJobs.update("aaa", 10)
        assertEquals(42, DownloadJobs.currentPercent())
        DownloadJobs.update("bbb", 99)
        assertEquals(99, DownloadJobs.currentPercent())
    }

    @Test
    fun `remove drops only the finished job`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A")
        DownloadJobs.register("bbb", "http://x/b.m3u8", "B")
        DownloadJobs.remove("aaa")
        assertEquals(listOf("bbb"), DownloadJobs.active().map { it.pid })
        DownloadJobs.remove("missing") // no-op
        assertEquals(1, DownloadJobs.count())
    }

    @Test
    fun `markCancelled hides the job once and arms the one-shot flag`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A")
        assertTrue(DownloadJobs.markCancelled("aaa"))
        assertEquals(0, DownloadJobs.count()) // immediately gone from the tab
        assertTrue(DownloadJobs.consumeCancelled("aaa"))
        assertFalse("flag is one-shot", DownloadJobs.consumeCancelled("aaa"))
        // unknown / already-finished pid: nothing to cancel
        assertFalse(DownloadJobs.markCancelled("aaa"))
        assertFalse(DownloadJobs.consumeCancelled("nope"))
    }

    @Test
    fun `clear empties jobs and cancel flags (service destroyed)`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A")
        DownloadJobs.markCancelled("aaa")
        DownloadJobs.register("bbb", "http://x/b.m3u8", "B")
        DownloadJobs.clear()
        assertEquals(0, DownloadJobs.count())
        assertEquals(-1, DownloadJobs.currentPercent())
        assertFalse(DownloadJobs.consumeCancelled("aaa")) // flags wiped too
    }

    @Test
    fun `clearActive keeps cancel and pause flags for the finishing worker`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A")
        DownloadJobs.markCancelled("aaa")
        DownloadJobs.register("bbb", "http://x/b.m3u8", "B")
        DownloadJobs.markPaused("bbb")
        DownloadJobs.clearActive()
        assertEquals(0, DownloadJobs.count())
        assertEquals(-1, DownloadJobs.currentPercent())
        // v1.9.42: the service is destroyed on the last cancel while the
        // worker still has to report download_cancel / paused
        assertTrue(DownloadJobs.consumeCancelled("aaa"))
        assertTrue(DownloadJobs.consumePaused("bbb"))
        assertFalse(DownloadJobs.consumeCancelled("aaa"))
    }

    // ---- v1.7.0: หยุดพัก (pause) mirrors the cancel one-shot semantics ----

    @Test
    fun `register keeps titleBase for the paused resume`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A", "clip 2")
        assertEquals("clip 2", DownloadJobs.get("aaa")?.titleBase)
        // default when the service did not pass one (old call shape)
        DownloadJobs.register("bbb", "http://x/b.m3u8", "B")
        assertEquals("", DownloadJobs.get("bbb")?.titleBase)
    }

    @Test
    fun `markPaused hides the job once and arms the one-shot flag`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A", "stem")
        assertTrue(DownloadJobs.markPaused("aaa"))
        assertEquals(0, DownloadJobs.count()) // immediately gone from the tab
        assertTrue(DownloadJobs.consumePaused("aaa"))
        assertFalse("flag is one-shot", DownloadJobs.consumePaused("aaa"))
        // unknown / already-finished pid: nothing to pause
        assertFalse(DownloadJobs.markPaused("aaa"))
        assertFalse(DownloadJobs.consumePaused("nope"))
    }

    @Test
    fun `pause and cancel flags do not leak into each other`() {
        DownloadJobs.register("aaa", "http://x/a.m3u8", "A")
        assertTrue(DownloadJobs.markPaused("aaa"))
        assertFalse("a paused job cannot be cancelled afterwards",
            DownloadJobs.markCancelled("aaa"))
        assertFalse(DownloadJobs.consumeCancelled("aaa"))
        DownloadJobs.register("bbb", "http://x/b.m3u8", "B")
        assertTrue(DownloadJobs.markCancelled("bbb"))
        assertFalse("a cancelled job cannot be paused afterwards",
            DownloadJobs.markPaused("bbb"))
        assertFalse(DownloadJobs.consumePaused("bbb"))
    }
}
