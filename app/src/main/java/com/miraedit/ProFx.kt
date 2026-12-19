package com.miraedit

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class FxOptions(
    var speedRamp: Boolean = false,
    var speedRampStrength: Double = 0.34,
    var shakeZoom: Boolean = false,
    var zoom: Boolean = false,
    var transitions: Boolean = false,
    var transitionDuration: Double = 0.16,
    var colorMatch: Boolean = false,
    var colorPreset: String = "auto",
    var autoCaptions: Boolean = false,
    var captionStyle: String = "reels",
    var captionsText: String = "",
    var sfx: Boolean = false,
    var sfxGain: Double = 0.8,
    var voiceoverPath: String? = null,
    var colorStats: Map<String, Double>? = null,
    var sourceColorStats: Map<String, Double>? = null,
    var sfxDir: String? = null,
    var beats: List<Double> = emptyList(),
    var beatDrops: List<Double> = emptyList(),
    var seed: Int = 0,
    // Long-term memory driven creative preferences.
    var glitchLevel: Double = 1.0,
    var favoriteTransitions: List<String> = emptyList(),
    var style: String = "cinematic",
    // Outputs filled by the command builder for logs / inspection.
    var colorGrade: String = "none",
    var transitionsPlan: List<Map<String, Any?>> = emptyList(),
    var sfxPlan: List<Map<String, Any?>> = emptyList(),
    var fxFallback: Boolean = false,
)

data class Shot(
    val index: Int,
    val start: Double,
    val end: Double,
    val duration: Double,
    val referenceStart: Double = 0.0,
    val referenceEnd: Double = 0.0,
)

data class SpeedRampPlan(
    val shotIndex: Int,
    val duration: Double,
    val mode: String,
    val amount: Double,
    val expr: String?,
)

data class MotionSpec(
    val zoompan: String?,
    val punchCount: Int,
    val periodFrames: Int,
    val punchFrames: Int,
    val zoomIn: Boolean,
    val shotsPunched: Int,
)

data class TransitionEdge(
    val index: Int = 0,
    val at: Double = 0.0,
    val kind: String = "",
    val style: String = "",
    val xfade: String = "fade",
    val label: String = "",
    val glitch: Boolean = false,
    val duration: Double = 0.16,
    val onBeat: Boolean = false,
    val beatDrop: Boolean = false,
    val fromShot: Int = -1,
    val toShot: Int = -1,
)

data class SfxCue(
    val name: String,
    val path: String,
    val at: Double,
    val gain: Double,
    var inputIndex: Int = -1,
)

data class CaptionWord(val word: String, val start: Double, val end: Double)
data class CaptionEvent(val start: Double, val end: Double, val text: String, val words: List<CaptionWord>)

/** Port of JarvisEdit/effects/pro_fx.py. */
object ProFx {
    val SFX_NAMES = listOf("whoosh", "riser", "bass_hit", "glitch")
    val SFX_DEFAULT_GAINS = mapOf("whoosh" to 0.7, "riser" to 0.55, "bass_hit" to 0.9, "glitch" to 0.6)

    private val BEAT_TRANSITIONS = listOf("flash_white", "glitch", "whip_pan", "flash_black", "blur_zoom", "whip_pan_right")
    private val SOFT_TRANSITIONS = listOf("dissolve", "slide", "blur_zoom", "circle")

    data class TransitionStyle(val xfade: String, val glitch: Boolean, val label: String)

    val TRANSITION_STYLES: Map<String, TransitionStyle> = mapOf(
        "flash_white" to TransitionStyle("fadewhite", false, "white flash"),
        "flash_black" to TransitionStyle("fadeblack", false, "black flash"),
        "whip_pan" to TransitionStyle("slideleft", false, "whip pan left"),
        "whip_pan_right" to TransitionStyle("slideright", false, "whip pan right"),
        "dissolve" to TransitionStyle("fade", false, "smooth dissolve"),
        "blur_zoom" to TransitionStyle("zoomin", false, "blur zoom"),
        "glitch" to TransitionStyle("hblur", true, "RGB glitch burst"),
        "slide" to TransitionStyle("smoothleft", false, "smooth slide"),
        "circle" to TransitionStyle("circleopen", false, "circle reveal"),
    )

    val COLOR_PRESETS: Map<String, String> = mapOf(
        "cinematic_teal_orange" to (
            "colorbalance=rs=-0.05:gs=0.02:bs=0.08:rm=0.04:bm=-0.04:rh=0.06:bh=-0.05," +
                "eq=contrast=1.08:saturation=1.12:brightness=-0.015," +
                "curves=r='0/0 0.5/0.54 1/1':g='0/0 0.5/0.5 1/0.97':b='0/0 0.5/0.46 1/0.92'"
            ),
        "moody_dark" to (
            "eq=contrast=1.16:brightness=-0.08:saturation=0.8:gamma=0.96," +
                "vignette=angle=PI/4.5,colorbalance=rs=-0.03:bs=0.04:bh=0.05"
            ),
        "vibrant_reel" to "eq=contrast=1.10:saturation=1.26:brightness=0.015,vibrance=intensity=0.32",
        "warm_film" to (
            "colorbalance=rs=0.06:gs=0.02:bs=-0.05:rm=0.04:gm=0.01:bm=-0.03:rh=0.05:bh=-0.05," +
                "eq=contrast=1.04:saturation=1.05:brightness=0.01,vignette=angle=PI/5.5"
            ),
    )

    private val FX_PRESET_ALIASES = mapOf(
        "teal-orange" to "cinematic_teal_orange",
        "teal_orange" to "cinematic_teal_orange",
        "tealorange" to "cinematic_teal_orange",
        "cinematic" to "cinematic_teal_orange",
        "moody" to "moody_dark",
        "dark" to "moody_dark",
        "vibrant" to "vibrant_reel",
        "reel" to "vibrant_reel",
        "warm" to "warm_film",
        "film" to "warm_film",
        "none" to "auto",
    )

    private val CAPTION_HIGHLIGHTS = mapOf(
        "reels" to ("&H0000FFFF" to "&H00FFFFFF"),
        "neon" to ("&H00FFFF00" to "&H00FFFFFF"),
        "clean" to ("&H00FFFFFF" to "&H00FFFFFF"),
    )

    fun normalizeColorPreset(value: String?): String {
        val text = (value ?: "auto").trim().lowercase().replace(" ", "_")
        val mapped = FX_PRESET_ALIASES[text] ?: text
        return if (mapped == "auto" || mapped in COLOR_PRESETS || mapped.startsWith("lut:")) mapped else "auto"
    }

    fun normalizeCaptionStyle(value: String?): String {
        val style = (value ?: "reels").trim().lowercase()
        return if (style in CAPTION_HIGHLIGHTS) style else "reels"
    }

