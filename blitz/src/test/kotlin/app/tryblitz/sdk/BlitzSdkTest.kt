package app.tryblitz.sdk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class MemoryKeeping(var kept: Saved? = null) : Keeping {
    override fun load(): Saved? = kept
    override fun save(saved: Saved) {
        kept = saved
    }
}

/** Stands in for Blitz: remembers what it was sent and answers as told. */
internal class Server {
    val sent = mutableListOf<JSONObject>()
    var status = 200
    var words: List<String>? = null

    /** What Blitz asks to have signed, until a request arrives with proof. */
    var ask: Wire.Ask? = null

    fun take(body: String): Pair<Int, String> {
        val read = JSONObject(body)
        sent += read
        if (status != 200) return status to """{"error":"no"}"""
        val events = read.getJSONArray("events")
        val proven = read.has("proof")
        val results = words ?: (0 until events.length()).map { index ->
            val type = events.getJSONObject(index).getString("type")
            if (ask != null && !proven && type != "purchase") "unproven" else "recorded"
        }
        val answer = JSONObject().put("results", JSONArray(results)).put("test", false)
        if (ask != null && !proven) answer.put("ask", JSONObject().put("project", ask!!.project.toString()).put("nonce", ask!!.nonce))
        return 200 to answer.toString()
    }
}

private const val KEY = "blitz_app_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaabbbbbbbbbbbbbbbb"
private const val CLICK = "0123456789abcdef0123"
private const val DEVICE = "00112233445566778899aabbccddeeff"
private val NOTHING = { Referred.Answered("") }

private fun client(keeping: MemoryKeeping, server: Server, now: () -> Long = { 0 }, proof: (Wire.Ask) -> String? = { "signed.by.google" }) =
    Client(key = KEY, keeping = keeping, send = { server.take(it) }, proof = proof, device = DEVICE, now = now)

private fun types(body: JSONObject): List<String> = body.getJSONArray("events").let { events -> (0 until events.length()).map { events.getJSONObject(it).getString("type") } }

class TokenTest {
    @Test
    fun findsTheTapInALink() {
        assertEquals(CLICK, Token.click("https://link.tryblitz.app/x/ab12cd34?blitz_click=$CLICK"))
        assertEquals(CLICK, Token.click("myapp://open?a=1&blitz_click=${CLICK.uppercase()}&b=2"))
        assertEquals(CLICK, Token.click("blitz_click=$CLICK"))
    }

    @Test
    fun findsTheTapInAPlayReferrer() {
        assertEquals(CLICK, Token.referrer("blitz_click=$CLICK"))
        assertEquals(CLICK, Token.referrer("utm_source=tiktok&blitz_click=$CLICK&utm_medium=video"))
        // One that arrives still encoded.
        assertEquals(CLICK, Token.referrer("blitz_click%3D$CLICK"))
        assertEquals(CLICK, Token.referrer("utm_source%3Dtiktok%26blitz_click%3D$CLICK"))
        // What Play says when the install came from no link at all.
        assertNull(Token.referrer("utm_source=google-play&utm_medium=organic"))
        assertNull(Token.referrer(""))
        assertNull(Token.referrer("%E0%A4%A"))
    }

    @Test
    fun leavesEverythingElseAlone() {
        assertNull(Token.click("https://example.com/?q=shoes"))
        assertNull(Token.click("my password is hunter2"))
        // Too short, too long, not hex, and a name that only ends the same way.
        assertNull(Token.click("?blitz_click=0123456789abcdef012"))
        assertNull(Token.click("?blitz_click=${CLICK}0"))
        assertNull(Token.click("?blitz_click=0123456789abcdefghij"))
        assertNull(Token.click("?not_blitz_click=$CLICK"))
        assertNull(Token.click("x".repeat(3_000) + "?blitz_click=$CLICK"))
    }

