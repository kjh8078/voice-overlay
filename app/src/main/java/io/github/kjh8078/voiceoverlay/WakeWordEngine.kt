package io.github.kjh8078.voiceoverlay

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Experimental wake-word matcher: speaker-dependent template matching.
 *
 * No external model / SDK / network. The user enrolls "하이 말로" a few
 * times; each enrollment becomes an MFCC feature sequence stored only on
 * device. Incoming speech segments are compared with DTW distance.
 * This is intentionally a Experimental: accuracy is speaker/room dependent and
 * must be measured on the real device (see release notes).
 *
 * Pure Kotlin (no Android imports) so it can be unit-tested on the JVM.
 */
object WakeWordEngine {
    const val SAMPLE_RATE = 16_000
    private const val FRAME = 400          // 25 ms
    private const val HOP = 160            // 10 ms
    private const val FFT_SIZE = 512
    private const val MEL_FILTERS = 26
    private const val MFCC_COUNT = 13      // c1..c13 (c0 dropped: loudness)
    const val FEATURE_DIM = MFCC_COUNT * 2 // static + delta

    /** One enrolled template: frames x FEATURE_DIM. */
    class Template(val frames: Array<FloatArray>) {
        val frameCount: Int get() = frames.size
    }

    /**
     * Extract MFCC+delta features from mono 16 kHz PCM in [-1, 1].
     * Silence at both ends is trimmed by energy before framing.
     * Returns null when there is too little speech.
     */
    fun extract(pcm: FloatArray): Template? {
        val trimmed = trimSilence(pcm) ?: return null
        if (trimmed.size < FRAME * 8) return null
        // Pre-emphasis
        val emphasized = FloatArray(trimmed.size)
        emphasized[0] = trimmed[0]
        for (i in 1 until trimmed.size) {
            emphasized[i] = trimmed[i] - 0.97f * trimmed[i - 1]
        }
        val frameCount = 1 + (emphasized.size - FRAME) / HOP
        if (frameCount < 12) return null
        val melBank = melFilterBank()
        val static = Array(frameCount) { f ->
            mfccFrame(emphasized, f * HOP, melBank)
        }
        // Cepstral mean/variance normalization per utterance: removes
        // much of the room/mic channel difference between enroll & use.
        cmvn(static)
        // Append delta (regression over +-2 frames)
        val features = Array(frameCount) { f ->
            val row = FloatArray(FEATURE_DIM)
            System.arraycopy(static[f], 0, row, 0, MFCC_COUNT)
            for (d in 0 until MFCC_COUNT) {
                var num = 0f
                var den = 0f
                for (k in -2..2) {
                    if (k == 0) continue
                    val idx = (f + k).coerceIn(0, frameCount - 1)
                    num += k * static[idx][d]
                    den += (k * k).toFloat()
                }
                row[MFCC_COUNT + d] = if (den > 0f) 0.5f * num / den else 0f
            }
            row
        }
        return Template(features)
    }

