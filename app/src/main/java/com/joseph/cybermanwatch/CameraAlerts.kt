package com.joseph.cybermanwatch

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
    val fromServer: Boolean
) {
    val cacheKey: String get() = "$sourceLabel:$name"
}

object CameraAlertsLogic {
    const val MAX_ALERTS = 30
    /** Newest alerts shown as thumbnails in the card strip. */
    const val RECENT_THUMBS = 6
    const val SOURCE_MAC = "Mac"
    const val SOURCE_PHONE = "Phone"

    fun alertsPath(limit: Int = MAX_ALERTS): String =
        "/api/lan/camera/alerts?limit=${limit.coerceIn(1, MAX_ALERTS)}"

    fun alertPath(name: String): String =
        "/api/lan/camera/alert?name=" +
            URLEncoder.encode(name, "UTF-8")

    /**
     * Parses the CC alerts reply
     * {ok,alerts:[{name,timeUnixMs,size,source}]}. Entries without a
     * usable name are dropped; newest first, unknown times last.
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
            // CC labels its own snapshots; anything it calls phone
            // still came through CC, so keep the Mac fetch path.
            val label = when (map["source"].asStr()?.lowercase(Locale.US)) {
                "phone" -> SOURCE_PHONE
                else -> SOURCE_MAC
            }
            out += CameraAlert(name, time, size, label, fromServer = false)
        }
        return sorted(out).take(MAX_ALERTS)
    }

    /** imageBase64 from the CC single-alert reply, or null. */
    fun parseAlertImage(resp: Map<String, Any?>): String? {
        if (resp["ok"] == false) return null
        return resp["imageBase64"].asStr()?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * Phone snapshots on CybermanServer: image files whose names say
     * motion/snapshot/alert (the phone uploads cyberman-motion-*.jpg).
     * Other hosted images (coins, screenshots) are not camera alerts.
     */
    fun isServerAlertName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        val image = lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".png")
        if (!image) return false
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
        val out = mutableListOf<CameraAlert>()
        for (item in files) {
            val map = item.asMap() ?: continue
            val name = map["name"].asStr()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            if (!isServerAlertName(name)) continue
            val modified = (map["modified"] as? Number)?.toLong()
            val timeMs = when {
                modified == null || modified <= 0 -> null
                modified > 100_000_000_000L -> modified
                else -> modified * 1000
            }
            val size = (map["size"] as? Number)?.toLong()
                ?.coerceAtLeast(0) ?: 0L
            out += CameraAlert(name, timeMs, size, SOURCE_PHONE,
                fromServer = true)
        }
        return sorted(out).take(MAX_ALERTS)
    }

    /** Newest first; unknown times sink to the bottom. */
    fun sorted(alerts: List<CameraAlert>): List<CameraAlert> =
        alerts.sortedWith(
            compareByDescending<CameraAlert> { it.timeUnixMs ?: Long.MIN_VALUE }
                .thenBy { it.name })

    /** Mac + phone merged, newest first, capped for display. */
    fun merge(mac: List<CameraAlert>,
              server: List<CameraAlert>): List<CameraAlert> =
        sorted(mac + server).take(MAX_ALERTS)

    /** Newest alerts for the Security Cameras card strip. */
    fun recentAlerts(alerts: List<CameraAlert>): List<CameraAlert> =
        alerts.take(RECENT_THUMBS)

    /** Full history for the View all dialog (already capped). */
    fun historyAlerts(alerts: List<CameraAlert>): List<CameraAlert> =
        alerts.take(MAX_ALERTS)

    /** Identity of a rendered list, to skip no-change rebuilds. */
    fun listKey(alerts: List<CameraAlert>): String =
        alerts.joinToString("|") {
            "${it.cacheKey}@${it.timeUnixMs ?: 0}:${it.sizeBytes}"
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

    /** "Mac · Today 2:03 PM · 123 KB" (size omitted when unknown). */
    fun subtitle(alert: CameraAlert, nowMs: Long,
                 timeZone: TimeZone = TimeZone.getDefault()): String =
        buildString {
            append(alert.sourceLabel)
            append(" · ").append(timeLabel(alert.timeUnixMs, nowMs, timeZone))
            if (alert.sizeBytes > 0) {
                append(" · ").append(ServerFormat.humanSize(alert.sizeBytes))
            }
        }

    /**
     * Safe Downloads filename for Save: basename only, no path
     * separators or odd characters, real image extension kept
     * (.jpg default).
     */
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

    fun saveName(alert: CameraAlert): String {
        val base = alert.name.substringAfterLast('/')
            .substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "-")
            .trim('-', '.')
        val lower = cleaned.lowercase(Locale.US)
        return when {
            cleaned.isEmpty() -> "cyberman-alert.jpg"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".png") -> cleaned
            else -> "$cleaned.jpg"
        }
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

    @Synchronized
    fun size(): Int = entries.size
}
