package com.miraedit

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class RenderSegment(
    val clipIndex: Int,
    val clipPath: String,
    val start: Double,
    val duration: Double,
    val hasAudio: Boolean,
    val shotIndex: Int = 0,
)

data class RenderPlan(
    val segments: List<RenderSegment>,
    val width: Int,
    val height: Int,
    val fps: Int,
    val duration: Double,
    val zoom: Boolean,
    val audioPath: String?,
    val shots: List<Shot>,
    val aspectRatio: String,
    val snapToBeats: Boolean,
    val snappedCuts: Int,
    val droppedShots: Int,
    val fx: FxOptions,
    var captionFile: String? = null,
)

/** Runtime check for optional encoders in the bundled FFmpegKit build. */
object FFmpegSupport {
    @Volatile
    private var libx264Checked = false
    @Volatile
    private var libx264Available = false

    fun hasLibx264(): Boolean {
        if (libx264Checked) return libx264Available
        synchronized(this) {
            if (libx264Checked) return libx264Available
            val available = runCatching {
                val session = FFmpegKit.executeWithArguments(arrayOf("-hide_banner", "-encoders"))
                val text = (session.allLogsAsString ?: "") + "\n" + (session.output ?: "")
                Regex("""\blibx264\b""").containsMatchIn(text)
            }.getOrDefault(false)
            libx264Available = available
            libx264Checked = true
            return available
        }
    }
}

/** Port of JarvisEdit/editors/ffmpeg_driver.py command planning and filter graphs. */
object FFmpegDriver {
    const val AUDIO_RATE = 44100
    const val ZOOM_MAX = 1.06
    const val ZOOM_RAMP_SECONDS = 3.0
    const val SNAP_WINDOW_DEFAULT = 0.35
    const val MIN_SHOT_DURATION = 0.20

    private fun even(value: Double): Int {
        val rounded = Math.round(value / 2.0) * 2
        return max(2, rounded.toInt())
    }

    fun targetDimensions(
        aspectRatio: String?,
        aspectValue: Double? = null,
        longSide: Int = 1920,
    ): Pair<Int, Int> {
        var ratio: Double? = null
        if (!aspectRatio.isNullOrBlank()) {
            val match = Regex("""^\s*(\d+(?:\.\d+)?)\s*:\s*(\d+(?:\.\d+)?)\s*$""").find(aspectRatio)
            if (match != null) {
                val w = match.groupValues[1].toDoubleOrNull()
                val h = match.groupValues[2].toDoubleOrNull()
                if (w != null && h != null && w > 0.0 && h > 0.0) ratio = w / h
            }
        }
        if (ratio == null && aspectValue != null && aspectValue > 0.0) ratio = aspectValue
        if (ratio == null || ratio <= 0.0) ratio = 9.0 / 16.0
        val safeLong = even(max(240.0, longSide.toDouble()).toDouble())
        if (abs(ratio - 1.0) < 1e-6) {
            val side = even(min(safeLong.toDouble(), 1080.0))
            return side to side
        }
        if (ratio < 1.0) {
            val height = safeLong
            var width = even(safeLong * ratio)
            if (width > safeLong) width = safeLong
            return width to height
        }
        val width = safeLong
        val height = even(safeLong / ratio)
        return width to height
    }

    fun snapCutsToBeats(
        cuts: List<Cut>,
        beats: List<Double>,
        window: Double = SNAP_WINDOW_DEFAULT,
        minShot: Double = MIN_SHOT_DURATION,
    ): Pair<List<Double>, Int> {
        val cleanCuts = mutableListOf<Pair<Double, Double>>()
        for (cut in cuts) {
            val start = max(0.0, cut.start)
            val end = cut.end
            if (end > start) cleanCuts.add(start to end)
        }
        if (cleanCuts.isEmpty()) return emptyList<Double>() to 0
        cleanCuts.sortBy { it.first }
        val total = cleanCuts.last().second
        val original = mutableListOf(0.0)
        for (cut in cleanCuts.dropLast(1)) original.add(round3(cut.second))
        original.add(round3(total))
        val beatList = beats.filter { it >= 0.0 }.sorted()
        if (beatList.isEmpty() || window <= 0.0) return original to 0

        var snapped = 0
        val proposed = mutableListOf(0.0)
        for (rawBoundary in original.subList(1, original.size - 1)) {
            var boundary = rawBoundary
            val nearest = beatList.minByOrNull { abs(it - boundary) }
            if (nearest != null && abs(nearest - boundary) <= window + 1e-9) {
                val target = round3(nearest)
                if (abs(target - boundary) > 0.004) snapped++
                boundary = target
            }
            if (boundary - proposed.last() < minShot) continue
            if (total - boundary < minShot) continue
            proposed.add(round3(boundary))
        }
        proposed.add(round3(total))
        if (proposed.size < 2) return original to 0
        if (proposed.size < max(2, original.size - max(1, original.size / 3))) {
            return original to 0
        }
        return proposed to snapped
    }

