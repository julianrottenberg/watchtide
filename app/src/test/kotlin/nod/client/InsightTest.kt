package nod.client

import java.io.File
import java.util.Locale
import nod.client.model.InsightParser
import nod.client.model.SetupParser
import nod.client.model.UsageCursor
import nod.client.model.VaultDeed
import nod.client.net.ApiException
import nod.client.net.commandRun
import nod.client.net.spending
import nod.client.net.vaultUses
import nod.client.ui.amountOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Spending by kind, uses of the vault and the print of a command. */
@RunWith(RobolectricTestRunner::class)
class InsightTest {
    @Test
    fun workWithAModelOfItsOwnBelongsToItsKind() {
        val nod = FakeNod()
        nod.on(
            "GET /api/usage/work",
            """{"lanes":{"chat":{"agentUsd":1,"otherUsd":0.5},"schedule":{"agentUsd":2,"otherUsd":0},"background":{"agentUsd":0,"otherUsd":0}},
               "schedules":{"s1":{"agentUsd":3,"otherUsd":1}},"tasks":{"t1":{"agentUsd":0.5,"otherUsd":0.25}},"own":[{"kind":"schedule","agentUsd":1,"otherUsd":1}]}""",
        )
        val found = nod.api.spending()
        assertEquals(1.5, found.chatUsd, 0.001)
        assertEquals(4.0, found.scheduleUsd, 0.001)
        assertEquals(5.5, found.totalUsd, 0.001)
        assertEquals(4.0, found.schedules.getValue("s1"), 0.001)
        assertEquals(0.75, found.tasks.getValue("t1"), 0.001)
        assertEquals(0.0, InsightParser.spending(JSONObject()).totalUsd, 0.0)
    }

    @Test
    fun usesOfTheVaultAreReadAndUnknownOnesLeftOut() {
        val nod = FakeNod()
        nod.on(
            "GET /api/vault/activity",
            """{"week":{"signIns":2,"payments":1,"held":0},"entries":[
               {"id":"a1","at":"2026-01-02T08:00:00Z","action":"card","origin":"https://www.shop.example.org/pay","itemKind":"card","amount":{"minor":1250,"currency":"EUR"},"task":"Buy","reason":"payment"},
               {"id":"a2","at":"2026-01-02T07:00:00Z","action":"something_new","origin":"https://example.org","task":""}],
               "next":{"at":"2026-01-01T00:00:00Z","id":"a3"}}""",
        )
        val uses = nod.api.vaultUses()
        val use = uses.entries.single()
        assertEquals(VaultDeed.CARD, use.deed)
        assertEquals("shop.example.org", use.host)
        assertEquals("€12.50", amountOf(use, Locale.US))
        assertNull(amountOf(use.copy(currency = "nothing"), Locale.US))
        assertEquals("¥1,250", amountOf(use.copy(currency = "JPY"), Locale.US))
        assertEquals(UsageCursor("2026-01-01T00:00:00Z", "a3"), uses.next)
        val hidden = InsightParser.vaultUses(JSONObject("""{"entries":[{"id":"a4","action":"card","origin":"https://shop\u202e.example.org","task":"B\u202euy"}]}""")).entries.single()
        assertEquals("shop.example.org", hidden.host)
        assertFalse('\u202e' in hidden.task)
    }

    /** Another program or page may have written what Nod reports as its action. */
    @Test
    fun hiddenCharactersInActionsAreMarked() {
        val hidden = "a\\u202eb"
        val usage = SetupParser.usage(
            JSONObject("""{"week":{},"month":{},"entries":[{"id":"u1","at":"2026-01-02T08:00:00Z","title":"$hidden","source":"chat","actions":[{"text":"$hidden"}]}]}"""),
        )
        assertFalse('\u202e' in usage.page.entries.single().title)
        val step = SetupParser.usageSteps(
            JSONObject("""{"total":1,"steps":[{"at":"2026-01-02T08:00:00Z","kind":"command","title":"$hidden","because":{"kind":"message","text":"$hidden"},"command":{"id":"c1","command":"$hidden"}}]}"""),
        ).toString()
        assertFalse('\u202e' in step)
    }

    @Test
    fun aCommandSaysHowItEnded() {
        val nod = FakeNod()
        nod.on("GET /api/trust/commands/c1", """{"command":{"id":"c1","command":"ls","state":"finished","exitCode":0,"output":"a\nb"}}""")
        val run = nod.api.commandRun("c1")
        assertEquals("a\nb", run.output)
        assertEquals(0, run.exitCode)
        assertFalse(run.running || run.failed)
        assertTrue(InsightParser.command(JSONObject("""{"command":{"state":"running","exitCode":null}}""")).let { it.running && it.exitCode == null })
        assertThrows(ApiException::class.java) { nod.api.commandRun("../state") }
    }

    /** The document that says what the app asks of Nod must not fall behind the door. */
    @Test
    fun everyRouteOfTheDoorIsInTheDocument() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "door/routes.go").isFile }
        fun routesIn(path: String) = Regex("(?m)^(GET|POST|PUT|PATCH|DELETE) /api/\\S+$").findAll(File(root, path).readText()).map { it.value }.toList()
        val routes = routesIn("door/routes.go")
        assertTrue(routes.size > 80)
        assertEquals(routes.joinToString("\n"), routesIn("docs/app/nod-api.md").joinToString("\n"))
    }
}
