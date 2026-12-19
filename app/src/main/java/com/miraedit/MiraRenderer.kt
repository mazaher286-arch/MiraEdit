package com.miraedit

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.Locale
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
    // Long-term memory overrides; defaults pull from MiraMemory.
    val preferredStyle: String = "",
    val glitchLevel: Double = -1.0,
    val favoriteTransitions: List<String> = emptyList(),
)

data class MediaInspection(
    val clips: List<MediaInfo>,
    val usableClipUris: List<Uri>,
    val reference: MediaInfo?,
    val sourceColorStats: Map<String, Double>?,
    val totalClipDuration: Double,
    val warnings: List<String>,
)

data class OutputVerification(
    val ok: Boolean,
    val outputUri: String,
    val durationSeconds: Double,
    val sizeBytes: Long,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val width: Int,
    val height: Int,
    val error: String = "",
)

data class RenderOutcome(
    val outputUri: String,
    val durationSeconds: Double,
    val width: Int,
    val height: Int,
    val fps: Double,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val videoCodec: String?,
    val audioCodec: String?,
    val sizeBytes: Long,
    val cuts: Int,
    val beats: Int,
    val plannedDuration: Double,
    val segments: Int,
    val effectsUsed: List<String>,
    val selfFixes: List<String>,
    val retryUsed: Boolean,
)

/**
 * In-app FFmpegKit renderer ported from JarvisEdit:
 * reference analysis (scene cuts + beat grid + colour stats), beat-snapped cuts,
 * speed ramps, beat zoom/shake, xfade transitions, colour match, animated ASS
 * Hinglish captions, procedural SFX, voiceover ducking and audio mastering.
 *
 * Source URIs are only read and copied into the app cache; originals are never
 * modified. The new video is published to Movies/MiraEdit. Render failures are
 * surfaced (never silently replaced by an unchanged clip) and the agent core
 * gets one self-correcting retry with a safer filter set before giving up.
 */
class MiraRenderer(private val context: Context) {

    fun render(request: RenderRequest, onLog: (String) -> Unit = {}): String =
        renderDetailed(request, onLog).outputUri

    /** Inspect selected media (copies only into cache; originals are never modified). */
    fun inspectMedia(request: RenderRequest, onLog: (String) -> Unit = {}): MediaInspection {
        val tempFiles = mutableListOf<File>()
        try {
            val stamp = System.currentTimeMillis()
            val clips = mutableListOf<MediaInfo>()
            val usableUris = mutableListOf<Uri>()
            val usableFiles = mutableListOf<File>()
            request.clipUris.forEachIndexed { index, uri ->
                val file = runCatching { copyUri(uri, "mira_inspect_clip_${index}_$stamp.mp4") }.getOrNull()
                if (file == null) {
                    onLog("[INSPECT] Raw clip ${index + 1} copy nahi hua — skip")
                    return@forEachIndexed
                }
                tempFiles.add(file)
                val info = runCatching { probeMedia(file.path) }.getOrNull()
                if (info != null && info.hasVideo && info.duration > 0.05) {
                    clips.add(info)
                    usableUris.add(uri)
                    usableFiles.add(file)
                } else {
                    onLog("[INSPECT] Raw clip ${index + 1} mein readable video stream nahi mila — skip")
                }
            }
            var reference: MediaInfo? = null
            val refUri = request.referenceUri
            if (refUri != null) {
                val refFile = runCatching { copyUri(refUri, "mira_inspect_ref_$stamp.mp4") }.getOrNull()
                if (refFile != null) {
                    tempFiles.add(refFile)
                    val info = runCatching { probeMedia(refFile.path) }.getOrNull()
                    if (info != null && info.hasVideo && info.duration > 0.05) {
                        reference = info
                    } else {
                        onLog("[INSPECT] Reference readable nahi hai — raw clips fallback use hoga")
                    }
                } else {
                    onLog("[INSPECT] Reference copy nahi hua — raw clips fallback use hoga")
                }
            }
            val sourceColorStats = if (usableFiles.isNotEmpty()) {
                runCatching { ProFx.extractColorStats(usableFiles.first().path, context.cacheDir) }
                    .onFailure { e -> onLog("[INSPECT] Source colour stats skip: ${e.message ?: "error"}") }
                    .getOrNull()
            } else {
                null
            }
            val totalClipDuration = round3(clips.sumOf { it.duration })
            val warnings = mutableListOf<String>()
            if (clips.isEmpty()) warnings.add("Koi readable raw clip nahi mila")
            if (request.clipUris.isNotEmpty() && clips.size < request.clipUris.size) {
                warnings.add("${request.clipUris.size - clips.size} clip(s) readable nahi thi")
            }
            if (reference == null) warnings.add("Reference video select nahi hai")
            if (clips.size == 1) warnings.add("Sirf 1 clip selected hai")
            onLog(
                "[INSPECT] ${clips.size} usable clip(s) · ${fmt2(totalClipDuration)}s" +
                    (reference?.let { " · reference ${fmt2(it.duration)}s (${it.aspectRatio})" } ?: " · no reference"),
            )
            return MediaInspection(
                clips = clips,
                usableClipUris = usableUris,
                reference = reference,
                sourceColorStats = sourceColorStats,
                totalClipDuration = totalClipDuration,
                warnings = warnings,
            )
        } finally {
            for (file in tempFiles) runCatching { file.delete() }
        }
    }