    private fun shotTable(boundaries: List<Double>): List<Shot> {
        val shots = mutableListOf<Shot>()
        for (i in 0 until boundaries.size - 1) {
            val start = boundaries[i]
            val end = boundaries[i + 1]
            val duration = round3(end - start)
            if (duration < 0.05) continue
            shots.add(Shot(0, round3(start), round3(end), duration))
        }
        return shots
    }

    fun buildRenderPlan(
        editPlan: EditPlan,
        clips: List<MediaInfo>,
        audioPath: String? = null,
        zoom: Boolean = true,
        snapToBeats: Boolean = true,
        snapWindow: Double = SNAP_WINDOW_DEFAULT,
        longSide: Int = 1920,
        fps: Int = 30,
        fx: FxOptions = FxOptions(),
        width: Int? = null,
        height: Int? = null,
    ): RenderPlan {
        val fxOpts = fx.copy()
        fxOpts.beats = editPlan.beats.map { round3(it) }.distinct().sorted()
        fxOpts.beatDrops = ProFx.beatDropTimes(editPlan)
        if (fxOpts.colorStats == null) fxOpts.colorStats = editPlan.colorStats
        fxOpts.zoom = zoom
        if (fxOpts.seed == 0) fxOpts.seed = 0

        val videoClips = clips.filter { it.hasVideo && it.duration > 0.05 }
        if (videoClips.isEmpty()) throw MediaException("No usable video raw clips were provided for rendering.")
        val safeFps = max(1, fps)
        val rawTotal = videoClips.sumOf { it.duration }

        val planDuration = editPlan.totalDuration
        var cuts = editPlan.cuts
        if (cuts.isEmpty() && planDuration > 0.0) {
            cuts = listOf(Cut(0.0, planDuration, planDuration))
        }

        // 1. Boundaries (cut points), optionally snapped to beats
        var snappedCount = 0
        var boundaries: List<Double> = emptyList()
        if (cuts.isNotEmpty()) {
            if (snapToBeats) {
                val (snapped, count) = snapCutsToBeats(cuts, editPlan.beats, window = snapWindow)
                boundaries = snapped
                snappedCount = count
            }
            if (boundaries.isEmpty()) {
                val valid = cuts.sortedBy { it.start }
                val total = valid.last().end.takeIf { it > 0.0 } ?: planDuration
                val list = mutableListOf(0.0)
                for (cut in valid.dropLast(1)) list.add(round3(cut.end))
                list.add(round3(total))
                boundaries = list
            }
        } else {
            boundaries = listOf(0.0)
        }
        val referenceTotal = if (boundaries.size >= 2) boundaries.last() else max(planDuration, rawTotal)

        // 2. Cap the timeline to available footage
        var targetTotal = if (referenceTotal > 0.0) min(referenceTotal, rawTotal) else rawTotal
        targetTotal = round3(targetTotal)
        if (targetTotal < 0.2) {
            throw MediaException(
                "Not enough raw footage to render: need at least 0.2s, have ${fmt2(rawTotal)}s.",
            )
        }
        val capped = mutableListOf(0.0)
        for (boundary in boundaries.drop(1)) {
            if (boundary >= targetTotal - 0.05) continue
            if (boundary - capped.last() < MIN_SHOT_DURATION) continue
            capped.add(round3(boundary))
        }
        capped.add(targetTotal)

        // Even a single raw clip must be split/trimmed at reference beat/cut timestamps.
        // If reference cuts were absent or fell outside the raw footage, derive split points
        // from detected beats (or an even 2s grid as a last resort).
        if (capped.size == 2 && targetTotal >= 0.9) {
            val beatTimes = editPlan.beats.map { round3(it) }
                .filter { it > MIN_SHOT_DURATION && it < targetTotal - MIN_SHOT_DURATION }
                .distinct()
                .sorted()
            val chosen = mutableListOf<Double>()
            val desiredGap = max(0.8, targetTotal / 16.0)
            var last = 0.0
            for (beat in beatTimes) {
                if (beat - last < desiredGap) continue
                if (targetTotal - beat < MIN_SHOT_DURATION) continue
                chosen.add(beat)
                last = beat
                if (chosen.size >= 15) break
            }
            if (chosen.isEmpty()) {
                val segmentsWanted = if (targetTotal >= 1.5) {
                    min(8, max(3, Math.round(targetTotal / 1.5).toInt()))
                } else {
                    2
                }
                val interval = targetTotal / segmentsWanted.toDouble()
                if (interval >= 0.4) {
                    for (i in 1 until segmentsWanted) chosen.add(round3(i * interval))
                }
            }
            if (chosen.isNotEmpty()) {
                val merged = mutableListOf(0.0)
                for (boundary in chosen.sorted()) {
                    if (boundary - merged.last() >= MIN_SHOT_DURATION && targetTotal - boundary >= MIN_SHOT_DURATION) {
                        merged.add(round3(boundary))
                    }
                }
                merged.add(targetTotal)
                capped.clear()
                capped.addAll(merged)
            }
        }

        val clipEdges = mutableListOf<Double>()
        var edge = 0.0
        for (clip in videoClips.dropLast(1)) {
            edge += clip.duration
            clipEdges.add(round3(edge))
        }
        if (clipEdges.isNotEmpty() && capped.size > 2) {
            for (i in 1 until capped.size - 1) {
                val nearest = clipEdges.minByOrNull { abs(it - capped[i]) }
                if (nearest != null && abs(nearest - capped[i]) <= max(0.04, 1.5 / safeFps)) {
                    capped[i] = nearest
                }
            }
        }
        var shots = shotTable(capped)
        if (shots.isEmpty()) shots = listOf(Shot(0, 0.0, targetTotal, targetTotal))

        // 3. Allocate sequential raw footage to each shot
        val segments = mutableListOf<RenderSegment>()
        var clipIndex = 0
        var cursor = 0.0
        for ((shotIndex, shot) in shots.withIndex()) {
            var remaining = shot.duration
            while (remaining > 0.02 && clipIndex < videoClips.size) {
                val clip = videoClips[clipIndex]
                val available = clip.duration - cursor
                if (available <= 0.02) {
                    clipIndex++
                    cursor = 0.0
                    continue
                }
                var use = min(available, remaining)
                if (remaining - use > 0.0 && remaining - use <= 0.05 && available >= remaining) {
                    use = remaining
                }
                if (use < 0.03) {
                    clipIndex++
                    cursor = 0.0
                    continue
                }
                segments.add(
                    RenderSegment(
                        clipIndex = clipIndex,
                        clipPath = clip.path,
                        start = round3(cursor),
                        duration = round3(use),
                        hasAudio = clip.hasAudio,
                        shotIndex = shotIndex,
                    ),
                )
                cursor += use
                remaining -= use
                if (clip.duration - cursor <= 0.03) {
                    clipIndex++
                    cursor = 0.0
                }
            }
            if (remaining > 0.05) break
        }
        if (segments.isEmpty()) throw MediaException("Could not map any raw footage into the edit timeline.")
        val totalDuration = round3(segments.sumOf { it.duration })
        if (totalDuration < 0.2) {
            throw MediaException("Rendered edit would be shorter than 0.2s; add longer raw clips.")
        }

        // Fill in per-shot metadata on the (possibly truncated) shots.
        val finalShots = mutableListOf<Shot>()
        var acc = 0.0
        for (shot in shots) {
            if (acc >= totalDuration - 0.02) break
            val dur = min(shot.duration, round3(totalDuration - acc))
            if (dur <= 0.02) break
            finalShots.add(
                Shot(
                    index = finalShots.size,
                    start = round3(acc),
                    end = round3(acc + dur),
                    duration = round3(dur),
                    referenceStart = shot.start,
                    referenceEnd = shot.end,
                ),
            )
            acc = round3(acc + dur)
        }

        val outW: Int
        val outH: Int
        if (width != null && height != null) {
            outW = even(width.toDouble())
            outH = even(height.toDouble())
        } else {
            val (w, h) = targetDimensions(
                editPlan.aspectRatio,
                aspectValue = editPlan.aspectRatioValue,
                longSide = longSide,
            )
            outW = w
            outH = h
        }
        return RenderPlan(
            segments = segments,
            width = outW,
            height = outH,
            fps = safeFps,
            duration = totalDuration,
            zoom = zoom,
            audioPath = audioPath,
            shots = finalShots,
            aspectRatio = editPlan.aspectRatio.ifBlank { "9:16" },
            snapToBeats = snapToBeats,
            snappedCuts = snappedCount,
            droppedShots = max(0, shotTable(boundaries).size - finalShots.size),
            fx = fxOpts,
        )
    }

