package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** v2.1.4 camera alerts (Recent alerts strip in the Security
 *  Cameras card + View all history): CC list/image parsing,
 *  CybermanServer phone-snapshot filtering, merge/caps, labels,
 *  cache bounds. */
class CameraAlertsTest {

    private fun macResp(): Map<String, Any?> = linkedMapOf(
        "ok" to true,
        "alerts" to listOf(
            linkedMapOf<String, Any?>(
                "name" to "mac-20261215-100000.jpg",
                "timeUnixMs" to 1_700_000_100_000L,
                "size" to 123_456, "source" to "mac"),
            linkedMapOf<String, Any?>(
                "name" to "mac-20261215-110000.jpg",
                "timeUnixMs" to 1_700_000_200_000L,
                "size" to 98_765, "source" to "mac")))

    @Test fun macAlertsParsedNewestFirst() {
        val alerts = CameraAlertsLogic.parseMacAlerts(macResp())
        assertEquals(2, alerts.size)
        assertEquals("mac-20261215-110000.jpg", alerts[0].name)
        assertEquals(1_700_000_200_000L, alerts[0].timeUnixMs)
        assertEquals(98_765L, alerts[0].sizeBytes)
        assertEquals("Mac", alerts[0].sourceLabel)
        assertFalse(alerts[0].fromServer)
    }

    @Test fun macAlertsTolerateJunkEntries() {
        val resp = linkedMapOf<String, Any?>(
            "ok" to true,
            "alerts" to listOf(
                "not a map",
                linkedMapOf<String, Any?>("size" to 5),
                linkedMapOf<String, Any?>("name" to "  "),
                linkedMapOf<String, Any?>(
                    "name" to "a.jpg", "timeUnixMs" to "1700000000000",
                    "size" to -4, "source" to "phone"),
                linkedMapOf<String, Any?>("name" to "a.jpg"),
                linkedMapOf<String, Any?>("name" to "b.jpg")))
        val alerts = CameraAlertsLogic.parseMacAlerts(resp)
        assertEquals(2, alerts.size)
        // Timed entry first, unknown time last; dupe dropped.
        assertEquals("a.jpg", alerts[0].name)
        assertEquals("Phone", alerts[0].sourceLabel)
        assertEquals(0L, alerts[0].sizeBytes)
        assertEquals("b.jpg", alerts[1].name)
        assertNull(alerts[1].timeUnixMs)
    }

    @Test fun macAlertsErrorAndMissingListAreEmpty() {
        assertTrue(CameraAlertsLogic.parseMacAlerts(
            linkedMapOf("ok" to false, "error" to "nope")).isEmpty())
        assertTrue(CameraAlertsLogic.parseMacAlerts(
            linkedMapOf("ok" to true)).isEmpty())
    }

    @Test fun macAlertsCappedAt30() {
        val many = (1..40).map {
            linkedMapOf<String, Any?>(
                "name" to "alert-$it.jpg",
                "timeUnixMs" to 1_700_000_000_000L + it)
        }
        val alerts = CameraAlertsLogic.parseMacAlerts(
            linkedMapOf("ok" to true, "alerts" to many))
        assertEquals(30, alerts.size)
        assertEquals("alert-40.jpg", alerts[0].name)
    }

    @Test fun alertPathsEncodedAndClamped() {
        assertEquals("/api/lan/camera/alerts?limit=30",
            CameraAlertsLogic.alertsPath())
        assertEquals("/api/lan/camera/alerts?limit=30",
            CameraAlertsLogic.alertsPath(999))
        assertEquals("/api/lan/camera/alerts?limit=1",
            CameraAlertsLogic.alertsPath(0))
        assertEquals(
            "/api/lan/camera/alert?name=mac+alert%2F1.jpg",
            CameraAlertsLogic.alertPath("mac alert/1.jpg"))
        // Through the LAN client: host normalization + :8772 kept.
        assertEquals(
            "http://192.168.254.79:8772/api/lan/camera/alerts?limit=30",
            MacCameraLanClient.requestUrl("192.168.254.79:8765",
                CameraAlertsLogic.alertsPath()))
    }

