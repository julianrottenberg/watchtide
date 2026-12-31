package nod.client

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Intent
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import nod.client.data.AppSettings
import nod.client.data.NotificationContent
import nod.client.data.SealedFile
import nod.client.data.SeenStore
import nod.client.data.SettingsCodec
import nod.client.data.SnoozeTime
import nod.client.logic.NotificationDecision
import nod.client.logic.NotificationKind
import nod.client.logic.PendingNotification
import nod.client.logic.QuickReplyLogic
import nod.client.logic.SeenState
import nod.client.logic.ShadeAction
import nod.client.logic.Snooze
import nod.client.logic.SnoozeLogic
import nod.client.model.AppState
import nod.client.model.ModelParser
import nod.client.net.HttpResponse
import nod.client.notify.NodPoller
import nod.client.notify.NotificationPoster
import nod.client.notify.Reads
import nod.client.notify.ReadsJob
import nod.client.notify.ShadeReceiver
import nod.client.notify.Snoozes
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** What was read on one device counts on the others, and the buttons that do so from a notification. */
@RunWith(RobolectricTestRunner::class)
class ReadsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val nod = FakeNod()
    private val ada = "11111111-1111-4111-8111-111111111111"
    private var saved = AppSettings(notificationContent = NotificationContent.FULL_TEXT)
    private val seenFile by lazy { File(context.cacheDir, "reads-test.bin") }
    private val snoozeFile by lazy { File(context.cacheDir, "reads-snooze-test.bin") }

    @Before
    fun start() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Reads.storeOf = { SeenStore(SealedFile(seenFile, { it }, { it })) }
        Snoozes.fileOf = { SealedFile(snoozeFile, { it }, { it }) }
        Snoozes.settingsOf = { saved }
        clean()
        nod.on("POST /api/chat-reads", """{"moved":true}""")
    }

    @After
    fun clean() {
        Reads.clear(context)
        Snoozes.clear(context)
        manager.cancelAll()
        File(context.noBackupFilesDir, "bg/seen.json").delete()
    }

    private fun json(reads: String?, main: String = "2026-01-02T08:00:00.000Z", bot: String = "2026-01-02T09:00:00.000Z") =
        """{"threadId":"t1","configuration":{"llmReady":true},"turns":[],"tasks":[],
            "messages":[{"id":"m-$main","role":"assistant","text":"Hi Ben","createdAt":"$main"}],
            "bots":[{"id":"$ada","name":"Ada","status":"idle","latestReply":{"id":"r-$bot","at":"$bot"},"lastMessage":{"text":"Done","role":"assistant","at":"$bot"}}]
            ${reads?.let { ""","chatReads":$it""" }.orEmpty()}}"""

    private fun state(reads: String?): AppState = ModelParser.parseState(JSONObject(json(reads)))

    private fun sent() = nod.sent("POST /api/chat-reads").map { it.getString("chatId") to it.getString("at") }

    private fun children(): List<Notification> =
        manager.activeNotifications.map { it.notification }.filter { it.flags and Notification.FLAG_GROUP_SUMMARY == 0 }

    @Test
    fun theStateSaysWhetherTheServerKeepsReads() {
        assertNull(state(null).chatReads)
        assertEquals(emptyMap<String, String>(), state("{}").chatReads)
        assertEquals(setOf("main"), state("""{"main":"2026-01-02T08:00:00.000Z","$ada":"soon"}""").chatReads?.keys)
    }

    @Test
    fun whatWasReadHereIsToldOnce() {
        val here = state("{}")
        Reads.look(mapOf("main" to "2026-01-02T08:00:00.000Z", "bot:$ada" to "2026-01-02T09:00:00.000Z", "bot:gone" to "2026-01-02T09:00:00.000Z"))
        Reads.send(context, nod.api, here)
        Reads.send(context, nod.api, here)
        assertEquals(listOf("main" to "2026-01-02T08:00:00.000Z", ada to "2026-01-02T09:00:00.000Z"), sent())
    }

    @Test
    fun aServerWithoutItIsNeverAsked() {
        Reads.look(mapOf("main" to "2026-01-02T08:00:00.000Z"))
        Reads.send(context, nod.api, state(null))
        Reads.sync(context, nod.api, state(null))
        assertTrue(nod.requests.isEmpty())
    }

    @Test
    fun aRestingChatIsNotToldUntilItIsOpened() {
        Reads.look(mapOf("main" to "2026-01-02T08:00:00.000Z"))
        Snoozes.set(context, "main", Snooze(1_000L))
        Reads.send(context, nod.api, state("{}"))
        Snoozes.ring(context, now = 1_000L)
        Reads.send(context, nod.api, state("{}"))
        assertTrue(sent().isEmpty())
        Snoozes.opened(context, "main")
        Reads.send(context, nod.api, state("{}"))
        assertEquals(1, sent().size)
    }

    @Test
    fun aLostTellingIsRepeatedAndARefusedOneIsNot() {
        Reads.look(mapOf("main" to "2026-01-02T08:00:00.000Z"))
        nod.on("POST /api/chat-reads", "{}", status = 502)
        repeat(2) { Reads.send(context, nod.api, state("{}")) }
        assertEquals(2, sent().size)
        nod.on("POST /api/chat-reads", "{}", status = 403)
        repeat(2) { Reads.send(context, nod.api, state("{}")) }
        assertEquals(3, sent().size)
    }

    @Test
    fun theFirstStartTrustsTheServerAndTellsNothingItOnlyAssumes() {
        val here = state("""{"main":"2026-01-01T08:00:00.000Z"}""")
        Reads.adopt(here)
        assertEquals("the server knows an older time, so there is something new", "2026-01-01T08:00:00.000Z", Reads.seen["main"])
        assertEquals("2026-01-02T09:00:00.000Z", Reads.seen["bot:$ada"])
        Reads.send(context, nod.api, here)
        assertTrue(sent().isEmpty())
    }

    @Test
    fun readingElsewhereClearsTheNotificationHere() {
        Reads.look(mapOf("main" to "2026-01-01T08:00:00.000Z", "bot:$ada" to "2026-01-01T09:00:00.000Z"))
        nod.on("GET /api/state", json("{}", main = "2026-01-01T08:00:00.000Z", bot = "2026-01-01T09:00:00.000Z"))
        NodPoller.poll(context, nod.api, 0, shareReads = true)
        nod.on("GET /api/state", json("{}"))
        NodPoller.poll(context, nod.api, 1, shareReads = true)
        assertEquals(2, children().size)
        nod.on("GET /api/state", json("""{"$ada":"2026-01-02T09:00:00.000Z"}"""))
        NodPoller.poll(context, nod.api, 2, shareReads = true)
        assertEquals("the other chat stays", 1, children().size)
        assertEquals("2026-01-02T09:00:00.000Z", Reads.seen["bot:$ada"])
        assertTrue("it is kept for the next start", seenFile.readText().contains("2026-01-02T09:00:00.000Z"))
    }

    @Test
    fun whatWasReadBeforeItGotHereMakesNoNotification() {
        for ((round, share) in listOf(true, false).withIndex()) {
            clean()
            nod.on("GET /api/state", json("{}", main = "2026-01-01T08:00:00.000Z", bot = "2026-01-01T09:00:00.000Z"))
            NodPoller.poll(context, nod.api, round, shareReads = share)
            nod.on("GET /api/state", json("""{"main":"2026-01-02T08:00:00.000Z"}"""))
            NodPoller.poll(context, nod.api, round, shareReads = share)
            assertEquals(if (share) 1 else 2, children().size)
        }
    }

    // The buttons

    private fun post(vararg items: PendingNotification) = items.forEach {
        NotificationPoster.post(context, NotificationDecision(listOf(it), SeenState()), contentOverride = saved.notificationContent)
    }

    private fun message(id: String, at: String) =
        PendingNotification(NotificationKind.MESSAGE, id, ada, "Tea at $id", helperName = "Ada", at = at)

    private fun press(notification: Notification, title: String) {
        val pending = shadowOf(notification.actions.single { it.title.toString() == title }.actionIntent)
        assertTrue(pending.isBroadcast)
        assertTrue(pending.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertEquals(ShadeReceiver::class.java.name, pending.savedIntent.component?.className)
        ShadeReceiver().act(context, pending.savedIntent)
    }

    @Test
    fun aMessageOffersReplyReadAndTheClock() {
        post(message("m1", "2026-01-02T09:00:00.000Z"))
        val actions = children().single().actions
        assertEquals(listOf("Reply", "Read", "Later"), actions.map { it.title.toString() })
        assertTrue(actions.all { it.isAuthenticationRequired })
        assertTrue(children().single().publicVersion?.actions.isNullOrEmpty())
    }

    @Test
    fun readClearsTheWholeChatAndPlansTheTelling() {
        post(message("m2", "2026-01-02T09:05:00.000Z"), message("m1", "2026-01-02T09:00:00.000Z"))
        val older = children().single { it.extras.getString(Notification.EXTRA_TEXT) == "Tea at m1" }
        press(older, "Read")
        assertTrue(children().isEmpty())
        assertEquals("as far as the newest one that is up", "2026-01-02T09:05:00.000Z", Reads.seen["bot:$ada"])
        val job = context.getSystemService(JobScheduler::class.java).getPendingJob(ReadsJob.JOB_ID)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, job?.networkType)
    }

    @Test
    fun readStaysOnThePhoneWhenTheOwnerWantsThat() {
        saved = saved.copy(shareReads = false)
        post(message("m1", "2026-01-02T09:00:00.000Z"))
        press(children().single(), "Read")
        assertNull(context.getSystemService(JobScheduler::class.java).getPendingJob(ReadsJob.JOB_ID))
        assertEquals("2026-01-02T09:00:00.000Z", Reads.seen["bot:$ada"])
    }

    @Test
    fun theClockPutsTheChatAwayForTheChosenTime() {
        saved = saved.copy(snoozeTime = SnoozeTime.QUARTER)
        post(message("m1", "2026-01-02T09:00:00.000Z"))
        val before = System.currentTimeMillis()
        press(children().single(), "Later")
        assertTrue(children().isEmpty())
        val mark = Snoozes.marks.getValue(ada)
        assertTrue(mark.until in before + 15 * 60_000..System.currentTimeMillis() + 15 * 60_000)
        assertEquals("Ada", mark.name)
        assertEquals("Tea at m1", mark.line)
        Reads.send(context, nod.api, state("{}"))
        assertTrue("not read yet", sent().isEmpty())
        // The reminder can be put off again, or be done with.
        Snoozes.ring(context, now = mark.until)
        assertEquals(listOf("Read", "Later"), children().single().actions.map { it.title.toString() })
        press(children().single(), "Read")
        assertTrue(children().isEmpty())
        assertTrue(Snoozes.marks.isEmpty())
    }

    @Test
    fun theClockKeepsNoWordsThatTheNotificationHides() {
        saved = saved.copy(notificationContent = NotificationContent.HIDDEN)
        post(message("m1", "2026-01-02T09:00:00.000Z"))
        val button = shadowOf(children().single().actions.last().actionIntent).savedIntent
        assertEquals(setOf(QuickReplyLogic.EXTRA_CHAT_ID, QuickReplyLogic.EXTRA_ITEM_ID), button.extras!!.keySet())
        assertFalse(children().single().extras.toString().contains("Tea"))
        press(children().single(), "Later")
        assertFalse(snoozeFile.readText().contains("Ada") || snoozeFile.readText().contains("Tea"))
    }

    @Test
    fun wordsTakenAwayLeaveNoneBehindForTheClock() {
        post(message("m1", "2026-01-02T09:00:00.000Z"))
        assertTrue(children().single().extras.let { bundle -> bundle.keySet().any { bundle.getString(it) == "Tea at m1" } })
        NotificationPoster.takeTextAway(context)
        val bare = children().single()
        val left = bare.extras.keySet().filter { "${bare.extras.getCharSequence(it)}".let { word -> "Tea" in word || "Ada" in word } }
        assertEquals(emptyList<String>(), left)
        press(bare, "Later")
        assertEquals("", Snoozes.marks.getValue(ada).line)
        assertEquals("the time stays", "2026-01-02T09:00:00.000Z", Reads.seen["bot:$ada"])
    }

    @Test
    fun aChatPutAwayWhileAnotherIsToldIsNotTold() {
        Reads.look(mapOf("main" to "2026-01-02T08:00:00.000Z", "bot:$ada" to "2026-01-02T09:00:00.000Z"))
        nod.on("POST /api/chat-reads") {
            Snoozes.set(context, ada, SnoozeLogic.unread)
            HttpResponse(200, emptyMap(), """{"moved":true}""")
        }
        Reads.send(context, nod.api, state("{}"))
        assertFalse(Reads.owing)
        assertEquals(listOf("main"), sent().map { it.first })
    }

    @Test
    fun onlyTheAppsOwnAddressesCount() {
        val uri = QuickReplyLogic.shadeUri(7, ada, "m1", ShadeAction.READ)
        assertEquals(ShadeAction.READ to ada, QuickReplyLogic.shade(uri, ada, "m1"))
        assertNull(QuickReplyLogic.shade(uri, "main", "m1"))
        assertNull(QuickReplyLogic.shade(uri, ada, "m2"))
        assertNull(QuickReplyLogic.shade(uri.replace("/read", "/approve"), ada, "m1"))
        assertNull(QuickReplyLogic.shade(null, ada, "m1"))
        ShadeReceiver().act(context, Intent())
        val info = context.packageManager.getReceiverInfo(android.content.ComponentName(context, ShadeReceiver::class.java), 0)
        assertFalse(info.exported)
    }

    // The settings

    @Test
    fun theChosenTimesFitTheClock() {
        val zone = ZoneId.of("Europe/Berlin")
        fun at(time: SnoozeTime, hour: Int, minute: Int = 0): String {
            val now: Instant = ZonedDateTime.of(2026, 3, 27, hour, minute, 0, 0, zone).toInstant()
            return SnoozeLogic.at(time, now, zone).atZone(zone).toLocalDateTime().toString()
        }
        assertEquals("2026-03-27T10:15", at(SnoozeTime.QUARTER, 10))
        assertEquals("2026-03-27T10:30", at(SnoozeTime.HALF, 10))
        assertEquals("2026-03-27T11:00", at(SnoozeTime.HOUR, 10))
        assertEquals("2026-03-27T13:00", at(SnoozeTime.THREE_HOURS, 10))
        assertEquals("2026-03-27T18:00", at(SnoozeTime.EVENING, 10))
        assertEquals("this evening is over", "2026-03-28T18:00", at(SnoozeTime.EVENING, 21))
        assertEquals("2026-03-28T08:00", at(SnoozeTime.MORNING, 10))
        assertEquals("before the night is over", "2026-03-27T08:00", at(SnoozeTime.MORNING, 1))
    }

    @Test
    fun theSettingsSurvive() {
        val chosen = AppSettings(snoozeTime = SnoozeTime.EVENING, shareReads = false)
        val back = SettingsCodec.decode(SettingsCodec.encode(chosen))!!
        assertEquals(SnoozeTime.EVENING, back.snoozeTime)
        assertFalse(back.shareReads)
        val old = SettingsCodec.decode(JSONObject(SettingsCodec.encode(chosen)).apply { remove("snoozeTime"); remove("shareReads") }.toString())!!
        assertEquals(SnoozeTime.HOUR, old.snoozeTime)
        assertTrue(old.shareReads)
    }

    @Test
    fun aServerThatIsAwayLosesNothing() {
        nod.on("POST /api/chat-reads") { throw java.io.IOException("away") }
        Reads.look(mapOf("main" to "2026-01-02T08:00:00.000Z"))
        Reads.send(context, nod.api, state("{}"))
        assertTrue(Reads.owing)
        nod.on("POST /api/chat-reads") { HttpResponse(200, emptyMap(), """{"moved":true}""") }
        Reads.send(context, nod.api, state("{}"))
        assertEquals(2, sent().size)
        assertFalse(Reads.owing)
    }

    @Test
    fun oneThatGotThroughDoesNotHideAnotherThatDidNot() {
        val both = state("{}")
        Reads.look(mapOf("main" to "2026-01-02T08:00:00.000Z", "bot:$ada" to "2026-01-02T09:00:00.000Z"))
        nod.on("POST /api/chat-reads") { request ->
            if ("main" in request.body!!.toString(Charsets.UTF_8)) {
                // A second round runs meanwhile, and its telling arrives.
                Reads.send(context, nod.api, both)
                throw java.io.IOException("away")
            }
            HttpResponse(200, emptyMap(), """{"moved":true}""")
        }
        Reads.send(context, nod.api, both)
        assertTrue(Reads.owing)
        // Another device was quicker: nothing is left to tell.
        Reads.send(context, nod.api, state("""{"main":"2026-01-02T08:00:00.000Z","$ada":"2026-01-02T09:00:00.000Z"}"""))
        assertFalse(Reads.owing)
    }
}
