package nod.client

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import nod.client.data.AppSettings
import nod.client.data.NotificationContent
import nod.client.data.NotificationMode
import nod.client.data.SealedFile
import nod.client.logic.NotificationDecision
import nod.client.logic.NotificationKind
import nod.client.logic.PendingNotification
import nod.client.logic.PostedItem
import nod.client.logic.SeenState
import nod.client.logic.Snooze
import nod.client.logic.SnoozeLogic
import nod.client.logic.SwipeReplyLogic
import nod.client.logic.VisibleChat
import nod.client.notify.AlertStore
import nod.client.notify.NodPoller
import nod.client.notify.NotificationPoster
import nod.client.notify.OtherListeners
import nod.client.notify.Snoozes
import nod.client.ui.NodController
import nod.client.ui.Route
import nod.client.ui.Samples
import nod.client.ui.SetupPage
import nod.client.ui.hasNews
import nod.client.ui.markRead
import nod.client.ui.markUnread
import nod.client.ui.openProfile
import nod.client.ui.saveNotificationPreferences
import nod.client.ui.setHome
import nod.client.ui.snooze
import nod.client.ui.snoozed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Swiping a chat in the overview: read, unread and later. And the way from a chat to who it is with. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class SnoozeTest {
    @get:Rule(order = 0)
    val permission = object : ExternalResource() {
        override fun before() = shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS, Manifest.permission.POST_NOTIFICATIONS)
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    private val controller by lazy { ViewModelProvider(compose.activity)[NodController::class.java] }
    private val context get() = RuntimeEnvironment.getApplication()
    private var saved = AppSettings(notificationContent = NotificationContent.FULL_TEXT)
    private val file by lazy { File(context.cacheDir, "snooze-test.bin") }
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val nextAlarm get() = shadowOf(context.getSystemService(AlarmManager::class.java)).peekNextScheduledAlarm()

    @Before
    fun start() {
        VisibleChat.current()?.let { VisibleChat.hide(it) }
        Snoozes.fileOf = { SealedFile(file, { it }, { it }) }
        // androidx keeps the list of readers for the whole process, also one from another test class.
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        OtherListeners.readers(context)
        Snoozes.settingsOf = { saved }
        Snoozes.clear(context)
        manager.cancelAll()
    }

    @After
    fun end() = Snoozes.clear(context)

    private fun list() {
        compose.waitForSettings(controller)
        compose.runOnUiThread { Samples.chats(controller) }
        compose.waitForIdle()
    }

    private fun until(what: () -> Boolean) = compose.waitUntil(5_000) { what() }

    private fun swipe(name: String, right: Boolean) {
        compose.onNodeWithText(name).performTouchInput {
            swipe(center, center.copy(x = center.x + (if (right) 400f else -400f)), 300)
        }
        compose.waitForIdle()
    }

    @Test
    fun theTimesOnOfferFitTheHour() {
        val zone = ZoneId.of("Europe/Berlin")
        fun at(hour: Int, minute: Int = 0) = ZonedDateTime.of(2026, 3, 28, hour, minute, 0, 0, zone).toInstant()
        fun offered(now: Instant) = SnoozeLogic.choices(now, zone).associate { it.first to it.second.atZone(zone).toLocalDateTime().toString() }
        val morning = offered(at(10))
        assertEquals("2026-03-28T18:00", morning[SnoozeLogic.Choice.EVENING])
        assertEquals("the clocks change that night", "2026-03-29T08:00", morning[SnoozeLogic.Choice.MORNING])
        assertFalse(SnoozeLogic.Choice.EVENING in offered(at(17, 30)))
        assertFalse(SnoozeLogic.Choice.EVENING in offered(at(22)))
        assertEquals("the night is not over", "2026-03-28T08:00", offered(at(1))[SnoozeLogic.Choice.MORNING])
        for (hour in 0..23) assertTrue(SnoozeLogic.choices(at(hour), zone).all { it.second.isAfter(at(hour)) })
    }

    @Test
    fun marksSurviveAndABrokenFileIsEmpty() {
        val all = mapOf("main" to Snooze(5L, name = "Ada", line = "Hi"), "bot-ada" to SnoozeLogic.unread)
        assertEquals(all, SnoozeLogic.decode(SnoozeLogic.encode(all)))
        assertEquals(emptyMap<String, Snooze>(), SnoozeLogic.decode("no json"))
        assertEquals(emptyMap<String, Snooze>(), SnoozeLogic.decode(null))
        assertEquals("words go once they were shown", Snooze(5L, due = true), SnoozeLogic.rung(all, setOf("main"))["main"])
        assertEquals(5L, SnoozeLogic.next(all))
    }

    @Test
    fun aRowMovesOnlyWhereThereIsSomethingToDo() {
        assertEquals(0f, SwipeReplyLogic.nextBoth(0f, 50f, 80f, 100f, right = false, left = true), 0f)
        assertEquals(-50f, SwipeReplyLogic.nextBoth(0f, -50f, 80f, 100f, right = false, left = true), 0f)
        assertEquals(-100f, SwipeReplyLogic.nextBoth(-90f, -500f, 80f, 100f, right = true, left = true), 0f)
        assertEquals("back at full speed", 70f, SwipeReplyLogic.nextBoth(90f, -20f, 80f, 100f, right = true, left = true), 0f)
    }

    @Test
    fun aReminderComesOnceAndMakesTheChatUnread() {
        Snoozes.set(context, "bot-ada", Snooze(1_000L, name = "Ada", line = "Hello Ben"))
        val planned = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
        assertEquals("one for a phone in use, one for a sleeping one", listOf(1_000L, 1_000L), planned.map { it.triggerAtMs })
        assertEquals(listOf(true, false), planned.map { it.isAllowWhileIdle }.sortedDescending())
        assertEquals(600_000L, planned.single { !it.isAllowWhileIdle }.windowLengthMs)
        Snoozes.ring(context, now = 999L)
        assertEquals(0, manager.activeNotifications.size)
        Snoozes.ring(context, now = 1_000L)
        val shown = manager.activeNotifications.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
        assertEquals(1, shown.size)
        assertEquals("nothing to answer from here", listOf("Read", "Later"), shown.single().notification.actions.map { it.title.toString() })
        assertEquals(Snooze(1_000L, due = true), Snoozes.marks["bot-ada"])
        assertNull("nothing left to wake for", nextAlarm)
        manager.cancelAll()
        Snoozes.ring(context, now = 2_000L)
        assertEquals(0, manager.activeNotifications.size)
        Snoozes.opened(context, "bot-ada")
        assertTrue(Snoozes.marks.isEmpty())
        assertEquals("{}", file.readText())
    }

    @Test
    fun theChatThatIsOpenNeedsNoReminderAndAGoneOneGetsNone() {
        Snoozes.set(context, "main", Snooze(1_000L))
        Snoozes.set(context, "bot-gone", Snooze(1_000L))
        Snoozes.keepOnly(context, setOf("main", "bot-ada"))
        VisibleChat.show("main")
        Snoozes.ring(context, now = 1_000L)
        VisibleChat.hide("main")
        assertEquals(0, manager.activeNotifications.size)
        assertTrue(Snoozes.marks.isEmpty())
    }

    @Test
    fun textIsKeptOnlyWhereNotificationsMayShowIt() {
        list()
        for ((content, kept) in listOf(NotificationContent.HIDDEN to false, NotificationContent.FULL_TEXT to true)) {
            compose.runOnUiThread {
                controller.setHome { it.copy(notificationContent = content) }
                controller.snooze("bot-ada", Instant.now().plusSeconds(3_600))
            }
            until { Snoozes.marks["bot-ada"]?.name?.isNotEmpty() == kept && Snoozes.marks["bot-ada"] != null }
            assertEquals(kept, Snoozes.marks["bot-ada"]?.line?.isNotEmpty())
        }
        assertNotNull(controller.snoozed("bot-ada"))
        assertFalse(controller.hasNews("bot-ada"))
    }

    @Test
    fun messagesInAChatThatRestsWaitForTheReminder() {
        val later = System.currentTimeMillis() + 3_600_000
        Snoozes.set(context, "bot-ada", Snooze(later, name = "Ada", line = "Old"))
        Snoozes.set(context, "main", Snooze(later))
        Snoozes.set(context, "bot-ben", SnoozeLogic.unread)
        val items = listOf(
            PendingNotification(NotificationKind.MESSAGE, "m1", "bot-ada", previewText = "New"),
            PendingNotification(NotificationKind.APPROVAL, "a1", "bot-ada"),
            PendingNotification(NotificationKind.MESSAGE, "m2", "main", previewText = "Secret"),
            PendingNotification(NotificationKind.MESSAGE, "m3", "bot-ben"),
        )
        val left = Snoozes.withoutResting(context, NotificationDecision(items, SeenState(initialized = true)))
        assertEquals(listOf("a1", "m3"), left.items.map { it.id })
        assertEquals("the reminder shows the newest line", "New", Snoozes.marks["bot-ada"]?.line)
        assertEquals("also where there was no line before", "Secret", Snoozes.marks["main"]?.line)
        saved = AppSettings(notificationContent = NotificationContent.HIDDEN)
        Snoozes.set(context, "main", Snooze(later))
        Snoozes.withoutResting(context, NotificationDecision(items, SeenState(initialized = true)))
        assertEquals("none where none may be kept", "", Snoozes.marks["main"]?.line)
    }

    private fun children() = manager.activeNotifications.filter { it.id != NotificationPoster.SUMMARY_ID }

    @Test
    fun puttingAwayOrReadingAChatLeavesWhatNeedsAnAnswer() {
        list()
        val items = listOf(
            PendingNotification(NotificationKind.MESSAGE, "m1", "bot-ada", previewText = "Hi"),
            PendingNotification(NotificationKind.APPROVAL, "a1", "bot-ada"),
            PendingNotification(NotificationKind.QUESTION, "q1", "bot-ada"),
        )
        val asks = setOf(
            NotificationPoster.notificationId(NotificationKind.APPROVAL, "a1"),
            NotificationPoster.notificationId(NotificationKind.QUESTION, "q1"),
        )
        for (act in listOf<() -> Unit>({ controller.markRead("bot-ada") }, { controller.snooze("bot-ada", Instant.now().plusSeconds(3_600)) })) {
            NotificationPoster.post(context, NotificationDecision(items, SeenState(initialized = true)))
            assertEquals(3, children().size)
            compose.runOnUiThread { act() }
            until { children().size < 3 }
            compose.waitForIdle()
            assertEquals(asks, children().map { it.id }.toSet())
        }
        NotificationPoster.withdraw(context, listOf(PostedItem(NotificationKind.QUESTION, "q1", "bot-ada")))
        assertEquals("Android would take the last one along with the summary", 2, manager.activeNotifications.size)
        NotificationPoster.withdraw(context, listOf(PostedItem(NotificationKind.APPROVAL, "a1", "bot-ada")))
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun withNotificationsOffOnlyTheDotComesBack() {
        for (settings in listOf(AppSettings(notificationMode = NotificationMode.OFF), null)) {
            Snoozes.settingsOf = { settings ?: error("not readable") }
            Snoozes.set(context, "bot-ada", Snooze(1_000L))
            Snoozes.ring(context, now = 1_000L)
            assertEquals(0, manager.activeNotifications.size)
            assertEquals(Snooze(1_000L, due = true), Snoozes.marks["bot-ada"])
        }
        list()
        compose.runOnUiThread {
            controller.setHome { it.copy(notificationMode = NotificationMode.OFF) }
            controller.snooze("bot-ada", Instant.now().plusSeconds(3_600))
        }
        assertEquals(context.getString(R.string.snoozed_off), controller.notice)
    }

    @Test
    fun aFileThatCannotBeDeletedHoldsNoReminders() {
        Snoozes.set(context, "bot-ada", Snooze(1_000L, name = "Ada", line = "Hello Ben"))
        val stuck = object : File(file.path) {
            override fun delete() = false
        }
        Snoozes.fileOf = { SealedFile(stuck, { it }, { it }) }
        Snoozes.clear(context)
        assertTrue(file.isFile)
        assertEquals(emptyMap<String, Snooze>(), SnoozeLogic.decode(file.readText()))
    }

    @Test
    fun aCheckThatEndsAfterSigningOutLeavesNothingInTheShade() {
        fun state(messages: String) = """{"threadId":"t1","messages":[$messages],"bots":[],"tasks":[],"hasEarlier":false}"""
        val nod = FakeNod()
        nod.on("GET /api/state", state(""))
        NodPoller.poll(context, nod.api, 0)
        nod.on("GET /api/state", state("""{"id":"m1","role":"assistant","text":"Hi","createdAt":"2026-12-24T09:00:00Z"}"""))
        Snoozes.set(context, "main", Snooze(System.currentTimeMillis() + 3_600_000))
        // The answer is there and the chat rests: this is asked just before anything is shown.
        var signedOut = false
        Snoozes.settingsOf = {
            signedOut = true
            AlertStore(context).clear()
            manager.cancelAll()
            NotificationPoster.postTest(context)
            saved
        }
        assertNull(NodPoller.poll(context, nod.api, 1))
        assertTrue(signedOut)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun aChatThatRestsHasNoDotUntilItsTimeWhateverArrives() {
        list()
        compose.runOnUiThread { controller.markUnread("bot-ada") }
        until { controller.hasNews("bot-ada") }
        Snoozes.set(context, "bot-ada", Snooze(System.currentTimeMillis() + 3_600_000))
        assertFalse(controller.hasNews("bot-ada"))
    }

    @Test
    fun wordsGoWhenNotificationsMayNoLongerShowThem() {
        list()
        Snoozes.set(context, "bot-ada", Snooze(System.currentTimeMillis() + 3_600_000, name = "Ada", line = "Hello Ben"))
        compose.runOnUiThread { controller.saveNotificationPreferences(NotificationMode.OFF, NotificationContent.HIDDEN) }
        until { Snoozes.marks["bot-ada"]?.let { it.name.isEmpty() && it.line.isEmpty() } == true }
        // The screen knows before the file does.
        until { "Hello Ben" !in file.readText() }
    }

    @Test
    fun swipingRightReadsAndMarksAsUnreadAgain() {
        list()
        val before = controller.hasNews("bot-ada")
        swipe("Ada", right = true)
        until { controller.hasNews("bot-ada") != before }
        swipe("Ada", right = true)
        until { controller.hasNews("bot-ada") == before }
        assertEquals("the chat did not open", Route.Chats, controller.route)
    }

    @Test
    fun swipingLeftOffersTimesAndTheRowShowsTheChosenOne() {
        list()
        swipe("Ada", right = false)
        compose.onNodeWithText("In three hours", substring = true).performClick()
        until { controller.snoozed("bot-ada") != null }
        compose.waitForIdle()
        swipe("Ada", right = false)
        compose.onNodeWithText("Do not remind me").performClick()
        until { controller.snoozed("bot-ada") == null }
    }

    @Test
    fun talkBackFindsBothOnTheRow() {
        list()
        val actions = compose.onNode(hasText("Ada") and androidx.compose.ui.test.hasClickAction()).fetchSemanticsNode()
            .config[SemanticsActions.CustomActions].map { it.label }
        assertTrue(actions.toString(), "Remind me later" in actions && actions.any { it.startsWith("Mark as") })
    }

    @Test
    fun theNameAboveAChatLeadsToItsSettings() {
        list()
        compose.runOnUiThread { controller.open(Route.Chat("bot-ada")) }
        compose.waitForIdle()
        compose.onNode(hasText("Ada") and androidx.compose.ui.test.hasClickAction()).performClick()
        compose.waitForIdle()
        assertEquals(Route.Setup(SetupPage.AGENT), controller.route)
        assertEquals("bot-ada", controller.setup.helpers.form?.bot?.id)
        compose.runOnUiThread { controller.open(Route.Chat(null)) }
        compose.waitForIdle()
        compose.runOnUiThread { controller.openProfile(null) }
        assertEquals(Route.Setup(SetupPage.NOD), controller.route)
        compose.runOnUiThread {
            controller.storedChatsAt = "2026-01-02T03:04:05Z"
            controller.open(Route.Chat("bot-ada"))
            controller.openProfile("bot-ada")
        }
        assertEquals("not from the copy on the phone", Route.Chat("bot-ada"), controller.route)
        assertNotNull(controller.notice)
    }
}
