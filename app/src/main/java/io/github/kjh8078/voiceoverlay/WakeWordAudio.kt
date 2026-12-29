package io.github.kjh8078.voiceoverlay

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Experimental wake-word ("하이 말로") audio plumbing.
 *
 * Templates live only in the app-private files dir. Raw audio is never
 * stored or sent anywhere: segments exist in memory just long enough to
 * extract MFCC features, then are dropped.
 */
object WakeWordStore {
    private const val FILE_NAME = "wakeword_templates.bin"
    private const val MAGIC = 0x4D414C4F // "MALO"

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    fun load(context: Context): List<WakeWordEngine.Template> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            DataInputStream(f.inputStream().buffered()).use { input ->
                if (input.readInt() != MAGIC) return emptyList()
                val count = input.readInt().coerceIn(0, 8)
                val result = mutableListOf<WakeWordEngine.Template>()
                repeat(count) {
                    val frames = input.readInt()
                    val dim = input.readInt()
                    if (frames !in 1..400 || dim != WakeWordEngine.FEATURE_DIM) {
                        return emptyList()
                    }
                    val data = Array(frames) {
                        FloatArray(dim) { input.readFloat() }
                    }
                    result.add(WakeWordEngine.Template(data))
                }
                result
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, templates: List<WakeWordEngine.Template>): Boolean {
        return try {
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(templates.size)
                for (t in templates) {
                    out.writeInt(t.frameCount)
                    out.writeInt(WakeWordEngine.FEATURE_DIM)
                    for (row in t.frames) for (v in row) out.writeFloat(v)
                }
            }
            tmp.renameTo(file(context))
        } catch (_: Exception) {
            false
        }
    }

    fun delete(context: Context) {
        try { file(context).delete() } catch (_: Exception) { }
    }

    fun count(context: Context): Int = load(context).size
}

/**
 * Microphone segmenter: waits for speech energy, cuts one utterance
 * (0.3–2.4 s), hands the PCM to [onSegment], repeats (or stops after
 * one segment when [oneShot]). Adaptive noise floor; no audio is kept
 * beyond the current segment.
 *
 * Caller must hold RECORD_AUDIO. [start] returns false when the mic
 * cannot be opened (busy / permission), so the caller can back off
 * instead of fighting Bixby / a call / the speech recognizer.
 */