    @Test
    fun codes() {
        assertEquals("MAYA20", Token.code("  MAYA20 \n"))
        assertNull(Token.code("no"))
        assertNull(Token.code("two words"))
        assertNull(Token.code("a".repeat(41)))
    }

    @Test
    fun appKeys() {
        assertTrue(Token.isAppKey(KEY))
        assertFalse(Token.isAppKey("blitz_sk_live_abc"))
        assertFalse(Token.isAppKey("blitz_app_short"))
    }
}

class WireTest {
    @Test
    fun readsAnswers() {
        assertEquals(Wire.Outcome.Answered(listOf("recorded")), Wire.outcome(200, """{"results":["recorded"],"test":false}"""))
        assertEquals(
            Wire.Outcome.Answered(listOf("unproven"), Wire.Ask(123456789012, "a".repeat(40))),
            Wire.outcome(200, """{"results":["unproven"],"test":false,"ask":{"project":"123456789012","nonce":"${"a".repeat(40)}"}}"""),
        )
        // An ask that can't be handed to Google is as good as none.
        assertEquals(Wire.Outcome.Answered(listOf("unproven")), Wire.outcome(200, """{"results":["unproven"],"ask":{"project":"abc","nonce":"short"}}"""))
        assertEquals(Wire.Outcome.Later, Wire.outcome(200, "<html>"))
        assertEquals(Wire.Outcome.Refused, Wire.outcome(400, ""))
        assertEquals(Wire.Outcome.Refused, Wire.outcome(401, ""))
        assertEquals(Wire.Outcome.Later, Wire.outcome(503, ""))
        assertEquals(Wire.Outcome.Later, Wire.outcome(0, ""))
    }

    @Test
    fun settlesTheQueue() {
        val queue = listOf(Pending(Pending.Kind.INSTALL), Pending(Pending.Kind.SIGNUP), Pending(Pending.Kind.PURCHASE, transaction = "t"))
        // Final words drop an event; "unproven" and "failed" keep it for another go.
        assertEquals(
            listOf(Pending(Pending.Kind.INSTALL, tries = 1), Pending(Pending.Kind.PURCHASE, transaction = "t")),
            Wire.settle(queue, 2, Wire.Outcome.Answered(listOf("unproven", "duplicate"))),
        )
        assertEquals(emptyList<Pending>(), Wire.settle(queue, 3, Wire.Outcome.Answered(listOf("recorded", "test", "unmatched"))))
        assertEquals(emptyList<Pending>(), Wire.settle(queue, 3, Wire.Outcome.Refused))
        assertEquals(queue, Wire.settle(queue, 3, Wire.Outcome.Later))
        // A short answer leaves the rest to try again, and nothing is tried for ever.
        assertEquals(listOf(Pending.Kind.SIGNUP, Pending.Kind.PURCHASE), Wire.settle(queue, 2, Wire.Outcome.Answered(listOf("recorded"))).map { it.type })
        assertEquals(emptyList<Pending>(), Wire.settle(listOf(Pending(Pending.Kind.INSTALL, tries = Wire.TRIES - 1)), 1, Wire.Outcome.Answered(listOf("failed"))))
        // While Google's word is being fetched, waiting for it is not a try.
        assertEquals(
            listOf(Pending(Pending.Kind.INSTALL), Pending(Pending.Kind.PURCHASE, transaction = "t")),
            Wire.settle(queue, 2, Wire.Outcome.Answered(listOf("unproven", "recorded")), proving = true),
        )
    }
}

class StoreTest {
    @Test
    fun whatIsKeptReadsBackTheSame() {
        val saved = Saved.fresh(now = 1_700_000_000_000)
            .copy(click = CLICK, code = "MAYA20", looked = true, looks = 2, announced = true, told = listOf("GPA.1", "GPA.1..0"))
            .queue(Pending(Pending.Kind.SIGNUP))!!
            .queue(Pending(Pending.Kind.PURCHASE, transaction = "token", subscription = true, tries = 2))!!
        assertEquals(saved, Saved.read(saved.json()))
        // A fresh one, with nothing in it yet.
        val fresh = Saved.fresh(now = 5)
        assertEquals(fresh, Saved.read(fresh.json()))
    }

