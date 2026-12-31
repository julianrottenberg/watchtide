package nod.client.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import nod.client.R
import nod.client.data.AppSettings
import nod.client.data.ChatArchive
import nod.client.data.DraftStore
import nod.client.data.OutboxStore
import nod.client.data.OutgoingFiles
import nod.client.data.ReadingPlaces
import nod.client.data.ReadingSource
import nod.client.data.ReadingSpeed
import nod.client.data.SettingsStore
import nod.client.data.ShareStaging
import nod.client.data.StartPage
import nod.client.data.StoredChats
import nod.client.data.VoiceFile
import nod.client.data.validHostname
import nod.client.logic.AppLogic
import nod.client.logic.AppSigns
import nod.client.logic.ConnectionLogic
import nod.client.logic.ConnectionState
import nod.client.logic.LiveState
import nod.client.logic.OutgoingMessage
import nod.client.logic.OwnPage
import nod.client.logic.OwnPageLink
import nod.client.logic.OwnPages
import nod.client.logic.PendingShare
import nod.client.logic.QuickReplyLogic
import nod.client.logic.SecondLook
import nod.client.logic.SharedItems
import nod.client.logic.ShortcutRequest
import nod.client.logic.SpokenLanguage
import nod.client.logic.SpokenText
import nod.client.logic.StagedFile
import nod.client.logic.TaskTap
import nod.client.logic.UploadedAttachment
import nod.client.logic.mergeLatestPage
import nod.client.markdown.artifactTarget
import nod.client.model.Activity
import nod.client.model.AppState
import nod.client.model.Artifact
import nod.client.model.ChatMessage
import nod.client.model.MessagePage
import nod.client.model.ModelParser
import nod.client.model.ServerInfo
import nod.client.net.ApiException
import nod.client.net.NetCall
import nod.client.net.NodApiClient
import nod.client.net.PhoneKey
import nod.client.net.TlsProxyTransport
import nod.client.net.Tunnels
import nod.client.notify.ReadingService
import nod.client.notify.Reads
import nod.client.notify.Snoozes
import nod.client.ts.TailscaleManager
import nod.client.ts.TailscaleNode
import nod.client.ts.TailscaleStart
import nod.client.widget.NodWidget
import org.json.JSONArray
import org.json.JSONObject

/** [error] says why there is nothing to show. */
data class ChatPage(val messages: List<ChatMessage>, val hasMore: Boolean, val error: String? = null)

private data class InitialData(
    val settings: AppSettings,
    val outbox: List<OutgoingMessage>,
    val stored: StoredChats?,
)

/** Messages that waited, and what happened since. */
data class StillSend(val messages: List<OutgoingMessage>, val look: SecondLook)

data class ReplyTarget(val messageId: String, val quote: String)

enum class UploadState { UPLOADING, READY, FAILED }

/** A file in the composer that has not been sent yet. */
data class PendingUpload(
    val localId: String,
    val chatKey: String,
    val name: String,
    val state: UploadState = UploadState.UPLOADING,
    val uploaded: UploadedAttachment? = null,
    val error: String? = null,
    /** The encrypted copy on the phone, until Nod has the file. With it the file can be sent again. */
    val source: StagedFile? = null,
)

/**
 * Everything the screens show and do. It lives as long as the app is open, so turning the
 * phone, changing the theme or a screen change loses nothing.
 */
class NodController(application: Application) : AndroidViewModel(application) {
    internal val context: Context get() = getApplication<Application>()

    internal val store = SettingsStore(application)

    internal var writeSettings: (AppSettings) -> Unit = store::save

    /** Tests put in their own. */
    internal var drafts = DraftStore(application)

    internal val outboxStore = OutboxStore(application)

    internal val diskDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    internal val diskScope = CoroutineScope(SupervisorJob() + diskDispatcher)

    internal val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val refreshLock = Mutex()

    internal val sendLock = Mutex()

    internal val wakeUps = Channel<Unit>(Channel.CONFLATED)

    internal val urgent = AtomicBoolean()

    internal val draftJobs = HashMap<String, Job>()

    internal val delivered = HashSet<String>()

    @Volatile internal var streaming = false

    /** The open event stream. It reads from the network it began on. */
    @Volatile internal var streamCall: NetCall? = null

    internal var seenLoaded = false

    /** Counts the servers this app was set up with, so an answer of the last one is not shown for the next. */
    internal var serverRound = 0

    internal var liveAnswered = false

    @VisibleForTesting
    internal var testApi: NodApiClient? = null

