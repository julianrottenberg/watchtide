package nod.client.logic

import org.json.JSONArray
import org.json.JSONObject

/**
 * The voices of Fish Audio's models. OpenRouter does not list them, and without one the model makes up a
 * new voice for every part of an answer. OpenRouter hands the name on, so the app asks Fish Audio for the
 * public ones, without a key, and always sends one along.
 */
object FishVoices {
    const val MAKER = "Fish Audio"

    /** What OpenRouter reads with when the owner chose nothing. */
    const val MODEL = "fish-audio/s3-pro:free"

    private const val HOST = "api.fish.audio"
    private const val NAME_LENGTH = 80
    private val idPattern = Regex("^[0-9a-f]{32}$")

    fun madeBy(model: String): Boolean = model.startsWith("fish-audio/")

    fun usual(language: SpokenLanguage): SpeechVoice =
        if (language == SpokenLanguage.GERMAN) {
            SpeechVoice("90042f762dbf49baa2e7776d011eee6b", "Vorlesen Stimlagen")
        } else {
            SpeechVoice("536d3a5e000945adb7038665781a4aca", "Ethan")
        }

    fun request(language: SpokenLanguage): SpeechRequest =
        SpeechRequest("https://$HOST/model?page_size=100&language=${language.tag}&sort_by=score&tag=narration")

    /** Everybody can upload there. What is tagged as a figure, a joke or a famous person is left out. */
    fun read(json: JSONObject, language: SpokenLanguage): List<SpeechVoice> {
        val items = json.optJSONArray("items") ?: JSONArray()
        return List(items.length()) { items.optJSONObject(it) }.filterNotNull().mapNotNull { item ->
            val id = item.optString("_id").takeIf { idPattern.matches(it) } ?: return@mapNotNull null
            val name = item.optString("title").trim().take(NAME_LENGTH).ifEmpty { return@mapNotNull null }
            val tags = item.optJSONArray("tags").let { all -> List(all?.length() ?: 0) { all?.optString(it).orEmpty().lowercase() } }
            if (tags.any { it in unwanted }) return@mapNotNull null
            val line = tags.mapNotNull { tag -> words[tag]?.let { if (language == SpokenLanguage.GERMAN) it else tag } }.take(4)
            SpeechVoice(id, name, line.joinToString(", "))
        }.distinctBy { it.id }
    }

    private val unwanted = setOf("character-voice", "character", "entertainment", "social-media", "meme", "gaming", "celebrity", "politician", "angry", "parody")

    private val words = mapOf(
        "female" to "weiblich", "male" to "männlich", "young" to "jung", "middle-aged" to "mittleres Alter", "old" to "älter",
        "calm" to "ruhig", "deep" to "tief", "soft" to "sanft", "warm" to "warm", "clear" to "klar", "serious" to "ernst",
        "smooth" to "weich", "energetic" to "lebhaft", "slow" to "langsam", "measured" to "bedächtig", "friendly" to "freundlich",
        "professional" to "sachlich", "gentle" to "sanft", "confident" to "sicher", "relaxed" to "entspannt",
    )
}