    // ------------------------------------------------------------------
    // FFmpeg command construction (arguments only; no binary name)
    // ------------------------------------------------------------------

    private fun videoEncoderArgs(preset: String, crf: Int): List<String> {
        return if (FFmpegSupport.hasLibx264()) {
            listOf("-c:v", "libx264", "-preset", preset, "-threads", "0", "-crf", crf.toString())
        } else {
            // ffmpeg-kit-full (non-GPL) does not include x264; use native MPEG-4 Part 2.
            listOf("-c:v", "mpeg4", "-q:v", "4", "-threads", "0")
        }
    }

    fun buildPlainCommand(
        plan: RenderPlan,
        outputPath: String,
        crf: Int = 21,
        preset: String = "medium",
    ): List<String> {
        val w = plan.width
        val h = plan.height
        val fps = plan.fps
        val cmd = mutableListOf("-y", "-hide_banner", "-nostdin", "-loglevel", "error")
        val filters = mutableListOf<String>()
        val n = plan.segments.size
        val videoInputs = (0 until n).map { "[v$it]" }
        val audioSlots = arrayOfNulls<String>(n)
        val silentSpecs = mutableListOf<Pair<Int, Double>>()

        for ((index, seg) in plan.segments.withIndex()) {
            cmd.addAll(listOf("-ss", fmt3(seg.start), "-i", seg.clipPath))
            val dur = fmt3(seg.duration)
            val chain = mutableListOf(
                "[$index:v]trim=duration=$dur",
                "setpts=PTS-STARTPTS",
                "scale=$w:$h:force_original_aspect_ratio=increase:flags=bicubic",
                "crop=$w:$h",
                "fps=$fps",
            )
            if (plan.zoom) {
                val step = (ZOOM_MAX - 1.0) / max(1.0, fps * ZOOM_RAMP_SECONDS)
                chain.add(
                    "zoompan=z='min(zoom+${String.format(Locale.US, "%.6f", step)},${String.format(Locale.US, "%.3f", ZOOM_MAX)})'" +
                        ":x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)'" +
                        ":d=1:s=${w}x${h}:fps=$fps",
                )
            }
            chain.add("setsar=1")
            chain.add("format=yuv420p[v$index]")
            filters.add(chain.joinToString(","))
        }

        if (plan.audioPath != null) {
            val extIndex = n
            cmd.addAll(listOf("-stream_loop", "-1", "-i", plan.audioPath))
            filters.add(
                "[$extIndex:a]aformat=sample_rates=$AUDIO_RATE:channel_layouts=stereo," +
                    "atrim=0:${fmt3(plan.duration)},asetpts=PTS-STARTPTS[aout]",
            )
            filters.add(videoInputs.joinToString("") + "concat=n=$n:v=1:a=0[vout]")
        } else {
            var nextInput = n
            for ((index, seg) in plan.segments.withIndex()) {
                val dur = fmt3(seg.duration)
                if (seg.hasAudio) {
                    filters.add(
                        "[$index:a]aformat=sample_rates=$AUDIO_RATE:channel_layouts=stereo," +
                            "apad,atrim=0:$dur,asetpts=PTS-STARTPTS[a$index]",
                    )
                } else {
                    silentSpecs.add(index to seg.duration)
                }
                audioSlots[index] = "[a$index]"
            }
            for ((index, duration) in silentSpecs) {
                val label = "a$index"
                val dur = fmt3(duration)
                cmd.addAll(listOf("-f", "lavfi", "-t", dur, "-i", "anullsrc=r=$AUDIO_RATE:cl=stereo"))
                filters.add("[$nextInput:a]atrim=0:$dur,asetpts=PTS-STARTPTS[$label]")
                audioSlots[index] = "[$label]"
                nextInput++
            }
            val interleaved = StringBuilder()
            for (i in 0 until n) {
                interleaved.append(videoInputs[i])
                audioSlots[i]?.let { interleaved.append(it) }
            }
            filters.add(interleaved.toString() + "concat=n=$n:v=1:a=1[vout][aout]")
        }

        cmd.addAll(
            listOf(
                "-filter_complex", filters.joinToString(";"),
                "-map", "[vout]", "-map", "[aout]",
            ),
        )
        cmd.addAll(videoEncoderArgs(preset, crf))
        cmd.addAll(
            listOf(
                "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "160k", "-ar", AUDIO_RATE.toString(), "-ac", "2",
                "-movflags", "+faststart",
                "-t", fmt3(plan.duration),
                outputPath,
            ),
        )
        return cmd
    }