    /** For tests that tell one server from another. */
    @VisibleForTesting
    internal var testApiFor: ((AppSettings) -> NodApiClient)? = null

    @VisibleForTesting
    internal var testArchive: ChatArchive? = null

    internal var node: TailscaleNode = TailscaleManager

    /** What helpers that work for Nod's chat ask, by the id of the message in the helper's chat. */
    var helperAsks by mutableStateOf<Map<String, HelperAsk>>(emptyMap())
        internal set

    /** The chats on the screen come from the phone, as of this time. Null once Nod has answered. */
    var storedChatsAt by mutableStateOf<String?>(null)
        internal set

    var settings by mutableStateOf<AppSettings?>(null)

    var stack by mutableStateOf<List<Route>>(listOf(Route.Chats))
        private set

    val route: Route get() = stack.last()

    var connectionState by mutableStateOf<ConnectionState>(ConnectionState.NotSetUp)

    var loginUrl by mutableStateOf("")

    var tagError by mutableStateOf<String?>(null)

    var nodeRunning by mutableStateOf(false)

    var nodeTagged by mutableStateOf(false)

    var connecting by mutableStateOf(false)

    /** Another computer answers under Nod's name. The app does not talk to it (NET-8). */
    var peerChanged by mutableStateOf(false)
        internal set

    /** When this phone's Tailscale sign-in runs out, as RFC 3339, or empty. */
    var signInExpiry by mutableStateOf("")
        internal set

    var appState by mutableStateOf<AppState?>(null)

    var pages by mutableStateOf<Map<String, ChatPage>>(emptyMap())

    var live by mutableStateOf(LiveState())

    var activity by mutableStateOf<List<Activity>>(emptyList())

    var outbox by mutableStateOf<List<OutgoingMessage>>(emptyList())

    var uploads by mutableStateOf<List<PendingUpload>>(emptyList())

    /** Names of files that were in a message when Android ended the app. Their copies are gone. */
    val lostFiles = mutableStateMapOf<String, List<String>>()

    val inputs = mutableStateMapOf<String, String>()

    val replies = mutableStateMapOf<String, ReplyTarget>()

    /**
     * Words typed outside the composer. They live here and not in the saved state of a screen,
     * which Android keeps outside the app.
     */
    val begunAnswers = mutableStateMapOf<String, BegunAnswer>()

    var searchText by mutableStateOf("")

    var filesText by mutableStateOf("")

    internal val seen: Map<String, String> get() = Reads.seen

    internal var readsJob: Job? = null

    internal var dismissedIds by mutableStateOf<Set<String>>(emptySet())

    /** Cards whose answer is on its way. */
    var answering by mutableStateOf<Set<String>>(emptySet())

    var stopping by mutableStateOf<Set<String>>(emptySet())

    var loadingOlder by mutableStateOf(false)

    var refreshing by mutableStateOf(false)

    var canRecord by mutableStateOf(false)

    /** One sentence for the bar at the bottom, shown once. */
    var notice by mutableStateOf<String?>(null)

    /** For tests: the speech engine the reader uses instead of the phone's. */
    internal var speechEngines: ((SpeechEngine.Listener) -> SpeechEngine)? = null

    internal val reader: ReadAloud = ReadAloud(
        context = context,
        onNotice = { notice = text(it) },
        engineFactory = { listener ->
            speechEngines?.invoke(listener) ?: when (settings?.aloudSource) {
                ReadingSource.ONLINE -> SoundSpeech(listener, OnlineSource({ settings?.let { it.aloudProvider to it.aloudAccount } }, onlineVoice.client))
                ReadingSource.LOCAL -> localVoice.engine(listener) { settings?.aloudLocalVoice ?: 0 }
                else -> AndroidSpeechEngine(context, listener, settings?.aloudEngine.orEmpty())
            }
        },
        choice = {
            settings?.let {
                SpeechChoice(mapOf(SpokenLanguage.GERMAN to it.aloudGerman, SpokenLanguage.ENGLISH to it.aloudEnglish), it.aloudSpeed.rate)
            } ?: SpeechChoice()
        },
        places = ReadingPlaces.on(context) { work -> if (!sampleMode) diskScope.launch { work() } },
    ).also { it.changed = ::followReading }

    internal val reading: Reading? get() = reader.reading

    /** Setting up the service that reads aloud over the internet. */
    internal val onlineVoice = OnlineVoice(this)

