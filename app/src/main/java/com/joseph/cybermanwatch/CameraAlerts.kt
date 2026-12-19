package com.joseph.cybermanwatch

import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Camera alerts (v2.1.4): motion snapshots integrated into the
 * dashboard Security Cameras card — a Recent alerts thumbnail
 * strip at the card's bottom, with View all opening the full
 * history dialog. No separate Camera Alerts card.
 *
 * Primary source is Command Center's LAN camera endpoint on :8772
 * (GET /api/lan/camera/alerts?limit=30, then
 * GET /api/lan/camera/alert?name=... for the image), reached through
 * [MacCameraLanClient] so host normalization + Mac-token auth match
 * the Mac camera controls. Phone motion snapshots that were uploaded
 * to CybermanServer (cyberman-motion-*.jpg in /files/) are merged in
 * when the server answers; when it doesn't, they are silently absent
 * — no warnings, Mac alerts are the point.
 *
 * v2.1.8: alerts can be video clips (capture mode Photo / Photo+Video
 * / Video per camera). Wire alert JSON:
 * {name,timeUnixMs,size,source:"mac"|"phone"|"server",
 *  type:"photo"|"video",thumbnailName?,durationSec?}. A paired
 * jpg+mp4 with the same stamp is ONE video alert whose thumbnail is
 * the jpg; a *-thumb.jpg beside an mp4 is thumbnail-only and never a
 * standalone alert. Phone alerts also live locally in the app-private
 * filesDir/camera-alerts/ (primary for phone; server copies merge in
 * only when the local copy isn't already shown).
 *
 * Pure parsing/formatting/cache logic here is unit-tested; the
 * dashboard owns the views and the network calls.
 */
data class CameraAlert(
    val name: String,
    /** Epoch ms, or null when the source didn't say. */
    val timeUnixMs: Long?,
    val sizeBytes: Long,
    /** Display label: "Mac" or "Phone". */
    val sourceLabel: String,
    /** True when the image lives on CybermanServer /files/. */
    val fromServer: Boolean,
    /** "photo" or "video" (wire type; inferred from name if absent). */
    val type: String = CameraAlertsLogic.TYPE_PHOTO,
    /** Thumbnail file name for a video alert, when the source has one. */
    val thumbnailName: String? = null,
    /** Clip length in seconds for a video alert, when known. */
    val durationSec: Double? = null,
    /** True when the file is in the phone's local camera-alerts dir. */
    val fromPhoneLocal: Boolean = false
) {
    val isVideo: Boolean get() = type == CameraAlertsLogic.TYPE_VIDEO
    val cacheKey: String get() =
        "$sourceLabel:${if (fromServer) "server" else if (fromPhoneLocal) "local" else "mac"}:$name"
    /** Cache key for this alert's thumbnail image bytes. */
    val thumbCacheKey: String get() = "$cacheKey#thumb"
}

/** Outcome of deleting one phone-local alert's files (v2.3.1). */
data class AlertDeleteResult(
    /** File names actually deleted. */
    val deleted: List<String>,
    /** File names that existed but could not be deleted. */
    val failed: List<String>
)

object CameraAlertsLogic {
    const val MAX_ALERTS = 30
    /** Newest alerts shown as thumbnails in the card strip. */
    const val RECENT_THUMBS = 6
    const val SOURCE_MAC = "Mac"
    const val SOURCE_PHONE = "Phone"
    const val TYPE_PHOTO = "photo"
    const val TYPE_VIDEO = "video"
    /** Newest phone clips kept locally; older mp4s (+their -thumb)
     *  are deleted. Photo jpgs are never retention-deleted. */
    const val MAX_LOCAL_VIDEOS = 50

    fun isVideoName(name: String): Boolean =
        name.lowercase(Locale.US).endsWith(".mp4")

    fun isThumbName(name: String): Boolean =
        name.lowercase(Locale.US).endsWith("-thumb.jpg") ||
            name.lowercase(Locale.US).endsWith("-thumb.jpeg")

    /** "cyberman-motion-STAMP.mp4" -> "cyberman-motion-STAMP";
     *  "…-thumb.jpg" -> "…-thumb". Null for other extensions. */
    fun stemOf(name: String): String? {
        val lower = name.lowercase(Locale.US)
        return when {
            lower.endsWith(".mp4") -> name.dropLast(4)
            lower.endsWith(".jpg") -> name.dropLast(4)
            lower.endsWith(".jpeg") -> name.dropLast(5)
            lower.endsWith(".png") -> name.dropLast(4)
            else -> null
        }
    }

    /** Alert type from wire value, falling back to the file name. */
    fun alertType(wireType: String?, name: String): String = when {
        wireType?.trim()?.lowercase(Locale.US) == TYPE_VIDEO -> TYPE_VIDEO
        wireType?.trim()?.lowercase(Locale.US) == TYPE_PHOTO -> TYPE_PHOTO
        isVideoName(name) -> TYPE_VIDEO
        else -> TYPE_PHOTO
    }

    /** "0:12" / "1:05" clip-length label; null when unknown. */
    fun durationLabel(durationSec: Double?): String? {
        if (durationSec == null || durationSec <= 0) return null
        val total = kotlin.math.round(durationSec).toInt()
        return "%d:%02d".format(total / 60, total % 60)
    }

    /** "▶ 0:12" badge for video tiles; "▶" when length unknown. */
    fun videoBadge(alert: CameraAlert): String? =
        if (!alert.isVideo) null
        else durationLabel(alert.durationSec)?.let { "▶ $it" } ?: "▶"

    /**
     * Pairs a flat file listing (name to (timeMs,size)) into alerts:
     * an mp4 plus a same-stem jpg is ONE video alert thumbnailed by
     * that jpg; an mp4 plus a same-stem "-thumb.jpg" is one video
     * alert thumbnailed by the thumb; a -thumb.jpg is never a
     * standalone alert (even orphaned); a lone jpg is a photo alert.
     * [keep] filters which names count at all (server motion filter;
     * local dir keeps everything alert-shaped).
     */
    fun pairFiles(
        files: List<Triple<String, Long?, Long>>,
        sourceLabel: String,
        fromServer: Boolean,
        fromPhoneLocal: Boolean = false,
        keep: (String) -> Boolean = { true }
    ): List<CameraAlert> {
        val byName = LinkedHashMap<String, Pair<Long?, Long>>()
        for ((name, time, size) in files) {
            val base = name.substringAfterLast('/')
                .substringAfterLast('\\')
            if (base.isEmpty() || !keep(base)) continue
            if (stemOf(base) == null) continue
            byName.putIfAbsent(base, time to size)
        }
        val out = mutableListOf<CameraAlert>()
        val consumedThumbs = mutableSetOf<String>()
        for ((name, meta) in byName) {
            if (!isVideoName(name)) continue
            val stem = stemOf(name)!!
            val thumb = listOf("$stem.jpg", "$stem.jpeg",
                "$stem-thumb.jpg", "$stem-thumb.jpeg")
                .firstOrNull { it in byName }
            if (thumb != null) consumedThumbs += thumb
            out += CameraAlert(
                name, meta.first, meta.second, sourceLabel, fromServer,
                type = TYPE_VIDEO, thumbnailName = thumb,
                fromPhoneLocal = fromPhoneLocal)
        }
        for ((name, meta) in byName) {
            if (isVideoName(name) || isThumbName(name)) continue
            if (name in consumedThumbs) continue
            out += CameraAlert(
                name, meta.first, meta.second, sourceLabel, fromServer,
                type = TYPE_PHOTO, fromPhoneLocal = fromPhoneLocal)
        }
        return sorted(out)
    }

    /**
     * Retention: given local file names newest-first by the caller's
     * ordering (we sort by the embedded stamp, which is sortable),
     * returns the mp4 names to delete beyond [keep] newest, each with
     * its -thumb.jpg if present. Never returns a plain jpg.
     */
    fun retentionDeletions(names: List<String>,
                           keep: Int = MAX_LOCAL_VIDEOS): List<String> {
        val videos = names.filter { isVideoName(it) }
            .sortedDescending() // stamp in name sorts chronologically
        if (videos.size <= keep) return emptyList()
        val present = names.toSet()
        val out = mutableListOf<String>()
        for (mp4 in videos.drop(keep)) {
            out += mp4
            val stem = stemOf(mp4) ?: continue
            for (thumb in listOf("$stem-thumb.jpg", "$stem-thumb.jpeg")) {
                if (thumb in present) out += thumb
            }
        }
        return out
    }

    fun alertsPath(limit: Int = MAX_ALERTS): String =
        "/api/lan/camera/alerts?limit=${limit.coerceIn(1, MAX_ALERTS)}"

    fun alertPath(name: String): String =
        "/api/lan/camera/alert?name=" +
            URLEncoder.encode(name, "UTF-8")

    /**
     * Parses the CC alerts reply
     * {ok,alerts:[{name,timeUnixMs,size,source,type?,
     * thumbnailName?,durationSec?}]}. Entries without a usable name
     * (and thumbnail-only -thumb.jpg entries) are dropped; newest
     * first, unknown times last. A photo entry whose name is the
     * thumbnail of a listed video is folded into that video alert.
     */
    fun parseMacAlerts(resp: Map<String, Any?>): List<CameraAlert> {
        if (resp["ok"] == false) return emptyList()
        val raw = resp["alerts"].asList().orEmpty()
        val seen = mutableSetOf<String>()
        val out = mutableListOf<CameraAlert>()
        for (item in raw) {
            val map = item.asMap() ?: continue
            val name = map["name"].asStr()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            if (!seen.add(name)) continue
            val time = (map["timeUnixMs"] as? Number)?.toLong()
                ?.takeIf { it > 0 }
                ?: (map["timeUnixMs"] as? String)?.toLongOrNull()
                    ?.takeIf { it > 0 }
            val size = (map["size"] as? Number)?.toLong()
                ?.coerceAtLeast(0) ?: 0L
            if (isThumbName(name)) continue // thumbnail only, never standalone
            // CC labels its own snapshots; anything it calls phone
            // still came through CC, so keep the Mac fetch path.
            val label = when (map["source"].asStr()?.lowercase(Locale.US)) {
                "phone" -> SOURCE_PHONE
                else -> SOURCE_MAC
            }
            val type = alertType(map["type"].asStr(), name)
            val thumb = map["thumbnailName"].asStr()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: if (type == TYPE_VIDEO) {
                    // Older/leaner CC: paired same-stem jpg is the thumb.
                    stemOf(name)?.let { "$it.jpg" }
                } else null
            val duration = (map["durationSec"] as? Number)?.toDouble()
                ?.takeIf { it > 0 }
                ?: map["durationSec"].asStr()?.toDoubleOrNull()
                    ?.takeIf { it > 0 }
            out += CameraAlert(
                name, time, size, label, fromServer = false,
                type = type,
                thumbnailName = if (type == TYPE_VIDEO) thumb else null,
                durationSec = if (type == TYPE_VIDEO) duration else null)
        }
        // Fold a separately-listed paired jpg into its video alert.
        val thumbNames = out.filter { it.isVideo }
            .mapNotNull { it.thumbnailName }.toSet()
        val folded = out.filter {
            it.isVideo || it.name !in thumbNames
        }
        return sorted(folded).take(MAX_ALERTS)
    }

    /** imageBase64 from the CC single-alert reply, or null. */
    fun parseAlertImage(resp: Map<String, Any?>): String? {
        if (resp["ok"] == false) return null
        return resp["imageBase64"].asStr()?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /** videoBase64 from the CC single-alert reply for an mp4
     *  ({ok,name,type:"video",videoBase64}), or null. */
    fun parseAlertVideo(resp: Map<String, Any?>): String? {
        if (resp["ok"] == false) return null
        return resp["videoBase64"].asStr()?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * Phone alerts on CybermanServer: files whose names say
     * motion/snapshot/alert (the phone uploads cyberman-motion-*.jpg
     * and, in video modes, cyberman-motion-*.mp4). Other hosted files
     * (coins, screenshots) are not camera alerts. A -thumb.jpg only
     * counts as a video's thumbnail, never standalone (pairFiles).
     */
    fun isServerAlertName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        val media = lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".png") || lower.endsWith(".mp4")
        if (!media) return false
        return "motion" in lower || "snapshot" in lower ||
            "alert" in lower
    }

    /**
     * Parses CybermanServer /api/files JSON into phone alerts, or
     * null when the reply isn't recognisable (server down/old) —
     * callers treat null as "no server alerts", silently.
     * `modified` is epoch seconds (ms tolerated).
     */
    fun parseServerAlerts(json: String): List<CameraAlert>? {
        val root = try {
            MiniJson.parse(json).asMap()
        } catch (e: Exception) {
            null
        } ?: return null
        if (root["ok"] != true) return null
        val files = root["files"].asList() ?: return null
        val triples = mutableListOf<Triple<String, Long?, Long>>()
        for (item in files) {
            val map = item.asMap() ?: continue
            val name = map["name"].asStr()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val modified = (map["modified"] as? Number)?.toLong()
            val timeMs = when {
                modified == null || modified <= 0 -> null
                modified > 100_000_000_000L -> modified
                else -> modified * 1000
            }
            val size = (map["size"] as? Number)?.toLong()
                ?.coerceAtLeast(0) ?: 0L
            triples += Triple(name, timeMs, size)
        }
        // Pairing: mp4+jpg / mp4+-thumb.jpg = one video alert.
        return pairFiles(triples, SOURCE_PHONE, fromServer = true) {
            isServerAlertName(it)
        }.take(MAX_ALERTS)
    }

    /**
     * Phone-local alerts from a filesDir/camera-alerts listing
     * (name,lastModifiedMs,size). Only cyberman-motion-* media count;
     * pairing/thumbnail rules as everywhere else.
     */
    fun localPhoneAlerts(
        files: List<Triple<String, Long?, Long>>
    ): List<CameraAlert> =
        pairFiles(files, SOURCE_PHONE, fromServer = false,
            fromPhoneLocal = true) { name ->
            name.lowercase(Locale.US).startsWith("cyberman-motion-")
        }.take(MAX_ALERTS)

    /** Wire maps for GET /api/camera/alerts (phone-local alerts). */
    fun alertWireMaps(alerts: List<CameraAlert>): List<Map<String, Any?>> =
        alerts.map { a ->
            val map = linkedMapOf<String, Any?>(
                "name" to a.name,
                "timeUnixMs" to a.timeUnixMs,
                "size" to a.sizeBytes,
                "source" to if (a.fromServer) "server"
                    else if (a.sourceLabel == SOURCE_MAC) "mac" else "phone",
                "type" to a.type
            )
            a.thumbnailName?.let { map["thumbnailName"] = it }
            a.durationSec?.let { map["durationSec"] = it }
            map
        }

    /** Newest first; unknown times sink to the bottom. */
    fun sorted(alerts: List<CameraAlert>): List<CameraAlert> =
        alerts.sortedWith(
            compareByDescending<CameraAlert> { it.timeUnixMs ?: Long.MIN_VALUE }
                .thenBy { it.name })

    /**
     * Mac + phone-local + server merged, newest first, capped.
     * Phone-local is primary for phone alerts: a server copy of a
     * file already shown locally (same name, or the paired jpg/mp4
     * of a local alert) is dropped so one motion shows once.
     */
    fun merge(mac: List<CameraAlert>,
              server: List<CameraAlert>,
              phoneLocal: List<CameraAlert> = emptyList()
    ): List<CameraAlert> {
        val localNames = mutableSetOf<String>()
        for (a in phoneLocal) {
            localNames += a.name
            a.thumbnailName?.let { localNames += it }
            stemOf(a.name)?.let { stem ->
                localNames += "$stem.jpg"
                localNames += "$stem.mp4"
                localNames += "$stem-thumb.jpg"
            }
        }
        val serverKept = server.filter { a ->
            a.name !in localNames &&
                (a.thumbnailName == null || a.thumbnailName !in localNames)
        }
        return sorted(mac + phoneLocal + serverKept).take(MAX_ALERTS)
    }

    /** Newest alerts for the Security Cameras card strip. */
    fun recentAlerts(alerts: List<CameraAlert>): List<CameraAlert> =
        alerts.take(RECENT_THUMBS)

    /** Full history for the View all dialog (already capped). */
    fun historyAlerts(alerts: List<CameraAlert>): List<CameraAlert> =
        alerts.take(MAX_ALERTS)

    /** Identity of a rendered list, to skip no-change rebuilds. */
    fun listKey(alerts: List<CameraAlert>): String =
        alerts.joinToString("|") {
            "${it.cacheKey}@${it.timeUnixMs ?: 0}:${it.sizeBytes}" +
                ":${it.type}:${it.thumbnailName ?: ""}" +
                ":${it.durationSec ?: ""}"
        }

    fun timeLabel(timeUnixMs: Long?, nowMs: Long,
                  timeZone: TimeZone = TimeZone.getDefault()): String {
        if (timeUnixMs == null || timeUnixMs <= 0) return "time unknown"
        val then = Calendar.getInstance(timeZone).apply {
            timeInMillis = timeUnixMs
        }
        val now = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
        }
        fun dayStart(c: Calendar): Long = (c.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dayDiff = (dayStart(now) - dayStart(then)) / 86_400_000L
        val clock = SimpleDateFormat("h:mm a", Locale.US).apply {
            this.timeZone = timeZone
        }.format(Date(timeUnixMs))
        return when (dayDiff) {
            0L -> "Today $clock"
            1L -> "Yesterday $clock"
            else -> SimpleDateFormat("MMM d, h:mm a", Locale.US).apply {
                this.timeZone = timeZone
            }.format(Date(timeUnixMs))
        }
    }

    /** "Mac · Today 2:03 PM · 123 KB" (size omitted when unknown);
     *  video alerts read "Phone · Today 2:03 PM · ▶ 0:12 · 2.1 MB". */
    fun subtitle(alert: CameraAlert, nowMs: Long,
                 timeZone: TimeZone = TimeZone.getDefault()): String =
        buildString {
            append(alert.sourceLabel)
            append(" · ").append(timeLabel(alert.timeUnixMs, nowMs, timeZone))
            videoBadge(alert)?.let { append(" · ").append(it) }
            if (alert.sizeBytes > 0) {
                append(" · ").append(ServerFormat.humanSize(alert.sizeBytes))
            }
        }
    /**
     * Enlarged-view navigation (v2.1.6): list is newest first, so
     * Previous (delta -1) goes to the newer alert and Next (+1) to
     * the older one. No wrap-around: null at either end, which the
     * UI renders as a disabled button.
     */
    fun navTarget(index: Int, delta: Int, size: Int): Int? {
        val target = index + delta
        return if (target in 0 until size) target else null
    }

    /** "3 of 12" counter for the enlarged view. */
    fun counterLabel(index: Int, size: Int): String =
        if (size <= 0) "" else "${index + 1} of $size"

    /**
     * Safe Downloads filename for Save: basename only, no path
     * separators or odd characters, real extension kept (.mp4 for
     * video alerts, .jpg default for photos).
     */
    fun saveName(alert: CameraAlert): String {
        val base = alert.name.substringAfterLast('/')
            .substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "-")
            .trim('-', '.')
        val lower = cleaned.lowercase(Locale.US)
        return when {
            cleaned.isEmpty() ->
                if (alert.isVideo) "cyberman-alert.mp4"
                else "cyberman-alert.jpg"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".png") || lower.endsWith(".mp4") -> cleaned
            alert.isVideo -> "$cleaned.mp4"
            else -> "$cleaned.jpg"
        }
    }

    /**
     * Strict basename validation for GET /api/camera/alert?name=:
     * a plain cyberman-motion-* .jpg/.mp4 file name, no separators,
     * no traversal, no leading dot. Null = refuse (400).
     */
    fun validLocalAlertName(name: String?): String? {
        val n = name?.trim() ?: return null
        if (n.isEmpty() || n.length > 128) return null
        if (n.contains('/') || n.contains('\\') || n.contains("..")) {
            return null
        }
        if (!Regex("""[A-Za-z0-9._-]+""").matches(n)) return null
        val lower = n.lowercase(Locale.US)
        if (!lower.startsWith("cyberman-motion-")) return null
        if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".mp4"))) return null
        return n
    }

    /**
     * Every file belonging to one phone-local alert (v2.3.1):
     * the photo, the paired video and the thumbnail variants of
     * the same stamp, whichever name of the alert was given
     * (photo, mp4 or -thumb.jpg). Null when [name] is not a valid
     * local alert name (traversal, separators, wrong shape) —
     * callers refuse with 400 and delete nothing.
     */
    fun alertDeleteNames(name: String?): List<String>? {
        val valid = validLocalAlertName(name) ?: return null
        var stem = stemOf(valid) ?: return null
        if (stem.lowercase(Locale.US).endsWith("-thumb")) {
            stem = stem.dropLast("-thumb".length)
        }
        if (stem.isEmpty()) return null
        return listOf(
            "$stem.jpg", "$stem.jpeg", "$stem.mp4",
            "$stem-thumb.jpg", "$stem-thumb.jpeg")
    }

    /**
     * Deletes [name]'s photo+video+thumbnail files from [dir]
     * (v2.3.1; dashboard Delete button + DELETE
     * /api/camera/alerts/<name> share this). Null = invalid name,
     * nothing touched. Missing variants are fine; a result with
     * no deleted and no failed names means the alert did not
     * exist (404). Each file's canonical path must stay inside
     * [dir], so a symlink pointing out is refused, not followed.
     */
    fun deleteLocalAlertFiles(dir: File,
                              name: String?): AlertDeleteResult? {
        val names = alertDeleteNames(name) ?: return null
        val canonicalDir = dir.canonicalPath
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (candidate in names) {
            val file = File(dir, candidate)
            if (!file.exists()) continue
            val inside = file.canonicalPath.startsWith(
                canonicalDir + File.separator)
            if (!inside || !file.isFile || !file.delete()) {
                failed += candidate
            } else {
                deleted += candidate
            }
        }
        return AlertDeleteResult(deleted, failed)
    }

    /**
     * Strict basename for a remote (Mac/server) alert file (v2.3.2):
     * plain media name, no separators/traversal/leading dot.
     * Null = refuse, send nothing.
     */
    fun validRemoteAlertName(name: String?): String? {
        val n = name?.trim() ?: return null
        if (n.isEmpty() || n.length > 128 || n.startsWith(".")) return null
        if (!Regex("""[A-Za-z0-9._-]+""").matches(n) || ".." in n) return null
        val lower = n.lowercase(Locale.US)
        if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".png") || lower.endsWith(".mp4"))) return null
        return n
    }

    /**
     * Files to delete for one remote alert (v2.3.2): main file
     * first, then its thumbnail / paired same-stem variants.
     * Empty = invalid name, delete nothing. Missing paired
     * variants are expected (404 tolerated by callers).
     */
    fun remoteDeleteNames(alert: CameraAlert): List<String> {
        val main = validRemoteAlertName(alert.name) ?: return emptyList()
        if (isThumbName(main)) return emptyList()
        val out = mutableListOf(main)
        alert.thumbnailName?.let { validRemoteAlertName(it) }
            ?.takeIf { it != main }?.let { out += it }
        stemOf(main)?.let { stem ->
            for (cand in listOf("$stem.jpg", "$stem.jpeg",
                    "$stem-thumb.jpg", "$stem-thumb.jpeg", "$stem.mp4")) {
                if (cand != main && cand !in out) out += cand
            }
        }
        return out
    }

    /** Where an alert's files live, for delete confirm text. */
    fun deleteSourceLabel(alert: CameraAlert): String = when {
        alert.fromPhoneLocal -> "this phone"
        alert.fromServer -> "CybermanServer"
        else -> "your Mac (Command Center)"
    }

    /** Byte cap for serving one local alert file. */
    fun localAlertCapBytes(name: String): Long =
        if (isVideoName(name)) 32L * 1024 * 1024 else 8L * 1024 * 1024

    /**
     * Parses an HTTP Range header ("bytes=start-end", "bytes=start-",
     * "bytes=-suffix") against [total] bytes. Returns the inclusive
     * (start,end) to serve with 206, or null when absent/invalid/
     * unsatisfiable (caller serves the full body, or 416 for a
     * well-formed but unsatisfiable range — see [rangeUnsatisfiable]).
     */
    fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header == null || total <= 0) return null
        val spec = header.trim().lowercase(Locale.US)
        if (!spec.startsWith("bytes=")) return null
        val range = spec.removePrefix("bytes=").trim()
        if (range.contains(',')) return null // multi-range: serve full
        val dash = range.indexOf('-')
        if (dash < 0) return null
        val startText = range.substring(0, dash).trim()
        val endText = range.substring(dash + 1).trim()
        if (startText.isEmpty() && endText.isEmpty()) return null
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull() ?: return null
            if (suffix <= 0) return null
            return maxOf(0L, total - suffix) to (total - 1)
        }
        val start = startText.toLongOrNull() ?: return null
        if (start < 0 || start >= total) return null
        val end = if (endText.isEmpty()) total - 1
            else endText.toLongOrNull() ?: return null
        if (end < start) return null
        return start to minOf(end, total - 1)
    }

    /** True for a well-formed Range that starts past EOF (416). */
    fun rangeUnsatisfiable(header: String?, total: Long): Boolean {
        if (header == null || total < 0) return false
        val spec = header.trim().lowercase(Locale.US)
        if (!spec.startsWith("bytes=")) return false
        val range = spec.removePrefix("bytes=").trim()
        if (range.contains(',')) return false
        val dash = range.indexOf('-')
        if (dash <= 0) return false
        val start = range.substring(0, dash).trim().toLongOrNull()
            ?: return false
        return start >= total && total > 0 || (total == 0L && start >= 0)
    }
}

