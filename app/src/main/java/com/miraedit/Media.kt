package com.miraedit

import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Error raised when FFmpeg/FFprobe is unavailable or media cannot be read. */
class MediaException(message: String) : RuntimeException(message)

fun round3(value: Double): Double = Math.round(value * 1000.0) / 1000.0
fun fmt3(value: Double): String = String.format(Locale.US, "%.3f", value)
fun fmt2(value: Double): String = String.format(Locale.US, "%.2f", value)
fun clamp(value: Double, lo: Double, hi: Double): Double = maxOf(lo, minOf(hi, value))

private fun gcdInt(a: Int, b: Int): Int {
    var x = abs(a)
    var y = abs(b)
    while (y != 0) {
        val t = x % y
        x = y
        y = t
    }
    return if (x == 0) 1 else x
}

data class MediaInfo(
    val path: String,
    val duration: Double,
    val width: Int,
    val height: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val fps: Double,
    val rotation: Int,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val aspectRatio: String = "unknown",
    val aspectValue: Double = 0.0,
    val formatName: String = "",
)

private val COMMON_RATIOS = listOf(
    9 to 16,
    16 to 9,
    1 to 1,
    4 to 5,
    5 to 4,
    4 to 3,
    3 to 4,
    3 to 2,
    2 to 3,
    21 to 9,
    2 to 1,
    1 to 2,
)

fun aspectRatioLabel(width: Int, height: Int): Pair<String, Double> {
    if (width <= 0 || height <= 0) return "unknown" to 0.0
    val value = width.toDouble() / height.toDouble()
    for ((rw, rh) in COMMON_RATIOS) {
        val ratio = rw.toDouble() / rh.toDouble()
        if (abs(value - ratio) / ratio <= 0.025) {
            return "${rw}:${rh}" to (Math.round(value * 10000.0) / 10000.0)
        }
    }
    val g = gcdInt(width, height)
    return "${width / g}:${height / g}" to (Math.round(value * 10000.0) / 10000.0)
}

private fun parseRate(value: String?): Double {
    if (value.isNullOrBlank() || value == "0/0" || value == "N/A") return 0.0
    val slash = value.indexOf('/')
    if (slash >= 0) {
        val numerator = value.substring(0, slash).toDoubleOrNull() ?: return 0.0
        val denominator = value.substring(slash + 1).toDoubleOrNull() ?: return 0.0
        return if (denominator == 0.0) 0.0 else numerator / denominator
    }
    return value.toDoubleOrNull() ?: 0.0
}

private fun extractRotation(stream: JSONObject): Int {
    val sideData = stream.optJSONArray("side_data_list")
    if (sideData != null) {
        for (i in 0 until sideData.length()) {
            val item = sideData.optJSONObject(i) ?: continue
            if (item.has("rotation")) {
                val rotation = item.optDouble("rotation", Double.NaN)
                if (!rotation.isNaN()) return Math.round(rotation).toInt()
            }
        }
    }
    val tags = stream.optJSONObject("tags")
    val raw = tags?.optString("rotate")?.toDoubleOrNull() ?: return 0
    return Math.round(raw).toInt()
}

/** Inspect a local media file with FFprobeKit's bundled FFprobe. */
fun probeMedia(path: String): MediaInfo {
    val file = File(path)
    if (!file.isFile) throw MediaException("Media file not found: $path")
    val args = arrayOf(
        "-v", "error", "-print_format", "json", "-show_format", "-show_streams", path,
    )
    val session = FFprobeKit.executeWithArguments(args)
    if (!ReturnCode.isSuccess(session.returnCode)) {
        val tail = (session.allLogsAsString ?: "").trim().takeLast(600)
        throw MediaException("ffprobe failed for ${file.name}: ${tail.ifBlank { session.failStackTrace ?: "unknown error" }}")
    }
    val raw = session.output ?: ""
    if (raw.isBlank()) throw MediaException("ffprobe returned no data for ${file.name}")
    val data = try {
        JSONObject(raw)
    } catch (e: Exception) {
        throw MediaException("ffprobe returned invalid JSON for ${file.name}")
    }
    val streams = data.optJSONArray("streams")
    val format = data.optJSONObject("format") ?: JSONObject()
    var video: JSONObject? = null
    var audio: JSONObject? = null
    if (streams != null) {
        for (i in 0 until streams.length()) {
            val stream = streams.optJSONObject(i) ?: continue
            when (stream.optString("codec_type")) {
                "video" -> if (video == null) {
                    val disposition = stream.optJSONObject("disposition")
                    if (disposition?.optInt("attached_pic", 0) == 0) video = stream
                }
                "audio" -> if (audio == null) audio = stream
                else -> Unit
            }
        }
    }
    val videoStream = video
    var duration = format.optString("duration").toDoubleOrNull() ?: 0.0
    if (duration <= 0 && videoStream != null) {
        duration = videoStream.optString("duration").toDoubleOrNull() ?: 0.0
    }
    val width = videoStream?.optInt("width", 0) ?: 0
    val height = videoStream?.optInt("height", 0) ?: 0
    val rotation = if (videoStream != null) extractRotation(videoStream) else 0
    val displayWidth: Int
    val displayHeight: Int
    if (abs(rotation) % 180 == 90) {
        displayWidth = height
        displayHeight = width
    } else {
        displayWidth = width
        displayHeight = height
    }
    var fps = 0.0
    if (videoStream != null) {
        fps = parseRate(videoStream.optString("avg_frame_rate"))
        if (fps <= 0.0) fps = parseRate(videoStream.optString("r_frame_rate"))
    }
    val (label, value) = aspectRatioLabel(displayWidth, displayHeight)
    return MediaInfo(
        path = path,
        duration = Math.round(duration * 10000.0) / 10000.0,
        width = width,
        height = height,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        fps = Math.round(fps * 1000.0) / 1000.0,
        rotation = rotation,
        hasVideo = videoStream != null,
        hasAudio = audio != null,
        videoCodec = videoStream?.optString("codec_name")?.takeIf { it.isNotBlank() },
        audioCodec = audio?.optString("codec_name")?.takeIf { it.isNotBlank() },
        aspectRatio = label,
        aspectValue = value,
        formatName = format.optString("format_name"),
    )
}
