package com.joseph.cybermanwatch

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * v1.7: real SMS from the wrist.
 *
 * Safety shape: every send goes through an explicit confirmation
 * ("Send to Mom (…1234): '…' ? Reply yes / no") and only a `yes`
 * inside the expiry window actually sends. Ambiguous contact matches
 * get a numbered choice first, then the same confirmation. Numbers
 * are only ever shown masked to the last 4 digits, and message
 * bodies/numbers are never logged.
 */

// ---------------------------------------------------------------------
// Pure logic (unit-tested on the JVM)
// ---------------------------------------------------------------------

data class SmsCandidate(val name: String, val number: String) {
    val masked: String get() = SmsText.mask(number)
}

object SmsText {
    fun digits(s: String): String = s.filter { it.isDigit() }

    /** "+1 (555) 123-4567" -> "…4567". Never show a full number. */
    fun mask(number: String): String {
        val d = digits(number)
        return if (d.length >= 4) "…" + d.takeLast(4) else "…"
    }

    /** Same subscriber? Compare digit suffixes (country-code tolerant). */
    fun sameNumber(a: String, b: String): Boolean {
        val da = digits(a); val db = digits(b)
        if (da.isEmpty() || db.isEmpty()) return false
        val n = minOf(da.length, db.length, 10)
        return n >= 7 && da.takeLast(n) == db.takeLast(n)
    }

    /** Emoji-safe truncation for message bodies shown on the watch. */
    fun truncate(body: String, max: Int = 300): String {
        val t = body.trim()
        if (t.length <= max) return t
        var cut = max
        if (Character.isHighSurrogate(t[cut - 1])) cut--
        return t.substring(0, cut) + "…"
    }

    fun confirmPrompt(c: SmsCandidate, message: String): String =
        "📱 Send to ${c.name} (${c.masked}): \"$message\"?\n" +
            "Reply yes to send, no to cancel."

    fun choicePrompt(candidates: List<SmsCandidate>): String = buildString {
        append("📱 Which one?")
        candidates.forEachIndexed { i, c ->
            append("\n").append(i + 1).append(" ").append(c.name)
                .append(" (").append(c.masked).append(")")
        }
        append("\nReply with a number, or no to cancel.")
    }
}

/** Reply-per-message eligibility: reply only to the exact sender
 *  address, never a guessed contact. Group/alphanumeric/blank
 *  senders cannot be answered by plain SMS here. */
object SmsReply {
    fun disabledReason(address: String): String? {
        val a = address.trim()
        if (a.isEmpty()) return "No sender address to reply to."
        if (a.contains(';') || a.contains(','))
            return "Group message — reply in your Messages app."
        if (a.any { it.isLetter() })
            return "Sender ID can't receive replies."
        if (SmsText.digits(a).length < 3)
            return "Sender address too short to reply to."
        if (!a.all { it.isDigit() || it in "+()-. " })
            return "Sender address can't receive replies."
        return null
    }
    fun replyable(address: String): Boolean = disabledReason(address) == null
}

object ContactMatcher {
    fun normalize(s: String): String =
        s.lowercase().replace('’', '\'')
            .replace(Regex("""[^a-z0-9 ]"""), " ")
            .replace(Regex("""\s+"""), " ").trim()