    /** Loading the voice that lives in the app. */
    internal val localVoice = LocalVoiceSetup(this, application)

    var files by mutableStateOf<List<Artifact>?>(null)

    val library = NodFiles(this, application)

    val shareOut = ShareOut(this, application)

    val work = NodWork(this)

    val voice = NodVoice(this, application)

    val talk = NodTalk(this)

    /** The voice messages and other sound files in chats. */
    val sounds = SoundPlayer(this, application)

    internal val keeper = ChatKeeper(this, application) { testArchive }

    /** Nod's own browser, for the page that shows it. */
    val browser = NodBrowser(this)

    /** Memory, vault, apps, channels and usage. */
    val setup = NodSetup(this)

    val camera = NodCamera(this, application)

    /** Pending camera and picker results survive activity recreation and the lock cover. */
    internal val handovers = Handovers(this)

    /** The connection form, and what comes of it. */
    val connection = NodConnection(this)

    /** What another app shared, and its page. */
    val sharing = NodShare(this)

    /** What a notification, a shortcut or a share asked for. It waits here for the unlock, also when the phone turns. */
    var requestedChat by mutableStateOf<String?>(null)

    /** The task whose live notification was tapped. */
    var requestedTask by mutableStateOf<TaskTap?>(null)

    var requestedShortcut by mutableStateOf<ShortcutRequest?>(null)

    var requestedShare by mutableStateOf<SharedItems?>(null)

    /** The page that makes or changes a schedule. */
    val scheduleEditor = ScheduleEditor(this)

    var serverInfo by mutableStateOf<ServerInfo?>(null)

    var serverInfoLoading by mutableStateOf(false)

    var serverInfoError by mutableStateOf<String?>(null)

    /** Made-up data for screenshots and tests. Only debug builds can turn it on. */
    var sampleMode by mutableStateOf(false)

    /** From choosing the offered model until the failed answer is on its way again. */
    var modelSwitching by mutableStateOf(false)
        internal set

    /** The settings are there but could not be read. Nothing that belongs to them is deleted or replaced. */
    @Volatile private var settingsLost = false

    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis

    init {
        viewModelScope.launch {
            // Tests put their settings and stores in place first.
            yield()
            load()
            // Messages on their way survive the end of the app, as drafts do.
            launch {
                var before = emptySet<String>()
                snapshotFlow { uploads }.collect { all ->
                    val names = all.groupBy({ it.chatKey }, { it.name.replace('\n', ' ') })
                    val gone = before - names.keys
                    before = names.keys
                    if (!sampleMode) withContext(diskDispatcher) {
                        runCatching {
                            gone.forEach { drafts.clear(filesKey(it)) }
                            names.forEach { (key, list) -> drafts.save(filesKey(key), list.joinToString("\n")) }
                        }
                    }
                }
            }
            snapshotFlow { outbox }.collect { waiting ->
                if (!sampleMode && !settingsLost) withContext(diskDispatcher) { runCatching { outboxStore.save(waiting.filterNot { QuickReplyLogic.carriesCardData(it.text) }) } }
            }
        }
    }

