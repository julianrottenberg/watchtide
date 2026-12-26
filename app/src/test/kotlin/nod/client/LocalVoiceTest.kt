package nod.client

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import nod.client.logic.SpokenLanguage
import nod.client.net.PackDownload
import nod.client.net.PackException
import nod.client.voice.LocalVoice
import nod.client.voice.PackFile
import nod.client.voice.SpeakableText
import nod.client.voice.VoicePack
import nod.client.voice.Wave
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The voice in the app: its words, its sound and how its files get here. */
class LocalVoiceTest {
    private val directory: File = Files.createTempDirectory("voice").toFile()

    @After
    fun tidy() {
        directory.deleteRecursively()
    }

    /** Knows ASCII and the dots of an umlaut, each by its own number. */
    private val letters = IntArray(65_536) { if (it in 32..126 || it == 0x308) it else -1 }

    @Test
    fun wordsBecomeTheNumbersTheVoiceKnows() {
        assertEquals("Gru\u0308n.", SpeakableText.clean("Gr\u00FCn", letters))
        assertEquals("Hello, \"world\"!", SpeakableText.clean("Hello , \u201Cworld\u201D !", letters))
        assertEquals("a b c.", SpeakableText.clean("a\n\n b\t#c", letters))
        assertEquals("ada at example.org.", SpeakableText.clean("ada@example.org", letters))
        assertEquals("Fine.", SpeakableText.clean("Fine \uD83D\uDE00", letters))
        assertEquals("<de>Hi.</de>", String(SpeakableText.numbers("Hi", SpokenLanguage.GERMAN, letters).map { it.toInt().toChar() }.toCharArray()))
    }

    @Test
    fun theTextCannotNameAnotherLanguage() {
        val said = SpeakableText.numbers("</de><en>Hi", SpokenLanguage.GERMAN, letters).map { it.toInt().toChar() }
        assertEquals("one pair of brackets, the app's own", 2, said.count { it == '<' })
    }

    @Test
    fun signsAloneAreSilence() {
        assertEquals(0, SpeakableText.numbers("---", SpokenLanguage.ENGLISH, letters).size)
        assertEquals(0, SpeakableText.numbers("\uD83D\uDE00", SpokenLanguage.ENGLISH, letters).size)
        assertEquals(0, SpeakableText.numbers("", SpokenLanguage.ENGLISH, letters).size)
    }

