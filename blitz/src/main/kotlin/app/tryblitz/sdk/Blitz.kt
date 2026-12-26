package app.tryblitz.sdk

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.android.billingclient.api.Purchase
import java.util.concurrent.Executors

/**
 * Blitz for apps: tells Blitz which creator an install, a sign-up or a
 * purchase came from, so the creator is paid for it.
 *
 *     Blitz.configure(this, "blitz_app_…")     // once, in Application.onCreate
 *     Blitz.trackSignUp()                       // when somebody makes an account
 *
 * Purchases made through Google Play are picked up without any code.
 */
object Blitz {
    /** How the SDK behaves. The defaults suit most apps. */
    class Options {
        /** Where Blitz is. Only change it to try the SDK against a server of your own. */
        @JvmField var endpoint: String = "https://tryblitz.app"

        /** Ask Google Play, on the first open, which link this install came from. Nobody is shown anything. */
        @JvmField var readsReferrer: Boolean = true

        /** Pick up Google Play purchases by itself. Turn it off to report each one with `Blitz.track(purchase)`. */
        @JvmField var watchesPurchases: Boolean = true

        /** Write what the SDK does to Logcat, under the tag "Blitz". For while you are putting it in. */
        @JvmField var logs: Boolean = false
    }

    private const val TAG = "Blitz"

    /** How often, at most, Google Play is asked again what was bought when the app comes back to the front. */
    private const val LOOK_EVERY_MS = 60_000L

    // One thread of the SDK's own: nothing here ever waits on the app's main thread, and nothing runs twice at once.
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "Blitz").apply { isDaemon = true } }

    @Volatile private var client: Client? = null
    @Volatile private var purchases: Purchases? = null
    @Volatile private var logs = false
    @Volatile private var looked = 0L

    private fun say(words: String) {
        if (logs) Log.d(TAG, words)
    }

    private fun run(what: (Client) -> Unit) {
        val made = client ?: return
        worker.execute {
            try {
                what(made)
            } catch (problem: Throwable) {
                say("something went wrong: ${problem.message}")
            }
        }
    }

    /**
     * Start the SDK. Call it once, in your `Application.onCreate`. `appKey` is
     * on the Connections page of the Blitz dashboard; it is not a secret.
     */
    @JvmStatic
    @JvmOverloads
    fun configure(context: Context, appKey: String, options: Options = Options()) {
        val app = context.applicationContext
        synchronized(this) {
            if (client != null) return
            logs = options.logs
            if (!Token.isAppKey(appKey)) {
                Log.w(TAG, "That isn't an app key. Copy it from Connections in the Blitz dashboard.")
                return
            }
            val endpoint = options.endpoint
            client = Client(
                key = appKey,
                keeping = FileKeeping(app.noBackupFilesDir),
                send = { body -> Phone.send(endpoint, body) },
                proof = { ask -> Phone.proof(app, ask) },
                device = Phone.device(app),
                log = { say(it) },
            )
        }
        run { made ->
            made.start { if (options.readsReferrer) Phone.referrer(app) else Referred.Answered("") }
            if (options.watchesPurchases) watch(app, made)
        }
        (app as? Application)?.registerActivityLifecycleCallbacks(Front)
    }

    private fun watch(app: Context, made: Client) {
        if (!Purchases.onHand()) {
            say("no Play Billing Library in this app, so there are no purchases to pick up")
            return
        }
        try {
            purchases = Purchases(app, made.saved.since, { id, token, subscription -> run { it.bought(id, token, subscription) } }, { say(it) }).also { it.look() }
            looked = SystemClock.elapsedRealtime()
        } catch (problem: Throwable) {
            // A Billing Library the SDK can't read. Purchases can still be handed over one by one.
            say("couldn't watch purchases with this Play Billing Library (${problem.javaClass.simpleName}). Report them with Blitz.track(purchase).")
        }
    }

    /**
     * Hand over a link that opened the app (an App Link or your own scheme).
     * True if it was a creator's link, so you can tell whether to handle it yourself.
     */
    @JvmStatic
    fun handle(uri: Uri?): Boolean = handle(uri?.toString().orEmpty())

    /** The same, from the intent an activity was opened with. */
    @JvmStatic
    fun handle(intent: Intent?): Boolean = handle(intent?.dataString.orEmpty())

    /** The same, from the link as text. */
    @JvmStatic
    fun handle(text: String): Boolean {
        if (Token.click(text) == null || client == null) return false
        run { it.came(text) }
        return true
    }

    /**
     * A creator's code somebody typed into your app. True if it could be a
     * code; Blitz decides whether it is one.
     */
    @JvmStatic
    fun applyCode(code: String): Boolean {
        if (Token.code(code) == null || client == null) return false
        run { it.typed(code) }
        return true
    }

    /** Somebody made an account. Call it once for each new account. */
    @JvmStatic
    fun trackSignUp() = run { it.signedUp() }

    /**
     * A purchase, as the Play Billing Library handed it to your
     * `PurchasesUpdatedListener`. Only needed for things bought more than once
     * (coins, credits), which your app consumes before the SDK can see them,
     * or with `watchesPurchases` off.
     */
    @JvmStatic
    fun track(purchase: Purchase) {
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return
        val id = Purchases.id(purchase)
        val token = purchase.purchaseToken
        run { it.bought(id, token, null) }
    }

    /**
     * The same, for an app that doesn't hold a `Purchase`: Google Play's
     * purchase token, and its order id if you have it.
     */
    @JvmStatic
    @JvmOverloads
    fun trackPurchase(purchaseToken: String, orderId: String? = null) {
        val token = purchaseToken.trim()
        if (token.isEmpty()) return
        val id = orderId?.trim()?.takeIf { it.isNotEmpty() } ?: token
        run { it.bought(id, token, null) }
    }

    /**
     * Stop or start reporting, for an app that asks its users first. Off, the
     * SDK sends nothing and forgets what was waiting. It stays as set between launches.
     */
    @JvmStatic
    fun setEnabled(enabled: Boolean) = run { it.turn(off = !enabled) }

    /**
     * Send anything that is still waiting. The SDK does this itself whenever
     * there is something new, and each time the app comes back to the front.
     */
    @JvmStatic
    fun flush() = run { it.flush() }

    /** Each time the app comes to the front: send what is waiting, and ask Google Play what has been bought since. */
    private object Front : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            flush()
            val now = SystemClock.elapsedRealtime()
            val watching = purchases ?: return
            if (now - looked < LOOK_EVERY_MS) return
            looked = now
            try {
                watching.look()
            } catch (_: Throwable) {
                // Asked again next time.
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}
