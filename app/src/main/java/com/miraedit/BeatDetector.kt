package com.miraedit

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class BeatResult(
    val bpm: Double = 0.0,
    val confidence: Double = 0.0,
    val beats: List<Double> = emptyList(),
    val onsets: List<Double> = emptyList(),
    val audioDetected: Boolean = false,
    val duration: Double = 0.0,
)

/**
 * Port of JarvisEdit/analyzer/beat_detect.py.
 *
 * FFmpeg (via FFmpegKit) decodes a mono 16-bit PCM stream to a temporary file;
 * energy-flux peaks, autocorrelation tempo, and the beat grid are computed
 * locally in Kotlin. No Python, NumPy or network access is needed.
 */
object BeatDetector {
    const val SAMPLE_RATE = 11025
    const val FRAME_SIZE = 512
    const val HOP_SIZE = 256
    const val ENV_FPS = SAMPLE_RATE.toDouble() / HOP_SIZE.toDouble()
    const val MIN_BPM = 70.0
    const val MAX_BPM = 160.0
    const val MIN_ONSET_GAP = 0.12

    private fun decodeMonoPcm(mediaPath: String, tempDir: File, sampleRate: Int): ShortArray {
        val output = File.createTempFile("mira_pcm_", ".pcm", tempDir)
        try {
            val args = arrayOf(
                "-v", "error", "-nostdin", "-y", "-i", mediaPath,
                "-vn", "-ac", "1", "-ar", sampleRate.toString(),
                "-f", "s16le", output.absolutePath,
            )
            val session = FFmpegKit.executeWithArguments(args)
            if (!ReturnCode.isSuccess(session.returnCode) || !output.isFile || output.length() < 2) {
                return ShortArray(0)
            }
            val bytes = output.readBytes()
            val count = bytes.size / 2
            if (count <= 0) return ShortArray(0)
            val buffer = ByteBuffer.wrap(bytes, 0, count * 2).order(ByteOrder.LITTLE_ENDIAN)
            val samples = ShortArray(count)
            buffer.asShortBuffer().get(samples)
            return samples
        } catch (_: Exception) {
            return ShortArray(0)
        } finally {
            runCatching { output.delete() }
        }
    }

    private fun energyEnvelope(samples: ShortArray): DoubleArray {
        if (samples.size < FRAME_SIZE) return DoubleArray(0)
        val frames = (samples.size - FRAME_SIZE) / HOP_SIZE + 1
        val env = DoubleArray(frames)
        val scale = 1.0 / (32768.0 * 32768.0)
        for (f in 0 until frames) {
            val start = f * HOP_SIZE
            var sum = 0.0
            for (i in 0 until FRAME_SIZE) {
                val v = samples[start + i].toDouble()
                sum += v * v
            }
            val ms = sum * scale / FRAME_SIZE.toDouble()
            env[f] = ln(1.0 + ms * 1000.0)
        }
        return env
    }

    private fun novelty(env: DoubleArray): DoubleArray {
        if (env.isEmpty()) return DoubleArray(0)
        val diff = DoubleArray(env.size)
        diff[0] = 0.0
        for (i in 1 until env.size) {
            diff[i] = max(0.0, env[i] - env[i - 1])
        }
        val out = diff.copyOf()
        for (i in 1 until diff.size - 1) {
            out[i] = 0.25 * diff[i - 1] + 0.5 * diff[i] + 0.25 * diff[i + 1]
        }
        return out
    }

    private fun normalise(values: DoubleArray): DoubleArray {
        if (values.isEmpty()) return DoubleArray(0)
        var sum = 0.0
        for (v in values) sum += v
        val mean = sum / values.size
        var variance = 0.0
        for (v in values) variance += (v - mean) * (v - mean)
        variance /= values.size
        val std = sqrt(variance)
        if (std < 1e-9) return DoubleArray(values.size)
        return DoubleArray(values.size) { (values[it] - mean) / std }
    }

    private fun findOnsets(env: DoubleArray, duration: Double): List<Double> {
        val n = env.size
        if (n < 3) return emptyList()
        val halfWindow = max(3, Math.round(0.35 * ENV_FPS).toInt())
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + env[i]
        val onsets = mutableListOf<Pair<Double, Double>>()
        for (i in 1 until n - 1) {
            val v = env[i]
            if (v < env[i - 1] || v < env[i + 1] || v <= 0.0) continue
            val lo = max(0, i - halfWindow)
            val hi = min(n, i + halfWindow + 1)
            val localMean = (prefix[hi] - prefix[lo]) / max(1, hi - lo).toDouble()
            val threshold = max(0.35, localMean * 1.35 + 0.25)
            if (v >= threshold) {
                val t = (i * HOP_SIZE + FRAME_SIZE / 2.0) / SAMPLE_RATE.toDouble()
                onsets.add(t to v)
            }
        }
        onsets.sortByDescending { it.second }
        val picked = mutableListOf<Double>()
        for ((t, _) in onsets) {
            if (t >= 0.0 && t <= duration && picked.all { abs(t - it) >= MIN_ONSET_GAP }) {
                picked.add(t)
            }
        }
        picked.sort()
        return picked.map { round3(it) }
    }