/**
 * Bounded in-memory cache of fetched alert images so thumbnail
 * refreshes and tap-to-enlarge don't refetch. Evicts eldest first;
 * a single image bigger than the byte cap is never stored.
 */
class AlertImageCache(
    private val maxEntries: Int = 16,
    private val maxBytes: Long = 8L * 1024 * 1024
) {
    private val entries = LinkedHashMap<String, ByteArray>()
    private var totalBytes = 0L

    @Synchronized
    fun get(key: String): ByteArray? {
        val bytes = entries.remove(key) ?: return null
        entries[key] = bytes // refresh recency
        return bytes
    }

    @Synchronized
    fun put(key: String, bytes: ByteArray) {
        if (bytes.size > maxBytes) return
        entries.remove(key)?.let { totalBytes -= it.size }
        entries[key] = bytes
        totalBytes += bytes.size
        val it = entries.entries.iterator()
        while ((entries.size > maxEntries || totalBytes > maxBytes) &&
            it.hasNext()) {
            val eldest = it.next()
            if (eldest.key == key) break
            totalBytes -= eldest.value.size
            it.remove()
        }
    }

    /** Drop one entry (alert deleted, v2.3.1). */
    @Synchronized
    fun remove(key: String) {
        entries.remove(key)?.let { totalBytes -= it.size }
    }

    @Synchronized
    fun size(): Int = entries.size
}
