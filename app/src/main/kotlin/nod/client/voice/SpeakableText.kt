package nod.client.voice

import java.text.Normalizer
import nod.client.logic.SpokenLanguage

/** Turns words into the numbers the voice was trained on. The rules follow Supertonic's own example code (MIT). */
internal object SpeakableText {
    /** [letters] has a number for each character up to U+FFFF, or -1 for one the voice does not know. */
    fun numbers(text: String, language: SpokenLanguage, letters: IntArray): LongArray {
        val clean = clean(text, letters)
        if (clean.none { it.isLetterOrDigit() }) return LongArray(0)
        return "<${language.tag}>$clean</${language.tag}>".map { letters[it.code].toLong() }.filter { it >= 0 }.toLongArray()
    }

    internal fun clean(text: String, letters: IntArray): String {
        val plain = buildString {
            for (letter in Normalizer.normalize(text, Normalizer.Form.NFKD)) {
                when {
                    letter == '@' -> append(" at ")
                    // The language is told in brackets, so the text must not bring any.
                    letter in "_[]|/#→←<>\\" || letter.isWhitespace() -> append(' ')
                    letter in "–‑—" -> append('-')
                    letter in "\u201C\u201D\u201E\u00AB\u00BB" -> append('"')
                    letter in "\u2018\u2019\u201A´`" -> append('\'')
                    letters.getOrElse(letter.code) { -1 } >= 0 -> append(letter)
                }
            }
        }
        val spaced = plain.replace(manySpaces, " ").replace(spaceBefore, "$1").replace(manyQuotes, "$1").trim()
        return if (spaced.isEmpty() || spaced.last() in ".!?;:,'\")}…") spaced else "$spaced."
    }

    private val manySpaces = Regex(" +")
    private val spaceBefore = Regex(" ([,.!?;:'])")
    private val manyQuotes = Regex("([\"'])\\1+")
}
