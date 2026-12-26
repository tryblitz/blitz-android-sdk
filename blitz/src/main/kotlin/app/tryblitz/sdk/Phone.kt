package app.tryblitz.sdk

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerClient.InstallReferrerResponse
import com.android.installreferrer.api.InstallReferrerStateListener
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityTokenRequest
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Everything that asks the phone or Google Play for something. Kept in one
 * file so the rest can be read, and tested, without a phone. Each of these
 * waits for its answer, so none may be called on the main thread.
 */
internal object Phone {
    /**
     * What Google Play says this install came from: the `referrer` the Play
     * Store link carried, which is where a creator's link puts its tap. Play
     * keeps it for 90 days after the install. Nobody is shown anything.
     */
    fun referrer(context: Context): Referred {
        val said = AtomicReference<Referred>(Referred.Unreachable)
        val done = CountDownLatch(1)
        val client = try {
            InstallReferrerClient.newBuilder(context).build()
        } catch (_: Throwable) {
            return Referred.Unreachable
        }
        try {
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(responseCode: Int) {
                    said.set(
                        when (responseCode) {
                            InstallReferrerResponse.OK -> try {
                                Referred.Answered(client.installReferrer.installReferrer.orEmpty())
                            } catch (_: Throwable) {
                                Referred.Unreachable
                            }
                            // A phone whose Play Store can't say, or has none: there is nothing to wait for.
                            InstallReferrerResponse.FEATURE_NOT_SUPPORTED, InstallReferrerResponse.DEVELOPER_ERROR -> Referred.Answered("")
                            else -> Referred.Unreachable
                        },
                    )
                    done.countDown()
                }

                override fun onInstallReferrerServiceDisconnected() {
                    done.countDown()
                }
            })
            done.await(10, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            // Left as unreachable.
        } finally {
            try {
                client.endConnection()
            } catch (_: Throwable) {
                // Already closed.
            }
        }
        return said.get()
    }

    /**
     * Google's signed word that this copy of the app is the one Google Play
     * distributes, on a phone Google trusts (the Play Integrity API). Blitz
     * counts an install only with it. Null on a phone without Google Play, or
     * when Google can't be reached.
     */
    fun proof(context: Context, ask: Wire.Ask): String? {
        val token = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        try {
            IntegrityManagerFactory.create(context)
                .requestIntegrityToken(IntegrityTokenRequest.builder().setNonce(ask.nonce).setCloudProjectNumber(ask.project).build())
                .addOnSuccessListener { answer ->
                    token.set(answer.token())
                    done.countDown()
                }
                .addOnFailureListener { done.countDown() }
            done.await(30, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            // Left as null.
        }
        return token.get()
    }

    /**
     * A value that is the same for this app on this phone after the app is
     * deleted and put back, so one phone counts as one install. It is made
     * from the id Android gives each developer's apps on a phone
     * (`Settings.Secure.ANDROID_ID`), which is different for every developer,
     * mixed with the app's name: nothing another app or company holds matches it.
     */
    @SuppressLint("HardwareIds")
    fun device(context: Context): String? = try {
        val id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        if (id.isNullOrBlank()) {
            null
        } else {
            MessageDigest.getInstance("SHA-256")
                .digest("blitz:${context.packageName}:$id".toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(32)
        }
    } catch (_: Throwable) {
        null
    }

    /** Send a body to Blitz. Hands back the status and the answer's text; throws when Blitz can't be reached. */
    fun send(endpoint: String, body: String): Pair<Int, String> {
        val connection = URL(endpoint.trimEnd('/') + Wire.PATH).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 20_000
            connection.readTimeout = 20_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            return status to (stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            connection.disconnect()
        }
    }
}
