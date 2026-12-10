package com.vdograbber.app

/**
 * v1.9.30: pure helpers for the downloaded-video health check / repair
 * (issue #11 follow-up). No Android types, so the JVM unit tests cover the
 * decision rules without an emulator - the Android side lives in
 * [MediaRepair].
 */
object MediaCheck {

    enum class Issue { OK, EMPTY, UNREADABLE, NO_STREAM }

    class Verdict(val issue: Issue, val detail: String = "") {
        val ok: Boolean get() = issue == Issue.OK
    }

    /** Why a finished download is not usable, decided from the metadata
     *  probe alone (ffmpeg's deeper tail probe is optional, see
     *  [MediaRepair.probeError]). */
    fun verdictOf(
        hasVideo: Boolean,
        hasAudio: Boolean,
        retrieverError: String?,
    ): Verdict = when {
        retrieverError != null -> Verdict(Issue.UNREADABLE, retrieverError.take(120))
        !hasVideo && !hasAudio -> Verdict(Issue.NO_STREAM, "ไม่พบสตรีมวิดีโอ/เสียง")
        else -> Verdict(Issue.OK)
    }

    /** ffmpeg args that rebuild a clean MP4 index without re-encoding.
     *  A stream copy keeps the original quality and is fast; the fresh
     *  container fixes a broken/odd header, a wrong extension (TS/FLV
     *  renamed to .mp4) and a missing faststart index. */
    fun remuxArgs(input: String, output: String): List<String> = listOf(
        "-hide_banner",
        "-nostdin",
        "-y",
        "-err_detect", "ignore_err",
        "-i", input,
        "-map", "0:v?",
        "-map", "0:a?",
        "-c", "copy",
        "-movflags", "+faststart",
        output,
    )

    /** ffmpeg args for a fast "is the tail readable?" probe: decode only the
     *  last two seconds, so a huge file is not fully decoded. */
    fun probeArgs(input: String): List<String> = listOf(
        "-hide_banner",
        "-nostdin",
        "-v", "error",
        "-sseof", "-2",
        "-i", input,
        "-f", "null",
        "-",
    )

    /** The most useful line of ffmpeg's output for a log record or a toast -
     *  the real cause instead of the whole banner. */
    fun errorSummary(output: String?): String {
        val text = output.orEmpty()
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val key = lines.lastOrNull {
            it.contains("Error", true) || it.contains("Invalid", true) ||
                it.contains("moov", true) || it.contains("could not", true)
        }
        return (key ?: lines.lastOrNull().orEmpty()).take(200)
    }
}