    private suspend fun load() {
        val initial = withContext(Dispatchers.IO) {
            // What an earlier run could not delete any more. Nothing in memory points to it.
            val waiting = outboxStore.load()
            VoiceFile.purgeRecordings(context, waiting.mapNotNull { it.recording?.voice?.path }.toSet())
            for (leftover in listOf(NodCamera.FOLDER, NodCamera.SEALED, OutgoingFiles.FOLDER, "voice", "attachment-images", "attachments")) {
                File(context.cacheDir, leftover).deleteRecursively()
            }
            // Shared files wait only while their share is open (APP-3).
            runCatching { ShareStaging.purge(context, PendingShare.current()?.files.orEmpty().map { it.sealed.path }.toSet()) }
            val found = store.load()
            val loaded = found ?: AppSettings(hostname = validHostname(null))
            val current = settings ?: loaded
            // A key store that fails once must not cost the owner the chats and the messages that wait.
            if (!sampleMode && settings == null && found == null && store.exists()) {
                settingsLost = true
                return@withContext InitialData(loaded, emptyList(), null)
            }
            if (!sampleMode && !current.isValid()) runCatching { NodWidget.forget(context) }
            // An earlier run may have died before it could take the chats away.
            if (!sampleMode && !(current.isValid() && current.keepChats)) runCatching { keeper.archive.delete() }
            val stored = if (!sampleMode && current.isValid() && current.keepChats) keeper.archive.load() else null
            // What came due while the app was stopped shows now.
            if (!sampleMode && current.isValid()) runCatching { Snoozes.ring(context) }
            Reads.reload(context)
            if (!sampleMode) reader.places.load()
            InitialData(loaded, waiting, stored)
        }
        val loaded = initial.settings
        val current = settings ?: loaded
        // Whether Nod got them is open. If it did, the next refresh takes them away again.
        if (!sampleMode && current.isValid()) outbox = initial.outbox.map { it.copy(error = text(R.string.app_closed)) } + outbox
        if (settings == null) settings = onlineVoice.repaired(loaded)
        if (settingsLost) notice = text(R.string.settings_unreadable)
        initial.stored?.takeIf { appState == null && !liveAnswered }?.let { stored ->
            appState = stored.state
            pages = buildMap {
                put(DraftStore.chatKey(null), ChatPage(stored.state.messages, stored.state.hasEarlierMessages))
                stored.pages.forEach { (key, page) -> put(key, ChatPage(page.messages, page.hasMore)) }
            }
            storedChatsAt = stored.savedAt
            storedClear = stored.clearedAt
        }
        // The owner chose to start in Nod's chat. Back leads to the chat list as always.
        if (!sampleMode && current.isValid() && current.startPage == StartPage.NOD && stack == listOf(Route.Chats)) {
            goTo(listOf(Route.Chats, Route.Chat(null)))
        }
        seenLoaded = true
        if (sampleMode) return
        nodeRunning = withContext(Dispatchers.IO) { TailscaleManager.statusText() } == "Connected"
        nodeTagged = nodeRunning && withContext(Dispatchers.IO) { TailscaleManager.runningTagged() }
        if (connectionState == ConnectionState.NotSetUp) connectionState = ConnectionLogic.initialState(current.isValid())
    }

    override fun onCleared() {
        voice.recorder?.pause()
        reader.shutdown()
        sounds.stop()
        camera.drop()
        shareOut.drop()
        ioScope.cancel()
        keeper.flush()
        diskScope.launch { diskDispatcher.close() }
        wakeUps.close()
    }

    // Navigation

    fun open(next: Route) {
        if (next == route) return
        val below = stack.indexOf(next)
        goTo(
            when {
                next == Route.Chats -> listOf(next)
                next is Route.Tab -> listOf(Route.Chats, next)
                below >= 0 -> stack.take(below + 1)
                else -> stack + next
            },
        )
        requestRefresh()
    }

    internal fun goTo(next: List<Route>) {
        val form = Route.Page(SettingsPage.CONNECTION)
        if ((form in stack) != (form in next)) connection.resetForm()
        if (next.none { it is Route.Search || it is Route.SearchAll }) searchText = ""
        val leavesShare = Route.Share in stack && Route.Share !in next
        val before = route
        stack = next
        clearAsked = false
        unread.moved(next)
        if (leavesShare) sharing.left()
        setup.left(next)
        scheduleEditor.left(next)
        // The microphone is on only while its clock is on the screen.
        val chat = route as? Route.Chat
        if (chat == null || chat.messageId != null || DraftStore.chatKey(chat.botId) != voice.recordingKey) voice.pauseRecording()
        if (talk.step != null && (chat == null || chat.messageId != null || !talk.isIn(DraftStore.chatKey(chat.botId)))) talk.stop()
        reading?.let { current ->
            // A sample belongs to its page. An answer goes on, as music would.
            if (current.chatKey == ReadAloud.SAMPLE) reader.stop()
        }
        if (route != before) sounds.pageChanged()
    }

    /** The chat page left the screen, such as behind the app lock. Turning the phone does not count. */
    fun stopReadingOnLeave(route: Route.Chat) {
        if (talk.isIn(DraftStore.chatKey(route.botId))) talk.stop()
    }

    /** Whether what is read now is heard when the app is no longer on the screen. */
    private val readingGoesOn: Boolean
        get() = talk.step == null && settings?.aloudGoesOn != false && reading.let { it != null && it.chatKey != ReadAloud.SAMPLE }

    internal fun followReading() = ReadingService.follow(context, reader, readingGoesOn)

    /** The chat of the answer that is read. */
    fun showReading() {
        val key = reading?.chatKey ?: return
        val botId = appState?.bots?.firstOrNull { DraftStore.chatKey(it.id) == key }?.id
        if (botId != null || key == DraftStore.chatKey(null)) open(Route.Chat(botId))
    }

