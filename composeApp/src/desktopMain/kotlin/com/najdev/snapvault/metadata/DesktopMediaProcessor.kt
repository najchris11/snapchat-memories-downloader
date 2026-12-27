package com.najdev.snapvault.metadata

import com.najdev.snapvault.BinaryExtractor
import com.najdev.snapvault.runCommand
import com.najdev.snapvault.waitForOrKill
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal fun gpsCoordinateArguments(extension: String, latitude: Double, longitude: Double): List<String> {
    // ExifTool stores GPSLatitude/Longitude on videos as signed XMP values. A separate
    // hemisphere Ref is ignored there, so absolute western/southern coordinates silently
    // become east/north. Image EXIF GPS uses the traditional absolute value + Ref pair.
    if (extension in SupportedMediaExtensions.VIDEO) {
        return listOf("-GPSLatitude=$latitude", "-GPSLongitude=$longitude")
    }
    val latRef = if (latitude >= 0) "N" else "S"
    val lonRef = if (longitude >= 0) "E" else "W"
    return listOf(
        "-GPSLatitude=${Math.abs(latitude)}",
        "-GPSLatitudeRef=$latRef",
        "-GPSLongitude=${Math.abs(longitude)}",
        "-GPSLongitudeRef=$lonRef",
    )
}

private fun videoDateArguments(exifDate: String): List<String> = listOf(
    "-CreateDate=$exifDate", "-MediaCreateDate=$exifDate", "-TrackCreateDate=$exifDate", "-ModifyDate=$exifDate",
)

private val isoDate = Regex("""(\d{4})-(\d{2})-(\d{2})(?:\s+(\d{2}):(\d{2}):(\d{2}))?""")
private val dottedDate = Regex("""(\d{2})\.(\d{2})\.(\d{4})(?:\s+(\d{2}):(\d{2}):(\d{2}))?""")
private val exifDateFormat = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

/** A date from an export, as exiftool wants it: "YYYY:MM:DD HH:MM:SS". */
private class ExportDate(val exif: String) {
    /** Best effort: a file system that refuses the time still has a correctly tagged file. */
    fun stampModificationTime(file: File) {
        try {
            file.setLastModified(LocalDateTime.parse(exif, exifDateFormat).toInstant(ZoneOffset.UTC).toEpochMilli())
        } catch (_: Exception) {}
    }
}

/** Accepts "YYYY-MM-DD" or "DD.MM.YYYY", each with an optional time; a missing time is midnight. */
private fun parseExportDate(text: String?): ExportDate? {
    if (text == null) return null
    fun exportDate(yearMonthDay: List<String>, time: List<String>) =
        ExportDate(yearMonthDay.joinToString(":") + " " + time.joinToString(":") { it.ifEmpty { "00" } })

    isoDate.find(text)?.groupValues?.let { return exportDate(it.slice(1..3), it.slice(4..6)) }
    dottedDate.find(text)?.groupValues?.let { return exportDate(it.slice(1..3).reversed(), it.slice(4..6)) }
    return null
}