    @Test fun alertImageParsing() {
        assertEquals("QUJD", CameraAlertsLogic.parseAlertImage(
            linkedMapOf("ok" to true, "name" to "a.jpg",
                "imageBase64" to "QUJD")))
        assertNull(CameraAlertsLogic.parseAlertImage(
            linkedMapOf("ok" to false, "imageBase64" to "QUJD")))
        assertNull(CameraAlertsLogic.parseAlertImage(
            linkedMapOf("ok" to true, "name" to "a.jpg")))
        assertNull(CameraAlertsLogic.parseAlertImage(
            linkedMapOf("ok" to true, "imageBase64" to "  ")))
    }

    @Test fun serverAlertNameFilter() {
        assertTrue(CameraAlertsLogic.isServerAlertName(
            "cyberman-motion-20261214-220000.jpg"))
        assertTrue(CameraAlertsLogic.isServerAlertName(
            "Snapshot_1.PNG"))
        assertTrue(CameraAlertsLogic.isServerAlertName(
            "alert-front.jpeg"))
        assertFalse(CameraAlertsLogic.isServerAlertName("coin.jpg"))
        assertFalse(CameraAlertsLogic.isServerAlertName(
            "cyberman-mac-20261214-220000.jpg"))
        assertFalse(CameraAlertsLogic.isServerAlertName(
            "motion-notes.txt"))
    }

    @Test fun serverAlertsParsedFromFilesJson() {
        val json = """{"ok":true,"files":[""" +
            """{"name":"notes.txt","size":33,"modified":1700000000},""" +
            """{"name":"coin.jpg","size":2500000,"modified":1700000100},""" +
            """{"name":"cyberman-motion-20261214-220000.jpg",""" +
            """"size":45678,"modified":1700000200}]}"""
        val alerts = CameraAlertsLogic.parseServerAlerts(json)!!
        assertEquals(1, alerts.size)
        assertEquals("cyberman-motion-20261214-220000.jpg",
            alerts[0].name)
        assertEquals(1_700_000_200_000L, alerts[0].timeUnixMs)
        assertEquals(45_678L, alerts[0].sizeBytes)
        assertEquals("Phone", alerts[0].sourceLabel)
        assertTrue(alerts[0].fromServer)
    }

    @Test fun serverAlertsUnrecognisableIsNullForSilentOffline() {
        assertNull(CameraAlertsLogic.parseServerAlerts("not json"))
        assertNull(CameraAlertsLogic.parseServerAlerts(
            """{"ok":false}"""))
        assertNull(CameraAlertsLogic.parseServerAlerts(
            """<html>dashboard</html>"""))
        assertEquals(0, CameraAlertsLogic.parseServerAlerts(
            """{"ok":true,"files":[]}""")!!.size)
    }

    @Test fun mergeSortsAndCapsStripAndHistoryBounded() {
        val mac = (1..20).map {
            CameraAlert("mac-$it.jpg", 1_000L * it, 10, "Mac", false)
        }
        val phone = (1..20).map {
            CameraAlert("cyberman-motion-$it.jpg",
                1_000L * it + 500, 10, "Phone", true)
        }
        val merged = CameraAlertsLogic.merge(mac, phone)
        assertEquals(30, merged.size)
        assertEquals("cyberman-motion-20.jpg", merged[0].name)
        // Card strip: newest 6 only.
        assertEquals(6, CameraAlertsLogic.recentAlerts(merged).size)
        assertEquals(merged.take(6),
            CameraAlertsLogic.recentAlerts(merged))
        // View all dialog: the full merged history.
        assertEquals(30, CameraAlertsLogic.historyAlerts(merged).size)
        assertEquals(merged, CameraAlertsLogic.historyAlerts(merged))
        // Short lists pass through both untouched.
        val few = merged.take(3)
        assertEquals(few, CameraAlertsLogic.recentAlerts(few))
        assertEquals(few, CameraAlertsLogic.historyAlerts(few))
        assertTrue(CameraAlertsLogic.recentAlerts(emptyList())
            .isEmpty())
        assertTrue(CameraAlertsLogic.historyAlerts(emptyList())
            .isEmpty())
    }

