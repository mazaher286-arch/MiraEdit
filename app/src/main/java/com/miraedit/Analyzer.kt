package com.miraedit

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.Locale
import kotlin.math.max

data class Cut(val start: Double, val end: Double, val duration: Double)

data class EditPlan(
    val aspectRatio: String,
    val totalDuration: Double,
    val fps: Double,
    val cuts: List<Cut>,
    val beats: List<Double>,
    val pacingSummary: String,
    val aspectRatioValue: Double = 0.0,
    val width: Int = 0,
    val height: Int = 0,
    val bpm: Double = 0.0,
    val beatConfidence: Double = 0.0,
    val beatOnsets: List<Double> = emptyList(),
    val beatDrops: List<Double> = emptyList(),
    val colorStats: Map<String, Double>? = null,
    val audioDetected: Boolean = false,
    val audioSource: String = "none",
    val sceneThreshold: Double = 0.35,
    val sceneChangeTimes: List<Double> = emptyList(),
)

/** Port of JarvisEdit/analyzer/analyze_ref.py using FFmpegKit. */
object Analyzer {
    const val SCENE_THRESHOLD = 0.35
    const val MIN_SCENE_GAP = 0.25
    private val PTS_RE = Regex("""pts_time:\s*([0-9]+(?:\.[0-9]+)?)""")

    fun detectScenes(referencePath: String, threshold: Double = SCENE_THRESHOLD, log: (String) -> Unit = {}): List<Double> {
        val thresholdText = String.format(Locale.US, "%.2f", threshold)
        val vf = "select='gt(scene,$thresholdText)',showinfo"
        val args = arrayOf(
            "-hide_banner", "-nostdin", "-v", "info",
            "-i", referencePath, "-an", "-vf", vf, "-f", "null", "-",
        )
        val session = FFmpegKit.executeWithArguments(args)
        if (!ReturnCode.isSuccess(session.returnCode)) {
            val tail = (session.allLogsAsString ?: "").trim().lines().takeLast(3).joinToString(" | ")
            throw MediaException("FFmpeg scene detection failed: ${tail.ifBlank { session.failStackTrace ?: "unknown error" }}")
        }
        val logs = session.allLogsAsString ?: ""
        val times = mutableListOf<Double>()
        for (match in PTS_RE.findAll(logs)) {
            match.groupValues[1].toDoubleOrNull()?.let { times.add(round3(it)) }
        }
        val unique = times.distinct().sorted()
        log("[ANALYZE] Scene pass (threshold $thresholdText): ${unique.size} change(s)")
        return unique
    }

    fun buildCuts(scenes: List<Double>, totalDuration: Double, minGap: Double = 0.01): List<Cut> {
        val boundaries = mutableListOf(0.0)
        for (scene in scenes.sorted()) {
            val t = round3(scene)
            if (t <= 0.05 || t >= totalDuration - 0.05) continue
            if (t - boundaries.last() < minGap) continue
            boundaries.add(t)
        }
        boundaries.add(round3(totalDuration))
        val cuts = mutableListOf<Cut>()
        for (i in 0 until boundaries.size - 1) {
            val start = boundaries[i]
            val end = boundaries[i + 1]
            val duration = round3(end - start)
            if (duration <= 0.05) continue
            cuts.add(Cut(round3(start), round3(end), duration))
        }
        if (cuts.isEmpty()) {
            val total = round3(totalDuration)
            cuts.add(Cut(0.0, total, total))
        }
        return cuts
    }

    fun classifyPacing(cuts: List<Cut>, totalDuration: Double): String {
        val shotCount = max(1, cuts.size)
        val asl = totalDuration / shotCount.toDouble()
        return when {
            asl < 2.5 -> "fast"
            asl <= 5.0 -> "medium"
            else -> "cinematic"
        }
    }

    fun clampBeatList(beats: List<Double>, totalDuration: Double): List<Double> =
        beats.filter { it >= 0.0 && it <= totalDuration + 0.01 }
            .map { round3(it) }
            .distinct()
            .sorted()
            .filter { it <= totalDuration }

