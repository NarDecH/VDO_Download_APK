package com.vdograbber.app

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * v1.9.30: integrity check + repair for downloaded videos.
 *
 * Check: MediaMetadataRetriever opens the container (audio/video streams
 * present) - the same rule the publish step used since v1.9.28 - plus an
 * ffmpeg tail probe that decodes the last two seconds, which catches a
 * truncated download that still opens.
 *
 * Repair: stream-copy remux into a fresh MP4 (`-c copy`, `+faststart`). This
 * fixes a bad/odd container, a TS/FLV payload saved under .mp4, and a
 * missing index - without re-encoding, so quality and speed are unchanged.
 * Broken media DATA cannot be restored; that case is reported, never hidden.
 *
 * ffmpeg comes from youtubedl-android: the binary is
 * `nativeLibraryDir/libffmpeg.so`, its shared libs are unpacked to
 * `noBackupFilesDir/youtubedl-android/packages/ffmpeg/usr/lib` by
 * [FFmpeg.init] (same layout YoutubeDL itself uses for postprocessing).
 */
object MediaRepair {

    /** Result of checking (and maybe repairing) one file. */
    class Outcome(
        val readable: Boolean,
        val wasDamaged: Boolean,
        val repaired: Boolean,
        val detail: String = "",
    )

    private const val FFMPEG_TIMEOUT_S = 300L
    @Volatile private var ffmpegReady = false

    // ------------------------------------------------------------- check

