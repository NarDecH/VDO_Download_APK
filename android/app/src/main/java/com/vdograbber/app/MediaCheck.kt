package com.vdograbber.app

/**
 * v1.9.30: pure helpers for the downloaded-video health check / repair
 * (issue #11 follow-up). No Android types, so the JVM unit tests cover the
 * decision rules without an emulator - the Android side lives in
 * [MediaRepair].
 */
object MediaCheck {

    enum class Issue { OK, EMPTY, UNREADABLE, NO_STREAM, TOO_SMALL, NO_DURATION }

    /** v1.9.31 (field log 2026-12-10): a playable clip is never a few hundred
     *  bytes. X's audio-only rendition gave 781 bytes with 0.0 s and was
     *  still reported as done, so anything under this floor is a stub.
     *  Desktop twin: MIN_MEDIA_BYTES in app/core/downloader.py. */
    const val MIN_MEDIA_BYTES = 4096L

    class Verdict(val issue: Issue, val detail: String = "") {
        val ok: Boolean get() = issue == Issue.OK
    }

    /** Why a finished download is not usable, decided from the metadata
     *  probe alone (ffmpeg's deeper tail probe is optional, see
     *  [MediaRepair.probeError]).
     *
     *  `sizeBytes` / `durationMs` are optional facts: -1 means "unknown", and
     *  an unknown value never fails a file, so older call sites keep working. */
    fun verdictOf(
        hasVideo: Boolean,
        hasAudio: Boolean,
        retrieverError: String?,
        sizeBytes: Long = -1L,
        durationMs: Long = -1L,
    ): Verdict = when {
        retrieverError != null -> Verdict(Issue.UNREADABLE, retrieverError.take(120))
        sizeBytes in 0L until MIN_MEDIA_BYTES ->
            Verdict(Issue.TOO_SMALL, "ไฟล์เล็กผิดปกติ ($sizeBytes ไบต์) - ข้อมูลวิดีโอไม่ครบ")
        !hasVideo && !hasAudio -> Verdict(Issue.NO_STREAM, "ไม่พบสตรีมวิดีโอ/เสียง")
        durationMs == 0L ->
            Verdict(Issue.NO_DURATION, "ไฟล์ไม่มีความยาว (duration 0) - ข้อมูลวิดีโอไม่ครบ")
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
