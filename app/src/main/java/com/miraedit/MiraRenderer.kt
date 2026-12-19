package com.miraedit

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class RenderRequest(
    val referenceUri: Uri?,
    val clipUris: List<Uri>,
    val audioUri: Uri? = null,
    val voiceoverUri: Uri? = null,
    val effects: Set<String> = emptySet(),
    val captionText: String = "",
    val captionStyle: String = "reels",
    val colorPreset: String = "auto",
)

/**
 * In-app FFmpegKit renderer ported from JarvisEdit:
 * reference analysis (scene cuts + beat grid + colour stats), beat-snapped cuts,
 * speed ramps, beat zoom/shake, xfade transitions, colour match, animated ASS
 * Hinglish captions, procedural SFX, voiceover ducking and audio mastering.
 *
 * Source URIs are only read and copied into the app cache; originals are never
 * modified. The new video is published to Movies/MiraEdit.
 */
class MiraRenderer(private val context: Context) {

    fun render(request: RenderRequest, onLog: (String) -> Unit = {}): String {
        if (request.clipUris.isEmpty()) throw MediaException("Choose one or more raw clips first.")
        val tempFiles = mutableListOf<File>()
        val cleanupPaths = mutableListOf<String>()
        var output: File? = null
        try {
            val stamp = System.currentTimeMillis()
            val clipFiles = request.clipUris.mapIndexed { index, uri ->
                copyUri(uri, "mira_source_${index}_$stamp.mp4").also { tempFiles.add(it) }
            }
            val referenceFile = request.referenceUri?.let { uri ->
                copyUri(uri, "mira_reference_$stamp.mp4").also { tempFiles.add(it) }
            }
            val audioFile = request.audioUri?.let { uri ->
                copyUri(uri, "mira_audio_$stamp.dat").also { tempFiles.add(it) }
            }
            val voiceoverFile = request.voiceoverUri?.let { uri ->
                copyUri(uri, "mira_voiceover_$stamp.dat").also { tempFiles.add(it) }
            }

            onLog("Checking raw clips…")
            val clipInfos = clipFiles.map { file ->
                val info = probeMedia(file.path)
                if (!info.hasVideo) throw MediaException("Raw clip has no video stream: ${file.name}")
                if (info.duration <= 0.05) throw MediaException("Raw clip is too short or unreadable: ${file.name}")
                info
            }

            val plan: EditPlan = if (referenceFile != null) {
                onLog("Analyzing reference video…")
                Analyzer.analyzeReference(
                    referencePath = referenceFile.path,
                    tempDir = context.cacheDir,
                    audioPath = audioFile?.path,
                    sceneThreshold = Analyzer.SCENE_THRESHOLD,
                    log = onLog,
                )
            } else {
                onLog("No reference selected; building a plan from raw clips…")
                buildFallbackPlan(clipInfos, audioFile?.path)
            }
            onLog(
                "[PLAN] Detected cuts: ${plan.cuts.size} · beats: ${plan.beats.size} · " +
                    "duration: ${fmt2(plan.totalDuration)}s · pacing: ${plan.pacingSummary} · ${plan.aspectRatio}",
            )
            val sourceColorStats = runCatching {
                ProFx.extractColorStats(clipInfos.first().path, context.cacheDir)
            }.onFailure { e ->
                onLog("[ANALYZE] Source colour stats skipped: ${e.message ?: "error"}")
            }.getOrNull()

            val fx = FxOptions(
                speedRamp = "Speed Ramp" in request.effects,
                speedRampStrength = 0.34,
                shakeZoom = "Beat Zoom" in request.effects,
                zoom = true,
                transitions = "Transitions" in request.effects,
                transitionDuration = 0.16,
                colorMatch = "Color Match" in request.effects,
                colorPreset = ProFx.normalizeColorPreset(request.colorPreset),
                autoCaptions = "Auto Captions" in request.effects,
                captionStyle = ProFx.normalizeCaptionStyle(request.captionStyle),
                captionsText = request.captionText,
                sfx = "SFX" in request.effects,
                sfxGain = 0.8,
                voiceoverPath = voiceoverFile?.path,
                colorStats = plan.colorStats,
                sourceColorStats = sourceColorStats,
                sfxDir = File(context.filesDir, "sfx").absolutePath,
                seed = 0,
            )

            val renderPlan = FFmpegDriver.buildRenderPlan(
                editPlan = plan,
                clips = clipInfos,
                audioPath = audioFile?.path,
                zoom = true,
                snapToBeats = true,
                snapWindow = FFmpegDriver.SNAP_WINDOW_DEFAULT,
                longSide = 1920,
                fps = 30,
                fx = fx,
            )
            val proActive = ProFx.fxActive(renderPlan.fx)
            val activeNames = ProFx.describeFx(renderPlan.fx)
            onLog(
                "[PLAN] Timeline: ${renderPlan.segments.size} segment(s) · ${renderPlan.shots.size} shot(s) · " +
                    "${renderPlan.snappedCuts} beat-snapped cut(s) across ${fmt2(renderPlan.duration)}s",
            )
            onLog(
                "Rendering ${fmt2(renderPlan.duration)}s at ${renderPlan.width}x${renderPlan.height} " +
                    "(${renderPlan.segments.size} segment(s)" +
                    (if (activeNames.isNotEmpty()) ", FX: ${activeNames.joinToString(", ")}" else "") + ")…",
            )

            val renderedOutput = File(context.cacheDir, "mira_render_$stamp.mp4")
            output = renderedOutput
            if (proActive) {
                cleanupPaths.addAll(FFmpegDriver.prepareProAssets(renderPlan, context.cacheDir, onLog))
            }

            val args = FFmpegDriver.buildFfmpegCommand(renderPlan, renderedOutput.absolutePath)
            val filterIndex = args.indexOf("-filter_complex")
            val graph = if (filterIndex >= 0) args.getOrNull(filterIndex + 1).orEmpty() else ""
            if (proActive && renderPlan.segments.size >= 2) {
                val xfadeCount = Regex("xfade=transition=").findAll(graph).count()
                onLog(
                    "[PLAN] Graph check: xfade=$xfadeCount · offset=${graph.contains(":offset=")} · " +
                        "timebase=${graph.contains("settb=AVTB")} · yuv420p=${graph.contains("format=yuv420p")} · " +
                        "colorbalance=${graph.contains("colorbalance=")}",
                )
            }
            val session = FFmpegKit.executeWithArguments(args.toTypedArray())
            val success = ReturnCode.isSuccess(session.returnCode) && renderedOutput.isFile && renderedOutput.length() > 0L
            if (!success) {
                // Never silently fall back to an unchanged clip + music copy. Surface the real FFmpeg error.
                val detail = ((session.allLogsAsString ?: "") + "\n" + (session.failStackTrace ?: ""))
                    .trim().lines().filter { it.isNotBlank() }.takeLast(10).joinToString(" | ")
                val message = "[FFMPEG ERROR] " + detail.ifBlank { "FFmpeg render failed (exit ${session.returnCode ?: "unknown"})" }
                onLog(message)
                throw MediaException(message)
            }

            // Verify before publishing.
            val info = probeMedia(renderedOutput.path)
            if (!info.hasVideo) throw MediaException("Rendered file has no video stream.")
            if (!info.hasAudio) throw MediaException("Rendered file has no audio stream.")
            if (abs(info.duration - renderPlan.duration) > 0.9) {
                throw MediaException(
                    "Rendered duration ${fmt2(info.duration)}s differs from planned ${fmt2(renderPlan.duration)}s.",
                )
            }
            onLog(
                "Render complete: ${fmt2(info.duration)}s · ${info.displayWidth}x${info.displayHeight} · " +
                    "${String.format(java.util.Locale.US, "%.1f", info.fps)}fps · audio ${info.audioCodec ?: "aac"}",
            )
            return publish(renderedOutput)
        } finally {
            output?.let { runCatching { it.delete() } }
            for (path in cleanupPaths) runCatching { File(path).delete() }
            for (file in tempFiles) runCatching { file.delete() }
        }
    }

