package nod.client.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nod.client.R
import nod.client.data.AppSettings
import nod.client.logic.FishVoices
import nod.client.logic.SpeechAccount
import nod.client.logic.SpeechApi
import nod.client.logic.SpeechException
import nod.client.logic.SpeechModel
import nod.client.logic.SpeechProblem
import nod.client.logic.SpeechProvider
import nod.client.logic.SpeechReply
import nod.client.logic.SpeechRequest
import nod.client.logic.SpeechVoice
import nod.client.logic.SpokenLanguage
import nod.client.net.SpeechCall
import nod.client.net.SpeechClient

/** The models and voices of the speech service being set up. They are asked for on a tap and kept in memory only. */
internal class OnlineVoice(private val nod: NodController) {
    /** For tests: what answers instead of the internet. */
    internal var client = SpeechClient()

    var models by mutableStateOf<List<SpeechModel>>(emptyList())
        private set
    var voices by mutableStateOf<List<SpeechVoice>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set

    /** What [models] and [voices] belong to. */
    private var modelsOf: SpeechProvider? = null
    private var voicesOf: String? = null
    private var job: Job? = null
    private var call: SpeechCall? = null

    private val language: SpokenLanguage
        get() = if (nod.speaksGerman) SpokenLanguage.GERMAN else SpokenLanguage.ENGLISH

    fun choose(provider: SpeechProvider) {
        nod.stopReading()
        forget()
        nod.setHome { settings ->
            val stored = settings.aloudAccounts[provider] ?: SpeechAccount()
            val usual = SpeechApi.usual(provider, language)
            val ready = if (stored.model.isEmpty() && usual != null) usual.copy(key = stored.key) else SpeechApi.steady(provider, stored, language)
            settings.copy(aloudProvider = provider, aloudAccounts = settings.aloudAccounts + (provider to ready))
        }
    }

    /** What was set up before the app knew the voices of every model gets a voice that stays the same. */
    fun repaired(settings: AppSettings): AppSettings =
        settings.copy(aloudAccounts = settings.aloudAccounts.mapValues { (provider, account) -> SpeechApi.steady(provider, account, language) })

    private fun change(edit: (SpeechAccount) -> SpeechAccount) {
        nod.stopReading()
        nod.setHome { it.copy(aloudAccounts = it.aloudAccounts + (it.aloudProvider to SpeechApi.steady(it.aloudProvider, edit(it.aloudAccount), language))) }
    }

    /** False when it cannot be a key. An empty one takes the stored key away. */
    fun setKey(raw: String): Boolean {
        val key = if (raw.isBlank()) "" else SpeechApi.key(raw) ?: return false
        forget()
        change { it.copy(key = key) }
        val settings = nod.settings ?: return true
        if (key.isNotEmpty() && settings.aloudProvider.listsVoicesWithKey && settings.aloudAccount.voice.isEmpty()) {
            loadVoices { found -> found.firstOrNull()?.let(::setVoice) }
        }
        return true
    }

    /** False when it is no https address. The key stays with the server it was typed for. */
    fun setAddress(raw: String): Boolean {
        val address = SpeechApi.address(raw) ?: return false
        if (address != nod.settings?.aloudAccount?.address) forget()
        change { if (it.address == address) it else it.copy(address = address, key = "") }
        return true
    }

    fun setModel(model: SpeechModel) = change { account ->
        val own = nod.settings?.aloudProvider == SpeechProvider.OWN
        val stays = when {
            own || (model.voices.isEmpty() && !model.freeVoice) -> true
            FishVoices.madeBy(model.id) -> FishVoices.madeBy(account.model)
            else -> model.voices.any { it.id == account.voice }
        }
        val voice = if (stays) SpeechVoice(account.voice, account.voiceName) else SpeechApi.sorted(model.voices, language).firstOrNull()
        account.copy(
            model = model.id,
            voice = voice?.id.orEmpty(),
            voiceName = voice?.name.orEmpty(),
            format = model.format,
            maxText = model.maxText,
        )
    }