    /** Where this answer was left the last time, or 0. */
    internal fun placeIn(message: ChatMessage): Int =
        SpokenText.of(message, text(R.string.aloud_code_block))?.let { reader.places.of(message.id, it) } ?: 0

    /** Reads one answer aloud, stopping whatever was read before. It goes on where the owner left it, unless [anew]. */
    fun readAloud(message: ChatMessage, botId: String?, anew: Boolean = false) {
        val spoken = SpokenText.of(message, text(R.string.aloud_code_block)) ?: return
        val speaker = if (botId == null) {
            message.speakerName ?: text(R.string.chat_title_nod)
        } else {
            appState?.bots?.firstOrNull { it.id == botId }?.name?.trim().orEmpty().ifBlank { text(R.string.helper_default) }
        }
        sounds.pause()
        voice.makeRoomForSound()
        // In a conversation every answer is new.
        val from = if (anew || talk.step != null) 0 else SpokenText.sentenceStart(spoken, reader.places.of(message.id, spoken))
        reader.start(message.id, DraftStore.chatKey(botId), speaker, spoken, from)
    }

    fun stopReading() = reader.stop()

    /** Each speech service has voices of its own, so the ones chosen before no longer count. */
    fun chooseSpeechService(name: String) {
        if (settings?.aloudEngine == name) return
        reader.forgetEngine()
        setHome { it.copy(aloudEngine = name, aloudGerman = "", aloudEnglish = "") }
    }

    internal val speaksGerman: Boolean get() = context.resources.configuration.locales[0].language == "de"

    /** Counts at once, also for what is being read or played. */
    fun setSpeed(speed: ReadingSpeed) {
        if (settings?.aloudSpeed == speed) return
        setHome { it.copy(aloudSpeed = speed) }
        reader.rateChanged()
        sounds.rateChanged()
    }

    fun readWith(source: ReadingSource) {
        if (settings?.aloudSource == source) return
        reader.forgetEngine()
        setHome { it.copy(aloudOnline = source == ReadingSource.ONLINE, aloudLocal = source == ReadingSource.LOCAL) }
        if (source == ReadingSource.ONLINE) settings?.let { onlineVoice.choose(it.aloudProvider) }
    }

    fun chooseLocalVoice(number: Int) {
        stopReading()
        setHome { it.copy(aloudLocalVoice = number) }
    }

    internal fun stopReadingIfGone() {
        val id = reading?.takeIf { it.chatKey != ReadAloud.SAMPLE }?.messageId ?: return
        if (id in dismissedIds || messageWith(id) == null) reader.stop()
    }

    /** When a shortcut asked for the keyboard in Nod's chat; 0 when nobody asks. */
    var composerWanted by mutableStateOf(0L)

    /** When a shortcut asked to record a voice message in Nod's chat; 0 when nobody asks. */
    var voiceWanted by mutableStateOf(0L)

    /** A long press on the app icon. It opens a screen; nothing is sent. */
    fun openShortcut(request: ShortcutRequest) {
        when (request) {
            ShortcutRequest.NEW_MESSAGE -> {
                openChatFromOutside(null)
                composerWanted = System.currentTimeMillis()
            }
            ShortcutRequest.VOICE_MESSAGE -> {
                openChatFromOutside(null)
                voiceWanted = System.currentTimeMillis()
            }
            ShortcutRequest.TASKS -> open(Route.Tasks)
            ShortcutRequest.CHATS -> open(Route.Chats)
        }
    }

    /** True once for a recent shortcut. A late answer from the server does not start the microphone. */
    fun takeVoiceWish(now: Long = System.currentTimeMillis()): Boolean {
        val asked = voiceWanted
        voiceWanted = 0L
        return asked > 0L && now - asked in 0..VOICE_WISH_MS
    }

    /** From a notification: the chat list lies underneath, so back does what it always does. */
    fun openChatFromOutside(botId: String?) {
        goTo(listOf(Route.Chats, Route.Chat(botId)))
        requestRefresh()
    }

    /** The page of this app that stands for a page of Nod's own web app, such as "/memory". */
    fun ownPage(url: String): OwnPageLink? = OwnPages.of(url, settings?.serverUrl.orEmpty())