    private fun asBool(value: Any?, default: Boolean): Boolean {
        if (value == null) return default
        if (value is Boolean) return value
        return when (value.toString().trim().lowercase()) {
            "1", "true", "yes", "on" -> true
            "0", "false", "no", "off" -> false
            else -> default
        }
    }

    private fun asFloat(value: Any?, default: Double, lo: Double, hi: Double): Double {
        val number = (value as? Number)?.toDouble() ?: value?.toString()?.toDoubleOrNull() ?: default
        return clamp(number, lo, hi)
    }

    private fun asStats(value: Any?): Map<String, Double>? {
        val map = value as? Map<*, *> ?: return null
        val out = linkedMapOf<String, Double>()
        for ((k, v) in map) {
            val number = (v as? Number)?.toDouble() ?: v?.toString()?.toDoubleOrNull() ?: continue
            out[k.toString()] = number
        }
        return out
    }

    fun normalizeFxOptions(raw: Map<String, Any?>?): FxOptions {
        val source = raw ?: emptyMap()
        return FxOptions(
            speedRamp = asBool(source["speed_ramp"], false),
            speedRampStrength = asFloat(source["speed_ramp_strength"], 0.34, 0.0, 0.5),
            shakeZoom = asBool(source["shake_zoom"], false),
            zoom = asBool(source["zoom"], false),
            transitions = asBool(source["transitions"], false),
            transitionDuration = asFloat(source["transition_duration"], 0.16, 0.05, 0.5),
            colorMatch = asBool(source["color_match"], false),
            colorPreset = normalizeColorPreset(source["color_preset"]?.toString()),
            autoCaptions = asBool(source["auto_captions"], false),
            captionStyle = normalizeCaptionStyle(source["caption_style"]?.toString()),
            captionsText = source["captions_text"]?.toString() ?: "",
            sfx = asBool(source["sfx"], false),
            sfxGain = asFloat(source["sfx_gain"], 0.8, 0.0, 2.0),
            voiceoverPath = source["voiceover_path"]?.toString()?.takeIf { it.isNotBlank() },
            colorStats = asStats(source["color_stats"]),
            sourceColorStats = asStats(source["source_color_stats"]),
            sfxDir = source["sfx_dir"]?.toString(),
            glitchLevel = asFloat(source["glitch_level"], 1.0, 0.0, 1.0),
            favoriteTransitions = (source["favorite_transitions"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList(),
            style = source["style"]?.toString() ?: "cinematic",
        )
    }

    fun fxActive(fx: FxOptions?): Boolean {
        if (fx == null) return false
        return fx.speedRamp || fx.shakeZoom || fx.transitions || fx.colorMatch || fx.autoCaptions || fx.sfx
    }

    fun describeFx(fx: FxOptions?): List<String> {
        if (fx == null) return emptyList()
        val names = mutableListOf<String>()
        if (fx.speedRamp) names.add("speed ramp")
        if (fx.shakeZoom) names.add("beat zoom & shake")
        if (fx.transitions) names.add("beat transitions")
        if (fx.colorMatch) {
            val preset = fx.colorPreset.ifBlank { "auto" }
            names.add(if (preset == "auto") "color match" else "color grade ($preset)")
        }
        if (fx.autoCaptions) names.add("animated captions")
        if (fx.sfx) names.add("SFX hits")
        return names
    }

    // ------------------------------------------------------------------
    // Beat drops
    // ------------------------------------------------------------------

    private fun cleanBeats(beats: List<Double>): List<Double> =
        beats.filter { it >= 0.0 }.map { round3(it) }.distinct().sorted()

    fun beatDropTimes(cuts: List<Cut>, beats: List<Double>, window: Double = 0.28, limit: Int = 24): List<Double> {
        val clean = cleanBeats(beats)
        var boundaries = cuts.map { round3(it.end) }
        if (boundaries.isNotEmpty()) boundaries = boundaries.dropLast(1)
        var drops = if (clean.isNotEmpty()) {
            boundaries.filter { t -> clean.any { abs(t - it) <= window } }
        } else emptyList()
        if (drops.isEmpty()) {
            drops = clean.filterIndexed { index, _ -> index % 4 == 0 }.map { round3(it) }
        }
        return drops.take(limit)
    }

    fun beatDropTimes(plan: EditPlan, window: Double = 0.28, limit: Int = 24): List<Double> =
        beatDropTimes(plan.cuts, plan.beats, window, limit)

    // ------------------------------------------------------------------
    // Speed ramping
    // ------------------------------------------------------------------

    fun speedRampAmountForShot(shotIndex: Int, fx: FxOptions, seed: Int = 0): Double {
        val strength = clamp(fx.speedRampStrength, 0.0, 0.5)
        if (strength <= 0.01) return 0.0
        val direction = if ((shotIndex + seed) % 2 == 0) 1.0 else -1.0
        val jitter = 0.82 + 0.18 * (((shotIndex * 7 + seed * 3) % 5) / 4.0)
        return Math.round(clamp(direction * strength * jitter, -0.45, 0.45) * 10000.0) / 10000.0
    }

    fun speedRampExpr(duration: Double, amount: Double): String? {
        if (abs(amount) < 0.02 || duration < 0.45) return null
        val a = abs(amount)
        val sign = if (amount > 0) "+" else "-"
        val aText = String.format(Locale.US, "%.4f", a)
        val dText = String.format(Locale.US, "%.3f", duration)
        return "(T$sign$aText*(T*T/$dText-T))/TB"
    }

    fun planSpeedRamps(shots: List<Shot>, fx: FxOptions, seed: Int = 0): List<SpeedRampPlan> {
        return shots.mapIndexed { index, shot ->
            val duration = if (shot.duration > 0.0) shot.duration else shot.end - shot.start
            val amount = if (fx.speedRamp) speedRampAmountForShot(index, fx, seed) else 0.0
            val expr = speedRampExpr(duration, amount)
            val mode = when {
                expr == null -> "off"
                amount > 0 -> "slow_start"
                else -> "fast_start"
            }
            SpeedRampPlan(
                shotIndex = index,
                duration = round3(duration),
                mode = mode,
                amount = if (expr != null) amount else 0.0,
                expr = expr,
            )
        }
    }

    // ------------------------------------------------------------------
    // Camera motion: beat zoom punches, slow push, handheld shake, pan
    // ------------------------------------------------------------------

    private fun beatFramesForShot(shot: Shot, beats: List<Double>, fps: Int): Pair<Int, Int> {
        val start = shot.start
        val end = if (shot.end > start) shot.end else start + max(0.1, shot.duration)
        val frames = beats
            .filter { it >= start - 0.03 && it <= end + 0.03 }
            .map { Math.round((it - start) * fps).toInt() }
            .filter { it >= 0 }
            .distinct()
            .sorted()
        val diffs = mutableListOf<Int>()
        for (i in 0 until frames.size - 1) {
            val diff = frames[i + 1] - frames[i]
            if (diff in 3..(fps * 4)) diffs.add(diff)
        }
        val period = (if (diffs.isNotEmpty()) {
            diffs.sort()
            diffs[diffs.size / 2]
        } else {
            max(4, Math.round(fps * 0.5).toInt())
        }).coerceAtLeast(4)
        val phase = if (frames.isNotEmpty()) frames[0] % period else 0
        return period to phase
    }

    fun planMotion(
        shot: Shot,
        beats: List<Double>,
        fx: FxOptions,
        fps: Int = 30,
        width: Int = 1080,
        height: Int = 1920,
        seed: Int = 0,
    ): MotionSpec {
        val safeFps = max(1, fps)
        val baseZoomOn = fx.zoom
        val punchOn = fx.shakeZoom
        if (!baseZoomOn && !punchOn) {
            return MotionSpec(null, 0, 0, 0, false, 0)
        }
        val duration = max(0.1, if (shot.duration > 0.0) shot.duration else shot.end - shot.start)
        val frames = max(1, Math.round(duration * safeFps).toInt())
        val ramp = if (baseZoomOn) 0.06 / max(1.0, safeFps * 3.0) else 0.0
        val base = if (ramp > 0.0) "1.0+${String.format(Locale.US, "%.6f", ramp)}*on" else "1.0"
        var period = 0
        var punchLen = 0
        var punchExpr = ""
        var punchCount = 0
        if (punchOn) {
            val (p, phase) = beatFramesForShot(shot, beats, safeFps)
            punchLen = max(2, Math.round(safeFps * 0.22).toInt())
            period = max(p, punchLen + 2)
            val punchAmp = String.format(Locale.US, "%.3f", 0.12)
            punchExpr = "+$punchAmp*max(0,1-mod(on-$phase,$period)/$punchLen)"
            punchCount = max(1, ceil(frames.toDouble() / period.toDouble()).toInt())
        }
        val zExpr = "min($base$punchExpr,1.38)"
        val xExpr: String
        val yExpr: String
        if (punchOn) {
            val direction = if ((seed + shot.index) % 2 == 0) 1 else -1
            val pan = direction * 9.0
            val panText = String.format(Locale.US, "%.2f", pan)
            xExpr = "max(0,min(iw-iw/zoom,iw/2-(iw/zoom/2)+9.0*sin(on*1.7)+$panText*(on/$frames-0.5)))"
            yExpr = "max(0,min(ih-ih/zoom,ih/2-(ih/zoom/2)+7.0*sin(on*2.3+1.1)))"
        } else {
            xExpr = "iw/2-(iw/zoom/2)"
            yExpr = "ih/2-(ih/zoom/2)"
        }
        val zoompan = "zoompan=z='$zExpr':x='$xExpr':y='$yExpr':d=1:s=${width}x${height}:fps=$safeFps"
        return MotionSpec(
            zoompan = zoompan,
            punchCount = punchCount,
            periodFrames = period,
            punchFrames = punchLen,
            zoomIn = baseZoomOn,
            shotsPunched = if (punchOn) 1 else 0,
        )
    }

    // ------------------------------------------------------------------
    // Pro transitions
    // ------------------------------------------------------------------

    private fun seededRandom(key: String): Random {
        var hash = 1125899906842597L
        for (ch in key) hash = 31L * hash + ch.code.toLong()
        return Random(hash)
    }

    private fun favoriteTransitionKinds(favorites: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (raw in favorites) {
            val token = raw.trim().lowercase(Locale.US).replace('-', '_').replace(' ', '_')
            when (token) {
                "flash", "white_or_black_flash", "flash_white_or_black" -> {
                    out.add("flash_white")
                    out.add("flash_black")
                }
                "flash_white", "white_flash" -> out.add("flash_white")
                "flash_black", "black_flash" -> out.add("flash_black")
                "whip", "whip_pan" -> {
                    out.add("whip_pan")
                    out.add("whip_pan_right")
                }
                "whip_pan_right" -> out.add("whip_pan_right")
                "zoom", "blur_zoom", "zoom_blur" -> out.add("blur_zoom")
                "fade", "dissolve" -> out.add("dissolve")
                "slide", "smooth_slide" -> out.add("slide")
                "circle", "circle_open" -> out.add("circle")
                "glitch", "rgb_glitch" -> out.add("glitch")
                else -> if (token in TRANSITION_STYLES) out.add(token)
            }
        }
        return out.distinct()
    }

    fun chooseTransition(
        index: Int,
        at: Double,
        beats: List<Double>,
        drops: List<Double>,
        seed: Int = 0,
        transitionDuration: Double = 0.16,
        prevDuration: Double? = null,
        nextDuration: Double? = null,
        allowGlitch: Boolean = true,
        favoriteTransitions: List<String> = emptyList(),
    ): TransitionEdge {
        val clean = cleanBeats(beats)
        val onBeat = clean.any { abs(at - it) <= 0.28 }
        val isDrop = drops.any { abs(at - it) <= 0.22 }
        val rng = seededRandom("$seed:$index:${Math.round(at * 1000.0)}")
        val energetic = onBeat || isDrop
        val pool = if (energetic || index % 3 == 0) BEAT_TRANSITIONS else SOFT_TRANSITIONS
        val favKinds = favoriteTransitionKinds(favoriteTransitions).filter { allowGlitch || it != "glitch" }
        // User favourites take priority; otherwise cycle energetic styles deterministically
        // so short edits include flash AND glitch bursts (unless memory disables glitch).
        val kind = if (favKinds.isNotEmpty()) {
            favKinds[Math.floorMod(index + seed, favKinds.size)]
        } else if (energetic || index % 3 == 0) {
            val picked = pool[Math.floorMod(index + seed, pool.size)]
            if (!allowGlitch && picked == "glitch") "flash_white" else picked
        } else {
            val picked = pool[rng.nextInt(pool.size)]
            if (!allowGlitch && picked == "glitch") "dissolve" else picked
        }
        var td = clamp(transitionDuration, 0.06, 0.45)
        val adjacent = listOfNotNull(prevDuration, nextDuration).filter { it > 0.0 }
        if (adjacent.isNotEmpty()) {
            td = min(td, max(0.06, 0.38 * (adjacent.minOrNull() ?: 0.0)))
        }
        val info = TRANSITION_STYLES.getValue(kind)
        return TransitionEdge(
            index = index,
            at = round3(at),
            kind = kind,
            style = kind,
            xfade = info.xfade,
            label = info.label,
            glitch = info.glitch,
            duration = round3(td),
            onBeat = onBeat,
            beatDrop = isDrop || (onBeat && clean.isNotEmpty()),
        )
    }

    fun planTransitions(
        shots: List<Shot>,
        beats: List<Double>,
        fx: FxOptions,
        seed: Int = 0,
        drops: List<Double>? = null,
    ): List<TransitionEdge> {
        if (shots.size < 2 || !fx.transitions) return emptyList()
        val clean = cleanBeats(beats)
        val dropList = drops ?: shots.dropLast(1).map { it.end }.filter { boundary ->
            clean.any { abs(boundary - it) <= 0.28 }
        }
        val out = mutableListOf<TransitionEdge>()
        val allowGlitch = fx.glitchLevel > 0.05
        val lowGlitch = fx.glitchLevel <= 0.45
        for (index in 0 until shots.size - 1) {
            val prev = shots[index]
            val next = shots[index + 1]
            val at = prev.end
            var tr = chooseTransition(
                index = index,
                at = at,
                beats = beats,
                drops = dropList,
                seed = seed,
                transitionDuration = fx.transitionDuration,
                prevDuration = prev.duration,
                nextDuration = next.duration,
                allowGlitch = allowGlitch,
                favoriteTransitions = fx.favoriteTransitions,
            )
            if (tr.glitch && (!allowGlitch || (lowGlitch && index % 2 == 1))) {
                val fallback = TRANSITION_STYLES.getValue("flash_white")
                tr = tr.copy(
                    kind = "flash_white",
                    style = "flash_white",
                    xfade = fallback.xfade,
                    label = fallback.label,
                    glitch = false,
                )
            }
            out.add(tr.copy(fromShot = index, toShot = index + 1))
        }
        return out
    }

    // ------------------------------------------------------------------
    // Color matching
    // ------------------------------------------------------------------

    fun buildAutoMatchFilter(target: Map<String, Double>, source: Map<String, Double>? = null): String {
        fun num(stats: Map<String, Double>, key: String, default: Double): Double =
            stats[key] ?: default

        val db: Double
        val dc: Double
        val ds: Double
        val dwarm: Double
        if (source != null) {
            db = (num(target, "brightness", 0.5) - num(source, "brightness", 0.5)) * 0.45
            dc = num(target, "contrast", 0.32) / max(0.05, num(source, "contrast", 0.32))
            ds = num(target, "saturation", 0.35) / max(0.05, num(source, "saturation", 0.35))
            dwarm = num(target, "warmth", 0.0) - num(source, "warmth", 0.0)
        } else {
            db = (num(target, "brightness", 0.5) - 0.5) * 0.4
            dc = 1.0 + (num(target, "contrast", 0.32) - 0.32) * 0.5
            ds = 0.85 + num(target, "saturation", 0.35) * 0.65
            dwarm = num(target, "warmth", 0.0) * 0.5
        }
        val b = clamp(db, -0.12, 0.12)
        val c = clamp(dc, 0.82, 1.25)
        val s = clamp(ds, 0.72, 1.38)
        val w = clamp(dwarm, -0.25, 0.25)
        var expr = String.format(Locale.US, "eq=contrast=%.3f:brightness=%.3f:saturation=%.3f", c, b, s)
        // Always include colorbalance for reference colour matching (neutral values when warmth matches).
        expr += String.format(
            Locale.US,
            ",colorbalance=rs=%.3f:rm=%.3f:bs=%.3f:bm=%.3f",
            w * 0.45, w * 0.25, -w * 0.35, -w * 0.2,
        )
        return expr
    }

    private fun lutFilterFor(name: String, lutDir: File? = null): String? {
        var token = name.trim()
        if (token.lowercase().startsWith("lut:")) token = token.substring(4)
        token = token.trim()
        if (token.isEmpty() || token.startsWith(".") || token.contains('/') || token.contains('\\')) return null
        val base = lutDir ?: File("/data/local/tmp")
        val candidates = mutableListOf(File(base, token))
        if (!token.lowercase().endsWith(".cube")) candidates.add(File(base, "$token.cube"))
        for (candidate in candidates) {
            if (candidate.name.lowercase().endsWith(".cube") && candidate.isFile) {
                val quoted = candidate.absolutePath.replace("'", "'\\''")
                return "lut3d=file='$quoted'"
            }
        }
        return null
    }

    fun colorFilterFor(
        preset: String,
        stats: Map<String, Double>? = null,
        sourceStats: Map<String, Double>? = null,
        lutDir: File? = null,
    ): Pair<String, String?> {
        val rawName = (preset.ifBlank { "auto" }).trim().lowercase().replace(" ", "_")
        val name = FX_PRESET_ALIASES[rawName] ?: rawName
        val known = name == "auto" || name in COLOR_PRESETS || name.startsWith("lut:")
        if (!known) return "none" to null
        if (name.startsWith("lut:")) {
            val filter = lutFilterFor(name, lutDir)
            return if (filter != null) name to filter else "none" to null
        }
        COLOR_PRESETS[name]?.let { return name to it }
        if (name == "auto") {
            if (!stats.isNullOrEmpty()) return "auto_match" to buildAutoMatchFilter(stats, sourceStats)
            return "auto_default" to
                "eq=contrast=1.04:saturation=1.10,colorbalance=rs=0.020:rm=0.010:bs=-0.010:bm=-0.010"
        }
        return "none" to null
    }

    /** Decode a few RGB frames with FFmpegKit and measure brightness/contrast/saturation/warmth. */
    fun extractColorStats(
        path: String,
        tempDir: File,
        maxFrames: Int = 12,
        sample: Int = 24,
    ): Map<String, Double> {
        val rawFile = File.createTempFile("mira_color_", ".rgb", tempDir)
        try {
            val filter = "fps=1,scale=${sample}:${sample}:flags=area,format=rgb24"
            val args = arrayOf(
                "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-i", path,
                "-vf", filter, "-frames:v", max(1, maxFrames).toString(),
                "-f", "rawvideo", rawFile.absolutePath,
            )
            val session = FFmpegKit.executeWithArguments(args)
            if (!ReturnCode.isSuccess(session.returnCode) || !rawFile.isFile) {
                val tail = (session.allLogsAsString ?: "").trim().lines().lastOrNull().orEmpty()
                throw MediaException("Color stats pass failed: ${tail.ifBlank { "ffmpeg error" }}")
            }
            val raw = rawFile.readBytes()
            val frameSize = sample * sample * 3
            val frames = raw.size / frameSize
            if (frames <= 0) throw MediaException("Color stats pass returned no frames")
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            var sumLuma = 0.0
            var sumLuma2 = 0.0
            var sumSat = 0.0
            var count = 0
            for (f in 0 until frames) {
                val base = f * frameSize
                var i = 0
                while (i < frameSize) {
                    val r = raw[base + i].toInt() and 0xFF
                    val g = raw[base + i + 1].toInt() and 0xFF
                    val b = raw[base + i + 2].toInt() and 0xFF
                    sumR += r
                    sumG += g
                    sumB += b
                    val luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
                    sumLuma += luma
                    sumLuma2 += luma * luma
                    val hi = maxOf(r, g, b)
                    val lo = minOf(r, g, b)
                    sumSat += if (hi > 0) (hi - lo).toDouble() / hi.toDouble() else 0.0
                    count++
                    i += 3
                }
            }
            if (count <= 0) throw MediaException("Color stats pass had no pixels")
            val meanLuma = sumLuma / count
            val varLuma = max(0.0, sumLuma2 / count - meanLuma * meanLuma)
            val meanR = sumR / count
            val meanG = sumG / count
            val meanB = sumB / count
            return linkedMapOf(
                "brightness" to (Math.round(meanLuma * 10000.0) / 10000.0),
                "contrast" to (Math.round(sqrt(varLuma) * 10000.0) / 10000.0),
                "saturation" to (Math.round((sumSat / count) * 10000.0) / 10000.0),
                "r" to (Math.round((meanR / 255.0) * 10000.0) / 10000.0),
                "g" to (Math.round((meanG / 255.0) * 10000.0) / 10000.0),
                "b" to (Math.round((meanB / 255.0) * 10000.0) / 10000.0),
                "warmth" to (Math.round(((meanR - meanB) / 255.0) * 10000.0) / 10000.0),
                "samples" to frames.toDouble(),
            )
        } finally {
            runCatching { rawFile.delete() }
        }
    }

    // ------------------------------------------------------------------
    // Captions: animated ASS subtitles
    // ------------------------------------------------------------------

    private val ASS_TIME_RE = Regex("""(\d+):(\d{2}):(\d{2})[,.](\d{3})""")
    private val SRT_CUE_RE = Regex(
        """(\d{1,2}:\d{2}:\d{2}[,.]\d{3})\s*-->\s*(\d{1,2}:\d{2}:\d{2}[,.]\d{3})[^\n]*\n(.*?)(?=\n\s*\n|\z)""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val TAG_RE = Regex("""<[^>]+>|\{\\[^}]*\}""")
    private val VTT_SHORT_TS_RE = Regex("""(?m)^(\d{1,2}):(\d{2})[.,](\d{3})(\s*-->)""")
    private val VTT_END_TS_RE = Regex("""(-->\s*)(\d{1,2}):(\d{2})[.,](\d{3})""")

    private fun parseTs(text: String): Double {
        val match = ASS_TIME_RE.find(text)
        if (match == null) return text.toDoubleOrNull() ?: 0.0
        val h = match.groupValues[1].toIntOrNull() ?: 0
        val m = match.groupValues[2].toIntOrNull() ?: 0
        val s = match.groupValues[3].toIntOrNull() ?: 0
        val ms = match.groupValues[4].toIntOrNull() ?: 0
        return h * 3600.0 + m * 60.0 + s + ms / 1000.0
    }

    fun formatAssTime(seconds: Double): String {
        val cs = max(0L, Math.round(seconds * 100.0))
        val h = cs / 360000
        val rem = cs % 360000
        val m = rem / 6000
        val rem2 = rem % 6000
        val s = rem2 / 100
        val c = rem2 % 100
        return String.format(Locale.US, "%d:%02d:%02d.%02d", h, m, s, c)
    }

    private fun cleanCaptionText(text: String): String {
        var out = TAG_RE.replace(text, "")
        out = out.replace("\n", " ").replace("\r", " ").replace("{", "(").replace("}", ")")
        out = out.replace("\\", "/")
        return Regex("""\s+""").replace(out, " ").trim()
    }

    private fun splitWords(text: String): List<String> =
        cleanCaptionText(text).split(Regex("""\s+""")).filter { it.isNotEmpty() }

    fun splitCaptionText(text: String?, maxWords: Int = 4): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val rawLines = text.replace("|", "\n").split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = mutableListOf<String>()
        for (line in rawLines) {
            val words = splitWords(line)
            if (words.isEmpty()) continue
            if (words.size <= maxWords) {
                chunks.add(words.joinToString(" "))
            } else {
                var i = 0
                while (i < words.size) {
                    val part = words.subList(i, min(words.size, i + maxWords))
                    if (part.isNotEmpty()) chunks.add(part.joinToString(" "))
                    i += maxWords
                }
            }
        }
        return chunks
    }

    private fun evenWords(text: String, start: Double, end: Double): List<CaptionWord> {
        val words = splitWords(text)
        if (words.isEmpty()) return emptyList()
        val span = max(0.05, end - start)
        val weights = words.map { max(1, it.trim { ch -> ch in ".,!?;:" }.length) }
        val total = weights.sum().toDouble()
        var cursor = start
        val out = mutableListOf<CaptionWord>()
        for ((word, weight) in words.zip(weights)) {
            val dur = span * weight.toDouble() / total
            out.add(CaptionWord(word, round3(cursor), round3(cursor + dur)))
            cursor += dur
        }
        if (out.isNotEmpty()) out[out.size - 1] = out.last().copy(end = round3(end))
        return out
    }

    private fun makeEvent(
        textIn: String,
        startIn: Double,
        endIn: Double,
        wordsIn: List<CaptionWord>,
        totalDuration: Double?,
    ): CaptionEvent? {
        val clean = cleanCaptionText(textIn)
        if (clean.isEmpty()) return null
        var start = max(0.0, startIn)
        var end = max(start + 0.05, endIn)
        if (totalDuration != null && totalDuration > 0.0) {
            start = min(start, max(0.0, totalDuration - 0.05))
            end = min(end, totalDuration)
            if (end - start < 0.05) return null
        }
        var words = wordsIn.map { w ->
            val ws = clamp(w.start, start, end)
            val we = max(ws, clamp(w.end, start, end))
            CaptionWord(cleanCaptionText(w.word), round3(ws), round3(we))
        }.filter { it.word.isNotEmpty() }
        if (words.isEmpty() || words.all { it.start == it.end }) {
            words = evenWords(clean, start, end)
        }
        return CaptionEvent(round3(start), round3(end), clean, words)
    }

    private fun normalizeParseTs(raw: String): Double = parseTs(raw)

    private fun normalizeVttTimestamps(raw: String): String {
        var text = raw.replace("\r\n", "\n").replace("\r", "\n")
        text = VTT_SHORT_TS_RE.replace(text) { m ->
            val tail = m.groupValues[4]
            "00:${m.groupValues[1].padStart(2, '0')}:${m.groupValues[2]},${m.groupValues[3]}$tail"
        }
        text = VTT_END_TS_RE.replace(text) { m ->
            "${m.groupValues[1]}00:${m.groupValues[2].padStart(2, '0')}:${m.groupValues[3]},${m.groupValues[4]}"
        }
        return text
    }

    private fun parseSrtOrVtt(raw: String, totalDuration: Double?): List<CaptionEvent> {
        val events = mutableListOf<CaptionEvent>()
        val text = normalizeVttTimestamps(raw)
        for (match in SRT_CUE_RE.findAll(text)) {
            val start = normalizeParseTs(match.groupValues[1])
            val end = normalizeParseTs(match.groupValues[2])
            val body = cleanCaptionText(match.groupValues[3])
            if (body.isEmpty()) continue
            makeEvent(body, start, end, emptyList(), totalDuration)?.let { events.add(it) }
        }
        return events
    }

    private fun jsonOptDouble(obj: JSONObject, key: String, default: Double): Double {
        if (!obj.has(key) || obj.isNull(key)) return default
        val value = obj.optDouble(key, Double.NaN)
        return if (value.isNaN()) default else value
    }

    private fun parseJsonEvent(obj: JSONObject, totalDuration: Double?): CaptionEvent? {
        val wordsRaw = obj.optJSONArray("words")
        var text = cleanCaptionText(obj.optString("text").ifEmpty { obj.optString("line") })
        if (text.isEmpty() && wordsRaw != null) {
            val pieces = mutableListOf<String>()
            for (i in 0 until wordsRaw.length()) {
                when (val item = wordsRaw.opt(i)) {
                    is JSONObject -> pieces.add(item.optString("word").ifEmpty { item.optString("text") })
                    is JSONArray -> if (item.length() > 0) pieces.add(item.optString(0))
                    else -> Unit
                }
            }
            text = cleanCaptionText(pieces.joinToString(" "))
        }
        if (text.isEmpty()) return null
        val hasBounds = obj.has("start") && !obj.isNull("start") && obj.has("end") && !obj.isNull("end")
        var start = jsonOptDouble(obj, "start", 0.0)
        var end = jsonOptDouble(obj, "end", start + 1.0)
        if (!hasBounds && wordsRaw != null && wordsRaw.length() > 0) {
            val first = wordsRaw.optJSONObject(0)
            val last = wordsRaw.optJSONObject(wordsRaw.length() - 1)
            if (first != null && last != null) {
                val s = jsonOptDouble(first, "start", Double.NaN)
                val e = jsonOptDouble(last, "end", Double.NaN)
                if (!s.isNaN() && !e.isNaN()) {
                    start = s
                    end = e
                }
            }
        }
        val words = mutableListOf<CaptionWord>()
        if (wordsRaw != null) {
            for (i in 0 until wordsRaw.length()) {
                when (val item = wordsRaw.opt(i)) {
                    is JSONObject -> {
                        val word = cleanCaptionText(item.optString("word").ifEmpty { item.optString("text") })
                        if (word.isEmpty()) continue
                        val ws = jsonOptDouble(item, "start", start)
                        val we = jsonOptDouble(item, "end", ws + 0.2)
                        words.add(CaptionWord(word, ws, we))
                    }
                    is JSONArray -> {
                        if (item.length() >= 3) {
                            val word = cleanCaptionText(item.optString(0))
                            val ws = item.optDouble(1, Double.NaN)
                            val we = item.optDouble(2, Double.NaN)
                            if (word.isNotEmpty() && !ws.isNaN() && !we.isNaN()) {
                                words.add(CaptionWord(word, ws, we))
                            }
                        }
                    }
                    else -> Unit
                }
            }
        }
        return makeEvent(text, start, end, words, totalDuration)
    }

    private fun parseJsonCaptionSource(raw: String, totalDuration: Double?): List<CaptionEvent>? {
        return try {
            val trimmed = raw.trim()
            if (trimmed.startsWith("[")) {
                val array = JSONArray(trimmed)
                val events = mutableListOf<CaptionEvent>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    parseJsonEvent(item, totalDuration)?.let { events.add(it) }
                }
                return events
            }
            val obj = JSONObject(trimmed)
            val array = obj.optJSONArray("events")
                ?: obj.optJSONArray("segments")
                ?: obj.optJSONArray("captions")
                ?: obj.optJSONArray("lines")
            if (array != null) {
                val events = mutableListOf<CaptionEvent>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    parseJsonEvent(item, totalDuration)?.let { events.add(it) }
                }
                return events
            }
            if (obj.optJSONArray("words") != null) {
                return listOfNotNull(parseJsonEvent(obj, totalDuration))
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun jsonObjectFromMap(map: Map<*, *>): JSONObject {
        val obj = JSONObject()
        for ((key, value) in map) obj.put(key.toString(), value)
        return obj
    }

    fun buildCaptionEvents(source: Any?, duration: Double, maxWords: Int = 4): List<CaptionEvent> {
        val safeDuration = max(0.1, duration)
        if (source == null) return emptyList()
        if (source is List<*>) {
            val events = source.mapNotNull { item ->
                when (item) {
                    is JSONObject -> parseJsonEvent(item, safeDuration)
                    is Map<*, *> -> parseJsonEvent(jsonObjectFromMap(item), safeDuration)
                    is CaptionEvent -> item
                    else -> null
                }
            }
            return events.sortedBy { it.start }
        }
        if (source is Map<*, *>) return buildCaptionEvents(jsonObjectFromMap(source), safeDuration, maxWords)
        if (source is JSONObject) {
            val array = source.optJSONArray("events")
                ?: source.optJSONArray("segments")
                ?: source.optJSONArray("captions")
                ?: source.optJSONArray("lines")
            if (array != null) {
                val events = mutableListOf<CaptionEvent>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    parseJsonEvent(item, safeDuration)?.let { events.add(it) }
                }
                return events.sortedBy { it.start }
            }
            return listOfNotNull(parseJsonEvent(source, safeDuration))
        }
        var text = source.toString().trim()
        if (text.isEmpty()) return emptyList()
        val stripped = text.trimStart()
        if (stripped.startsWith("[") || stripped.startsWith("{")) {
            parseJsonCaptionSource(text, safeDuration)?.let { return it.sortedBy { e -> e.start } }
        }
        val lower = text.lowercase()
        val suffix = listOf(".json", ".srt", ".vtt", ".txt").firstOrNull { lower.endsWith(it) }
        val looksLikePath = !text.contains("\n") && text.length < 260 && suffix != null
        if (looksLikePath) {
            val file = File(text)
            if (file.isFile) {
                val fileText = runCatching { file.readText() }.getOrDefault("")
                when (suffix) {
                    ".json" -> parseJsonCaptionSource(fileText, safeDuration)?.let { return it.sortedBy { e -> e.start } }
                    ".srt", ".vtt" -> {
                        val parsed = parseSrtOrVtt(fileText, safeDuration)
                        return if (parsed.isNotEmpty()) parsed.sortedBy { it.start } else emptyList()
                    }
                    ".txt" -> text = fileText
                    else -> Unit
                }
            }
        }
        val chunks = splitCaptionText(text, maxWords)
        if (chunks.isEmpty()) return emptyList()
        val weights = chunks.map { max(4, it.length) }
        val total = weights.sum().toDouble()
        val minSpan = min(0.45, safeDuration / max(1, chunks.size).toDouble())
        val spanAvailable = max(0.1, safeDuration - 0.2)
        var cursor = if (safeDuration > 1.0) 0.15 else 0.0
        val events = mutableListOf<CaptionEvent>()
        for (index in chunks.indices) {
            val chunk = chunks[index]
            val share = spanAvailable * weights[index].toDouble() / total
            val start = cursor
            var end = cursor + max(minSpan, share)
            if (index == chunks.lastIndex) end = max(start + 0.2, safeDuration - 0.15)
            end = min(safeDuration, end)
            if (end <= start) break
            makeEvent(chunk, start, end, emptyList(), safeDuration)?.let { events.add(it) }
            cursor = end
        }
        return events
    }

    fun buildAss(
        events: List<CaptionEvent>,
        width: Int,
        height: Int,
        style: String = "reels",
        font: String = "Droid Sans",
    ): String {
        val safeWidth = max(120, width)
        val safeHeight = max(120, height)
        val safeStyle = normalizeCaptionStyle(style)
        val (highlight, primary) = CAPTION_HIGHLIGHTS.getValue(safeStyle)
        val fontSize = max(18, min(96, Math.round(safeHeight * 0.046).toInt()))
        val outline = max(2, Math.round(fontSize * 0.09).toInt())
        val shadow = max(1, Math.round(fontSize * 0.055).toInt())
        val marginV = Math.round(safeHeight * 0.16).toInt()
        val marginH = Math.round(safeWidth * 0.055).toInt()
        val cx = safeWidth / 2
        val cy = safeHeight - marginV
        val lines = mutableListOf(
            "[Script Info]",
            "ScriptType: v4.00+",
            "PlayResX: $safeWidth",
            "PlayResY: $safeHeight",
            "WrapStyle: 0",
            "ScaledBorderAndShadow: yes",
            "YCbCr Matrix: TV.709",
            "",
            "[V4+ Styles]",
            "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, " +
                "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, " +
                "BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding",
            "Style: Mira,$font,$fontSize,$primary,&H00FFFFFF,&H00141414,&H99000000," +
                "-1,0,0,0,100,100,0,0,1,$outline,$shadow,2,$marginH,$marginH,$marginV,1",
            "",
            "[Events]",
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
        )
        for (ev in events) {
            val start = ev.start
            val end = ev.end
            if (end - start < 0.04) continue
            val words = if (ev.words.isNotEmpty()) ev.words else evenWords(ev.text, start, end)
            if (words.isEmpty()) continue
            val starts = words.map { clamp(it.start, start, end) }.toMutableList()
            starts[0] = start
            for (i in words.indices) {
                val segStart = starts[i]
                val segEnd = if (i + 1 < words.size) starts[i + 1] else end
                if (segEnd - segStart < 0.02) continue
                val prefix = StringBuilder("{\\an2\\pos($cx,$cy)")
                if (i == 0) {
                    prefix.append("\\fad(50,60)\\fscx90\\fscy90\\t(0,110,\\fscx100\\fscy100)")
                } else if (i == words.size - 1) {
                    prefix.append("\\fad(0,80)")
                }
                prefix.append("}")
                val parts = mutableListOf<String>()
                for (j in words.indices) {
                    val token = cleanCaptionText(words[j].word)
                    if (token.isEmpty()) continue
                    if (j == i) {
                        if (safeStyle == "clean") {
                            parts.add("{\\fscx112\\fscy112\\t(0,90,\\fscx100\\fscy100)}$token{\\fscx100\\fscy100}")
                        } else {
                            parts.add(
                                "{\\c$highlight&\\fscx116\\fscy116\\t(0,90,\\fscx100\\fscy100)}" +
                                    "$token{\\c$primary&\\fscx100\\fscy100}",
                            )
                        }
                    } else {
                        parts.add(token)
                    }
                }
                lines.add(
                    "Dialogue: 0,${formatAssTime(segStart)},${formatAssTime(segEnd)}," +
                        "Mira,,0,0,0,,$prefix${parts.joinToString("")}",
                )
            }
        }
        return lines.joinToString("\n") + "\n"
    }

    fun writeAss(
        events: List<CaptionEvent>,
        width: Int,
        height: Int,
        path: File,
        style: String = "reels",
        font: String = "Droid Sans",
    ): File {
        path.parentFile?.mkdirs()
        path.writeText(buildAss(events, width, height, style, font), Charsets.UTF_8)
        return path
    }

    // ------------------------------------------------------------------
    // SFX placement + audio mastering / ducking
    // ------------------------------------------------------------------

    fun planSfx(
        shots: List<Shot>,
        transitions: List<TransitionEdge>?,
        sfxDir: String?,
        gain: Double = 0.8,
        beats: List<Double>? = null,
        cuts: List<Cut>? = null,
    ): List<SfxCue> {
        if (sfxDir.isNullOrBlank()) return emptyList()
        val base = File(sfxDir)
        val available = SFX_NAMES.associateWith { File(base, "$it.wav") }.filterValues { it.isFile }
        if (available.isEmpty()) return emptyList()
        val safeGain = clamp(gain, 0.0, 2.0)
        val cues = mutableListOf<SfxCue>()

        fun add(name: String, at: Double) {
            val file = available[name] ?: return
            if (at < 0.0) return
            val cueGain = (SFX_DEFAULT_GAINS[name] ?: 0.7) * safeGain
            cues.add(SfxCue(name, file.absolutePath, round3(at), Math.round(cueGain * 1000.0) / 1000.0))
        }

        val drops = mutableListOf<Double>()
        val transitionList = transitions.orEmpty()
        if (transitionList.isNotEmpty()) {
            for (tr in transitionList) {
                val at = tr.at
                val kind = tr.kind
                val isDrop = tr.beatDrop
                if (isDrop) drops.add(at)
                if (tr.glitch || kind == "glitch") {
                    add("glitch", max(0.0, at - 0.04))
                } else if (isDrop) {
                    add("bass_hit", at)
                }
                add("whoosh", max(0.0, at - 0.05))
            }
        } else {
            val cutList = cuts
            val boundaries = if (cutList != null && cutList.isNotEmpty()) {
                cutList.map { round3(it.end) }.dropLast(1)
            } else {
                shots.dropLast(1).map { round3(it.end) }
            }
            val clean = cleanBeats(beats.orEmpty())
            for ((i, at) in boundaries.withIndex()) {
                val onBeat = clean.any { abs(at - it) <= 0.28 }
                add("whoosh", max(0.0, at - 0.05))
                if (onBeat && i % 2 == 0) {
                    drops.add(at)
                    add("bass_hit", at)
                }
            }
        }
        if (drops.isNotEmpty()) {
            val firstDrop = drops.minOrNull() ?: 0.0
            add("riser", max(0.0, firstDrop - 1.2))
        }
        if (cues.isEmpty()) {
            add("whoosh", 0.0)
            add("bass_hit", 0.05)
        }
        cues.sortWith(compareBy<SfxCue> { it.at }.thenBy { it.name })
        val cleaned = mutableListOf<SfxCue>()
        for (cue in cues) {
            if (cleaned.any { it.name == cue.name && abs(it.at - cue.at) < 0.12 }) continue
            cleaned.add(cue)
        }
        return cleaned.take(16)
    }

    fun sfxPrepare(sfxDir: String?): Map<String, String> {
        if (sfxDir.isNullOrBlank()) return emptyMap()
        val base = File(sfxDir)
        return SFX_NAMES.mapNotNull { name ->
            val file = File(base, "$name.wav")
            if (file.isFile) name to file.absolutePath else null
        }.toMap()
    }

    fun masterAudioFilter(sampleRate: Int = 44100): String =
        "loudnorm=I=-14:TP=-1.5:LRA=11,aresample=${sampleRate}," +
            "alimiter=level_in=1:level_out=1:limit=0.95:attack=5:release=50"

    fun duckingFilter(threshold: Double = 0.04, ratio: Double = 8.0, attack: Double = 20.0, release: Double = 350.0): String =
        String.format(
            Locale.US,
            "sidechaincompress=threshold=%.3f:ratio=%.2f:attack=%.1f:release=%.1f:makeup=1",
            threshold, ratio, attack, release,
        )

    fun sfxMixFilter(planDuration: Double, sampleRate: Int = 44100, sfxInputs: Int = 1): String {
        val inputs = 1 + max(1, sfxInputs)
        return "amix=inputs=$inputs:duration=first:dropout_transition=0:normalize=0," +
            "atrim=0:${fmt3(planDuration)},asetpts=PTS-STARTPTS"
    }

    // ------------------------------------------------------------------
    // Procedural SFX generator (WAV synthesis, no external assets needed)
    // ------------------------------------------------------------------

    private fun toPcm16(value: Double): Short {
        val v = clamp(value, -1.0, 1.0)
        return (v * 32767.0).toInt().toShort()
    }

    private fun writeWav(path: File, samples: ShortArray, rate: Int) {
        path.parentFile?.mkdirs()
        val dataSize = samples.size * 2
        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(1)
        buffer.putInt(rate)
        buffer.putInt(rate * 2)
        buffer.putShort(2)
        buffer.putShort(16)
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        for (sample in samples) buffer.putShort(sample)
        path.writeBytes(buffer.array())
    }

    fun generateProceduralSfx(directory: File, overwrite: Boolean = false, rate: Int = 44100): Map<String, File> {
        directory.mkdirs()
        val out = linkedMapOf<String, File>()
        val rng = Random(20261217L)

        fun shouldWrite(path: File): Boolean = overwrite || !path.isFile || path.length() == 0L

        // whoosh: filtered noise swelling then fading (0.5s)
        val whooshFile = File(directory, "whoosh.wav")
        if (shouldWrite(whooshFile)) {
            val n = (rate * 0.5).toInt()
            val samples = ShortArray(n)
            var lp = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / n.toDouble()
                val env = sin(PI * t).pow(2)
                val cutoff = 0.04 + 0.5 * sin(PI * t)
                val noise = rng.nextDouble() * 2.0 - 1.0
                lp += cutoff * (noise - lp)
                samples[i] = toPcm16(lp * env * 0.9)
            }
            writeWav(whooshFile, samples, rate)
        }
        out["whoosh"] = whooshFile

        // riser: rising tone + noise swell (1.2s)
        val riserFile = File(directory, "riser.wav")
        if (shouldWrite(riserFile)) {
            val n = (rate * 1.2).toInt()
            val samples = ShortArray(n)
            var phase = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / n.toDouble()
                val freq = 180.0 + 720.0 * t * t
                phase += 2.0 * PI * freq / rate.toDouble()
                val env = t.pow(1.6)
                val tone = sin(phase) * 0.5 + sin(phase * 2.01) * 0.18
                val noise = (rng.nextDouble() * 2.0 - 1.0) * 0.22 * t
                samples[i] = toPcm16((tone + noise) * env * 0.85)
            }
            writeWav(riserFile, samples, rate)
        }
        out["riser"] = riserFile

        // bass_hit: low thump with a click (0.45s)
        val bassFile = File(directory, "bass_hit.wav")
        if (shouldWrite(bassFile)) {
            val n = (rate * 0.45).toInt()
            val samples = ShortArray(n)
            var phase = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / n.toDouble()
                val freq = 64.0 * (1.0 - 0.45 * t) + 38.0
                phase += 2.0 * PI * freq / rate.toDouble()
                val env = exp(-6.5 * t)
                val click = 0.35 * exp(-90.0 * t) * (rng.nextDouble() * 2.0 - 1.0)
                samples[i] = toPcm16((sin(phase) * 0.95 + sin(phase * 2.0) * 0.15) * env + click)
            }
            writeWav(bassFile, samples, rate)
        }
        out["bass_hit"] = bassFile

        // glitch: stuttery digital bursts (0.32s)
        val glitchFile = File(directory, "glitch.wav")
        if (shouldWrite(glitchFile)) {
            val n = (rate * 0.32).toInt()
            val samples = ShortArray(n)
            for (i in 0 until n) {
                val t = i.toDouble() / n.toDouble()
                val block = (t * 16.0).toInt()
                val gate = if (block % 3 != 0) 1.0 else 0.15
                val freq = 300.0 + (block % 5) * 420.0
                var tone = sin(2.0 * PI * freq * (i.toDouble() / rate.toDouble()))
                tone = if (tone >= 0.0) 1.0 else -1.0
                val noise = rng.nextDouble() * 2.0 - 1.0
                val env = max(0.0, 1.0 - t) * gate
                samples[i] = toPcm16((tone * 0.35 + noise * 0.35) * env)
            }
            writeWav(glitchFile, samples, rate)
        }
        out["glitch"] = glitchFile
        return out
    }
}