    /** 0 = no match. Higher is better; see resolve() thresholds. */
    fun score(queryRaw: String, nameRaw: String): Int {
        val q = normalize(queryRaw)
        val name = normalize(nameRaw)
        if (q.isEmpty() || name.isEmpty()) return 0
        if (q == name) return 100
        val nameTokens = name.split(' ')
        if (q == nameTokens.first()) return 92
        if (name.startsWith(q)) return 85
        if (nameTokens.any { it.startsWith(q) }) return 78
        val qTokens = q.split(' ')
        if (qTokens.all { it in nameTokens }) return 75
        if (name.contains(q)) return 65
        // Dictation typo tolerance: one edit from the first name.
        if (q.length >= 4 && levenshtein(q, nameTokens.first()) <= 1) return 60
        return 0
    }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(
                    prev[j] + 1, cur[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                )
            }
            prev = cur
        }
        return prev[b.length]
    }

    sealed class Resolution {
        data class One(val candidate: SmsCandidate) : Resolution()
        data class Ambiguous(val candidates: List<SmsCandidate>) : Resolution()
        object None : Resolution()
    }

    /**
     * Rank contacts for [query]. One clear winner -> One. Several
     * close scores (two Johns, same name two numbers) -> Ambiguous
     * so the watch can ask, never guess.
     */
    fun resolve(candidates: List<SmsCandidate>, query: String): Resolution {
        val scored = candidates
            .map { it to score(query, it.name) }
            .filter { it.second > 0 }
            // Same number listed twice (duplicate contact rows): keep best.
            .groupBy { SmsText.digits(it.first.number).takeLast(10) }
            .values.map { group -> group.maxByOrNull { it.second }!! }
            .sortedWith(compareByDescending<Pair<SmsCandidate, Int>> { it.second }
                .thenBy { it.first.name.lowercase() })
        if (scored.isEmpty()) return Resolution.None
        val top = scored.first().second
        val contenders = scored.filter { it.second >= top - 7 && it.second >= 60 }
        return if (contenders.size == 1) Resolution.One(contenders.first().first)
        else Resolution.Ambiguous(contenders.take(5).map { it.first })
    }
}

/** Splits `text <who> <message>` into target + message. */
object SmsCommandParse {
    sealed class Parsed {
        data class Target(val candidate: SmsCandidate, val message: String) : Parsed()
        data class Choice(val candidates: List<SmsCandidate>, val message: String) : Parsed()
        data class Error(val message: String) : Parsed()
    }

    private val NUMBER_TOKEN = Regex("""^\+?[\d][\d\-().]*$""")

    fun parse(argRaw: String, contacts: List<SmsCandidate>): Parsed {
        val arg = argRaw.trim()
        if (arg.isEmpty()) return Parsed.Error(USAGE)

        // Quoted name: text "John Smith" running late
        if (arg.startsWith("\"")) {
            val end = arg.indexOf('"', 1)
            if (end > 1) {
                val name = arg.substring(1, end)
                val message = arg.substring(end + 1).trim()
                if (message.isEmpty()) return Parsed.Error(USAGE)
                return when (val r = ContactMatcher.resolve(contacts, name)) {
                    is ContactMatcher.Resolution.One -> Parsed.Target(r.candidate, message)
                    is ContactMatcher.Resolution.Ambiguous -> Parsed.Choice(r.candidates, message)
                    ContactMatcher.Resolution.None ->
                        Parsed.Error("📱 No contact matching \"$name\". " +
                            "Try 'text <full name> <message>' or 'text <number> <message>'.")
                }
            }
        }

        val tokens = arg.split(Regex("""\s+"""))

        // Number first: text 5551234567 hi / text 555 123 4567 hi there
        if (NUMBER_TOKEN.matches(tokens.first().trim(',', '.'))) {
            var consumed = 0
            var digitCount = 0
            while (consumed < tokens.size &&
                NUMBER_TOKEN.matches(tokens[consumed].trim(',', '.')) &&
                digitCount < 15
            ) {
                digitCount += SmsText.digits(tokens[consumed]).length
                consumed++
                if (digitCount >= 10) break
            }
            val message = tokens.drop(consumed).joinToString(" ").trim()
            if (digitCount in 7..15 && message.isNotEmpty()) {
                val number = tokens.take(consumed).joinToString("")
                    .filter { it.isDigit() || it == '+' }
                // Prefer the contact's name if this number is known.
                val known = contacts.firstOrNull {
                    SmsText.sameNumber(it.number, number)
                }
                return Parsed.Target(
                    SmsCandidate(known?.name ?: SmsText.mask(number), number),
                    message
                )
            }
            if (digitCount < 7)
                return Parsed.Error("📱 That number looks too short. " + USAGE)
            return Parsed.Error(USAGE)
        }

        // Name first: try longest prefix (3, 2, 1 words) so
        // "text John Smith hi" beats matching just "John", and
        // "text Mom call John" still matches "Mom".
        for (words in minOf(3, tokens.size - 1) downTo 1) {
            val name = tokens.take(words).joinToString(" ")
                .trim(',', '.', '!', '?')
            val message = tokens.drop(words).joinToString(" ").trim()
            if (message.isEmpty()) continue
            when (val r = ContactMatcher.resolve(contacts, name)) {
                is ContactMatcher.Resolution.One ->
                    return Parsed.Target(r.candidate, message)
                is ContactMatcher.Resolution.Ambiguous ->
                    return Parsed.Choice(r.candidates, message)
                ContactMatcher.Resolution.None -> Unit // try shorter prefix
            }
        }
        return Parsed.Error(
            "📱 Couldn't match a contact in \"$arg\". " +
                "Try 'text <full name> <message>' or 'text <number> <message>'."
        )
    }

