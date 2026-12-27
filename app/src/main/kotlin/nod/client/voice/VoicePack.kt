package nod.client.voice

import android.content.Context
import java.io.File

/** One file of the voice, pinned to its exact content. */
class PackFile(val name: String, val size: Long, val sha256: String)

/**
 * The voice that lives on the phone: Supertonic 3, ten speakers and 31 languages, made smaller by the
 * sherpa-onnx project. The files are data for the runtime in the APK, and nothing else than these very
 * bytes is ever used (SUP-1).
 */
object VoicePack {
    const val HOST = "huggingface.co"
    private const val PLACE = "csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
    private const val VERSION = "cca5a0e6c96e1d2c720986bf7e75fcc81dee3ae4"
    private const val BASE = "https://$HOST/$PLACE/resolve/$VERSION/"

    // What the owner is told about it.
    const val NAME = "Supertonic 3"
    const val MAKER = "Supertone"
    const val MAKER_PAGE = "https://$HOST/Supertone/supertonic-3"
    const val LICENCE = "OpenRAIL-M"

    /** The very files the app loads, for everyone to look at. */
    const val FILES_PAGE = "https://$HOST/$PLACE/tree/$VERSION"

    const val DURATION = "duration_predictor.int8.onnx"
    const val TEXT = "text_encoder.int8.onnx"
    const val VECTOR = "vector_estimator.int8.onnx"
    const val VOCODER = "vocoder.int8.onnx"
    const val LETTERS = "unicode_indexer.bin"
    const val SPEAKERS = "voice.bin"

    val files = listOf(
        PackFile(DURATION, 3_700_147, "c3eb91414d5ff8a7a239b7fe9e34e7e2bf8a8140d8375ffb14718b1c639325db"),
        PackFile(TEXT, 36_416_150, "c7befd5ea8c3119769e8a6c1486c4edc6a3bc8365c67621c881bbb774b9902ff"),
        PackFile(VECTOR, 78_400_833, "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd"),
        PackFile(VOCODER, 25_991_073, "e923d60f53f95eb1ce235f1dc33ec56d9c057823c96fa6f8acf98f32b0da6152"),
        PackFile(LETTERS, 262_144, "8402ca48e5189a8950138580b0fff64db6f072f24ac07cd54ba8b2fbb9883b30"),
        PackFile(SPEAKERS, 517_168, "67d5209b0ee8ce6c74105ffbe12fe6a7628aea3b4ba2fcb308a4a67938a93ce8"),
    )

    val size: Long = files.sumOf { it.size }

    fun url(file: PackFile): String = BASE + file.name

    fun directory(context: Context): File = File(context.noBackupFilesDir, "voice-pack/supertonic-3")

    /** A file gets its name only after its content was checked, so name and size are enough here. */
    fun has(directory: File, file: PackFile): Boolean = File(directory, file.name).length() == file.size

    fun isComplete(directory: File): Boolean = files.all { has(directory, it) }
}
