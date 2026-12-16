package com.joseph.cybermanwatch

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Clipboard Time Machine (v1.8): phone-side history of every clip
 * that passes through CybermanWatch — `clip <text>` (set phone),
 * `mac clip <text>` (set Mac), and `mac clipboard` fetch results.
 *
 * Honest limit: Android blocks background clipboard reading, and a
 * Mac copy that is never fetched never reaches the phone, so only
 * clips Cyberman itself touches are recorded. History is capped,
 * stored encrypted at rest (Prefs AES-GCM, same as the bot token),
 * and never leaves the phone except previews/entries the paired
 * chat explicitly asks for. The relay-topic copy button in settings
 * deliberately does NOT record (the topic is a secret).
 *
 * Pure logic (ClipHistoryLogic / ClipCommandParse / ClipPickSession /
 * FollowupPriority) is unit-tested; ClipHistoryStore is the thin
 * Android persistence wrapper.
 */

enum class ClipSource(val label: String) { PHONE("phone"), MAC("mac") }

data class ClipEntry(val text: String, val source: ClipSource, val atMs: Long)

object ClipHistoryLogic {
    const val MAX_ENTRIES = 50
    const val MAX_TEXT_CHARS = 4000
    const val LIST_COUNT = 10
    const val PREVIEW_CHARS = 60

    /** Cap stored text (emoji-safe); blank clips are not recorded. */
    fun normalize(text: String): String? {
        if (text.isBlank()) return null
        if (text.length <= MAX_TEXT_CHARS) return text
        var cut = MAX_TEXT_CHARS
        if (Character.isHighSurrogate(text[cut - 1])) cut--
        return text.substring(0, cut)
    }

    /**
     * Newest-first history with [text] recorded. Consecutive
     * duplicates collapse: re-recording the newest text refreshes
     * its time/source instead of growing the list (so restoring the
     * top entry, or fetching the same Mac clip twice, stays one
     * entry). Capped at [MAX_ENTRIES]; oldest fall off.
     */
    fun add(
        entries: List<ClipEntry>, text: String,
        source: ClipSource, nowMs: Long
    ): List<ClipEntry> {
        val clean = normalize(text) ?: return entries
        val entry = ClipEntry(clean, source, nowMs)
        val rest = if (entries.firstOrNull()?.text == clean)
            entries.drop(1) else entries
        return (listOf(entry) + rest).take(MAX_ENTRIES)
    }

    /** 1-based lookup as shown in the list (1 = newest). */
    fun entryAt(entries: List<ClipEntry>, number: Int): ClipEntry? =
        entries.getOrNull(number - 1)

    /**
     * Latest [LIST_COUNT], or case-insensitive substring matches.
     * Results keep their original 1-based numbers so
     * `clip restore <n>` means the same entry either way.
     */
    fun search(
        entries: List<ClipEntry>, query: String
    ): List<Pair<Int, ClipEntry>> {
        val indexed = entries.mapIndexed { i, e -> (i + 1) to e }
        val q = query.trim()
        if (q.isEmpty()) return indexed.take(LIST_COUNT)
        return indexed.filter { it.second.text.contains(q, ignoreCase = true) }
            .take(LIST_COUNT)
    }

    /** One-line preview: whitespace collapsed, emoji-safe truncation. */
    fun preview(text: String, maxChars: Int = PREVIEW_CHARS): String {
        val oneLine = text.replace(Regex("""\s+"""), " ").trim()
        if (oneLine.length <= maxChars) return oneLine
        var cut = maxChars
        if (Character.isHighSurrogate(oneLine[cut - 1])) cut--
        return oneLine.substring(0, cut) + "…"
    }