    const val USAGE = "📱 Usage: text <name or number> <message>\n" +
        "e.g. text Mom on my way\n" +
        "'texts' reads your latest messages; " +
        "'text reply <message>' answers the last sender."
}

/**
 * Confirmation state machine. A pending send can only be completed by
 * an explicit yes (after choosing, if ambiguous) inside the TTL.
 * Any other command cancels it (BridgeService enforces that).
 */
class SmsSession(private val ttlMs: Long = 15 * 60 * 1000L) {
    sealed class Pending {
        abstract val message: String
        abstract val createdAtMs: Long
        data class Choice(
            val candidates: List<SmsCandidate>,
            override val message: String,
            override val createdAtMs: Long
        ) : Pending()
        data class Confirm(
            val candidate: SmsCandidate,
            override val message: String,
            override val createdAtMs: Long
        ) : Pending()
    }

    @Volatile private var pending: Pending? = null

    fun isActive(nowMs: Long): Boolean {
        val p = pending ?: return false
        if (nowMs - p.createdAtMs > ttlMs) {
            pending = null
            return false
        }
        return true
    }

    fun offerChoice(candidates: List<SmsCandidate>, message: String, nowMs: Long) {
        pending = Pending.Choice(candidates, message, nowMs)
    }

    fun offerConfirm(candidate: SmsCandidate, message: String, nowMs: Long) {
        pending = Pending.Confirm(candidate, message, nowMs)
    }

    fun cancel() {
        pending = null
    }

    /** Number reply while choosing. Returns the Confirm prompt target. */
    fun choose(number: Int, nowMs: Long): SmsCandidate? {
        if (!isActive(nowMs)) return null
        val p = pending as? Pending.Choice ?: return null
        val picked = p.candidates.getOrNull(number - 1) ?: return null
        pending = Pending.Confirm(picked, p.message, nowMs)
        return picked
    }

    fun pendingMessage(): String? = pending?.message

    /** Yes reply. Returns (candidate, message) exactly once, or null. */
    fun confirmYes(nowMs: Long): Pair<SmsCandidate, String>? {
        if (!isActive(nowMs)) return null
        val p = pending as? Pending.Confirm ?: return null
        pending = null
        return p.candidate to p.message
    }
}

data class SmsItem(
    val senderLabel: String,
    val timeLabel: String,
    val body: String,
    val outgoing: Boolean = false,
    /** Exact sender address for reply; display stays masked/name. */
    val address: String = ""
)

object SmsFormat {
    fun inbox(items: List<SmsItem>): String {
        if (items.isEmpty()) return "📱 No text messages found."
        return buildString {
            append("📱 Latest texts:")
            for (item in items) {
                append("\n• ").append(item.senderLabel)
                if (item.timeLabel.isNotBlank())
                    append(" (").append(item.timeLabel).append(")")
                append(": ").append(SmsText.truncate(item.body))
            }
            append("\n'text reply <message>' answers the last sender.")
        }
    }

