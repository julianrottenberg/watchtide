package nod.client.logic

/** One area of a sign: its colour as ARGB and its outline as SVG path data. */
data class SignPath(val color: Int, val outline: String)

/** A drawn sign. [box] is the part of the plane it covers: left, top, width, height. */
data class DrawnSign(val box: List<Float>, val paths: List<SignPath>) {
    /** A single pale colour is hard to see on white, so it becomes the ground and the sign turns dark. */
    val pale: Int? = paths.singleOrNull()?.color?.takeIf { brightness(it) > PALE }

    private fun brightness(color: Int): Double =
        (0.299 * (color shr 16 and 0xff) + 0.587 * (color shr 8 and 0xff) + 0.114 * (color and 0xff)) / 255

    private companion object {
        const val PALE = 0.72
    }
}

/** The signs of well-known apps that come with this app, made by tools/app_signs.py. */
class AppSigns(text: String) {
    private val lines = text.lineSequence().filter { it.isNotBlank() }.associate { it.substringBefore('\t') to it.substringAfter('\t') }

    val names: Set<String> get() = lines.keys

    /**
     * By the app's exact short name in Nod's catalog. An app reached another way, `name_mcp`, has the same sign.
     * Any other name is another app, however much it looks like a known one.
     */
    fun of(slug: String): DrawnSign? {
        val (box, paths) = lines[slug.removeSuffix("_mcp")]?.split('\t') ?: return null
        return DrawnSign(
            box = box.split(' ').map { it.toFloat() },
            paths = paths.split('|').map { SignPath(it.substringBefore(' ').toLong(16).toInt(), it.substringAfter(' ')) },
        )
    }
}