    /** Opens a link to a file or a page in Nod here in the app. False for every other link. */
    fun openOwnLink(url: String): Boolean {
        val file = artifactTarget(url)
        val link = if (file == null) ownPage(url) ?: return false else null
        when {
            file != null -> openFile(file)
            link == null -> return false
            link.page == OwnPage.HELPER && link.botId != null -> open(Route.Chat(link.botId))
            link.page == OwnPage.CHAT -> open(Route.Chat(null))
            link.page == OwnPage.PREPARED && link.preparedId != null -> open(Route.Prepared(link.preparedId))
            link.page == OwnPage.TASKS -> open(Route.Tasks)
            link.page == OwnPage.FILES -> open(Route.Files)
            link.page == OwnPage.SETTINGS -> open(Route.Settings)
            link.page == OwnPage.VAULT && link.addCard -> setup.openVaultEntry(null, card = true)
            link.appId != null -> setup.openSetup(link.appId)
            OwnPages.hasScreen(link.page) -> open(Route.Setup(setupPage(link.page)))
            else -> return false
        }
        return true
    }

    private fun setupPage(page: OwnPage): SetupPage = when (page) {
        OwnPage.MEMORY -> SetupPage.MEMORY
        OwnPage.VAULT -> SetupPage.VAULT
        OwnPage.APPS -> SetupPage.APPS
        OwnPage.CHANNELS -> SetupPage.CHANNELS
        OwnPage.USAGE -> SetupPage.USAGE
        OwnPage.MODELS -> SetupPage.MODELS
        OwnPage.NOD_SETTINGS -> SetupPage.NOD
        else -> error("No setup page for $page")
    }

    /** The signs that come with the app. Read once, away from the screen. */
    internal val appSigns = lazy { AppSigns(context.resources.openRawResource(R.raw.app_signs).bufferedReader().use { it.readText() }) }

    /** The sign of an app, from the Nod server only. For an [account] Nod asks the app's own site. */
    suspend fun loadSign(logo: String, account: String?): Bitmap? {
        val path = AppLogic.picturePath(logo) ?: account?.let(AppLogic::accountPicture) ?: return null
        AttachmentImageCache.get(path)?.let { return it }
        if (sampleMode) return null
        return signLoads.withPermit {
            // Another row may have brought the same one meanwhile.
            AttachmentImageCache.get(path) ?: guarded {
                val bytes = runningApi().smallPicture(path)
                library.decode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
            }.getOrNull()?.also { AttachmentImageCache.put(path, it) }
        }
    }

    /** With the three pictures of [library] at most six come from Nod at a time (CON-4). */
    private val signLoads = Semaphore(3)

    /** A link to a file in Nod. Its page loads the rest from the id. */
    fun openFile(id: String) = open(Route.File(Artifact(id = id, name = "", mimeType = "", size = 0L, url = "")))

    /** Another version of what the page shows takes its place, so back leads out of the page. */
    fun replace(next: Route) = goTo(stack.dropLast(1) + next)

    fun back() {
        if (stack.size <= 1) return
        goTo(stack.dropLast(1))
        // The app may have opened on Nod's chat, so the list has not loaded what it shows yet.
        if (route == Route.Chats && work.schedules == null && settings?.homeSchedules == true) requestRefresh()
    }

    // Connection

    fun requestRefresh() {
        urgent.set(true)
        wakeUps.trySend(Unit)
    }

    /** The owner pulled the list or pressed Retry. */
    fun refreshByHand() {
        if (sampleMode || refreshing) return
        viewModelScope.launch {
            refreshing = true
            refreshNow()
            refreshing = false
        }
    }

    suspend fun refreshNow() {
        if (sampleMode) return
        refreshLock.withLock { refreshOnce() }
        if (wantsSchedules() && connectionState is ConnectionState.Connected) work.loadSchedules()
    }

    internal var askedForKeyAt: Long? = null

    internal suspend fun <T> withConnection(block: suspend () -> T): T = refreshLock.withLock { block() }

    internal fun apiFor(
        current: AppSettings,
        started: TailscaleStart.Running,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): NodApiClient {
        (testApiFor?.invoke(current) ?: testApi)?.let { return it }
        val host = current.serverHost ?: throw AppException(text(R.string.invalid_address))
        return NodApiClient(TlsProxyTransport(host, started.proxyPort, started.credential, readTimeoutMs), current.token)
    }

    internal fun runningApi(readTimeoutMs: Int = READ_TIMEOUT_MS): NodApiClient {
        if (testApiFor == null) testApi?.let { return it }
        val current = settings
        if (current == null || !current.isValid()) throw AppException(text(R.string.not_configured))
        val started = node.start(context, current)
        if (started !is TailscaleStart.Running) throw AppException(startMessage(started))
        return apiFor(current, started, readTimeoutMs)
    }