    private fun filterQuote(value: String): String = value.replace("'", "'\\''")

    fun transitionSchedule(
        plan: RenderPlan,
    ): Triple<List<TransitionEdge?>, List<Double>, List<TransitionEdge>> {
        val segs = plan.segments
        val n = segs.size
        val fx = plan.fx
        val edges = MutableList<TransitionEdge?>(max(0, n - 1)) { null }
        val outPad = MutableList(n) { 0.0 }
        val used = mutableListOf<TransitionEdge>()
        if (!fx.transitions || n < 2) return Triple(edges, outPad, used)
        val beats = fx.beats
        val drops = fx.beatDrops
        val seed = fx.seed
        val planned = mutableMapOf<String, TransitionEdge>()
        for (tr in ProFx.planTransitions(plan.shots, beats, fx, seed = seed, drops = drops)) {
            planned["${tr.fromShot},${tr.toShot}"] = tr
        }
        var cumulative = 0.0
        for (k in 0 until n - 1) {
            cumulative += segs[k].duration
            val a = segs[k]
            val b = segs[k + 1]
            val entry: TransitionEdge
            if (a.shotIndex != b.shotIndex) {
                val tr = planned["${a.shotIndex},${b.shotIndex}"] ?: ProFx.chooseTransition(
                    index = k,
                    at = cumulative,
                    beats = beats,
                    drops = drops,
                    seed = seed,
                    transitionDuration = fx.transitionDuration,
                    prevDuration = a.duration,
                    nextDuration = b.duration,
                )
                var td = tr.duration
                td = max(0.04, min(td, 0.42 * min(a.duration, b.duration)))
                entry = tr.copy(
                    index = k,
                    at = round3(cumulative),
                    duration = round3(td),
                    fromShot = a.shotIndex,
                    toShot = b.shotIndex,
                )
            } else {
                val td = max(0.03, min(0.05, 0.25 * min(a.duration, b.duration)))
                entry = TransitionEdge(
                    index = k,
                    at = round3(cumulative),
                    kind = "cut",
                    style = "cut",
                    xfade = "fade",
                    label = "hard cut",
                    glitch = false,
                    duration = round3(td),
                    beatDrop = false,
                    fromShot = a.shotIndex,
                    toShot = b.shotIndex,
                )
            }
            edges[k] = entry
            outPad[k] = entry.duration
            used.add(entry)
        }
        return Triple(edges, outPad, used)
    }