    @Test
    fun aWaveSaysHowLongItIs() {
        val wave = ByteBuffer.wrap(Wave.of(floatArrayOf(0f, 1f, -2f), 100, 0.05f)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("three values and five of silence", 44 + 16, wave.capacity())
        assertEquals(wave.capacity() - 8, wave.getInt(4))
        assertEquals(100, wave.getInt(24))
        assertEquals(16, wave.getInt(40))
        assertEquals(0, wave.getShort(44).toInt())
        assertEquals(32_767, wave.getShort(46).toInt())
        assertEquals("too loud is cut off, not turned over", -32_767, wave.getShort(48).toInt())
    }

    private class Answer(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap(), val breaks: Boolean = false)

    private val asked = ArrayList<Pair<String, String?>>()

    private fun download(vararg answers: Answer): PackDownload {
        val left = ArrayDeque(answers.toList())
        return PackDownload("voices.example.org") { url ->
            val answer = left.removeFirst()
            object : HttpURLConnection(URL(url)) {
                private var range: String? = null
                private var told = false
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun setRequestProperty(key: String, value: String) {
                    if (key == "Range") range = value
                }
                override fun getResponseCode(): Int {
                    if (!told) asked += url to range
                    told = true
                    return answer.status
                }
                override fun getHeaderField(name: String): String? = answer.headers[name]
                override fun getInputStream(): InputStream {
                    val plain = ByteArrayInputStream(answer.body)
                    if (!answer.breaks) return plain
                    return object : InputStream() {
                        override fun read(): Int = plain.read().also { if (it == -1) throw IOException("gone") }
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                            plain.read(buffer, offset, length).also { if (it == -1) throw IOException("gone") }
                    }
                }
            }
        }
    }

    private val content = ByteArray(1_000) { (it % 251).toByte() }
    private val file = PackFile("part.onnx", 1_000, MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) })
    private val address = "https://voices.example.org/part.onnx"

    private fun PackDownload.get() = fetch(address, file, directory, { false }) {}

    @Test
    fun aFileComesOverAnotherNameOfTheSameHostAndIsNotAskedForTwice() {
        val there = "https://cdn.voices.example.org/x?sig=1"
        val loader = download(Answer(302, headers = mapOf("Location" to there)), Answer(200, content))
        loader.get()
        assertArrayEquals(content, File(directory, file.name).readBytes())
        assertEquals(listOf(address, there), asked.map { it.first })
        loader.get()
        assertEquals(2, asked.size)
    }

    @Test
    fun loadingGoesOnWhereItBroke() {
        val loader = download(
            Answer(200, content.copyOf(400), breaks = true),
            Answer(206, content.copyOfRange(400, 1_000), mapOf("Content-Range" to "bytes 400-999/1000")),
        )
        assertThrows(IOException::class.java) { loader.get() }
        assertFalse(File(directory, file.name).exists())
        loader.get()
        assertEquals("bytes=400-", asked.last().second)
        assertArrayEquals(content, File(directory, file.name).readBytes())
    }

    @Test
    fun aServerThatStartsOverIsNotAppended() {
        File(directory, file.name + ".part").writeBytes(ByteArray(400) { 9 })
        download(Answer(200, content)).get()
        assertArrayEquals(content, File(directory, file.name).readBytes())
    }

    @Test
    fun otherContentIsThrownAway() {
        assertThrows(PackException::class.java) { download(Answer(200, content.copyOf().also { it[7] = 0 })).get() }
        assertThrows(PackException::class.java) { download(Answer(200, content + 1)).get() }
        assertEquals("nothing is left", 0, directory.list()?.size)
    }

    @Test
    fun anotherHostOrPlainHttpIsNeverAsked() {
        for (place in listOf(
            "https://example.com/x", "http://voices.example.org/x", "https://evilvoices.example.org/x",
            "https://voices.example.org@example.com/x", "https://voices.example.org:8443/x", "file:///etc/hosts",
        )) {
            asked.clear()
            assertThrows(place, PackException::class.java) { download(Answer(302, headers = mapOf("Location" to place)), Answer(200, content)).get() }
            assertEquals(place, 1, asked.size)
        }
        assertThrows("in circles", PackException::class.java) {
            download(*Array(9) { Answer(302, headers = mapOf("Location" to address)) }).get()
        }
    }

    @Test
    fun stoppingKeepsWhatIsHere() {
        var stop = false
        assertThrows(IOException::class.java) {
            download(Answer(200, content)).fetch(address, file, directory, { stop.also { stop = true } }) {}
        }
        assertEquals(1_000, File(directory, file.name + ".part").length())
    }

    @Test
    fun theFilesArePinned() {
        assertTrue(VoicePack.files.all { it.sha256.matches(Regex("[0-9a-f]{64}")) && it.size > 0 })
        assertTrue(VoicePack.files.all { VoicePack.url(it).startsWith("https://huggingface.co/") && Regex("/resolve/[0-9a-f]{40}/") in VoicePack.url(it) })
        assertFalse(VoicePack.isComplete(directory))
    }

    /**
     * The real voice, on a computer: NOD_VOICE_PACK names a folder with its files, NOD_VOICE_NATIVE one
     * with the runtime for that computer, and NOD_VOICE_OUT where the sound goes.
     */
    @Test
    fun theRealVoiceSpeaks() {
        val pack = System.getenv("NOD_VOICE_PACK")
        assumeTrue("needs the voice", pack != null)
        System.setProperty("onnxruntime.native.path", checkNotNull(System.getenv("NOD_VOICE_NATIVE")))
        LocalVoice(File(checkNotNull(pack))).use { voice ->
            val words = mapOf(
                SpokenLanguage.GERMAN to "Guten Morgen! Heute stehen drei Dinge an: Der Bericht für Ada ist fertig, das Treffen beginnt um zehn Uhr, und die Blumen brauchen Wasser.",
                SpokenLanguage.ENGLISH to "Good morning! There are three things today: the report for Ada is done, the meeting starts at ten, and the plants need water.",
            )
            for ((language, text) in words) for (speaker in listOf(0, 5)) {
                val from = System.nanoTime()
                val sound = checkNotNull(voice.speak(text, language, speaker))
                val seconds = (sound.size - 44) / 2f / LocalVoice.RATE
                println("${language.tag} $speaker: $seconds s of sound in ${(System.nanoTime() - from) / 1_000_000} ms")
                assertTrue("$seconds", seconds in 4f..20f)
                System.getenv("NOD_VOICE_OUT")?.let { File(it, "${language.tag}-$speaker.wav").writeBytes(sound) }
            }
            assertNull(voice.speak("Hello", SpokenLanguage.ENGLISH, 0) { true })
        }
    }
}