    fun thread(name: String, items: List<SmsItem>): String {
        if (items.isEmpty()) return "📱 No texts with $name found."
        return buildString {
            append("📱 Texts with ").append(name).append(":")
            for (item in items) {
                append("\n").append(if (item.outgoing) "You" else name)
                if (item.timeLabel.isNotBlank())
                    append(" (").append(item.timeLabel).append(")")
                append(": ").append(SmsText.truncate(item.body))
            }
        }
    }
}

// ---------------------------------------------------------------------
// Android side: permissions, contacts, inbox, sending
// ---------------------------------------------------------------------

object SmsStore {
    fun canSend(context: Context): Boolean = granted(context, Manifest.permission.SEND_SMS)
    fun canRead(context: Context): Boolean = granted(context, Manifest.permission.READ_SMS)
    fun canContacts(context: Context): Boolean =
        granted(context, Manifest.permission.READ_CONTACTS)

    private fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun permissionHint(): String =
        "Open CybermanWatch on your phone, Step 3 — Permissions, tap " +
            "'Grant SMS + contacts access' and allow it. If Android " +
            "greys it out, long-press the app icon → App info → ⋮ → " +
            "Allow restricted settings, then grant again."

    /** All phone contacts (name + number). Empty if not granted. */
    fun contacts(context: Context): List<SmsCandidate> {
        if (!canContacts(context)) return emptyList()
        val out = ArrayList<SmsCandidate>()
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { c ->
                while (c.moveToNext() && out.size < 2000) {
                    val name = c.getString(0)?.trim().orEmpty()
                    val number = c.getString(1)?.trim().orEmpty()
                    if (name.isNotEmpty() && SmsText.digits(number).length >= 7)
                        out.add(SmsCandidate(name, number))
                }
            }
        } catch (e: Exception) {
            // Permission revoked mid-flight etc.: behave as no contacts.
        }
        return out
    }

    /** Contact display name for an address, or masked number. */
    fun nameFor(context: Context, address: String): String {
        if (canContacts(context) && SmsText.digits(address).length >= 7) {
            try {
                val uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(address)
                )
                context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0)?.trim().orEmpty()
                        if (name.isNotEmpty()) return name
                    }
                }
            } catch (e: Exception) {
            }
        }
        // Short codes / alphanumeric senders: show as-is if not a number.
        return if (SmsText.digits(address).length >= 7) SmsText.mask(address)
        else address
    }

    private fun timeLabel(dateMs: Long): String {
        val now = System.currentTimeMillis()
        val fmt = if (now - dateMs < 24 * 60 * 60 * 1000L)
            SimpleDateFormat("HH:mm", Locale.US)
        else SimpleDateFormat("MMM d HH:mm", Locale.US)
        return fmt.format(Date(dateMs))
    }

    /** Latest inbox messages, newest first. */
    fun latestInbox(context: Context, limit: Int = 5): List<SmsItem> {
        val out = ArrayList<SmsItem>()
        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                null, null, Telephony.Sms.DATE + " DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val address = c.getString(0).orEmpty()
                    out.add(
                        SmsItem(
                            nameFor(context, address),
                            timeLabel(c.getLong(2)),
                            c.getString(1).orEmpty(),
                            address = address
                        )
                    )
                }
            }
        } catch (e: Exception) {
        }
        return out
    }

    /** Most recent inbox sender (for 'text reply'). */
    fun mostRecentSender(context: Context): SmsCandidate? {
        try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS),
                null, null, Telephony.Sms.DATE + " DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val address = c.getString(0).orEmpty()
                    if (SmsText.digits(address).length >= 7)
                        return SmsCandidate(nameFor(context, address), address)
                }
            }
        } catch (e: Exception) {
        }
        return null
    }

    /** Recent thread with a number (in + out), newest first. */
    fun thread(context: Context, candidate: SmsCandidate, limit: Int = 10): List<SmsItem> {
        val out = ArrayList<SmsItem>()
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
                    Telephony.Sms.DATE, Telephony.Sms.TYPE
                ),
                null, null, Telephony.Sms.DATE + " DESC"
            )?.use { c ->
                var scanned = 0
                while (c.moveToNext() && out.size < limit && scanned < 500) {
                    scanned++
                    val address = c.getString(0).orEmpty()
                    if (!SmsText.sameNumber(address, candidate.number)) continue
                    out.add(
                        SmsItem(
                            candidate.name,
                            timeLabel(c.getLong(2)),
                            c.getString(1).orEmpty(),
                            outgoing = c.getInt(3) == Telephony.Sms.MESSAGE_TYPE_SENT,
                            address = candidate.number
                        )
                    )
                }
            }
        } catch (e: Exception) {
        }
        return out
    }

    /**
     * Sends via SmsManager (multipart when long). The sent-result
     * broadcast reports real success/failure back to the watch.
     * Returns the number of parts queued. Throws on immediate failure.
     */
    fun send(context: Context, candidate: SmsCandidate, message: String): Int {
        val smsManager = if (android.os.Build.VERSION.SDK_INT >= 31)
            context.getSystemService(SmsManager::class.java)
        else @Suppress("DEPRECATION") SmsManager.getDefault()
        val parts = smsManager.divideMessage(message)
        val id = System.currentTimeMillis()
        val sentIntents = ArrayList<PendingIntent>()
        for (i in parts.indices) {
            val intent = Intent(context, SmsSentReceiver::class.java).apply {
                action = SmsSentReceiver.ACTION
                data = Uri.parse("cybermanwatch-sms://$id/$i")
                putExtra(SmsSentReceiver.EXTRA_ID, id)
                putExtra(SmsSentReceiver.EXTRA_TOTAL, parts.size)
                putExtra(SmsSentReceiver.EXTRA_NAME, candidate.name)
                putExtra(SmsSentReceiver.EXTRA_MASKED, candidate.masked)
            }
            sentIntents.add(
                PendingIntent.getBroadcast(
                    context, (id % 100000).toInt() * 10 + i, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        }
        if (parts.size == 1) {
            smsManager.sendTextMessage(
                candidate.number, null, message, sentIntents[0], null)
        } else {
            smsManager.sendMultipartTextMessage(
                candidate.number, null, parts, sentIntents, null)
        }
        return parts.size
    }
}

/**
 * Sent-result reporter: counts part results, then sends ONE summary
 * to the paired chat. Only masked numbers, never bodies.
 */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(EXTRA_ID, 0L)
        val total = intent.getIntExtra(EXTRA_TOTAL, 1)
        val name = intent.getStringExtra(EXTRA_NAME) ?: "them"
        val masked = intent.getStringExtra(EXTRA_MASKED) ?: ""
        val ok = resultCode == Activity.RESULT_OK
        val summary = synchronized(lock) {
            val entry = pending.getOrPut(id) { intArrayOf(0, 0) } // ok, failed
            if (ok) entry[0]++ else entry[1]++
            if (entry[0] + entry[1] >= total) {
                pending.remove(id)
                entry.copyOf()
            } else null
        } ?: return
        val text = when {
            summary[1] == 0 -> "✅ Text sent to $name ($masked)."
            summary[0] == 0 ->
                "⚠️ Text to $name ($masked) FAILED to send. " +
                    "Check signal/credit on the phone and try again."
            else ->
                "⚠️ Text to $name ($masked) partly failed " +
                    "(${summary[0]}/$total parts sent)."
        }
        val pendingResult = goAsync()
        thread(name = "sms-sent-report", isDaemon = true) {
            try {
                val prefs = Prefs(context)
                if (prefs.isConfigured())
                    TelegramApi(prefs.botToken).sendMessage(prefs.chatId, text)
            } catch (e: Exception) {
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION = "com.joseph.cybermanwatch.SMS_SENT"
        const val EXTRA_ID = "id"
        const val EXTRA_TOTAL = "total"
        const val EXTRA_NAME = "name"
        const val EXTRA_MASKED = "masked"
        private val lock = Any()
        private val pending = HashMap<Long, IntArray>()
    }
}
