package app.tryblitz.sdk

import java.net.URLDecoder

/**
 * Reading what a creator's link or code looks like. Nothing here touches the
 * phone, so the tests can run it anywhere.
 */
internal object Token {
    /** The name the tap's token travels under, in a link and in Google Play's install referrer. */
    const val NAME = "blitz_click"

    private val clickPattern = Regex("(?:^|[?&#])$NAME=([0-9a-fA-F]{20})(?![0-9a-fA-F])")
    private val codePattern = Regex("^[A-Za-z0-9_-]{3,40}$")

    /** The tap's token in a piece of text, usually a link. Null if there is none. */
    fun click(text: String): String? {
        // A link is short. Anything long is none of our business.
        if (text.length > 2_000) return null
        return clickPattern.find(text)?.groupValues?.get(1)?.lowercase()
    }

    /**
     * The tap's token in what Google Play hands an app as its install referrer.
     * Play gives it already decoded; one that arrives still encoded is read too.
     */
    fun referrer(text: String): String? {
        click(text)?.let { return it }
        if (text.length > 2_000 || !text.contains('%')) return null
        val decoded = try {
            URLDecoder.decode(text, "UTF-8")
        } catch (_: Exception) {
            return null
        }
        return click(decoded)
    }

    /** A creator's code as somebody typed it, tidied. Null if it can't be one. */
    fun code(typed: String): String? {
        val tidy = typed.trim()
        return if (codePattern.matches(tidy)) tidy else null
    }

    /** Whether a string is a key from the Blitz dashboard. */
    fun isAppKey(key: String): Boolean = key.startsWith("blitz_app_") && key.length == 58
}