    internal suspend fun save(updated: AppSettings) {
        settings = updated
        write(updated)
    }

    /** False when the phone could not write it down. */
    internal suspend fun write(updated: AppSettings): Boolean =
        withContext(diskDispatcher) { runCatching { writeSettings(updated) }.isSuccess }.also { if (it) settingsLost = false }

    internal fun saveSoon(updated: AppSettings, after: () -> Unit = {}) {
        settings = updated
        diskScope.launch {
            runCatching {
                writeSettings(updated)
                after()
            }
        }
    }

    /** Counts up when a notification setting has taken effect, so its page can look again. */
    var notificationsApplied by mutableIntStateOf(0)
        internal set

    /** Where the unread answers of the open chat begin. The list goes there once, the line above it stays. */
    internal val unread = UnreadStart(this)

    internal val sharesReads: Boolean get() = !sampleMode && settings?.shareReads == true

    /** Set while the owner is asked whether the chat should start afresh. */
    var clearAsked by mutableStateOf(false)

    /** The same number until Nod has said yes. A second try after a lost answer clears nothing new. */
    internal var clearId: String? = null

    /** The clear mark from before the owner's own /clear. Until Nod names the new one, none is known. */
    internal var markBeforeClear: String? = null

    /** Counts the answers of Nod that reached the screen. */
    internal var answersSeen = 0

    /** The clear mark of the stored chats. Words written under them belong to that chat, not to the one Nod has by now. */
    internal var storedClear: String? = null

    /** The app is no longer on the screen. */
    fun left() {
        talk.stop()
        voice.pauseRecording()
        if (!readingGoesOn) stopReading()
        sounds.appLeft()
        setup.lockVault()
        keeper.flush()
        ioScope.launch { Tunnels.shared.clear() }
    }

    /** Set while the owner is asked once more whether these should go out. */
    var stillSend by mutableStateOf<StillSend?>(null)

    /** One call that changes something, then a refresh so the screen shows the result. */
    internal fun act(
        ignore: (Throwable) -> Boolean = { false },
        onSuccess: () -> Unit = {},
        onFailure: () -> Unit = {},
        always: () -> Unit = {},
        block: (NodApiClient) -> Unit,
    ) {
        if (sampleMode) {
            onSuccess()
            always()
            return
        }
        viewModelScope.launch {
            val failure = guarded { block(runningApi()) }.exceptionOrNull()
            if (failure == null || ignore(failure)) {
                onSuccess()
            } else {
                onFailure()
                notice = friendly(failure)
            }
            refreshNow()
            refreshFound()
            always()
        }
    }

    /** Nod answers like this when a card is gone or was already closed. */
    internal fun isClosed(error: Throwable): Boolean = error is ApiException && error.code in closedCodes

    internal fun loadSpeech() {
        viewModelScope.launch {
            canRecord = guarded { runningApi().speech().transcription }
                .onSuccess { if (!it && takeVoiceWish()) notice = text(R.string.voice_no_transcription) }.getOrDefault(false)
        }
    }

    suspend fun loadServerInfo() {
        if (sampleMode) return
        serverInfoLoading = true
        guarded {
            val api = runningApi()
            val desktop = try {
                ModelParser.parseDesktopStatus(api.desktopStatus())
            } catch (missing: ApiException) {
                // Only a server in desktop mode has this route.
                if (missing.status == 404) null else throw missing
            }
            ModelParser.parseConfiguration(api.configuration(), desktop)
        }.fold(
            onSuccess = {
                serverInfo = it
                serverInfoError = null
            },
            onFailure = { serverInfoError = friendly(it) },
        )
        serverInfoLoading = false
    }

    // Errors and time limits

    /** Words the app wrote itself, already in the owner's language. */
    internal class AppException(message: String) : Exception(message)

    private class TimeLimitException : Exception()

    internal suspend fun <T> guarded(timeoutMs: Long = ConnectionLogic.TIMEOUT_MS, block: suspend () -> T): Result<T> {
        val call = NetCall()
        val work = ioScope.async(NetCall.current.asContextElement(call)) { block() }
        return try {
            withTimeoutOrNull(timeoutMs) { Result.success(work.await()) } ?: Result.failure(TimeLimitException())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        } finally {
            // Nobody waits any more, so its connections must not stay open either.
            if (!work.isCompleted) call.cancel()
            work.cancel()
        }
    }

