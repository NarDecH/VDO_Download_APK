package com.vdograbber.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaCheckTest {

    @Test
    fun fileWithVideoIsOk() {
        val v = MediaCheck.verdictOf(hasVideo = true, hasAudio = false, retrieverError = null)
        assertTrue(v.ok)
        assertEquals(MediaCheck.Issue.OK, v.issue)
    }

    @Test
    fun fileWithAudioOnlyIsOk() {
        assertTrue(MediaCheck.verdictOf(hasVideo = false, hasAudio = true, null).ok)
    }

    @Test
    fun containerWithoutStreamsIsNoStream() {
        val v = MediaCheck.verdictOf(false, false, null)
        assertFalse(v.ok)
        assertEquals(MediaCheck.Issue.NO_STREAM, v.issue)
        assertTrue(v.detail.isNotEmpty())
    }

    @Test
    fun unreadableContainerKeepsTheErrorKind() {
        val v = MediaCheck.verdictOf(true, true, "IllegalStateException")
        assertFalse(v.ok)
        assertEquals(MediaCheck.Issue.UNREADABLE, v.issue)
        assertEquals("IllegalStateException", v.detail)
    }

    @Test
    fun tinyFileIsTooSmall() {
        // v1.9.31: X's audio-only rendition = 781 bytes, 0.0 s, reported done
        val v = MediaCheck.verdictOf(true, true, null, sizeBytes = 781L, durationMs = 0L)
        assertFalse(v.ok)
        assertEquals(MediaCheck.Issue.TOO_SMALL, v.issue)
        assertTrue(v.detail.isNotEmpty())
    }

    @Test
    fun zeroDurationIsNoDuration() {
        val v = MediaCheck.verdictOf(
            hasVideo = true, hasAudio = false, retrieverError = null,
            sizeBytes = 19_022_771L, durationMs = 0L,
        )
        assertFalse(v.ok)
        assertEquals(MediaCheck.Issue.NO_DURATION, v.issue)
    }

    @Test
    fun unknownSizeAndDurationKeepTheOldVerdict() {
        // -1 means "not measured": never fails a file on a missing fact
        assertTrue(MediaCheck.verdictOf(true, false, null, -1L, -1L).ok)
        assertTrue(MediaCheck.verdictOf(
            true, true, null, MediaCheck.MIN_MEDIA_BYTES, 140_010L).ok)
    }

    @Test
    fun remuxArgsStreamCopyIntoFaststartMp4() {
        val args = MediaCheck.remuxArgs("/tmp/in.ts", "/tmp/out.mp4")
        assertTrue(args.containsAll(listOf("-c", "copy")))
        assertTrue(args.containsAll(listOf("-movflags", "+faststart")))
        // optional stream maps: audio-less and video-less files must not fail
        assertTrue(args.contains("0:v?"))
        assertTrue(args.contains("0:a?"))
        assertEquals("/tmp/out.mp4", args.last())
        assertTrue(args.indexOf("-i") < args.indexOf("/tmp/in.ts"))
    }

    @Test
    fun probeReadsOnlyTheEndOfTheFile() {
        val args = MediaCheck.probeArgs("/tmp/in.mp4")
        assertTrue(args.containsAll(listOf("-sseof", "-2")))
        assertEquals("error", args[args.indexOf("-v") + 1])
    }

    @Test
    fun errorSummaryPrefersTheErrorLine() {
        val out = "ffmpeg version 6.1\nInput #0, mov,mp4\nError opening output files: Invalid argument\n"
        assertEquals("Error opening output files: Invalid argument", MediaCheck.errorSummary(out))
    }

    @Test
    fun errorSummaryFallsBackToTheLastLine() {
        assertEquals("frame=  1 fps=0.0", MediaCheck.errorSummary("line one\nframe=  1 fps=0.0\n"))
        assertEquals("", MediaCheck.errorSummary(null))
    }
}