    @Test
    fun anythingElseIsNotOurs() {
        assertNull(Saved.read(""))
        assertNull(Saved.read("{}"))
        assertNull(Saved.read("""{"install":"NOT AN ID","since":1}"""))
    }

    @Test
    fun theQueueHoldsOneOfEachAndStopsAtFifty() {
        var saved = Saved.fresh()
        saved = saved.queue(Pending(Pending.Kind.INSTALL))!!
        assertNull(saved.queue(Pending(Pending.Kind.INSTALL)))
        saved = saved.queue(Pending(Pending.Kind.PURCHASE, transaction = "a"))!!
        assertNull(saved.queue(Pending(Pending.Kind.PURCHASE, transaction = "a")))
        for (index in 0 until 48) saved = saved.queue(Pending(Pending.Kind.PURCHASE, transaction = "t$index"))!!
        assertNull(saved.queue(Pending(Pending.Kind.PURCHASE, transaction = "one too many")))
    }
}

class ClientTest {
    @Test
    fun firstOpenSendsTheInstallWithTheTap() {
        val keeping = MemoryKeeping()
        val server = Server()
        client(keeping, server).start { Referred.Answered("blitz_click=$CLICK") }

        assertEquals(1, server.sent.size)
        val body = server.sent[0]
        assertEquals(KEY, body.getString("key"))
        assertEquals("android", body.getString("platform"))
        assertEquals(CLICK, body.getString("click"))
        assertEquals(DEVICE, body.getString("device"))
        assertEquals(listOf("install"), types(body))
        assertTrue(Regex("^[0-9a-f-]{36}$").matches(body.getString("install")))
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
    }

    @Test
    fun googlesWordIsFetchedWhenBlitzAsksForIt() {
        val keeping = MemoryKeeping()
        val server = Server().apply { ask = Wire.Ask(123456789012, "n".repeat(40)) }
        val asks = mutableListOf<Wire.Ask>()
        client(keeping, server) { asks += it; "signed.by.google" }.start { Referred.Answered("blitz_click=$CLICK") }

        // Once without, then again with what Google signed. The wait was not counted as a try.
        assertEquals(2, server.sent.size)
        assertFalse(server.sent[0].has("proof"))
        assertEquals("signed.by.google", server.sent[1].getString("proof"))
        assertEquals(listOf("install"), types(server.sent[1]))
        assertEquals(listOf(Wire.Ask(123456789012, "n".repeat(40))), asks)
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
    }

    @Test
    fun withoutGooglesWordItIsTriedAgainButNotForEver() {
        val keeping = MemoryKeeping()
        val server = Server().apply { ask = Wire.Ask(123456789012, "n".repeat(40)) }
        var clock = 0L
        val made = client(keeping, server, { clock }) { null }
        made.start(NOTHING)
        assertEquals(listOf(Pending(Pending.Kind.INSTALL, tries = 1)), keeping.kept?.pending)
        // Each time Google is asked again and can't vouch is a try, and after the last the install is let go.
        repeat(10) {
            clock += 11 * 60_000L
            made.flush()
        }
        assertEquals(Wire.TRIES, server.sent.size)
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
        assertFalse(server.sent[0].has("proof"))
    }

    @Test
    fun googleIsLeftAloneForAWhileAfterItCouldNotVouch() {
        val keeping = MemoryKeeping()
        val server = Server().apply { ask = Wire.Ask(123456789012, "n".repeat(40)) }
        var clock = 0L
        var asks = 0
        var vouches = false
        val made = client(keeping, server, { clock }) { asks += 1; if (vouches) "signed.by.google" else null }
        made.start(NOTHING)
        assertEquals(1, asks)

        // Opened, signed up in and brought to the front within seconds: Google isn't asked again, and nothing is counted as tried.
        made.signedUp()
        repeat(5) { made.flush() }
        assertEquals(1, asks)
        assertEquals(listOf(Pending(Pending.Kind.INSTALL, tries = 1), Pending(Pending.Kind.SIGNUP)), keeping.kept?.pending)

        // Ten minutes on Google is asked again, and this time vouches.
        clock += 10 * 60_000L
        vouches = true
        made.flush()
        assertEquals(2, asks)
        assertEquals("signed.by.google", server.sent.last().getString("proof"))
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
    }