    fun analyzeReference(
        referencePath: String,
        tempDir: File,
        audioPath: String? = null,
        sceneThreshold: Double = SCENE_THRESHOLD,
        log: (String) -> Unit = {},
    ): EditPlan {
        val ref = File(referencePath)
        if (!ref.isFile) throw MediaException("Reference video not found: ${ref.path}")
        val info = probeMedia(ref.path)
        if (!info.hasVideo) throw MediaException("No video stream found in reference: ${ref.name}")
        if (info.duration <= 0.0) throw MediaException("Reference video has no readable duration: ${ref.name}")
        val totalDuration = round3(info.duration)
        log(
            "[ANALYZE] Reference: ${ref.name} · ${fmt2(totalDuration)}s · " +
                "${info.displayWidth}x${info.displayHeight} · ${fmt2(info.fps)} fps · ${info.aspectRatio}",
        )

        // 1. Scene detection
        val usedThreshold = sceneThreshold
        val scenes = detectScenes(ref.path, usedThreshold, log)
        val cuts = buildCuts(scenes, totalDuration, minGap = 0.01)
        log("[ANALYZE] Cuts: ${cuts.size} shot(s)")

        // 2. Audio / beats
        var beatSource = ref.path
        var audioDetected = info.hasAudio
        if (!audioPath.isNullOrBlank()) {
            val audioFile = File(audioPath)
            if (!audioFile.isFile) throw MediaException("Audio track not found: ${audioFile.path}")
            beatSource = audioFile.path
            audioDetected = true
            log("[ANALYZE] Using optional audio track for beats: ${audioFile.name}")
        }
        val beatData = try {
            BeatDetector.detectBeats(beatSource, tempDir)
        } catch (e: Exception) {
            log("[ANALYZE] Beat detection skipped: ${e.message ?: "error"}")
            BeatResult()
        }
        val beats = clampBeatList(beatData.beats, totalDuration)
        val onsets = clampBeatList(beatData.onsets, totalDuration)
        val bpm = beatData.bpm
        if (beats.isNotEmpty()) {
            log(
                "[ANALYZE] Beats: ${beats.size} at ~${String.format(Locale.US, "%.1f", bpm)} BPM " +
                    "(confidence ${String.format(Locale.US, "%.2f", beatData.confidence)})",
            )
        } else {
            log("[ANALYZE] Beats: none detected (no audio or silent track)")
        }

        // 2b. Reference colour profile + beat-drop highlights
        val colorStats = try {
            ProFx.extractColorStats(ref.path, tempDir).also { stats ->
                log(
                    "[ANALYZE] Color reference: brightness ${String.format(Locale.US, "%.2f", stats["brightness"] ?: 0.0)} · " +
                        "contrast ${String.format(Locale.US, "%.2f", stats["contrast"] ?: 0.0)} · " +
                        "saturation ${String.format(Locale.US, "%.2f", stats["saturation"] ?: 0.0)} · " +
                        "warmth ${String.format(Locale.US, "%+.2f", stats["warmth"] ?: 0.0)}",
                )
            }
        } catch (e: Exception) {
            log("[ANALYZE] Color stats skipped: ${e.message ?: "error"}")
            null
        }
        val beatDrops = try {
            ProFx.beatDropTimes(cuts, beats)
        } catch (_: Exception) {
            emptyList()
        }

        // 3. Pacing & plan
        val pacing = classifyPacing(cuts, totalDuration)
        val asl = totalDuration / max(1, cuts.size).toDouble()
        log("[ANALYZE] Pacing: $pacing (avg shot ${String.format(Locale.US, "%.2f", asl)}s)")
        return EditPlan(
            aspectRatio = info.aspectRatio,
            totalDuration = totalDuration,
            fps = info.fps,
            cuts = cuts,
            beats = beats,
            pacingSummary = pacing,
            aspectRatioValue = info.aspectValue,
            width = info.displayWidth,
            height = info.displayHeight,
            bpm = bpm,
            beatConfidence = beatData.confidence,
            beatOnsets = onsets,
            beatDrops = beatDrops,
            colorStats = colorStats,
            audioDetected = beatData.audioDetected || (audioDetected && beats.isNotEmpty()),
            audioSource = when {
                !audioPath.isNullOrBlank() -> "external"
                beats.isNotEmpty() -> "reference"
                else -> "none"
            },
            sceneThreshold = usedThreshold,
            sceneChangeTimes = scenes,
        )
    }
}