    @Test fun timeLabelsTodayYesterdayOlderUnknown() {
        val tz = TimeZone.getTimeZone("America/New_York")
        fun at(dayOffset: Int, hour: Int): Long =
            Calendar.getInstance(tz).apply {
                set(2026, Calendar.DECEMBER, 15, 12, 0, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, 3)
            }.timeInMillis
        val now = at(0, 13)
        assertEquals("Today 2:03 PM",
            CameraAlertsLogic.timeLabel(at(0, 14), now, tz))
        assertEquals("Yesterday 2:03 PM",
            CameraAlertsLogic.timeLabel(at(-1, 14), now, tz))
        assertEquals("Dec 12, 2:03 PM",
            CameraAlertsLogic.timeLabel(at(-3, 14), now, tz))
        assertEquals("time unknown",
            CameraAlertsLogic.timeLabel(null, now, tz))
        assertEquals("time unknown",
            CameraAlertsLogic.timeLabel(0, now, tz))
    }

    @Test fun subtitleAndSaveName() {
        val tz = TimeZone.getTimeZone("America/New_York")
        val now = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 15, 13, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val alert = CameraAlert("mac-1.jpg", now - 3_600_000,
            123_456, "Mac", false)
        assertEquals("Mac · Today 12:00 PM · 120.6 KB",
            CameraAlertsLogic.subtitle(alert, now, tz))
        assertEquals("mac-1.jpg", CameraAlertsLogic.saveName(alert))
        assertEquals("evil-name.jpg", CameraAlertsLogic.saveName(
            CameraAlert("../../evil name", null, 0, "Mac", false)))
        assertEquals("shot.png", CameraAlertsLogic.saveName(
            CameraAlert("shot.png", null, 0, "Phone", true)))
        assertEquals("cyberman-alert.jpg",
            CameraAlertsLogic.saveName(
                CameraAlert("///", null, 0, "Mac", false)))
    }

    @Test fun listKeyChangesWithContent() {
        val a = listOf(CameraAlert("a.jpg", 1, 2, "Mac", false))
        val b = listOf(CameraAlert("a.jpg", 1, 3, "Mac", false))
        assertEquals(CameraAlertsLogic.listKey(a),
            CameraAlertsLogic.listKey(a.toList()))
        assertFalse(CameraAlertsLogic.listKey(a) ==
            CameraAlertsLogic.listKey(b))
    }

    @Test fun imageCacheEvictsEldestAndCapsBytes() {
        val cache = AlertImageCache(maxEntries = 2, maxBytes = 10)
        cache.put("a", ByteArray(4))
        cache.put("b", ByteArray(4))
        assertEquals(4, cache.get("a")!!.size) // a now most recent
        cache.put("c", ByteArray(4))
        assertNull(cache.get("b"))
        assertEquals(2, cache.size())
        // Oversize single image is never stored.
        cache.put("big", ByteArray(11))
        assertNull(cache.get("big"))
        // Byte cap evicts even under the entry cap.
        val byteCache = AlertImageCache(maxEntries = 10, maxBytes = 10)
        byteCache.put("x", ByteArray(6))
        byteCache.put("y", ByteArray(6))
        assertNull(byteCache.get("x"))
        assertEquals(6, byteCache.get("y")!!.size)
    }

    @Test fun navTargetNoWrapAtEnds() {
        // Newest first: Previous (-1) = newer, Next (+1) = older.
        assertEquals(1, CameraAlertsLogic.navTarget(2, -1, 12))
        assertEquals(3, CameraAlertsLogic.navTarget(2, 1, 12))
        assertNull(CameraAlertsLogic.navTarget(0, -1, 12))
        assertNull(CameraAlertsLogic.navTarget(11, 1, 12))
        assertNull(CameraAlertsLogic.navTarget(0, 1, 1))
        assertNull(CameraAlertsLogic.navTarget(0, -1, 0))
    }

    @Test fun counterLabel() {
        assertEquals("3 of 12", CameraAlertsLogic.counterLabel(2, 12))
        assertEquals("1 of 1", CameraAlertsLogic.counterLabel(0, 1))
        assertEquals("", CameraAlertsLogic.counterLabel(0, 0))
    }
}