    internal fun <T> Result<T>.worded(): Result<T> =
        fold(onSuccess = { Result.success(it) }, onFailure = { Result.failure(AppException(friendly(it))) })

    internal fun text(@StringRes id: Int): String = context.getString(id)

    internal fun startMessage(started: TailscaleStart): String = when (started) {
        is TailscaleStart.Running -> ""
        is TailscaleStart.NeedsLogin -> text(R.string.tailscale_sign_in)
        is TailscaleStart.Failed -> when (started.code) {
            "" -> started.message
            "no-network" -> text(R.string.error_offline)
            "timeout" -> text(R.string.error_sign_in_timeout)
            "state-unreadable" -> text(R.string.error_tailscale_state)
            else -> text(R.string.error_tailscale)
        }
    }

    internal fun friendly(error: Throwable, token: String = settings?.token.orEmpty()): String = when (error) {
        is AppException -> error.message.orEmpty()
        is TimeLimitException -> text(R.string.connection_timed_out)
        is ApiException -> if (error.status == 401 && PhoneKey.isKey(token)) {
            text(R.string.error_phone_key)
        } else if (error.fromNod) context.getString(R.string.error_from_nod, error.message.orEmpty()) else text(
            when (error.status) {
                0 -> R.string.error_unreachable
                200 -> R.string.error_unreadable
                401 -> R.string.error_token
                403 -> R.string.error_forbidden
                404 -> R.string.error_not_found
                409 -> R.string.error_conflict
                413 -> R.string.attachment_too_large
                429 -> R.string.error_too_many
                503 -> R.string.error_not_ready
                else -> R.string.error_server
            },
        )
        else -> text(R.string.error_unreachable)
    }

    internal companion object {
        const val SEARCHES_AT_ONCE = 4
        @VisibleForTesting
        fun forTest(
            application: Application,
            settings: AppSettings,
            archive: ChatArchive,
            api: NodApiClient,
            writeSettings: (AppSettings) -> Unit = {},
        ): NodController = NodController(application).apply {
            this.writeSettings = writeSettings
            this.settings = settings
            testArchive = archive
            testApi = api
            node = AlwaysRunning
        }

        /** A node for tests that are not about Tailscale. */
        @VisibleForTesting
        internal object AlwaysRunning : TailscaleNode {
            private val running = TailscaleStart.Running(0, "", null)
            override fun start(context: Context, settings: AppSettings, authKey: String?): TailscaleStart = running
            override fun restart(context: Context, settings: AppSettings, authKey: String?): TailscaleStart = running
            override fun refresh(context: Context, settings: AppSettings): TailscaleStart = running
            override fun recheck(context: Context, settings: AppSettings): TailscaleStart = running
            override fun signOut(context: Context) = true
            override fun pin(peer: String) = true
            override fun loginUrl(): String = ""
            override fun peerChanged(): Boolean = false
        }

        const val FAST_POLL_MS = 4_000L
        const val READS_PAUSE_MS = 700L
        const val VOICE_WISH_MS = 20_000L
        /** The stream says what changed. This only catches what it might have missed. */
        const val SLOW_POLL_MS = 60_000L
        const val SIGN_IN_POLL_MS = 3_000L
        const val SETTLE_MS = 120L
        const val RELOAD_GAP_MS = 2_000L
        const val KEY_RETRY_MS = 10 * 60_000L
        /** Nod takes no longer message. */
        const val LONGEST_MESSAGE = 100_000
        /** So many messages may wait on the phone (ACT-10). */
        const val MOST_WAITING = 100
        const val MOST_WAITING_BYTES = 200L * 1024 * 1024
        const val CLEAR = "/clear"
        const val STREAM_RETRY_MS = 2_000L
        const val STREAM_SHORT_MS = 30_000L
        const val EVENTS_WAITING = 256
        const val LIVE_FRAME_MS = 50L
        const val DRAFT_PAUSE_MS = 400L
        const val READ_TIMEOUT_MS = 45_000
        // Nod may take two minutes to write down a long recording.
        const val RECORDING_READ_TIMEOUT_MS = 130_000
        const val RECORDING_TIMEOUT_MS = 180_000L
        const val FOCUS = "at:"
        // Nod's words when the message a reply points to belongs to an earlier conversation.
        const val REPLY_GONE = "reply is unavailable"
        val closedCodes = setOf(
            "question_not_found",
            "question_unavailable",
            "interaction_not_found",
            "interaction_closed",
            "interaction_expired",
        )

        fun focusKey(messageId: String) = FOCUS + messageId
    }
}