    private fun resolveGlitchCuts(used: List<TransitionEdge>): List<Double> =
        used.filter { it.glitch && it.kind != "cut" }.map { it.at }

    fun buildProCommand(
        plan: RenderPlan,
        outputPath: String,
        crf: Int = 21,
        preset: String = "medium",
    ): List<String> {
        val w = plan.width
        val h = plan.height
        val fps = max(1, plan.fps)
        val total = plan.duration
        val fx = plan.fx
        val seed = fx.seed
        val beats = fx.beats
        val cmd = mutableListOf("-y", "-hide_banner", "-nostdin", "-loglevel", "error")
        val n = plan.segments.size
        for (seg in plan.segments) {
            cmd.addAll(listOf("-ss", fmt3(seg.start), "-i", seg.clipPath))
        }
        val filters = mutableListOf<String>()
        val (edges, outPad, usedTrans) = transitionSchedule(plan)
        val useXfade = fx.transitions && n >= 2

        // Colour grade
        var colorGrade = "none"
        var colorFilter: String? = null
        if (fx.colorMatch) {
            val (name, filter) = ProFx.colorFilterFor(
                fx.colorPreset.ifBlank { "auto" },
                stats = fx.colorStats,
                sourceStats = fx.sourceColorStats,
            )
            colorGrade = name
            colorFilter = filter
        }
        fx.colorGrade = colorGrade
        fx.transitionsPlan = usedTrans.filter { it.kind != "cut" }.map { e ->
            mapOf(
                "at" to e.at,
                "kind" to e.kind,
                "label" to e.label,
                "glitch" to e.glitch,
                "beat_drop" to e.beatDrop,
                "duration" to e.duration,
            )
        }

        // Per-segment video chains
        val speeds = if (fx.speedRamp) ProFx.planSpeedRamps(plan.shots, fx, seed) else emptyList()
        val motionFx = fx.copy(zoom = plan.zoom, shakeZoom = fx.shakeZoom)
        var segmentTimelineStart = 0.0
        for ((i, seg) in plan.segments.withIndex()) {
            val shotIdx: Int
            val shot: Shot
            if (plan.shots.isNotEmpty()) {
                shotIdx = min(max(0, seg.shotIndex), plan.shots.size - 1)
                shot = plan.shots[shotIdx]
            } else {
                shotIdx = 0
                shot = Shot(0, 0.0, seg.duration, seg.duration)
            }
            val d = seg.duration
            val segStartOnTimeline = segmentTimelineStart
            segmentTimelineStart = round3(segmentTimelineStart + d)
            val localShot = Shot(
                index = shot.index,
                start = segStartOnTimeline,
                end = round3(segStartOnTimeline + d),
                duration = d,
                referenceStart = shot.referenceStart,
                referenceEnd = shot.referenceEnd,
            )
            val amount = speeds.getOrNull(shotIdx)?.amount ?: 0.0
            val rampExpr = if (fx.speedRamp && amount != 0.0) ProFx.speedRampExpr(d, amount) else null
            val chain = mutableListOf<String>()
            if (!rampExpr.isNullOrEmpty()) {
                chain.add("trim=duration=${fmt3(d)}")
                chain.add("setpts='$rampExpr'")
                chain.add("fps=$fps")
                chain.add("trim=duration=${fmt3(d)}")
                chain.add("setpts=PTS-STARTPTS")
            } else {
                chain.add("trim=duration=${fmt3(d)}")
                chain.add("setpts=PTS-STARTPTS")
            }
            chain.add("scale=$w:$h:force_original_aspect_ratio=increase:flags=bicubic")
            chain.add("crop=$w:$h")
            val motion = if (motionFx.zoom || motionFx.shakeZoom) {
                ProFx.planMotion(localShot, beats, motionFx, fps = fps, width = w, height = h, seed = seed + shotIdx)
            } else null
            if (rampExpr.isNullOrEmpty()) chain.add("fps=$fps")
            motion?.zoompan?.let { chain.add(it) }
            colorFilter?.let { chain.add(it) }
            chain.add("setsar=1")
            val pad = if (useXfade) outPad[i] else 0.0
            if (pad > 0.001) {
                chain.add("tpad=stop_mode=clone:stop_duration=${fmt3(pad)}")
                chain.add("trim=duration=${fmt3(d + pad)}")
                chain.add("setpts=PTS-STARTPTS")
            }
            // Normalise fps/timebase/pixel format so xfade accepts every input link.
            chain.add("fps=$fps")
            chain.add("setpts=PTS-STARTPTS")
            chain.add("settb=AVTB")
            chain.add("format=yuv420p")
            filters.add("[$i:v]" + chain.joinToString(",") + "[v$i]")
        }

        // Join shots (xfade chain or plain concat)
        if (useXfade) {
            var acc = "[v0]"
            for (k in 0 until n - 1) {
                val edge = edges[k]
                val td = edge?.duration ?: 0.04
                val filt = edge?.xfade ?: "fade"
                val at = edge?.at ?: 0.0
                filters.add(
                    "${acc}[v${k + 1}]xfade=transition=$filt:duration=${fmt3(td)}" +
                        ":offset=${fmt3(at)}[vx$k]",
                )
                acc = "[vx$k]"
            }
            filters.add("${acc}trim=duration=${fmt3(total)},setpts=PTS-STARTPTS[vcat]")
        } else {
            filters.add((0 until n).joinToString("") { "[v$it]" } + "concat=n=$n:v=1:a=0[vcat]")
        }

        // Glitch bursts + captions -> [vout]
        val vtail = mutableListOf<String>()
        val glitchCuts = if (fx.glitchLevel > 0.05) {
            resolveGlitchCuts(usedTrans).ifEmpty {
                // Short edits (e.g. a single clip split in two) still get one visible glitch burst
                // even when the only transition is a flash — unless memory lowered/disabled glitch.
                if (fx.glitchLevel > 0.45 && useXfade && total >= 0.8) {
                    val candidates = beats.filter { it > 0.25 && it < total - 0.25 }
                    val at = candidates.getOrNull(candidates.size / 2) ?: (total / 2.0)
                    listOf(round3(at))
                } else {
                    emptyList()
                }
            }
        } else {
            emptyList()
        }
        if (glitchCuts.isNotEmpty()) {
            val enabled = glitchCuts.joinToString("+") { t ->
                "between(t,${fmt3(max(0.0, t - 0.02))},${fmt3(t + 0.14)})"
            }
            vtail.add("format=gbrp")
            vtail.add("rgbashift=rh=7:bh=-7:rv=2:bv=-2:enable='$enabled'")
            vtail.add("format=yuv420p")
        }
        val blurWindows = usedTrans.filter { it.kind == "blur_zoom" }.map { edge ->
            max(0.0, edge.at - edge.duration / 2.0) to (edge.at + edge.duration / 2.0)
        }
        if (blurWindows.isNotEmpty()) {
            val enabled = blurWindows.joinToString("+") { (start, end) ->
                "between(t,${fmt3(start)},${fmt3(end)})"
            }
            vtail.add("boxblur=2:1:enable='$enabled'")
        }
        val captionPath = plan.captionFile
        if (fx.autoCaptions && captionPath != null && File(captionPath).isFile) {
            vtail.add("ass=filename='${filterQuote(File(captionPath).absolutePath)}'")
        }
        vtail.add("format=yuv420p")
        filters.add("[vcat]" + vtail.joinToString(",") + "[vout]")

        // Audio inputs
        var nextIdx = n
        var musicIdx: Int? = null
        if (plan.audioPath != null) {
            cmd.addAll(listOf("-stream_loop", "-1", "-i", plan.audioPath))
            musicIdx = nextIdx
            nextIdx++
        }
        val silentMap = mutableMapOf<Int, Int>()
        if (musicIdx == null) {
            for ((i, seg) in plan.segments.withIndex()) {
                if (!seg.hasAudio) {
                    cmd.addAll(
                        listOf(
                            "-f", "lavfi", "-t", fmt3(seg.duration),
                            "-i", "anullsrc=r=$AUDIO_RATE:cl=stereo",
                        ),
                    )
                    silentMap[i] = nextIdx
                    nextIdx++
                }
            }
        }
        val voPath = fx.voiceoverPath
        var voIdx: Int? = null
        if (voPath != null && voPath.isNotBlank() && File(voPath).isFile) {
            cmd.addAll(listOf("-i", voPath))
            voIdx = nextIdx
            nextIdx++
        }

        var sfxCues: List<SfxCue> = emptyList()
        if (fx.sfx) {
            val transitionsForSfx = if (useXfade) usedTrans.filter { it.kind != "cut" } else null
            sfxCues = ProFx.planSfx(
                shots = plan.shots,
                transitions = transitionsForSfx,
                sfxDir = fx.sfxDir,
                gain = fx.sfxGain,
                beats = beats,
                cuts = null,
            )
            for (cue in sfxCues) {
                cue.inputIndex = nextIdx
                cmd.addAll(listOf("-i", cue.path))
                nextIdx++
            }
        }
        fx.sfxPlan = sfxCues.map { cue ->
            mapOf("name" to cue.name, "at" to cue.at, "gain" to cue.gain)
        }

        // Program audio: music / clip audio -> ducking -> SFX -> mastering
        var program: String
        val musicInput = musicIdx
        if (musicInput != null) {
            filters.add(
                "[$musicInput:a]aformat=sample_rates=$AUDIO_RATE:channel_layouts=stereo," +
                    "atrim=0:${fmt3(total)},asetpts=PTS-STARTPTS[aprog]",
            )
            program = "[aprog]"
        } else {
            val parts = mutableListOf<String>()
            for ((i, seg) in plan.segments.withIndex()) {
                val src = if (seg.hasAudio) i else (silentMap[i] ?: i)
                filters.add(
                    "[$src:a]aformat=sample_rates=$AUDIO_RATE:channel_layouts=stereo," +
                        "apad,atrim=0:${fmt3(seg.duration)},asetpts=PTS-STARTPTS[a$i]",
                )
                parts.add("[a$i]")
            }
            filters.add(parts.joinToString("") + "concat=n=${parts.size}:v=0:a=1[aprog]")
            program = "[aprog]"
        }

        val voiceInput = voIdx
        if (voiceInput != null) {
            if (musicInput != null) {
                filters.add(
                    "[$voiceInput:a]aformat=sample_rates=$AUDIO_RATE:channel_layouts=stereo," +
                        "atrim=0:${fmt3(total)},asetpts=PTS-STARTPTS,apad=whole_dur=${fmt3(total)}," +
                        "volume=1.6,asplit=2[avo1][avo2]",
                )
                filters.add(
                    "$program[avo2]sidechaincompress=threshold=0.035:ratio=10:" +
                        "attack=15:release=300:makeup=1[aduckmusic]",
                )
                filters.add(
                    "[aduckmusic][avo1]amix=inputs=2:duration=first:dropout_transition=0:" +
                        "normalize=0[amixed]",
                )
            } else {
                filters.add(
                    "[$voiceInput:a]aformat=sample_rates=$AUDIO_RATE:channel_layouts=stereo," +
                        "atrim=0:${fmt3(total)},asetpts=PTS-STARTPTS,apad=whole_dur=${fmt3(total)}," +
                        "volume=1.6[avo1]",
                )
                filters.add(
                    "$program[avo1]amix=inputs=2:duration=first:dropout_transition=0:" +
                        "normalize=0[amixed]",
                )
            }
            program = "[amixed]"
        }

        if (sfxCues.isNotEmpty()) {
            val labels = mutableListOf<String>()
            for ((j, cue) in sfxCues.withIndex()) {
                val ms = max(1, Math.round(cue.at * 1000.0).toInt())
                filters.add(
                    "[${cue.inputIndex}:a]aformat=sample_rates=$AUDIO_RATE:" +
                        "channel_layouts=stereo,volume=${fmt3(cue.gain)}," +
                        "adelay=$ms|$ms[sfx$j]",
                )
                labels.add("[sfx$j]")
            }
            filters.add(
                program + labels.joinToString("") +
                    "amix=inputs=${1 + labels.size}:duration=first:dropout_transition=0:" +
                    "normalize=0[amixedfx]",
            )
            program = "[amixedfx]"
        }

        filters.add(
            "$program" + "atrim=0:${fmt3(total)},asetpts=PTS-STARTPTS," +
                ProFx.masterAudioFilter(AUDIO_RATE) + "[aout]",
        )

        cmd.addAll(
            listOf(
                "-filter_complex", filters.joinToString(";"),
                "-map", "[vout]", "-map", "[aout]",
            ),
        )
        cmd.addAll(videoEncoderArgs(preset, crf))
        cmd.addAll(
            listOf(
                "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "160k", "-ar", AUDIO_RATE.toString(), "-ac", "2",
                "-movflags", "+faststart",
                "-t", fmt3(total),
                outputPath,
            ),
        )
        return cmd
    }

