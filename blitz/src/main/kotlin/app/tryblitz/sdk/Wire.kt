package app.tryblitz.sdk

import org.json.JSONArray
import org.json.JSONObject

/**
 * What is sent to Blitz, and how its answer is read.
 *
 *     POST <endpoint>/api/sdk/events
 *     { key, install, platform: "android", click?, code?, device?, proof?, events: [{ type, transaction?, subscription? }] }
 *
 *     200 { results: [...], test, ask? }   one word for each event, in order
 *     400, 401                             it will never be taken: stop sending it
 *     anything else                        send it again later
 *
 * `ask` is how Blitz asks for Google's word that this copy of the app came
 * from Google Play: `{ project, nonce }`, which the SDK hands to the Play
 * Integrity API and sends the answer back as `proof`.
 */
internal object Wire {
    /** At most this many events in one request. Blitz reads no more. */
    const val MOST = 20

    /** An event that keeps coming back unsettled is given up on after this many tries. */
    const val TRIES = 5

    const val PATH = "/api/sdk/events"

    /** What Blitz wants Google to sign: Blitz's Google Cloud project number, and a value made for this request. */
    data class Ask(val project: Long, val nonce: String)

    fun body(key: String, saved: Saved, device: String?, proof: String?, sending: List<Pending>): String {
        val root = JSONObject()
        root.put("key", key)
        root.put("install", saved.install)
        root.put("platform", "android")
        if (saved.click != null) root.put("click", saved.click)
        if (saved.code != null) root.put("code", saved.code)
        if (device != null) root.put("device", device)
        if (proof != null) root.put("proof", proof)
        val events = JSONArray()
        for (item in sending) {
            val one = JSONObject()
            one.put("type", item.type.word)
            if (item.transaction != null) one.put("transaction", item.transaction)
            if (item.subscription != null) one.put("subscription", item.subscription)
            events.put(one)
        }
        root.put("events", events)
        return root.toString()
    }

    /** What became of a send. */
    sealed class Outcome {
        /** Blitz answered: one word for each event sent, and what it wants signed, if anything. */
        data class Answered(val results: List<String>, val ask: Ask? = null) : Outcome()

        /** Blitz will never take these. Drop them. */
        object Refused : Outcome()

        /** Nothing settled. Keep them for next time. */
        object Later : Outcome()
    }

    fun outcome(status: Int, text: String): Outcome = when (status) {
        200 -> try {
            val root = JSONObject(text)
            val words = root.getJSONArray("results")
            val asked = root.optJSONObject("ask")
            val project = asked?.optString("project")?.toLongOrNull()
            val nonce = asked?.optString("nonce").orEmpty()
            Outcome.Answered(
                results = (0 until words.length()).map { words.optString(it) },
                ask = if (project != null && project > 0 && nonce.length in 16..500) Ask(project, nonce) else null,
            )
        } catch (_: Exception) {
            Outcome.Later
        }
        400, 401 -> Outcome.Refused
        else -> Outcome.Later
    }

    /** Whether Blitz answered that it has no proof yet for something sent. */
    fun unproven(outcome: Outcome, sent: Int): Boolean = outcome is Outcome.Answered && (0 until sent).any { outcome.results.getOrNull(it) == "unproven" }

    /**
     * The queue after a send. `sent` is the front of the queue as it was sent.
     * `proving` is true when Google's word is about to be fetched and the same
     * sent again: what is unproven then waits without that counting as a try.
     */
    fun settle(pending: List<Pending>, sent: Int, outcome: Outcome, proving: Boolean = false): List<Pending> {
        val count = minOf(sent, pending.size)
        val rest = pending.drop(count)
        return when (outcome) {
            is Outcome.Refused -> rest
            is Outcome.Later -> pending
            is Outcome.Answered -> {
                val kept = pending.take(count).mapIndexedNotNull { index, item ->
                    // "unproven": Google's word wasn't to hand yet. "failed": Blitz's fault.
                    // Both may go through another time; every other word is final.
                    val word = outcome.results.getOrNull(index) ?: "failed"
                    if (word != "unproven" && word != "failed") return@mapIndexedNotNull null
                    if (proving && word == "unproven") return@mapIndexedNotNull item
                    val again = item.copy(tries = item.tries + 1)
                    if (again.tries < TRIES) again else null
                }
                kept + rest
            }
        }
    }
}