    fun renderDetailed(
        request: RenderRequest,
        onLog: (String) -> Unit = {},
        prebuiltPlan: EditPlan? = null,
    ): RenderOutcome {
        if (request.clipUris.isEmpty()) throw MediaException("Choose one or more raw clips first.")
        MiraMemory.init(context)
        val tempFiles = mutableListOf<File>()
        val cleanupPaths = mutableListOf<String>()
        val renderedFiles = mutableListOf<File>()
        val selfFixes = mutableListOf<String>()
        try {
            val stamp = System.currentTimeMillis()
            val clipFiles = request.clipUris.mapIndexed { index, uri ->
                copyUri(uri, "mira_source_${index}_$stamp.mp4").also { tempFiles.add(it) }
            }
            val referenceFile = if (prebuiltPlan == null) {
                request.referenceUri?.let { uri ->
                    copyUri(uri, "mira_reference_$stamp.mp4").also { tempFiles.add(it) }
                }
            } else {
                null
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

            var plan: EditPlan = if (prebuiltPlan != null) {
                onLog("Using analyzed edit plan (cuts/beats/color ready)…")
                prebuiltPlan
            } else if (referenceFile != null) {
                onLog("Analyzing reference video…")
                val firstAttempt = runCatching {
                    Analyzer.analyzeReference(
                        referencePath = referenceFile.path,
                        tempDir = context.cacheDir,
                        audioPath = audioFile?.path,
                        sceneThreshold = Analyzer.SCENE_THRESHOLD,
                        log = onLog,
                    )
                }
                if (firstAttempt.isSuccess) {
                    var p = firstAttempt.getOrThrow()
                    if (p.cuts.size <= 1 && p.totalDuration >= 3.5) {
                        val lowerThreshold = 0.20
                        onLog(
                            "[SELF-CRITIQUE] Sirf ${p.cuts.size} cut mila (threshold ${fmt2(Analyzer.SCENE_THRESHOLD)}) — " +
                                "scene threshold ${fmt2(lowerThreshold)} karke ek baar retry…",
                        )
                        val retryPlan = runCatching {
                            Analyzer.analyzeReference(
                                referencePath = referenceFile.path,
                                tempDir = context.cacheDir,
                                audioPath = audioFile?.path,
                                sceneThreshold = lowerThreshold,
                                log = onLog,
                            )
                        }.getOrNull()
                        if (retryPlan != null && retryPlan.cuts.size > p.cuts.size) {
                            val note = "Scene threshold ${fmt2(Analyzer.SCENE_THRESHOLD)} → ${fmt2(lowerThreshold)}: " +
                                "cuts ${p.cuts.size} → ${retryPlan.cuts.size}"
                            onLog("[SELF-CRITIQUE] Fixed: $note")
                            selfFixes.add(note)
                            p = retryPlan
                        } else {
                            val note = "Scene cuts kam the — beat/equal-grid split fallback use kiya"
                            onLog("[SELF-CRITIQUE] $note")
                            selfFixes.add(note)
                        }
                    }
                    p
                } else {
                    val err = firstAttempt.exceptionOrNull()?.message ?: "unknown error"
                    val note = "Reference analysis fail hui ($err) — raw clips fallback plan se retry"
                    onLog("[SELF-CRITIQUE] $note")
                    selfFixes.add(note)
                    buildFallbackPlan(clipInfos, audioFile?.path)
                }
            } else {
                onLog("No reference selected; building a plan from raw clips…")
                buildFallbackPlan(clipInfos, audioFile?.path)
            }

            if (plan.cuts.size <= 1) {
                if (plan.beats.size > 1) {
                    onLog("[PLAN] Single/zero scene cut — ${plan.beats.size} beat-grid points par split fallback active")
                } else {
                    onLog("[PLAN] Single/zero scene cut — equal-grid split fallback active")
                }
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

            val memory = MiraMemory.snapshot()
            val style = request.preferredStyle.ifBlank { memory.preferredStyle }
            val favorites = if (request.favoriteTransitions.isNotEmpty()) request.favoriteTransitions else memory.favoriteTransitions
            val glitchLevel = clamp(
                if (request.glitchLevel >= 0.0) request.glitchLevel else memory.glitchLevel,
                0.0,
                1.0,
            )
            val baseFx = FxOptions(
                speedRamp = "Speed Ramp" in request.effects,
                speedRampStrength = if (style == "fast") 0.42 else 0.26,
                shakeZoom = "Beat Zoom" in request.effects,
                zoom = true,
                transitions = "Transitions" in request.effects,
                transitionDuration = if (style == "fast") 0.12 else 0.20,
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
                glitchLevel = glitchLevel,
                favoriteTransitions = favorites,
                style = style,
            )

            var currentFx = baseFx
            var retryUsed = false
            var renderedOutput: File? = null
            var finalRenderPlan: RenderPlan? = null
            var attempt = 0
            while (true) {
                attempt++
                val renderPlan = FFmpegDriver.buildRenderPlan(
                    editPlan = plan,
                    clips = clipInfos,
                    audioPath = audioFile?.path,
                    zoom = true,
                    snapToBeats = true,
                    snapWindow = FFmpegDriver.SNAP_WINDOW_DEFAULT,
                    longSide = 1920,
                    fps = 30,
                    fx = currentFx,
                )
                val proActive = ProFx.fxActive(renderPlan.fx)
                val activeNames = ProFx.describeFx(renderPlan.fx)
                if (attempt == 1) {
                    onLog(
                        "[PLAN] Timeline: ${renderPlan.segments.size} segment(s) · ${renderPlan.shots.size} shot(s) · " +
                            "${renderPlan.snappedCuts} beat-snapped cut(s) across ${fmt2(renderPlan.duration)}s",
                    )
                }
                onLog(
                    "Rendering ${fmt2(renderPlan.duration)}s at ${renderPlan.width}x${renderPlan.height} " +
                        "(${renderPlan.segments.size} segment(s)" +
                        (if (activeNames.isNotEmpty()) ", FX: ${activeNames.joinToString(", ")}" else "") +
                        (if (attempt > 1) ", retry attempt $attempt" else "") + ")…",
                )

                val attemptOutput = File(context.cacheDir, "mira_render_${stamp}_a$attempt.mp4")
                renderedFiles.add(attemptOutput)
                if (proActive) {
                    cleanupPaths.addAll(FFmpegDriver.prepareProAssets(renderPlan, context.cacheDir, onLog))
                }
                val args = FFmpegDriver.buildFfmpegCommand(renderPlan, attemptOutput.absolutePath)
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
                val success = ReturnCode.isSuccess(session.returnCode) &&
                    attemptOutput.isFile && attemptOutput.length() > 0L
                if (success) {
                    renderedOutput = attemptOutput
                    finalRenderPlan = renderPlan
                    break
                }
                val detail = ((session.allLogsAsString ?: "") + "\n" + (session.failStackTrace ?: ""))
                    .trim().lines().filter { it.isNotBlank() }.takeLast(10).joinToString(" | ")
                val message = "[FFMPEG ERROR] " + detail.ifBlank {
                    "FFmpeg render failed (exit ${session.returnCode ?: "unknown"})"
                }
                onLog(message)
                if (!retryUsed) {
                    retryUsed = true
                    val fallbackFx = buildFallbackFx(currentFx)
                    val changed = describeFxChanges(currentFx, fallbackFx)
                    val note = "FFmpeg filter fail hua — $changed ke saath fallback filter retry"
                    onLog("[SELF-CRITIQUE] $note")
                    selfFixes.add(note)
                    currentFx = fallbackFx
                    continue
                }
                throw MediaException(message)
            }

            val output = renderedOutput ?: throw MediaException("FFmpeg render produced no output.")
            val finalPlan = finalRenderPlan ?: throw MediaException("FFmpeg render plan missing.")
            val info = probeMedia(output.path)
            if (!info.hasVideo) throw MediaException("Rendered file has no video stream.")
            if (!info.hasAudio) throw MediaException("Rendered file has no audio stream.")
            if (abs(info.duration - finalPlan.duration) > 0.9) {
                throw MediaException(
                    "Rendered duration ${fmt2(info.duration)}s differs from planned ${fmt2(finalPlan.duration)}s.",
                )
            }
            val sizeBytes = output.length()
            if (sizeBytes <= 1024L) {
                throw MediaException("Rendered file is suspiciously small (${sizeBytes} bytes).")
            }
            onLog(
                "Render complete: ${fmt2(info.duration)}s · ${info.displayWidth}x${info.displayHeight} · " +
                    "${String.format(Locale.US, "%.1f", info.fps)}fps · ${formatMb(sizeBytes)} MB · " +
                    "audio ${info.audioCodec ?: "aac"}",
            )
            val published = publish(output)
            return RenderOutcome(
                outputUri = published,
                durationSeconds = info.duration,
                width = info.displayWidth,
                height = info.displayHeight,
                fps = info.fps,
                hasVideo = info.hasVideo,
                hasAudio = info.hasAudio,
                videoCodec = info.videoCodec,
                audioCodec = info.audioCodec,
                sizeBytes = sizeBytes,
                cuts = plan.cuts.size,
                beats = plan.beats.size,
                plannedDuration = finalPlan.duration,
                segments = finalPlan.segments.size,
                effectsUsed = ProFx.describeFx(finalPlan.fx),
                selfFixes = selfFixes.distinct(),
                retryUsed = retryUsed,
            )
        } finally {
            for (file in renderedFiles) runCatching { file.delete() }
            for (path in cleanupPaths) runCatching { File(path).delete() }
            for (file in tempFiles) runCatching { file.delete() }
        }
    }

    private fun buildFallbackFx(fx: FxOptions): FxOptions {
        if (fx.autoCaptions || fx.sfx) {
            val base = fx.copy(autoCaptions = false, sfx = false)
            return if (ProFx.fxActive(base)) base else base.copy(shakeZoom = true, colorMatch = true, zoom = true)
        }
        if (fx.transitions || fx.speedRamp) {
            val base = fx.copy(transitions = false, speedRamp = false)
            return if (ProFx.fxActive(base)) base else base.copy(shakeZoom = true, colorMatch = true, zoom = true)
        }
        if (fx.colorMatch) return fx.copy(colorMatch = false, shakeZoom = true, zoom = true)
        return fx.copy(shakeZoom = true, colorMatch = true, zoom = true)
    }

    private fun describeFxChanges(before: FxOptions, after: FxOptions): String {
        val removed = mutableListOf<String>()
        if (before.autoCaptions && !after.autoCaptions) removed.add("captions")
        if (before.sfx && !after.sfx) removed.add("SFX")
        if (before.transitions && !after.transitions) removed.add("transitions")
        if (before.speedRamp && !after.speedRamp) removed.add("speed ramp")
        if (before.colorMatch && !after.colorMatch) removed.add("color match")
        val added = mutableListOf<String>()
        if (!before.shakeZoom && after.shakeZoom) added.add("beat zoom")
        if (!before.colorMatch && after.colorMatch) added.add("color match")
        val parts = mutableListOf<String>()
        if (removed.isNotEmpty()) parts.add("${removed.joinToString(", ")} disable")
        if (added.isNotEmpty()) parts.add("${added.joinToString(", ")} enable")
        return parts.joinToString(" + ").ifBlank { "stable fallback filter" }
    }

    /** Re-open the published MP4 through the content resolver and probe duration, streams and size. */
    fun verifyPublished(uriString: String): OutputVerification {
        var temp: File? = null
        return try {
            val uri = Uri.parse(uriString)
            val file = copyUri(uri, "mira_verify_${System.currentTimeMillis()}.mp4")
            temp = file
            val size = file.length()
            if (size <= 0L) {
                return OutputVerification(false, uriString, 0.0, size, false, false, 0, 0, "Output file is empty")
            }
            val info = probeMedia(file.path)
            val error = when {
                !info.hasVideo -> "Output has no video stream"
                !info.hasAudio -> "Output has no audio stream"
                info.duration <= 0.05 -> "Output duration invalid (${fmt2(info.duration)}s)"
                size <= 1024L -> "Output file is too small ($size bytes)"
                info.displayWidth <= 0 || info.displayHeight <= 0 -> "Output dimensions invalid"
                else -> ""
            }
            OutputVerification(
                ok = error.isEmpty(),
                outputUri = uriString,
                durationSeconds = info.duration,
                sizeBytes = size,
                hasVideo = info.hasVideo,
                hasAudio = info.hasAudio,
                width = info.displayWidth,
                height = info.displayHeight,
                error = error,
            )
        } catch (e: Exception) {
            OutputVerification(
                ok = false,
                outputUri = uriString,
                durationSeconds = 0.0,
                sizeBytes = 0L,
                hasVideo = false,
                hasAudio = false,
                width = 0,
                height = 0,
                error = "Output probe failed: ${e.message ?: "unknown error"}",
            )
        } finally {
            temp?.let { runCatching { it.delete() } }
        }
    }

    /** Analyze the reference (or raw clips as fallback) to build the edit plan for CapCut/VN automation. */
    fun analyzeOnly(
        request: RenderRequest,
        onLog: (String) -> Unit = {},
        sceneThreshold: Double = Analyzer.SCENE_THRESHOLD,
    ): EditPlan {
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
                    sceneThreshold = sceneThreshold,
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
        val beatSource = audioPath ?: creditsFirstPath(clips)
        val beatData = if (beatSource != null) {
            runCatching { BeatDetector.detectBeats(beatSource, context.cacheDir) }.getOrDefault(BeatResult())
        } else {
            BeatResult()
        }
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

    private fun creditsFirstPath(clips: List<MediaInfo>): String? = clips.firstOrNull()?.path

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