    fun typeModel(name: String) = change { it.copy(model = name.trim()) }

    fun setVoice(voice: SpeechVoice) = change { it.copy(voice = voice.id, voiceName = voice.name) }

    fun typeVoice(name: String) = change { it.copy(voice = name.trim(), voiceName = "") }

    /** The chosen model as the service describes it, once its list was read. */
    fun chosenModel(): SpeechModel? = models.firstOrNull { it.id == nod.settings?.aloudAccount?.model }

    /** [orElse] when the owner's server has no list. */
    fun loadModels(orElse: (() -> Unit)? = null, then: () -> Unit = {}) {
        val settings = nod.settings ?: return
        val provider = settings.aloudProvider
        val known = SpeechApi.knownModels(provider)
        if (known.isNotEmpty()) {
            modelsOf = provider
            models = known
            return then()
        }
        if (modelsOf == provider && models.isNotEmpty()) return then()
        val request = SpeechApi.modelsRequest(provider, settings.aloudAccount) ?: return (orElse ?: ::needKey)()
        val own = language
        ask(
            provider,
            request,
            { reply -> SpeechApi.ordered(SpeechApi.models(provider, reply), own) },
            orElse,
        ) {
            modelsOf = provider
            models = it
            then()
        }
    }

    /** The voices of the chosen model or, where they belong to the account, of the service. */
    fun loadVoices(orElse: (() -> Unit)? = null, then: (List<SpeechVoice>) -> Unit) {
        val settings = nod.settings ?: return
        val provider = settings.aloudProvider
        val own = language
        val request = SpeechApi.voicesRequest(provider, settings.aloudAccount, own)
        if (request == null) {
            if (provider.listsVoicesWithKey) return needKey()
            if (provider == SpeechProvider.OWN) return (orElse ?: ::needKey)()
            return loadModels {
                voicesOf = null
                voices = SpeechApi.sorted(chosenModel()?.voices.orEmpty(), language)
                then(voices)
            }
        }
        if (voicesOf == request.url && voices.isNotEmpty()) return then(voices)
        ask(provider, request, { SpeechApi.sorted(SpeechApi.voices(provider, it, own), own) }, orElse) {
            voicesOf = request.url
            voices = it
            then(voices)
        }
    }

    private fun needKey() {
        nod.notice = nod.text(R.string.online_key_first)
    }

    private fun <T> ask(
        provider: SpeechProvider,
        request: SpeechRequest,
        read: (SpeechReply) -> List<T>,
        orElse: (() -> Unit)?,
        use: (List<T>) -> Unit,
    ) {
        if (loading) return
        loading = true
        val asked = SpeechCall()
        call = asked
        job = nod.viewModelScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { read(client.send(request, asked, LIST_BYTES)) }
                }
                if (nod.settings?.aloudProvider != provider) return@launch
                loading = false
                outcome.fold(
                    onSuccess = use,
                    onFailure = { error ->
                        if (orElse != null) return@launch orElse()
                        val problem = (error as? SpeechException)?.problem ?: SpeechProblem.SOUND
                        nod.notice = nod.text(if (problem == SpeechProblem.SOUND) R.string.online_list_failed else OnlineSource.noticeOf(problem))
                    },
                )
            } finally {
                if (job === coroutineContext[Job]) loading = false
            }
        }
    }

    /** Another service, key or owner. */
    fun forget() {
        job?.cancel()
        job = null
        call?.let { gone ->
            gone.giveUp()
            // Closing a connection writes to it, which Android forbids on the main thread.
            if (loading) thread(name = "speech") { gone.cancel() }
        }
        call = null
        loading = false
        modelsOf = null
        voicesOf = null
        models = emptyList()
        voices = emptyList()
    }

    private companion object {
        const val LIST_BYTES = 8 * 1024 * 1024
    }
}