    /** Container check from Android's own metadata parser (fast, no deps). */
    fun inspect(file: File): MediaCheck.Verdict {
        if (!file.exists() || file.length() <= 0L) {
            return MediaCheck.Verdict(MediaCheck.Issue.EMPTY, "ไฟล์ว่าง (0 ไบต์)")
        }
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val hasVideo = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            // v1.9.31: size and length are part of the verdict - a 781-byte
            // 0.0 s stub opened fine but was not playable
            val durationMs = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
            MediaCheck.verdictOf(hasVideo, hasAudio, null, file.length(), durationMs)
        } catch (e: Exception) {
            MediaCheck.Verdict(MediaCheck.Issue.UNREADABLE, e.javaClass.simpleName)
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    /** Decode the last two seconds with ffmpeg. Returns "" when the tail is
     *  clean, otherwise the error line ("" also when ffmpeg itself cannot
     *  run - an engine problem must not mark a good file as damaged). */
    fun probeError(ctx: Context, file: File): String {
        if (!ffmpegUsable(ctx)) return ""
        val (code, out) = runFfmpeg(ctx, MediaCheck.probeArgs(file.absolutePath))
        if (code == 0 && out.isBlank()) return ""
        return MediaCheck.errorSummary(out).ifEmpty { if (code == 0) "" else "ffmpeg exit $code" }
    }

    // ------------------------------------------------------------ repair

    /** Remux [input] into [output]; true only when the result re-verifies. */
    fun repairTo(ctx: Context, input: File, output: File): Pair<Boolean, String> {
        if (!ffmpegUsable(ctx)) return false to "ไม่พบ ffmpeg ในแอป"
        try { if (output.exists()) output.delete() } catch (_: Exception) {}
        val (code, out) = runFfmpeg(ctx, MediaCheck.remuxArgs(input.absolutePath, output.absolutePath))
        if (code != 0 || !output.exists() || output.length() <= 0L) {
            try { if (output.exists()) output.delete() } catch (_: Exception) {}
            return false to MediaCheck.errorSummary(out).ifEmpty { "ffmpeg exit $code" }
        }
        val v = inspect(output)
        if (!v.ok) {
            try { output.delete() } catch (_: Exception) {}
            return false to v.detail.ifEmpty { "ผลลัพธ์ยังเปิดไม่ได้" }
        }
        return true to ""
    }

    /**
     * Repair [file] in place: remux to a sibling temp file and swap it in only
     * when the result verifies. The original is untouched on failure.
     */
    fun repairInPlace(ctx: Context, file: File): Pair<Boolean, String> {
        val tmp = File(file.parentFile ?: ctx.cacheDir, "${file.nameWithoutExtension}.repaired.mp4")
        val (ok, err) = repairTo(ctx, file, tmp)
        if (!ok) return false to err
        return try {
            if (!file.delete()) return false to "แทนที่ไฟล์เดิมไม่ได้"
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            true to ""
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Check one finished download from the media sheet and repair it when
     * needed. MediaStore rows are read through the content resolver into the
     * cache (the public Downloads/VDOGrabber path is not readable on Q+), then
     * written back to the same URI so the gallery entry keeps its name.
     */
    fun checkCandidate(ctx: Context, uri: Uri?, raw: File?, name: String): Outcome {
        val dir = File(ctx.cacheDir, "media-check").apply { mkdirs() }
        val safe = StreamArgs.sanitizeFilename(name).ifEmpty { "file" }
        val src = File(dir, "in-$safe")
        var viaUri = false
        try {
            when {
                uri != null -> {
                    ctx.contentResolver.openInputStream(uri)?.use { input ->
                        src.outputStream().use { input.copyTo(it) }
                    } ?: return Outcome(false, false, false, "เปิดไฟล์ไม่ได้")
                    viaUri = true
                }
                raw != null && raw.canRead() -> src.delete()
                else -> return Outcome(false, false, false, "อ่านไฟล์ไม่ได้")
            }
            val input = if (viaUri) src else raw!!

            var verdict = inspect(input)
            var probe = if (verdict.ok) probeError(ctx, input) else ""
            if (verdict.ok && probe.isEmpty()) {
                return Outcome(true, false, false)
            }
            val reason = if (!verdict.ok) verdict.detail else probe
            FileLog.app("WARN", "dl", "file check failed: $name ($reason)")

            val fixed = File(dir, "out-$safe.mp4")
            val (ok, err) = repairTo(ctx, input, fixed)
            if (!ok) {
                FileLog.app("ERROR", "dl", "repair failed: $name ($err)")
                return Outcome(true, true, false, err)
            }
            // the repaired file must replace the original identity
            if (viaUri) {
                ctx.contentResolver.openOutputStream(uri!!, "wt")?.use { out ->
                    fixed.inputStream().use { it.copyTo(out) }
                } ?: return Outcome(true, true, false, "เขียนทับไฟล์ไม่ได้")
            } else {
                fixed.copyTo(raw!!, overwrite = true)
            }
            fixed.delete()
            return Outcome(true, true, true)
        } catch (e: Exception) {
            FileLog.app("ERROR", "dl", "check/repair error: $name ($e)")
            return Outcome(true, true, false, e.message ?: e.javaClass.simpleName)
        } finally {
            try { if (src.exists()) src.delete() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------ ffmpeg

    /** True when the bundled ffmpeg binary and its libs are on disk. */
    fun ffmpegUsable(ctx: Context): Boolean = try {
        ensureFfmpeg(ctx)
        ffmpegBinary(ctx).let { it.exists() && it.canExecute() } && ffmpegLibDir(ctx).isDirectory
    } catch (e: Exception) {
        FileLog.app("ERROR", "dl", "ffmpeg unavailable: $e")
        false
    }

    /** Run ffmpeg with [args]; returns (exit code, merged output tail). */
    fun runFfmpeg(ctx: Context, args: List<String>): Pair<Int, String> = try {
        ensureFfmpeg(ctx)
        val pb = ProcessBuilder(listOf(ffmpegBinary(ctx).absolutePath) + args)
        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = ffmpegLibDir(ctx).absolutePath
        env["HOME"] = ctx.cacheDir.absolutePath
        pb.redirectErrorStream(true)
        val p = pb.start()
        val text = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(FFMPEG_TIMEOUT_S, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            -1 to "timeout"
        } else {
            p.exitValue() to text.takeLast(4000)
        }
    } catch (e: Exception) {
        -1 to (e.message ?: e.javaClass.simpleName)
    }

    private fun ensureFfmpeg(ctx: Context) {
        if (ffmpegReady) return
        synchronized(this) {
            if (ffmpegReady) return
            FFmpeg.getInstance().init(ctx.applicationContext)
            ffmpegReady = true
        }
    }

    private fun ffmpegBinary(ctx: Context): File =
        File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    private fun ffmpegLibDir(ctx: Context): File = File(
        File(ctx.noBackupFilesDir, "youtubedl-android"),
        "packages/ffmpeg/usr/lib",
    )
}