    fun timeLabel(
        atMs: Long, nowMs: Long, tz: TimeZone = TimeZone.getDefault()
    ): String {
        fun dayStart(ms: Long): Long {
            val c = Calendar.getInstance(tz)
            c.timeInMillis = ms
            c.set(Calendar.HOUR_OF_DAY, 0)
            c.set(Calendar.MINUTE, 0)
            c.set(Calendar.SECOND, 0)
            c.set(Calendar.MILLISECOND, 0)
            return c.timeInMillis
        }
        val time = SimpleDateFormat("HH:mm", Locale.US)
            .apply { timeZone = tz }.format(Date(atMs))
        val today = dayStart(nowMs)
        val day = dayStart(atMs)
        return when {
            day == today -> time
            day == today - 24 * 60 * 60 * 1000L -> "yest $time"
            else -> SimpleDateFormat("MMM d", Locale.US)
                .apply { timeZone = tz }.format(Date(atMs)) + " $time"
        }
    }

    /** Numbered list for the watch; [query] non-blank = search results. */
    fun formatList(
        results: List<Pair<Int, ClipEntry>>, nowMs: Long, query: String = ""
    ): String {
        if (results.isEmpty()) {
            return if (query.isBlank())
                "🕰 No clips saved yet. Clips you set/fetch through " +
                    "Cyberman ('clip <text>', 'mac clipboard') land here."
            else "🕰 No saved clip matches \"$query\". Send 'clips' for the latest."
        }
        return buildString {
            append(
                if (query.isBlank()) "🕰 Clipboard history (newest first):"
                else "🕰 Clips matching \"$query\":"
            )
            for ((number, entry) in results) {
                append("\n").append(number).append(". ")
                    .append(timeLabel(entry.atMs, nowMs))
                    .append(" · ").append(entry.source.label)
                    .append(" · ").append(preview(entry.text))
            }
            append("\nReply with a number to put it on your phone clipboard,")
            append("\nor 'clip restore <n>' / 'mac clip restore <n>'.")
        }
    }

    // --- codec (JSON via MiniJson; stored encrypted by Prefs) ---

    fun encode(entries: List<ClipEntry>): String =
        MiniJson.stringify(entries.map {
            linkedMapOf<String, Any?>(
                "t" to it.text, "s" to it.source.label, "at" to it.atMs
            )
        })

    /** Tolerant decode: garbage/corruption yields an empty history. */
    fun decode(json: String): List<ClipEntry> {
        if (json.isBlank()) return emptyList()
        val parsed = try {
            MiniJson.parse(json)
        } catch (e: Exception) {
            return emptyList()
        }
        val list = parsed as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val text = (map["t"] as? String)?.let { normalize(it) }
                ?: return@mapNotNull null
            val source = if (map["s"] == ClipSource.MAC.label)
                ClipSource.MAC else ClipSource.PHONE
            val at = (map["at"] as? Number)?.toLong() ?: 0L
            ClipEntry(text, source, at)
        }.take(MAX_ENTRIES)
    }
}

/** Parsing for `clips ...` and the reserved `clip restore <n>` form. */
object ClipCommandParse {

    sealed class Clips {
        object List : Clips()
        data class Search(val query: String) : Clips()
        object ClearRequest : Clips()
        object ClearConfirmed : Clips()
    }

    const val USAGE: String = "🕰 Usage:\n" +
        "clips — clipboard history (reply with a number to restore)\n" +
        "clips <word> — search saved clips\n" +
        "clip restore <n> — put saved clip n on your phone clipboard\n" +
        "mac clip restore <n> — put saved clip n on your Mac clipboard\n" +
        "clips clear — wipe history (asks first)"

    fun parseClips(arg: String): Clips {
        val structured = DictationText.structuredArg(arg)
        return when (structured) {
            "" -> Clips.List
            "clear" -> Clips.ClearRequest
            "clear yes", "clear confirm" -> Clips.ClearConfirmed
            else -> Clips.Search(arg.trim().trimEnd('.', '!', '?', ','))
        }
    }

    /**
     * "restore 3" / "restore three"? Numbers only (dictation usually
     * gives digits for bare numbers). Returns the entry number, or
     * null when [arg] is not a restore form at all; -1 when it is a
     * restore attempt without a usable number (show usage instead
     * of putting the literal text on the clipboard).
     */
    fun parseRestore(arg: String): Int? {
        val structured = DictationText.structuredArg(arg)
        if (structured != "restore" && !structured.startsWith("restore "))
            return null
        val n = structured.removePrefix("restore").trim().toIntOrNull()
        return if (n != null && n in 1..ClipHistoryLogic.MAX_ENTRIES) n else -1
    }
}