    /** Analyze the reference (or raw clips as fallback) to build the edit plan for CapCut/VN automation. */
    fun analyzeOnly(request: RenderRequest, onLog: (String) -> Unit = {}): EditPlan {
        val tempFiles = mutableListOf<File>()
        try {
            val stamp = System.currentTimeMillis()
            val clipFiles = request.clipUris.mapIndexed { index, uri ->
                copyUri(uri, "mira_plan_clip_${index}_$stamp.mp4").also { tempFiles.add(it) }
            }
            val referenceFile = request.referenceUri?.let { uri ->
                copyUri(uri, "mira_plan_ref_$stamp.mp4").also { tempFiles.add(it) }
            }
            val audioFile = request.audioUri?.let { uri ->
                copyUri(uri, "mira_plan_audio_$stamp.dat").also { tempFiles.add(it) }
            }
            val clipInfos = clipFiles.mapNotNull { file ->
                runCatching { probeMedia(file.path) }.getOrNull()?.takeIf { it.hasVideo && it.duration > 0.05 }
            }
            if (referenceFile == null && clipInfos.isEmpty()) {
                throw MediaException("Choose a reference video or at least one raw clip first.")
            }
            val plan: EditPlan = if (referenceFile != null) {
                onLog("Analyzing reference video for edit plan…")
                Analyzer.analyzeReference(
                    referencePath = referenceFile.path,
                    tempDir = context.cacheDir,
                    audioPath = audioFile?.path,
                    sceneThreshold = Analyzer.SCENE_THRESHOLD,
                    log = onLog,
                )
            } else {
                onLog("No reference selected; building edit plan from raw clips…")
                buildFallbackPlan(clipInfos, audioFile?.path)
            }
            onLog(
                "Edit plan: ${plan.cuts.size} cut(s), ${plan.beats.size} beat(s), " +
                    "${fmt2(plan.totalDuration)}s, ${plan.aspectRatio}",
            )
            return plan
        } finally {
            for (file in tempFiles) runCatching { file.delete() }
        }
    }