    @Test
    fun aNewLaunchAsksGoogleAgainAtOnce() {
        val keeping = MemoryKeeping()
        val server = Server().apply { ask = Wire.Ask(123456789012, "n".repeat(40)) }
        client(keeping, server) { null }.start(NOTHING)
        var asks = 0
        client(keeping, server) { asks += 1; "signed.by.google" }.start(NOTHING)
        assertEquals(1, asks)
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
    }

    @Test
    fun playIsAskedUntilItAnswersOnce() {
        val keeping = MemoryKeeping()
        val server = Server()
        client(keeping, server).start { Referred.Answered("utm_source=google-play&utm_medium=organic") }
        var looks = 0
        // The next launch: same storage, a new client.
        client(keeping, server).start { looks += 1; Referred.Answered("blitz_click=$CLICK") }
        assertEquals(0, looks)
        assertEquals(1, server.sent.size)
        assertFalse(server.sent[0].has("click"))
    }

    @Test
    fun playThatCouldNotBeReachedIsAskedAgainNextLaunch() {
        val keeping = MemoryKeeping()
        val server = Server()
        client(keeping, server).start { Referred.Unreachable }
        assertEquals(1, server.sent.size)
        assertFalse(server.sent[0].has("click"))
        // Next launch Play answers: the install is told again, now with the tap.
        client(keeping, server).start { Referred.Answered("blitz_click=$CLICK") }
        assertEquals(2, server.sent.size)
        assertEquals(CLICK, server.sent[1].getString("click"))
        assertEquals(listOf("install"), types(server.sent[1]))
        // And never asked after that.
        var looks = 0
        client(keeping, server).start { looks += 1; Referred.Unreachable }
        assertEquals(0, looks)
        assertEquals(2, server.sent.size)
    }

    @Test
    fun playIsGivenUpOnAfterThreeLaunches() {
        val keeping = MemoryKeeping()
        val server = Server()
        var looks = 0
        repeat(5) { client(keeping, server).start { looks += 1; Referred.Unreachable } }
        assertEquals(3, looks)
        assertEquals(1, server.sent.size)
    }

    @Test
    fun offlineKeepsTheInstallForNextTime() {
        val keeping = MemoryKeeping()
        val server = Server().apply { status = 503 }
        client(keeping, server).start { Referred.Answered("blitz_click=$CLICK") }
        assertEquals(listOf(Pending.Kind.INSTALL), keeping.kept?.pending?.map { it.type })

        server.status = 200
        client(keeping, server).start(NOTHING)
        assertEquals(2, server.sent.size)
        assertEquals(CLICK, server.sent[1].getString("click"))
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
    }

    @Test
    fun blitzOutOfReachKeepsTheInstallToo() {
        val keeping = MemoryKeeping()
        val made = Client(key = KEY, keeping = keeping, send = { throw java.io.IOException("no network") }, proof = { null })
        made.start(NOTHING)
        assertEquals(listOf(Pending(Pending.Kind.INSTALL)), keeping.kept?.pending)
    }

    @Test
    fun aRefusedKeyStopsTheResends() {
        val keeping = MemoryKeeping()
        val server = Server().apply { status = 401 }
        val made = client(keeping, server)
        made.start(NOTHING)
        made.flush()
        assertEquals(1, server.sent.size)
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
    }