/**
 * Follow-up state after `clips` (bare number restores to phone) or
 * `clips clear` (yes wipes, no keeps). 15-minute expiry, same as
 * the menu and SMS confirmation.
 */
class ClipPickSession(private val ttlMs: Long = 15 * 60 * 1000L) {

    sealed class Pending {
        abstract val createdAtMs: Long
        data class Pick(
            val numbers: Set<Int>,
            override val createdAtMs: Long
        ) : Pending()
        data class ConfirmClear(override val createdAtMs: Long) : Pending()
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

    fun isConfirmClear(nowMs: Long): Boolean =
        isActive(nowMs) && pending is Pending.ConfirmClear

    fun offerPick(numbers: Collection<Int>, nowMs: Long) {
        pending = if (numbers.isEmpty()) null
        else Pending.Pick(numbers.toSet(), nowMs)
    }

    fun offerClear(nowMs: Long) {
        pending = Pending.ConfirmClear(nowMs)
    }

    fun cancel() {
        pending = null
    }

    /**
     * Bare-number reply while picking. Only numbers actually shown
     * in the list/search restore; anything else returns null and
     * the state stays open for a corrected reply.
     */
    fun choose(number: Int, nowMs: Long): Int? {
        if (!isActive(nowMs)) return null
        val p = pending as? Pending.Pick ?: return null
        if (number !in p.numbers) return null
        pending = null
        return number
    }

    /** Yes reply to `clips clear`. Consumes the state exactly once. */
    fun confirmClear(nowMs: Long): Boolean {
        if (!isConfirmClear(nowMs)) return false
        pending = null
        return true
    }
}

/**
 * Which pending state a follow-up reply belongs to. Priority is
 * deliberate and documented: a pending SMS confirmation outranks a
 * clips pick/clear, which outranks the numbered menu — a bare
 * number or yes/no must never be stolen by a lower-priority state,
 * and sending any other command cancels the pending states first
 * (handled by BridgeService) so no stale yes/number fires later.
 */
object FollowupPriority {
    enum class Target { SMS, CLIPS, MENU, NONE }

    private val YES_NO = setOf(
        "yes", "y", "yeah", "yep", "send", "no", "cancel"
    )

    fun decide(
        smsActive: Boolean, clipsActive: Boolean,
        word: String, isBareNumber: Boolean
    ): Target = when {
        smsActive && (word in YES_NO || isBareNumber) -> Target.SMS
        clipsActive && (word in YES_NO || isBareNumber) -> Target.CLIPS
        isBareNumber -> Target.MENU
        else -> Target.NONE
    }
}

/** Android persistence: history JSON encrypted at rest via Prefs. */
object ClipHistoryStore {

    @Synchronized
    fun load(context: Context): List<ClipEntry> =
        ClipHistoryLogic.decode(Prefs(context).clipHistoryJson)

    /** Records a clip Cyberman just touched. Never throws. */
    @Synchronized
    fun record(context: Context, text: String, source: ClipSource) {
        try {
            val prefs = Prefs(context)
            val updated = ClipHistoryLogic.add(
                ClipHistoryLogic.decode(prefs.clipHistoryJson),
                text, source, System.currentTimeMillis()
            )
            prefs.clipHistoryJson = ClipHistoryLogic.encode(updated)
        } catch (e: Exception) {
            // History is a convenience; a storage failure must not
            // fail the clip command itself.
            android.util.Log.w("CybermanWatch", "clip history save failed", e)
        }
    }

    @Synchronized
    fun clear(context: Context) {
        try {
            Prefs(context).clipHistoryJson = ""
        } catch (e: Exception) {
            android.util.Log.w("CybermanWatch", "clip history clear failed", e)
        }
    }
}
