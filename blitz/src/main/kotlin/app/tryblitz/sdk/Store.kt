package app.tryblitz.sdk

import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** One thing waiting to be told to Blitz. */
internal data class Pending(
    val type: Kind,
    /** For a purchase: Google Play's purchase token. */
    val transaction: String? = null,
    /** For a purchase: whether it is a subscription, where that is known. */
    val subscription: Boolean? = null,
    /** How many times it has been sent and not settled. */
    val tries: Int = 0,
) {
    enum class Kind(val word: String) {
        INSTALL("install"),
        SIGNUP("signup"),
        PURCHASE("purchase"),
    }
}

/**
 * What this copy of the app remembers between launches. It lives in the app's
 * own storage, is left out of backups, and goes when the app is deleted.
 */
internal data class Saved(
    /** A random id this copy of the app made for itself. No other app can see it. */
    val install: String,
    /** When the app was first opened with the SDK in it, in milliseconds. Nothing bought before then is told. */
    val since: Long,
    /** The tap this install came from, if one was found. */
    val click: String? = null,
    /** The creator's code somebody typed, if any. */
    val code: String? = null,
    /** Whether Google Play has been asked what this install came from, and answered. */
    val looked: Boolean = false,
    /** How many times Google Play was asked and couldn't be reached. */
    val looks: Int = 0,
    /** Whether the install has been queued. */
    val announced: Boolean = false,
    /** Whether the person has turned reporting off. */
    val off: Boolean = false,
    val pending: List<Pending> = emptyList(),
    /** Google Play's order ids of purchases already told, so none is told twice. */
    val told: List<String> = emptyList(),
) {
    /**
     * Queue something. Null if it is already waiting, or the queue is full: an
     * app left offline for a year should not send a year at once.
     */
    fun queue(item: Pending): Saved? {
        if (item.type != Pending.Kind.PURCHASE && pending.any { it.type == item.type }) return null
        if (item.transaction != null && pending.any { it.transaction == item.transaction }) return null
        if (pending.size >= QUEUE) return null
        return copy(pending = pending + item)
    }

    /** Note a purchase as told. */
    fun tell(id: String): Saved = if (id in told) this else copy(told = (told + id).takeLast(TOLD))

    fun json(): String {
        val root = JSONObject()
        root.put("install", install)
        root.put("since", since)
        if (click != null) root.put("click", click)
        if (code != null) root.put("code", code)
        root.put("looked", looked)
        root.put("looks", looks)
        root.put("announced", announced)
        root.put("off", off)
        val queue = JSONArray()
        for (item in pending) {
            val one = JSONObject()
            one.put("type", item.type.word)
            if (item.transaction != null) one.put("transaction", item.transaction)
            if (item.subscription != null) one.put("subscription", item.subscription)
            one.put("tries", item.tries)
            queue.put(one)
        }
        root.put("pending", queue)
        root.put("told", JSONArray(told))
        return root.toString()
    }

    companion object {
        private const val QUEUE = 50
        private const val TOLD = 200

        fun fresh(now: Long = System.currentTimeMillis()): Saved = Saved(install = UUID.randomUUID().toString().lowercase(), since = now)

        /** What was kept, read back. Null for anything that isn't ours: the app then starts over as a fresh install. */
        fun read(text: String): Saved? = try {
            val root = JSONObject(text)
            val install = root.getString("install")
            if (!Regex("^[0-9a-f-]{16,64}$").matches(install)) {
                null
            } else {
                val queue = root.optJSONArray("pending") ?: JSONArray()
                val pending = (0 until queue.length()).mapNotNull { index ->
                    val one = queue.optJSONObject(index) ?: return@mapNotNull null
                    val kind = Pending.Kind.entries.firstOrNull { it.word == one.optString("type") } ?: return@mapNotNull null
                    Pending(
                        type = kind,
                        transaction = if (one.has("transaction")) one.getString("transaction") else null,
                        subscription = if (one.has("subscription")) one.getBoolean("subscription") else null,
                        tries = one.optInt("tries", 0),
                    )
                }
                val told = root.optJSONArray("told") ?: JSONArray()
                Saved(
                    install = install,
                    since = root.getLong("since"),
                    click = if (root.has("click")) root.getString("click") else null,
                    code = if (root.has("code")) root.getString("code") else null,
                    looked = root.optBoolean("looked", false),
                    looks = root.optInt("looks", 0),
                    announced = root.optBoolean("announced", false),
                    off = root.optBoolean("off", false),
                    pending = pending,
                    told = (0 until told.length()).map { told.getString(it) },
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}

/** Where `Saved` is kept. An interface so the tests can keep it in memory. */
internal interface Keeping {
    fun load(): Saved?
    fun save(saved: Saved)
}

/**
 * Kept as one small file in the app's no-backup folder. Android's backup would
 * otherwise hand one phone's install id to the person's next phone, and that
 * phone's install would look like one already told.
 */
internal class FileKeeping(folder: File) : Keeping {
    private val file = File(folder, "app.tryblitz.sdk.v1.json")

    override fun load(): Saved? = try {
        if (file.exists()) Saved.read(file.readText()) else null
    } catch (_: Exception) {
        null
    }

    override fun save(saved: Saved) {
        try {
            // Written beside it and moved into place, so a crash halfway leaves the old one whole.
            val next = File(file.parentFile, file.name + ".new")
            next.writeText(saved.json())
            if (!next.renameTo(file)) {
                file.writeText(saved.json())
                next.delete()
            }
        } catch (_: Exception) {
            // Nothing kept this time: the next change tries again.
        }
    }
}