class DesktopMediaProcessor(
    private val gpsExiftool: () -> String? = { BinaryExtractor.checkCommand("exiftool") },
    private val writeGpsTags: (List<String>) -> Int = { runCommand(it).exitCode },
) : MediaProcessor {

    // Probed once on first use; null means videos are software-encoded (libx264).
    private val hwEncoder: String? by lazy { detectHwEncoder() }

    // After repeated real-file failures the hardware encoder is demoted for the rest of
    // the session — the probe validated it once, so persistent failures mean something
    // environmental (driver state, GPU contention) that retrying every file won't fix.
    @Volatile private var hwDemoted = false
    private val consecutiveHwFailures = java.util.concurrent.atomic.AtomicInteger(0)
    private val hwEncodedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val swEncodedCount = java.util.concurrent.atomic.AtomicInteger(0)

    private companion object {
        const val HW_DEMOTION_THRESHOLD = 3
        const val PROBE_TIMEOUT_SECONDS = 20L
    }

    // `ffmpeg -encoders` lists every encoder compiled into the build, not what the
    // hardware can run (distro builds list NVENC on AMD-only machines), so detection
    // runs a real 1-frame test encode per candidate and picks the first that works.
    private fun detectHwEncoder(): String? {
        val ffmpegPath = BinaryExtractor.checkCommand("ffmpeg") ?: return null
        return EncoderConfig.CANDIDATES.firstOrNull { probeEncoder(ffmpegPath, it) }
    }

    private fun probeEncoder(ffmpegPath: String, encoder: String): Boolean = try {
        val proc = ProcessBuilder(EncoderConfig.probeArgs(ffmpegPath, encoder))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!proc.waitFor(PROBE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            false
        } else {
            proc.exitValue() == 0
        }
    } catch (_: Exception) {
        false
    }

    override fun activeVideoEncoder(): String? = if (hwDemoted) null else hwEncoder

    override fun videoEncodeStats(): VideoEncodeStats =
        VideoEncodeStats(hardware = hwEncodedCount.get(), software = swEncodedCount.get())

    override fun resetVideoEncodeStats() {
        hwEncodedCount.set(0)
        swEncodedCount.set(0)
    }

    override fun checkExifTool(): Boolean {
        val path = BinaryExtractor.checkCommand("exiftool") ?: return false
        return try {
            val process = ProcessBuilder(path, "-ver").start()
            process.waitFor() == 0
        } catch (e: IOException) {
            false
        } catch (e: InterruptedException) {
            false
        }
    }

    override fun checkFFmpeg(): Boolean {
        val path = BinaryExtractor.checkCommand("ffmpeg") ?: return false
        return try {
            val process = ProcessBuilder(path, "-version").start()
            process.waitFor() == 0
        } catch (e: IOException) {
            false
        } catch (e: InterruptedException) {
            false
        }
    }

    private fun hasRiffSignature(file: File): Boolean = try {
        file.inputStream().use { s ->
            val h = ByteArray(4).also { s.read(it) }
            h[0] == 'R'.code.toByte() && h[1] == 'I'.code.toByte() &&
                h[2] == 'F'.code.toByte() && h[3] == 'F'.code.toByte()
        }
    } catch (_: Exception) { false }

    override fun writeGpsMetadata(filePath: String, latitude: Double, longitude: Double, dateStr: String?): Boolean {
        val file = File(filePath)
        if (!file.exists()) return false

        val path = gpsExiftool() ?: return false

        val args = mutableListOf(
            path,
            "-overwrite_original",
            "-q",
        )
        args += gpsCoordinateArguments(file.extension.lowercase(), latitude, longitude)

        val date = parseExportDate(dateStr)
        if (date != null) {
            val ext = file.extension.lowercase()
            if (ext in SupportedMediaExtensions.IMAGE) {
                val capture = gpsCaptureTime(dateStr, latitude, longitude)
                args += imageDateArguments(capture?.exifLocalDateTime ?: date.exif, capture?.offset)
            } else if (ext in SupportedMediaExtensions.VIDEO) {
                args += videoDateArguments(date.exif)
            }
        }

        args.add(filePath)

        return try {
            val exitCode = writeGpsTags(args)

            date?.stampModificationTime(file)
            exitCode == 0
        } catch (e: Exception) {
            false
        }
    }

    override fun writeDateMetadata(filePath: String, dateTimeUtc: String): Boolean {
        val file = File(filePath)
        if (!file.exists()) return false

        val path = BinaryExtractor.checkCommand("exiftool") ?: return false

        val date = parseExportDate(dateTimeUtc) ?: return false

        val ext = file.extension.lowercase()
        val args = mutableListOf(path, "-overwrite_original", "-q")

        if (ext in SupportedMediaExtensions.IMAGE) {
            args += imageDateArguments(date.exif)
        } else if (ext in SupportedMediaExtensions.VIDEO) {
            args += videoDateArguments(date.exif)
        } else {
            return false
        }

        args.add(filePath)

        return try {
            val exitCode = runCommand(args).exitCode
            if (exitCode == 0) date.stampModificationTime(file)
            exitCode == 0
        } catch (e: Exception) {
            false
        }
    }

    // One exiftool call for the images and one for the videos; other files are not counted.
    override fun writeDateMetadataBatch(
        filePaths: List<String>,
        dateOnly: String,
        onError: ((String) -> Unit)?,
    ): Int {
        if (filePaths.isEmpty()) return 0
        val exifPath = BinaryExtractor.checkCommand("exiftool")
            ?: return super.writeDateMetadataBatch(filePaths, dateOnly, onError)

        // exiftool expects "YYYY:MM:DD HH:MM:SS"
        val exifDate = "${dateOnly.replace("-", ":")} 00:00:00"

        val imageExts = SupportedMediaExtensions.IMAGE
        val videoExts = SupportedMediaExtensions.VIDEO
        val images = filePaths.filter { File(it).extension.lowercase() in imageExts }
        val videos = filePaths.filter { File(it).extension.lowercase() in videoExts }

        val epochMs = runCatching {
            LocalDate.parse(dateOnly).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrNull()

        // Run one exiftool call for the given group. Returns the list of paths that succeeded.
        // Pre-filters missing files and RIFF-misnamed PNGs (both cause exiftool rc=1, poisoning
        // the whole batch). On batch failure for other reasons, falls back per-file.
        fun runGroup(paths: List<String>, tagArgs: List<String>): List<String> {
            val present = mutableListOf<String>()
            for (path in paths) {
                val f = File(path)
                when {
                    !f.exists() -> onError?.invoke("[metadata] file not found: ${f.name}")
                    // Snapchat stores some overlays as WebP but names them .png; exiftool rejects
                    // them as "not a valid PNG (looks more like a RIFF)" and fails the whole batch.
                    f.extension.lowercase() == "png" && hasRiffSignature(f) ->
                        onError?.invoke("[metadata] skipped RIFF-as-PNG (WebP mislabeled): ${f.name}")
                    else -> present.add(path)
                }
            }
            if (present.isEmpty()) return emptyList()

            val batchArgs = listOf(exifPath, "-overwrite_original", "-q") + tagArgs + present
            return runCatching {
                val (rc, output) = runCommand(batchArgs)
                if (rc == 0) return present

                // Batch failed for another reason — surface output and retry per-file to pinpoint
                if (output.isNotBlank()) onError?.invoke("[exiftool batch rc=$rc] ${output.trim()}")
                val succeeded = mutableListOf<String>()
                for (path in present) {
                    val singleArgs = listOf(exifPath, "-overwrite_original", "-q") + tagArgs + listOf(path)
                    val (singleRc, singleOut) = runCommand(singleArgs)
                    if (singleRc == 0) {
                        succeeded.add(path)
                    } else {
                        val name = File(path).name
                        val reason = singleOut.trim().ifBlank { "exit $singleRc" }
                        onError?.invoke("[exiftool] $name — $reason")
                    }
                }
                succeeded
            }.getOrElse { e ->
                onError?.invoke("[exiftool] exception: ${e.message}")
                emptyList()
            }
        }

        var successCount = 0

        if (images.isNotEmpty()) {
            val succeeded = runGroup(images, imageDateArguments(exifDate))
            successCount += succeeded.size
            epochMs?.let { ms -> succeeded.forEach { File(it).setLastModified(ms) } }
        }

        if (videos.isNotEmpty()) {
            val succeeded = runGroup(videos, videoDateArguments(exifDate))
            successCount += succeeded.size
            epochMs?.let { ms -> succeeded.forEach { File(it).setLastModified(ms) } }
        }

        return successCount
    }

    override fun combineVideoWithOverlay(videoPath: String, overlayPath: String, outputPath: String): Boolean {
        val ffmpegPath = BinaryExtractor.checkCommand("ffmpeg") ?: return false

        // Discard stdout+stderr — FFmpeg writes verbose progress to stderr and the pipe buffer
        // (~64 KB on macOS) fills up for long videos, causing waitFor() to block forever.
        fun runEncode(encoder: String?): Int =
            ProcessBuilder(EncoderConfig.combineArgs(ffmpegPath, encoder, videoPath, overlayPath, outputPath))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start().waitForOrKill()

        val encoder = if (hwDemoted) null else hwEncoder
        var usedHardware = encoder != null
        var exitCode = runEncode(encoder)

        if (exitCode != 0 && encoder != null) {
            // Hardware encoder failed on a real file (probe passed, so this is content- or
            // state-specific) — retry this file with libx264 and count toward demotion.
            System.err.println("[hwaccel] $encoder failed for ${File(videoPath).name}, retrying with libx264")
            if (consecutiveHwFailures.incrementAndGet() >= HW_DEMOTION_THRESHOLD && !hwDemoted) {
                hwDemoted = true
                System.err.println("[hwaccel] $encoder demoted after $HW_DEMOTION_THRESHOLD consecutive failures; using libx264 for the rest of this session")
            }
            File(outputPath).delete()
            usedHardware = false
            exitCode = runEncode(null)
        } else if (exitCode == 0 && encoder != null) {
            consecutiveHwFailures.set(0)
        }

        if (exitCode == 0) {
            if (usedHardware) hwEncodedCount.incrementAndGet() else swEncodedCount.incrementAndGet()
        }

        // Metadata is no longer copied here: OverlayCombiner.processPair runs the same
        // copyMetadata seam it uses for images, so original-deletion is gated on the copy's
        // actual result for video too, not on FFmpeg's exit code alone.
        return exitCode == 0
    }
}