    private fun copyUri(uri: Uri, name: String): File {
        val file = File(context.cacheDir, name)
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        } ?: throw MediaException("Could not read selected media: $uri")
        return file
    }

    private fun buildFallbackPlan(clips: List<MediaInfo>, audioPath: String?): EditPlan {
        val total = round3(clips.sumOf { it.duration })
        var cursor = 0.0
        val cuts = mutableListOf<Cut>()
        for (clip in clips) {
            val start = round3(cursor)
            val end = round3(min(total, cursor + clip.duration))
            cursor += clip.duration
            val duration = round3(end - start)
            if (duration > 0.05) cuts.add(Cut(start, end, duration))
        }
        if (cuts.isEmpty()) cuts.add(Cut(0.0, total, total))
        val beatSource = audioPath ?: clips.first().path
        val beatData = runCatching { BeatDetector.detectBeats(beatSource, context.cacheDir) }.getOrDefault(BeatResult())
        val beats = Analyzer.clampBeatList(beatData.beats, total)
        val first = clips.first()
        val aspect = if (first.aspectRatio != "unknown") first.aspectRatio else "9:16"
        return EditPlan(
            aspectRatio = aspect,
            totalDuration = total,
            fps = if (first.fps > 0.0) first.fps else 30.0,
            cuts = cuts,
            beats = beats,
            pacingSummary = Analyzer.classifyPacing(cuts, total),
            aspectRatioValue = if (first.aspectValue > 0.0) first.aspectValue else 9.0 / 16.0,
            width = first.displayWidth,
            height = first.displayHeight,
            bpm = beatData.bpm,
            beatConfidence = beatData.confidence,
            beatOnsets = Analyzer.clampBeatList(beatData.onsets, total),
            beatDrops = ProFx.beatDropTimes(cuts, beats),
            colorStats = null,
            audioDetected = audioPath != null || clips.any { it.hasAudio } || beats.isNotEmpty(),
            audioSource = when {
                audioPath != null -> "external"
                beats.isNotEmpty() -> "clip"
                else -> "none"
            },
        )
    }

    private fun publish(rendered: File): String {
        val name = "MiraEdit_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/MiraEdit")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw MediaException("Could not create output media entry")
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                rendered.inputStream().use { input -> input.copyTo(out) }
            } ?: throw MediaException("Could not write rendered video")
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw e
        }
        return uri.toString()
    }
}