    @Test
    fun nothingGoesOutBeforeTheFirstLook() {
        val keeping = MemoryKeeping()
        val server = Server()
        val made = client(keeping, server)
        made.signedUp()
        assertEquals(0, server.sent.size)
        made.start { Referred.Answered("blitz_click=$CLICK") }
        assertEquals(1, server.sent.size)
        assertEquals(listOf("signup", "install"), types(server.sent[0]))
        assertEquals(CLICK, server.sent[0].getString("click"))
    }

    @Test
    fun aCodeTypedLaterSendsTheInstallAgain() {
        val keeping = MemoryKeeping()
        val server = Server()
        val made = client(keeping, server)
        made.start(NOTHING)
        assertFalse(made.typed("no"))
        assertTrue(made.typed(" MAYA20 "))
        assertEquals(2, server.sent.size)
        assertEquals("MAYA20", server.sent[1].getString("code"))
        assertEquals(listOf("install"), types(server.sent[1]))
        // It already came from somewhere now: a link later changes nothing and sends nothing.
        assertTrue(made.came("myapp://x?blitz_click=$CLICK"))
        assertEquals(2, server.sent.size)
    }

    @Test
    fun aPurchaseIsToldOnceAndEachRenewalOnce() {
        val keeping = MemoryKeeping()
        val server = Server()
        val made = client(keeping, server)
        made.start(NOTHING)
        made.bought("GPA.1111-2222", "token-1", true)
        made.bought("GPA.1111-2222", "token-1", true)
        assertEquals(2, server.sent.size)
        val events = server.sent[1].getJSONArray("events")
        assertEquals(1, events.length())
        assertEquals("purchase", events.getJSONObject(0).getString("type"))
        assertEquals("token-1", events.getJSONObject(0).getString("transaction"))
        assertTrue(events.getJSONObject(0).getBoolean("subscription"))
        // A renewal has an order of its own, under the same token.
        made.bought("GPA.1111-2222..0", "token-1", true)
        assertEquals(3, server.sent.size)
        // And none of it again after a relaunch.
        val next = client(keeping, server)
        next.start(NOTHING)
        next.bought("GPA.1111-2222", "token-1", true)
        next.bought("GPA.1111-2222..0", "token-1", true)
        assertEquals(3, server.sent.size)
        // Where it isn't known whether it is a subscription, nothing is said about it.
        next.bought("GPA.3333-4444", "token-2", null)
        assertFalse(server.sent[3].getJSONArray("events").getJSONObject(0).has("subscription"))
    }

    @Test
    fun offSendsNothingAndForgetsTheQueue() {
        val keeping = MemoryKeeping()
        val server = Server().apply { status = 503 }
        val made = client(keeping, server)
        made.start { Referred.Answered("blitz_click=$CLICK") }
        made.turn(off = true)
        server.status = 200
        made.signedUp()
        made.bought("GPA.1", "token", null)
        made.flush()
        assertEquals(1, server.sent.size)
        assertEquals(listOf(Pending.Kind.SIGNUP), keeping.kept?.pending?.map { it.type })
        // Off before the first open: Play isn't asked at all.
        val fresh = MemoryKeeping(Saved.fresh().copy(off = true))
        var looks = 0
        client(fresh, server).start { looks += 1; Referred.Answered("") }
        assertEquals(0, looks)
        // Back on: what is waiting goes.
        made.turn(off = false)
        assertEquals(2, server.sent.size)
    }

    @Test
    fun aLongQueueGoesInTwenties() {
        var saved = Saved.fresh().copy(looked = true, announced = true)
        for (index in 0 until 45) saved = saved.queue(Pending(Pending.Kind.PURCHASE, transaction = "t$index"))!!
        val keeping = MemoryKeeping(saved)
        val server = Server()
        client(keeping, server).start(NOTHING)
        assertEquals(listOf(20, 20, 5), server.sent.map { types(it).size })
        assertEquals(emptyList<Pending>(), keeping.kept?.pending)
        assertNotNull(keeping.kept)
    }
}