    private fun autocorr(env: DoubleArray, lag: Double): Double {
        val n = env.size
        if (lag <= 0.0 || n <= lag + 2.0) return 0.0
        val lo = floor(lag).toInt()
        val frac = lag - lo
        var total = 0.0
        var count = 0
        for (i in 0 until n - lo - 1) {
            val a = env[i]
            val b = env[i + lo] * (1.0 - frac) + env[i + lo + 1] * frac
            total += a * b
            count++
        }
        return total / max(1, count).toDouble()
    }

    private fun estimateTempo(env: DoubleArray): Pair<Double, Double> {
        if (env.size < (ENV_FPS * 2.5).toInt()) return 0.0 to 0.0
        var bestScore = Double.NEGATIVE_INFINITY
        var bestBpm = 0.0
        var bpm = MIN_BPM
        while (bpm <= MAX_BPM + 1e-6) {
            val period = ENV_FPS * 60.0 / bpm
            val score = autocorr(env, period) +
                0.45 * autocorr(env, period * 2.0) +
                0.20 * autocorr(env, period * 3.0)
            val log2 = ln(bpm / 110.0) / ln(2.0)
            val prior = exp(-0.5 * (log2 / 0.85) * (log2 / 0.85))
            val weighted = score * prior
            if (weighted > bestScore || (weighted == bestScore && bpm > bestBpm)) {
                bestScore = weighted
                bestBpm = bpm
            }
            bpm += 0.5
        }
        if (bestBpm <= 0.0) return 0.0 to 0.0
        val rawEnergy = autocorr(env, 0.0)
        val energy = if (rawEnergy == 0.0) 1.0 else rawEnergy
        val period = ENV_FPS * 60.0 / bestBpm
        val strength = autocorr(env, period) / energy
        val confidence = max(0.0, min(1.0, strength)) * min(1.0, max(0.0, bestScore / 0.25))
        return (Math.round(bestBpm * 100.0) / 100.0) to (Math.round(confidence * 1000.0) / 1000.0)
    }

    private fun sampleEnv(env: DoubleArray, index: Double): Double {
        if (index < 0.0 || index > env.size - 1) return 0.0
        val lo = floor(index).toInt()
        val frac = index - lo
        if (lo + 1 >= env.size) return env[lo]
        return env[lo] * (1.0 - frac) + env[lo + 1] * frac
    }

    private fun beatGrid(env: DoubleArray, bpm: Double, duration: Double): List<Double> {
        val period = ENV_FPS * 60.0 / bpm
        var bestPhase = 0.0
        var bestScore = -1.0
        val steps = max(8, (period * 8.0).toInt())
        for (s in 0 until steps) {
            val phase = period * s.toDouble() / steps.toDouble()
            var score = 0.0
            var k = 0.0
            var idx = phase
            while (idx < env.size - 1) {
                score += sampleEnv(env, idx)
                k += 1.0
                idx = phase + k * period
            }
            if (score > bestScore) {
                bestScore = score
                bestPhase = phase
            }
        }
        val beats = mutableListOf<Double>()
        var k = 0.0
        while (true) {
            val envIndex = bestPhase + k * period
            val t = (envIndex * HOP_SIZE + FRAME_SIZE / 2.0) / SAMPLE_RATE.toDouble()
            if (t > duration - 0.04) break
            if (t >= 0.0) beats.add(round3(t))
            k += 1.0
            if (k > 5000) break
        }
        return beats
    }

    fun detectBeats(mediaPath: String, tempDir: File, sampleRate: Int = SAMPLE_RATE): BeatResult {
        val samples = decodeMonoPcm(mediaPath, tempDir, sampleRate)
        if (samples.size < FRAME_SIZE * 2) return BeatResult()
        val duration = samples.size / sampleRate.toDouble()
        val rawEnv = novelty(energyEnvelope(samples))
        val env = normalise(rawEnv)
        val onsets = findOnsets(env, duration)
        val (bpm, confidence) = estimateTempo(env)
        var beats: List<Double> = if (bpm >= MIN_BPM && duration >= 2.5) {
            beatGrid(env, bpm, duration)
        } else {
            onsets
        }
        if (beats.size < 2) beats = onsets
        val detected = beats.isNotEmpty()
        return BeatResult(
            bpm = if (detected) bpm else 0.0,
            confidence = if (detected) confidence else 0.0,
            beats = beats,
            onsets = onsets,
            audioDetected = true,
            duration = round3(duration),
        )
    }
}