    /** Normalized DTW distance; smaller = more similar. */
    fun distance(a: Template, b: Template): Float {
        val n = a.frameCount
        val m = b.frameCount
        if (n == 0 || m == 0) return Float.MAX_VALUE
        // Length ratio guard: "하이 말로" vs a long sentence.
        val ratio = max(n, m).toFloat() / min(n, m).toFloat()
        if (ratio > 1.55f) return Float.MAX_VALUE / 2
        val band = max(6, (max(n, m) * 0.25f).toInt())
        val inf = Float.MAX_VALUE / 4
        var prev = FloatArray(m + 1) { inf }
        var curr = FloatArray(m + 1) { inf }
        prev[0] = 0f
        for (i in 1..n) {
            curr[0] = inf
            val jFrom = max(1, (i.toFloat() * m / n).toInt() - band)
            val jTo = min(m, (i.toFloat() * m / n).toInt() + band)
            for (j in 1..m) {
                if (j < jFrom || j > jTo) {
                    curr[j] = inf
                    continue
                }
                val cost = euclidean(a.frames[i - 1], b.frames[j - 1])
                val best = min(prev[j], min(curr[j - 1], prev[j - 1]))
                curr[j] = if (best >= inf) inf else best + cost
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        val total = prev[m]
        if (total >= inf) return Float.MAX_VALUE / 2
        return total / (n + m)
    }

    /** Best (smallest) distance to any enrolled template. */
    fun bestDistance(candidate: Template, templates: List<Template>): Float {
        var best = Float.MAX_VALUE
        for (t in templates) {
            val d = distance(candidate, t)
            if (d < best) best = d
        }
        return best
    }

    /**
     * Auto-calibrated threshold from enrollment self-distances:
     * the loosest pair the user produced, scaled by [multiplier]
     * (sensitivity setting; larger = easier to trigger).
     */
    fun calibrateThreshold(templates: List<Template>, multiplier: Float): Float {
        if (templates.size < 2) return DEFAULT_THRESHOLD * multiplier
        val pairs = mutableListOf<Float>()
        for (i in templates.indices) {
            for (j in i + 1 until templates.size) {
                val d = distance(templates[i], templates[j])
                if (d < Float.MAX_VALUE / 2) pairs.add(d)
            }
        }
        if (pairs.isEmpty()) return DEFAULT_THRESHOLD * multiplier
        // poc3: median pair, not the loosest. The loosest-pair x1.8 default
        // matched ordinary speech and kept re-waking the fan.
        pairs.sort()
        val median = pairs[pairs.size / 2]
        return median * multiplier
    }

    /** How many enrolled templates the candidate is close to. */
    fun closeTemplateCount(candidate: Template, templates: List<Template>, limit: Float): Int =
        templates.count { distance(candidate, it) < limit }

    // Fallback only; real threshold comes from calibrateThreshold().
    const val DEFAULT_THRESHOLD = 2.2f

    // ---- internals -------------------------------------------------------

    private fun euclidean(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) {
            val diff = a[i] - b[i]
            sum += diff * diff
        }
        return sqrt(sum)
    }

    private fun trimSilence(pcm: FloatArray): FloatArray? {
        if (pcm.isEmpty()) return null
        val win = 160 // 10 ms
        val windows = pcm.size / win
        if (windows < 10) return null
        val energy = FloatArray(windows)
        var peak = 0f
        for (w in 0 until windows) {
            var sum = 0f
            for (i in 0 until win) {
                val s = pcm[w * win + i]
                sum += s * s
            }
            energy[w] = sqrt(sum / win)
            if (energy[w] > peak) peak = energy[w]
        }
        if (peak < 0.01f) return null // essentially silent
        val gate = peak * 0.08f
        var first = 0
        while (first < windows && energy[first] < gate) first++
        var last = windows - 1
        while (last > first && energy[last] < gate) last--
        val from = max(0, first * win - win * 2)
        val to = min(pcm.size, (last + 1) * win + win * 2)
        if (to - from < FRAME * 8) return null
        return pcm.copyOfRange(from, to)
    }

    private fun cmvn(frames: Array<FloatArray>) {
        val dim = frames[0].size
        for (d in 0 until dim) {
            var mean = 0f
            for (f in frames) mean += f[d]
            mean /= frames.size
            var variance = 0f
            for (f in frames) {
                val diff = f[d] - mean
                variance += diff * diff
            }
            val std = sqrt(variance / frames.size).coerceAtLeast(0.35f)
            for (f in frames) f[d] = (f[d] - mean) / std
        }
    }

    private fun mfccFrame(signal: FloatArray, offset: Int, melBank: Array<FloatArray>): FloatArray {
        val re = DoubleArray(FFT_SIZE)
        val im = DoubleArray(FFT_SIZE)
        for (i in 0 until FRAME) {
            val window = 0.54 - 0.46 * cos(2.0 * PI * i / (FRAME - 1))
            re[i] = signal[offset + i] * window
        }
        fft(re, im)
        val power = DoubleArray(FFT_SIZE / 2 + 1)
        for (k in power.indices) {
            power[k] = (re[k] * re[k] + im[k] * im[k]) / FFT_SIZE
        }
        val melEnergies = DoubleArray(MEL_FILTERS)
        for (f in 0 until MEL_FILTERS) {
            var sum = 0.0
            val filter = melBank[f]
            for (k in power.indices) {
                if (filter[k] != 0f) sum += power[k] * filter[k]
            }
            melEnergies[f] = ln(max(sum, 1e-10))
        }
        val mfcc = FloatArray(MFCC_COUNT)
        for (c in 1..MFCC_COUNT) {
            var sum = 0.0
            for (f in 0 until MEL_FILTERS) {
                sum += melEnergies[f] * cos(PI * c * (f + 0.5) / MEL_FILTERS)
            }
            mfcc[c - 1] = sum.toFloat()
        }
        return mfcc
    }

    private fun melFilterBank(): Array<FloatArray> {
        fun hzToMel(hz: Double): Double = 2595.0 * kotlin.math.log10(1.0 + hz / 700.0)
        fun melToHz(mel: Double): Double = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)
        val lowMel = hzToMel(80.0)
        val highMel = hzToMel(7600.0)
        val points = IntArray(MEL_FILTERS + 2)
        for (i in points.indices) {
            val hz = melToHz(lowMel + (highMel - lowMel) * i / (MEL_FILTERS + 1))
            points[i] = ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt()
                .coerceIn(0, FFT_SIZE / 2)
        }
        return Array(MEL_FILTERS) { f ->
            val filter = FloatArray(FFT_SIZE / 2 + 1)
            val left = points[f]
            val center = points[f + 1]
            val right = points[f + 2]
            for (k in left until center) {
                if (center > left) filter[k] = (k - left).toFloat() / (center - left)
            }
            for (k in center until right) {
                if (right > center) filter[k] = (right - k).toFloat() / (right - center)
            }
            filter
        }
    }

    /** Iterative radix-2 FFT, in place. */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var tmp = re[i]; re[i] = re[j]; re[j] = tmp
                tmp = im[i]; im[i] = im[j]; im[j] = tmp
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wRe = cos(angle)
            val wIm = sin(angle)
            var i = 0
            while (i < n) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * curRe - im[i + k + len / 2] * curIm
                    val vIm = re[i + k + len / 2] * curIm + im[i + k + len / 2] * curRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nextRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }
    }
}
