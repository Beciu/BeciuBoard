// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.tasta

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs

/**
 * Verification codes from text messages, offered in the suggestion strip like Gboard does: when a message with
 * a one-time code arrived in the last few minutes, the strip shows the code and one tap types it.
 *
 * Gboard gets the codes from Google Messages and Play services. An open source keyboard can only read the SMS
 * inbox itself (READ_SMS); notification listeners get "Sensitive notification content hidden" for codes since
 * Android 15. Messages are read only on the phone, only when the keyboard opens or a new message arrives, only
 * the last [MAX_AGE_MS], and nothing is stored or sent anywhere.
 */
object TastaOtp {
    const val PREF_SMS_CODES = "tasta_sms_codes"
    const val DEFAULT_SMS_CODES = true
    private const val PREF_ASKED = "tasta_sms_codes_asked"
    private const val TAG = "TastaOtp"

    /** a code is offered this long after its message arrived */
    const val MAX_AGE_MS = 10 * 60 * 1000L

    class Code(val messageId: Long, val code: String, val time: Long)

    /** messages whose code was typed or dismissed: not offered again */
    private val done = HashSet<Long>()
    private var observer: ContentObserver? = null
    private val SMS_URI: Uri by lazy { Uri.parse("content://sms") }
    private val INBOX_URI: Uri by lazy { Uri.parse("content://sms/inbox") }

    /** whether this APK asks for READ_SMS at all: only the "-sms" build does (Play Protect blocks it in sideloaded apps) */
    fun declared(context: Context): Boolean = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.contains(Manifest.permission.READ_SMS) == true
    } catch (e: Exception) {
        false
    }

    fun hasPermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    fun enabled(context: Context) =
        context.prefs().getBoolean(PREF_SMS_CODES, DEFAULT_SMS_CODES) && hasPermission(context)

    /** the newest code from a message of the last [MAX_AGE_MS] that was not used or dismissed yet */
    fun latest(context: Context): Code? {
        if (!enabled(context)) return null
        val since = System.currentTimeMillis() - MAX_AGE_MS
        try {
            context.contentResolver.query(INBOX_URI, arrayOf("_id", "body", "date"), "date > ?",
                arrayOf(since.toString()), "date DESC")?.use { c ->
                var n = 0
                while (c.moveToNext() && n++ < 5) {
                    val id = c.getLong(0)
                    if (id in done) continue
                    val code = extract(c.getString(1) ?: continue) ?: continue
                    return Code(id, code, c.getLong(2))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not read messages", e)
        }
        return null
    }

    fun markDone(code: Code) { done.add(code.messageId) }

    /** calls [onNew] on the main thread when a message arrives, while the keyboard is shown */
    @JvmStatic
    fun watch(context: Context, onNew: () -> Unit) {
        stopWatching(context)
        if (!enabled(context)) return
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onNew()
        }
        try {
            context.contentResolver.registerContentObserver(SMS_URI, true, o)
            observer = o
        } catch (e: Exception) {
            Log.w(TAG, "could not watch messages", e)
        }
    }

    @JvmStatic
    fun stopWatching(context: Context) {
        observer?.let { context.contentResolver.unregisterContentObserver(it) }
        observer = null
    }

    /** asked once, when settings are opened (with the notification permission, see TastaUpdater) */
    fun shouldAsk(context: Context): Boolean {
        val prefs = context.prefs()
        if (!prefs.getBoolean(PREF_SMS_CODES, DEFAULT_SMS_CODES) || prefs.getBoolean(PREF_ASKED, false)) return false
        if (hasPermission(context) || !declared(context)) return false
        prefs.edit().putBoolean(PREF_ASKED, true).apply()
        return true
    }

    // ---- finding the code in a message ----

    /** words that mark a message as carrying a one-time code (Romanian and English, lowercase, no diacritics) */
    private val KEYWORDS = listOf(
        "code", "cod", "otp", "verif", "pin", "parola", "password", "passcode", "token", "one-time", "one time",
        "unica", "autentific", "authenticat", "autoriz", "authoriz", "confirm", "login", "log in", "sign in",
        "securitate", "security", "2fa", "activare", "activation",
    )

    /** a group of 4-8 digits, maybe split once by a space or dash (123 456, 123-456), maybe after a letter and
     *  a dash (G-123456) */
    private val CANDIDATE = Regex("""(?<![\w.,+/:-])(?:[A-Z]-)?(\d{3,4}[ -]\d{3,4}|\d{4,8})(?![\w/]|[.,]\d)""")
    /** letters and digits mixed, right after "code:" or "cod:" (a code like K7Q2ZB) */
    private val ALNUM = Regex("""(?i)\b(?:code|cod|codul|otp|pin)\s*(?:is|este|:)?\s*:?\s*([A-Z0-9]{5,8})\b""")
    private val MONEY_AFTER = Regex("""^\s*(?:ron|lei|eur|euro|usd|\$|€|%|ore|min|zile|days|mb|gb|km)\b""", RegexOption.IGNORE_CASE)
    private val MONEY_BEFORE = Regex("""(?:ron|lei|eur|usd|\$|€|suma|amount|total|nr\.?|no\.?|tel\.?|card)\s*:?\s*$""", RegexOption.IGNORE_CASE)

    private fun plain(s: String) = s.lowercase()
        .replace('ă', 'a').replace('â', 'a').replace('î', 'i').replace('ș', 's').replace('ş', 's')
        .replace('ț', 't').replace('ţ', 't')

    /** the one-time code in [message], or null if it does not look like a code message */
    fun extract(message: String): String? {
        val low = plain(message)
        val keywordAt = KEYWORDS.mapNotNull { k -> low.indexOf(k).takeIf { it >= 0 } }
        if (keywordAt.isEmpty()) return null
        val candidates = CANDIDATE.findAll(message).mapNotNull { m ->
            val digits = m.groupValues[1].filter { it.isDigit() }
            if (digits.length !in 4..8) return@mapNotNull null
            val after = message.substring(m.range.last + 1).take(8)
            val before = message.substring(0, m.range.first).takeLast(10)
            if (MONEY_AFTER.containsMatchIn(after) || MONEY_BEFORE.containsMatchIn(before)) return@mapNotNull null
            // a year or a time of day is not a code
            if (digits.length == 4 && (digits.startsWith("19") || digits.startsWith("20")) && m.groupValues[1] == digits) return@mapNotNull null
            if (after.startsWith(":") || before.endsWith(":") && before.dropLast(1).lastOrNull()?.isDigit() == true) return@mapNotNull null
            val distance = keywordAt.minOf { k -> if (k < m.range.first) m.range.first - k else k - m.range.last }
            Triple(digits, distance, m.range.first)
        }.toList()
        if (candidates.isNotEmpty()) {
            // the nearest to a keyword; 6 digits first when two are about as near
            return candidates.minWith(compareBy({ it.second + (if (it.first.length == 6) 0 else 15) }, { it.third })).first
        }
        return ALNUM.find(message)?.groupValues?.get(1)?.takeIf { s -> s.any { it.isDigit() } && s.any { it.isLetter() } }
    }
}