class WakeWordSegmenter(
    private val oneShot: Boolean,
    private val timeoutMs: Long = 0L,
    private val onSegment: (FloatArray) -> Unit,
    private val onTimeout: () -> Unit = {},
    private val onError: (String) -> Unit = {}
) {
    @Volatile private var running = false
    @Volatile private var recorderRef: AudioRecord? = null
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBuffer = AudioRecord.getMinBufferSize(
            WakeWordEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WakeWordEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, CHUNK * 2 * 8)
            )
        } catch (_: Exception) {
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            try { recorder.release() } catch (_: Exception) { }
            return false
        }
        recorderRef = recorder
        running = true
        thread = Thread({ loop(recorder) }, "wakeword-segmenter").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /**
     * poc5: stop AND release the mic before returning (bounded).
     * The old stop() only flipped a flag; the AudioRecord kept the mic
     * until the read loop noticed, so a SpeechRecognizer started right
     * after a wake detection (or a button tap while wake-waiting) raced
     * the still-open recorder and got ERROR_AUDIO / BUSY / silence --
     * "잘돼다가 음성인식이 잘 안 돼". recorder.stop() unblocks read();
     * join (max 500 ms, never self-join) waits for release in finally.
     */
    fun stop() {
        val wasRunning = running
        running = false
        if (!wasRunning) return
        try { recorderRef?.stop() } catch (_: Exception) { }
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(500L) } catch (_: Exception) { }
        }
    }

    private fun loop(recorder: AudioRecord) {
        val startedAt = System.currentTimeMillis()
        var noiseFloorDb = -60.0
        val preRoll = ArrayDeque<ShortArray>()
        var segment = mutableListOf<ShortArray>()
        var inSpeech = false
        var speechChunks = 0
        var hangoverChunks = 0
        var cooldownUntil = 0L
        try {
            recorder.startRecording()
            val buffer = ShortArray(CHUNK)
            while (running) {
                val read = recorder.read(buffer, 0, CHUNK)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION ||
                        read == AudioRecord.ERROR_BAD_VALUE
                    ) {
                        onError("마이크를 열 수 없어요.")
                        break
                    }
                    continue
                }
                if (!running) break
                val now = System.currentTimeMillis()
                if (oneShot && timeoutMs > 0 && now - startedAt > timeoutMs && !inSpeech) {
                    onTimeout()
                    break
                }
                val chunk = buffer.copyOf(read)
                val db = rmsDb(chunk)
                val triggerDb = maxOf(noiseFloorDb + TRIGGER_ABOVE_NOISE_DB, MIN_TRIGGER_DB)
                if (!inSpeech) {
                    // Track the room level only while quiet.
                    if (db < triggerDb) {
                        noiseFloorDb = noiseFloorDb * 0.98 + db * 0.02
                    }
                    preRoll.addLast(chunk)
                    while (preRoll.size > PRE_ROLL_CHUNKS) preRoll.removeFirst()
                    if (db >= triggerDb && now >= cooldownUntil) {
                        inSpeech = true
                        speechChunks = 1
                        hangoverChunks = 0
                        segment = mutableListOf()
                        segment.addAll(preRoll)
                        segment.add(chunk)
                        preRoll.clear()
                    }
                } else {
                    segment.add(chunk)
                    if (db >= triggerDb - HANGOVER_DROP_DB) {
                        speechChunks++
                        hangoverChunks = 0
                    } else {
                        hangoverChunks++
                    }
                    val totalChunks = segment.size
                    val ended = hangoverChunks >= HANGOVER_CHUNKS
                    val tooLong = totalChunks >= MAX_SEGMENT_CHUNKS
                    if (ended || tooLong) {
                        val pcm = toFloatPcm(segment)
                        segment = mutableListOf()
                        inSpeech = false
                        cooldownUntil = now + COOLDOWN_MS
                        if (speechChunks >= MIN_SPEECH_CHUNKS) {
                            // poc3: a stopped segmenter must not deliver.
                            // The old code could fire after stop(), so a
                            // stale segment re-opened the fan by itself.
                            if (running) onSegment(pcm)
                            if (oneShot) break
                        } else if (oneShot && timeoutMs > 0 && now - startedAt > timeoutMs) {
                            onTimeout()
                            break
                        }
                        speechChunks = 0
                        hangoverChunks = 0
                    }
                }
            }
        } catch (e: Exception) {
            if (running) onError("마이크 대기 중 오류가 났어요.")
        } finally {
            running = false
            if (recorderRef === recorder) recorderRef = null
            try { recorder.stop() } catch (_: Exception) { }
            try { recorder.release() } catch (_: Exception) { }
        }
    }

    private fun rmsDb(chunk: ShortArray): Double {
        var sum = 0.0
        for (s in chunk) {
            val v = s / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / chunk.size)
        return if (rms <= 1e-7) -90.0 else 20.0 * log10(rms)
    }

    private fun toFloatPcm(chunks: List<ShortArray>): FloatArray {
        val total = chunks.sumOf { it.size }
        val out = FloatArray(total)
        var pos = 0
        for (chunk in chunks) {
            for (s in chunk) out[pos++] = s / 32768f
        }
        return out
    }

    companion object {
        private const val CHUNK = 320              // 20 ms at 16 kHz
        private const val PRE_ROLL_CHUNKS = 10     // 200 ms
        private const val TRIGGER_ABOVE_NOISE_DB = 13.0
        private const val MIN_TRIGGER_DB = -44.0
        private const val HANGOVER_DROP_DB = 4.0
        private const val HANGOVER_CHUNKS = 18     // 360 ms of quiet ends it
        private const val MIN_SPEECH_CHUNKS = 15   // 300 ms
        private const val MAX_SEGMENT_CHUNKS = 120 // 2.4 s
        private const val COOLDOWN_MS = 1500L
    }
}