    fun buildFfmpegCommand(
        plan: RenderPlan,
        outputPath: String,
        crf: Int = 21,
        preset: String = "medium",
    ): List<String> {
        return if (ProFx.fxActive(plan.fx)) {
            buildProCommand(plan, outputPath, crf, preset)
        } else {
            buildPlainCommand(plan, outputPath, crf, preset)
        }
    }

    // ------------------------------------------------------------------
    // Pro FX asset preparation (procedural SFX + ASS captions)
    // ------------------------------------------------------------------

    fun prepareProAssets(
        plan: RenderPlan,
        cacheDir: File,
        log: (String) -> Unit = {},
    ): List<String> {
        val cleanup = mutableListOf<String>()
        val fx = plan.fx
        if (!ProFx.fxActive(fx)) return cleanup
        if (fx.sfx) {
            val sfxDir = File(fx.sfxDir ?: File(cacheDir, "sfx").absolutePath)
            val existing = ProFx.sfxPrepare(sfxDir.absolutePath)
            if (existing.size < ProFx.SFX_NAMES.size) {
                val generated = ProFx.generateProceduralSfx(sfxDir)
                fx.sfxDir = sfxDir.absolutePath
                log("[PLAN] Generated procedural SFX WAVs: ${generated.keys.sorted().joinToString(", ")}")
            }
            fx.sfxDir = sfxDir.absolutePath
        }
        if (fx.autoCaptions && plan.captionFile == null) {
            val source = fx.captionsText
            var events = emptyList<CaptionEvent>()
            try {
                events = ProFx.buildCaptionEvents(source, plan.duration, maxWords = 4)
            } catch (e: Exception) {
                log("[WARN] Caption parsing failed: ${e.message ?: "error"}")
            }
            if (events.isNotEmpty()) {
                val assPath = File(cacheDir, ".mira-captions-${UUID.randomUUID().toString().take(8)}.ass")
                try {
                    ProFx.writeAss(
                        events,
                        plan.width,
                        plan.height,
                        assPath,
                        style = fx.captionStyle,
                    )
                    plan.captionFile = assPath.absolutePath
                    cleanup.add(assPath.absolutePath)
                    log(
                        "[PLAN] Captions: ${events.size} line(s) · style ${fx.captionStyle} · " +
                            "animated ASS subtitles",
                    )
                } catch (e: Exception) {
                    log("[WARN] Could not write caption file: ${e.message ?: "error"}")
                }
            } else {
                log("[WARN] Auto captions skipped: no caption text was provided.")
            }
        }
        return cleanup
    }
}
