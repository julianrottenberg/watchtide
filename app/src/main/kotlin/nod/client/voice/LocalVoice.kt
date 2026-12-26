package nod.client.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Random
import nod.client.logic.SpokenLanguage

/**
 * Supertonic 3 on the phone: four networks that turn letters into a length, a meaning, a picture of the
 * sound and at last the sound. One thread at a time, and never the main one.
 */
internal class LocalVoice(directory: File, threads: Int = THREADS) : Closeable {
    private val environment = OrtEnvironment.getEnvironment()
    private val sessions = ArrayList<OrtSession>()
    private val duration: OrtSession
    private val encoder: OrtSession
    private val vector: OrtSession
    private val vocoder: OrtSession
    private val letters: IntArray
    private val speakers: FloatBuffer

    init {
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
        try {
            fun session(name: String) = environment.createSession(File(directory, name).path, options).also { sessions += it }
            duration = session(VoicePack.DURATION)
            encoder = session(VoicePack.TEXT)
            vector = session(VoicePack.VECTOR)
            vocoder = session(VoicePack.VOCODER)
            letters = bytes(File(directory, VoicePack.LETTERS)).asIntBuffer().let { all -> IntArray(all.remaining()).also(all::get) }
            speakers = bytes(File(directory, VoicePack.SPEAKERS)).apply { position(HEADER) }.asFloatBuffer()
        } catch (error: Throwable) {
            close()
            throw error
        } finally {
            options.close()
        }
    }

    private fun bytes(file: File): ByteBuffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)

    /** A WAV file with [text], or null when it was [cancelled] on the way. */
    fun speak(text: String, language: SpokenLanguage, speaker: Int, cancelled: () -> Boolean = { false }): ByteArray? {
        val numbers = SpeakableText.numbers(text, language, letters)
        // Only signs, such as a line of dashes: a short silence.
        if (numbers.isEmpty()) return Wave.of(FloatArray(0), RATE, PAUSE)
        val one = speaker.coerceIn(0, SPEAKERS - 1)
        val open = ArrayList<AutoCloseable>()
        fun <T : AutoCloseable> T.kept(): T = also { open += it }
        fun floats(values: FloatBuffer, vararg shape: Long) = OnnxTensor.createTensor(environment, values, shape).kept()
        fun run(session: OrtSession, vararg inputs: Pair<String, OnnxTensor>): OnnxTensor = session.run(mapOf(*inputs)).kept().get(0) as OnnxTensor
        try {
            val count = numbers.size.toLong()
            val ids = OnnxTensor.createTensor(environment, LongBuffer.wrap(numbers), longArrayOf(1, count)).kept()
            val textMask = floats(ones(numbers.size), 1, 1, count)
            val sound = floats(style(one * SOUND_SIZE, SOUND_SIZE), 1, 50, 256)
            val rhythm = floats(style(SPEAKERS * SOUND_SIZE + one * RHYTHM_SIZE, RHYTHM_SIZE), 1, 8, 16)

            val seconds = run(duration, "text_ids" to ids, "style_dp" to rhythm, "text_mask" to textMask).floatBuffer.get(0)
            // A length that makes no sense would only fill the memory.
            val samples = (seconds.takeIf { it.isFinite() } ?: 0f).coerceIn(SHORTEST, LONGEST).times(RATE).toInt()
            if (cancelled()) return null
            val meaning = run(encoder, "text_ids" to ids, "style_ttl" to sound, "text_mask" to textMask)

            val length = (samples + CHUNK - 1) / CHUNK
            val random = Random()
            var picture = FloatBuffer.wrap(FloatArray(CHANNELS * length) { random.nextGaussian().toFloat() })
            val mask = floats(ones(length), 1, 1, length.toLong())
            val steps = floats(FloatBuffer.wrap(floatArrayOf(STEPS.toFloat())), 1)
            for (step in 0 until STEPS) {
                if (cancelled()) return null
                picture = run(
                    vector,
                    "noisy_latent" to floats(picture, 1, CHANNELS.toLong(), length.toLong()),
                    "text_emb" to meaning,
                    "style_ttl" to sound,
                    "latent_mask" to mask,
                    "text_mask" to textMask,
                    "current_step" to floats(FloatBuffer.wrap(floatArrayOf(step.toFloat())), 1),
                    "total_step" to steps,
                ).floatBuffer
            }
            if (cancelled()) return null
            val wave = run(vocoder, "latent" to floats(picture, 1, CHANNELS.toLong(), length.toLong())).floatBuffer
            return Wave.of(FloatArray(minOf(samples, wave.remaining())).also(wave::get), RATE, PAUSE)
        } finally {
            open.asReversed().forEach { it.close() }
        }
    }

    private fun ones(count: Int): FloatBuffer = FloatBuffer.wrap(FloatArray(count) { 1f })

    private fun style(from: Int, count: Int): FloatBuffer =
        FloatBuffer.wrap(FloatArray(count).also { values -> speakers.duplicate().apply { position(from) }.get(values) })

    override fun close() {
        sessions.forEach { runCatching { it.close() } }
        sessions.clear()
    }

    companion object {
        const val SPEAKERS = 10

        /** The first five are women, the others men. */
        const val WOMEN = 5
        const val RATE = 44_100

        /** With fewer it swallowed German words in tests, with more it only takes longer. */
        private const val STEPS = 8
        private const val THREADS = 4
        private const val CHUNK = 512 * 6
        private const val CHANNELS = 24 * 6
        private const val SOUND_SIZE = 50 * 256
        private const val RHYTHM_SIZE = 8 * 16

        /** Six whole numbers of eight bytes that name the sizes above. */
        private const val HEADER = 48
        private const val SHORTEST = 0.2f
        private const val LONGEST = 60f
        private const val PAUSE = 0.2f
    }
}

internal object Wave {
    private const val HEAD = 44

    /** 16 bit, one channel, with [pause] seconds of silence at the end. */
    fun of(sound: FloatArray, rate: Int, pause: Float): ByteArray {
        val data = (sound.size + (pause * rate).toInt()) * 2
        val out = ByteBuffer.allocate(HEAD + data).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(HEAD - 8 + data).put("WAVEfmt ".toByteArray())
        out.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        out.put("data".toByteArray()).putInt(data)
        for (value in sound) out.putShort((value.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        return out.array()
    }
}
