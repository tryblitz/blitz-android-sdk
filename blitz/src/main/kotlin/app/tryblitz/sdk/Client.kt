package app.tryblitz.sdk

/** What Google Play said when asked what this install came from. */
internal sealed class Referred {
    /** Play answered. `text` is the referrer as the link carried it; empty when the install came from no link. */
    data class Answered(val text: String) : Referred()

    /** Play couldn't be reached this time. It is asked again on a later launch. */
    object Unreachable : Referred()
}

/**
 * The part that does the work: remembers where this install came from, queues
 * what there is to tell, and tells Blitz. Everything that touches the phone is
 * handed in, so the tests run it as it is.
 *
 * It is not safe to call from two threads at once: `Blitz` runs it on one
 * thread of its own.
 */
internal class Client(
    private val key: String,
    private val keeping: Keeping,
    /** Sends a body to Blitz and hands back the status and the answer's text. Throws when Blitz can't be reached. */
    private val send: (String) -> Pair<Int, String>,
    /** Google's signed word that this copy came from Google Play, for what Blitz asked to have signed. Null when it can't be had. */
    private val proof: (Wire.Ask) -> String?,
    /** A value that stays the same for this app on this phone across reinstalls, so one phone is one install. */
    private val device: String? = null,
    private val log: (String) -> Unit = {},
    /** A clock that only goes forward, in milliseconds. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    var saved: Saved = keeping.load() ?: Saved.fresh()
        private set

    /** Nothing is sent until the first look for a tap is over, so an install never goes out ahead of what it came from. */
    private var ready = false

    /**
     * When Google Play last couldn't vouch for this copy, on this launch. For
     * a while after, it isn't asked again and what waits on its word isn't
     * counted as tried: an app is opened, signed up in and brought to the front
     * within seconds, and Play is often not ready that soon after an install.
     */
    private var refusedAt: Long? = null

    private fun keep(next: Saved) {
        saved = next
        keeping.save(next)
    }

    /**
     * The first thing done on every launch. `referrer` is asked for only until
     * Google Play has answered once: it hands back what the install came from.
     */
    fun start(referrer: () -> Referred) {
        var next = saved
        var found: String? = null
        if (!next.looked && !next.off) {
            when (val said = referrer()) {
                is Referred.Answered -> {
                    found = Token.referrer(said.text)
                    next = next.copy(looked = true)
                }
                is Referred.Unreachable -> {
                    // Asked again next launch, a few times: after that the install is nobody's.
                    next = next.copy(looks = next.looks + 1, looked = next.looks + 1 >= LOOKS)
                }
            }
        }
        val hadNothing = next.click == null && next.code == null
        if (found != null && next.click == null) {
            next = next.copy(click = found)
            log("came from a creator's link")
        }
        if (!next.announced) {
            next = (next.queue(Pending(Pending.Kind.INSTALL)) ?: next).copy(announced = true)
        } else if (found != null && hadNothing) {
            // Play answered on a later launch: the install is told again, with what it came from.
            next = next.queue(Pending(Pending.Kind.INSTALL)) ?: next
        }
        keep(next)
        ready = true
        flush()
    }

    /** A link that opened the app. True if it named a tap. */
    fun came(from: String): Boolean {
        val click = Token.click(from) ?: return false
        val hadNothing = saved.click == null && saved.code == null
        var next = if (saved.click == null) saved.copy(click = click) else saved
        if (hadNothing && next.announced) next = next.queue(Pending(Pending.Kind.INSTALL)) ?: next
        keep(next)
        flush()
        return true
    }

    /** A creator's code the person typed. True if it could be one. */
    fun typed(code: String): Boolean {
        val tidy = Token.code(code) ?: return false
        val hadNothing = saved.click == null && saved.code == null
        var next = saved.copy(code = tidy)
        if (hadNothing && next.announced) next = next.queue(Pending(Pending.Kind.INSTALL)) ?: next
        keep(next)
        flush()
        return true
    }

    fun signedUp() {
        keep(saved.queue(Pending(Pending.Kind.SIGNUP)) ?: saved)
        flush()
    }

    /**
     * A purchase. `id` is Google Play's order id for it (a renewal has one of
     * its own), so the same one is not told twice; `token` is its purchase token.
     */
    fun bought(id: String, token: String, subscription: Boolean?) {
        if (saved.off || id in saved.told) return
        val queued = saved.queue(Pending(Pending.Kind.PURCHASE, transaction = token, subscription = subscription)) ?: return
        keep(queued.tell(id))
        flush()
    }

    fun turn(off: Boolean) {
        keep(if (off) saved.copy(off = true, pending = emptyList()) else saved.copy(off = false))
        if (!off) flush()
    }

    /** Tell Blitz what is waiting. Safe to call at any time. */
    fun flush() {
        if (!ready || saved.off || saved.pending.isEmpty()) return
        var signed: String? = null
        var asked = false
        val resting = refusedAt?.let { now() - it < REST_MS } == true
        // A few requests in a row, so a long queue empties without one launch sending without end.
        repeat(ROUNDS) {
            val batch = saved.pending.take(Wire.MOST)
            if (batch.isEmpty() || saved.off) return
            val outcome = try {
                val (status, text) = send(Wire.body(key, saved, device, signed, batch))
                if (status == 401) log("Blitz didn't know this app key. Copy it again from Connections in the Blitz dashboard.")
                Wire.outcome(status, text)
            } catch (_: Exception) {
                Wire.Outcome.Later
            }
            if (outcome is Wire.Outcome.Answered) {
                log("told Blitz: " + batch.mapIndexed { index, item -> "${item.type.word} ${outcome.results.getOrNull(index) ?: "failed"}" }.joinToString(", "))
            }
            // Blitz wants Google's word first. Fetch it once, and send what is unproven again with it.
            val ask = (outcome as? Wire.Outcome.Answered)?.ask
            val wanted = ask != null && Wire.unproven(outcome, batch.size)
            if (ask != null && wanted && !asked && !resting) {
                asked = true
                signed = try {
                    proof(ask)
                } catch (_: Exception) {
                    null
                }
                if (signed != null) {
                    keep(saved.copy(pending = Wire.settle(saved.pending, batch.size, outcome, proving = true)))
                    return@repeat
                }
                refusedAt = now()
                log("Google Play couldn't vouch for this copy of the app just now")
            }
            // Whatever was queued while the send was away stays behind the batch, so the front is still the batch.
            // While Google is being left alone, what waits on its word waits without that counting as a try.
            keep(saved.copy(pending = Wire.settle(saved.pending, batch.size, outcome, proving = wanted && resting)))
            if (outcome is Wire.Outcome.Later) return
            if (wanted && resting) return
            if (outcome is Wire.Outcome.Answered && saved.pending.any { it.tries > 0 }) return
        }
    }

    private companion object {
        /** How many launches Google Play is asked on before giving up on what the install came from. */
        const val LOOKS = 3
        const val ROUNDS = 4

        /** How long Google Play is left alone after it couldn't vouch for this copy. A new launch asks again at once. */
        const val REST_MS = 10 * 60_000L
    }
}
