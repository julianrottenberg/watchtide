package nod.client.net

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import nod.client.voice.PackFile

/** Thrown when what came is not what the app expects. Asking again would bring the same. */
class PackException : IOException("not the expected file")

/**
 * Fetches a large public file whose content is known beforehand, over the phone's normal network: https
 * only, no cookie, no word about the phone, and redirects only within the host's own names. What came
 * is on disk as ".part" until its checksum is right, and goes on from there after a break.
 */
class PackDownload(
    private val host: String,
    private val open: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
) {
    fun fetch(url: String, file: PackFile, directory: File, stopped: () -> Boolean, onBytes: (Long) -> Unit) {
        val target = File(directory, file.name)
        if (target.length() == file.size) return onBytes(file.size)
        directory.mkdirs()
        val part = File(directory, file.name + ".part")
        if (part.length() > file.size) part.delete()
        if (part.length() < file.size) load(url, part, file.size, stopped, onBytes)
        if (part.length() != file.size) throw IOException("the connection ended early")
        if (checksum(part) != file.sha256) {
            part.delete()
            throw PackException()
        }
        target.delete()
        if (!part.renameTo(target)) throw IOException("cannot keep the file")
    }

    private fun load(url: String, part: File, size: Long, stopped: () -> Boolean, onBytes: (Long) -> Unit) {
        val connection = connect(url, part.length())
        try {
            val status = connection.responseCode
            val from = part.length()
            val goesOn = status == HttpURLConnection.HTTP_PARTIAL &&
                connection.getHeaderField("Content-Range").orEmpty().startsWith("bytes $from-")
            if (!goesOn && status != HttpURLConnection.HTTP_OK) throw IOException("status $status")
            var done = if (goesOn) from else 0L
            FileOutputStream(part, goesOn).use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (stopped()) throw IOException("stopped")
                        val count = input.read(buffer)
                        if (count == -1) break
                        done += count
                        if (done > size) {
                            out.close()
                            part.delete()
                            throw PackException()
                        }
                        out.write(buffer, 0, count)
                        onBytes(done)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun connect(url: String, from: Long): HttpURLConnection {
        var next = url
        repeat(MOST_HOPS) {
            if (!allowed(next)) throw PackException()
            val connection = open(next)
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = CONNECT_MS
            connection.readTimeout = READ_MS
            connection.setRequestProperty("User-Agent", "voice-download")
            // Otherwise the platform unpacks on the way and the lengths no longer fit.
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (from > 0) connection.setRequestProperty("Range", "bytes=$from-")
            if (connection.responseCode !in 300..399) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            next = runCatching { URI(next).resolve(location).toString() }.getOrNull() ?: throw PackException()
        }
        throw PackException()
    }

    /** The files themselves lie on a second name of the same company. */
    private fun allowed(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val name = uri.host?.lowercase() ?: return false
        return uri.scheme == "https" && uri.rawUserInfo == null && (uri.port == -1 || uri.port == 443) &&
            (name == host || name.endsWith(".$host") || name.endsWith(STORAGE))
    }

    private fun checksum(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    }

    private companion object {
        const val MOST_HOPS = 4
        const val CONNECT_MS = 15_000
        const val READ_MS = 30_000
        const val STORAGE = ".hf.co"
    }
}
