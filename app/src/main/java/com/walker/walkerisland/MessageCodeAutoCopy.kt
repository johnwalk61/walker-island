package com.walker.walkerisland

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Build
import android.os.PersistableBundle

/**
 * Auto-copy for sign-in codes arriving by text/MMS/email: when a messaging or mail notification contains a
 * labelled code, put it on the clipboard (marked sensitive) so it can be pasted straight away.
 * Adapted from Smarter Island's OtpCodes detection. Skipped when the notification carries its own copy
 * action (the expanded card's copy button fires that instead) and de-duped per notification key + code.
 */
object MessageCodeAutoCopy {

    val MESSAGE_PACKAGES = setOf(
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.samsung.android.messaging",
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.samsung.android.email.provider",
        "ch.protonmail.android",
        "com.yahoo.mobile.client.android.mail"
    )

    private val KEYWORD = Regex(
        "otp|one[- ]?time|verification|verify|security code|authentication|auth code|login code|log-in code|" +
            "sign-?in code|passcode|confirmation code|2fa|two-factor|code is|your code",
        RegexOption.IGNORE_CASE
    )

    private val LABELED = Regex(
        "(?:otp|code|pin|passcode|password)(?:\\s+(?:is|are))?\\s*[:\\-–]?\\s*" +
            "((?:G-)?\\d{3,4}[- ]\\d{2,4}|\\d{4,8})(?![\\w%]|[.,:/-]\\d)",
        RegexOption.IGNORE_CASE
    )

    private val CANDIDATE = Regex(
        "(?<![\\w.,:/+#$€£-])((?:G-)?(?:\\d{3}[- ]\\d{3}|\\d{4,8}))(?![\\w%]|[.,:/-]\\d)",
        RegexOption.IGNORE_CASE
    )

    private val AMOUNT_BEFORE = Regex(
        "(?:(?<![a-z])(?:rs\\.?|inr|usd|eur|amt|amount)|[₹$€£])\\s*$",
        RegexOption.IGNORE_CASE
    )

    @Volatile private var lastStamp: String? = null

    /** The code in a message, null when it is not a code message or the number is not labelled as the code. */
    fun find(title: String, text: String, bigText: String): String? {
        val body = text.ifBlank { bigText }
        val all = listOf(title, body).filter { it.isNotBlank() }.joinToString("\n")
        if (!KEYWORD.containsMatchIn(all)) return null
        LABELED.findAll(all).firstOrNull { !isAmount(all, it.groups[1]!!.range.first) }
            ?.let { return clean(it.groupValues[1]) }
        val unlabeled = CANDIDATE.findAll(all)
            .filter { !isAmount(all, it.groups[1]!!.range.first) }
            .map { clean(it.groupValues[1]) }
            .toList()
        return unlabeled.singleOrNull()
    }

    /** Copies the detected code once per notification key + code. False when nothing was copied. */
    fun maybeCopy(
        context: Context,
        packageName: String,
        key: String,
        title: String,
        text: String,
        bigText: String,
        hasCopyAction: Boolean
    ): Boolean {
        if (packageName !in MESSAGE_PACKAGES || hasCopyAction) return false
        val code = find(title, text, bigText) ?: return false
        val stamp = "$key|$code"
        synchronized(this) {
            if (stamp == lastStamp) return false
            lastStamp = stamp
        }
        return copySensitive(context, code)
    }

    private fun copySensitive(context: Context, code: String): Boolean = runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = ClipData.newPlainText("One-time code", code)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
        android.util.Log.d("WalkerIsland", "auto-copied sign-in code")
        true
    }.getOrDefault(false)

    private fun isAmount(text: String, start: Int): Boolean =
        AMOUNT_BEFORE.containsMatchIn(text.substring(0, start))

    private fun clean(code: String): String {
        val plain = code.removePrefix("G-").removePrefix("g-")
        val joined = plain.filter { it.isDigit() }
        return if (joined.length in 4..8) joined else plain
    }
}
