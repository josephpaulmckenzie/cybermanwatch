package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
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
            "https://192.168.254.79:8772/api/lan/camera/alerts?limit=30",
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

    // ------------------------------------------------ v2.1.8 video

    @Test fun macVideoAlertParsedWithThumbAndDuration() {
        val resp = linkedMapOf<String, Any?>(
            "ok" to true,
            "alerts" to listOf(
                linkedMapOf<String, Any?>(
                    "name" to "mac-20261215-120000.mp4",
                    "timeUnixMs" to 1_700_000_300_000L,
                    "size" to 2_400_000, "source" to "mac",
                    "type" to "video",
                    "thumbnailName" to "mac-20261215-120000-thumb.jpg",
                    "durationSec" to 12.0),
                linkedMapOf<String, Any?>(
                    "name" to "mac-20261215-110000.jpg",
                    "timeUnixMs" to 1_700_000_200_000L,
                    "size" to 98_765, "source" to "mac",
                    "type" to "photo")))
        val alerts = CameraAlertsLogic.parseMacAlerts(resp)
        assertEquals(2, alerts.size)
        assertTrue(alerts[0].isVideo)
        assertEquals("mac-20261215-120000-thumb.jpg",
            alerts[0].thumbnailName)
        assertEquals(12.0, alerts[0].durationSec!!, 0.0)
        assertEquals("▶ 0:12",
            CameraAlertsLogic.videoBadge(alerts[0]))
        assertFalse(alerts[1].isVideo)
        assertNull(CameraAlertsLogic.videoBadge(alerts[1]))
        // Type inferred from name when wire type absent.
        val inferred = CameraAlertsLogic.parseMacAlerts(
            linkedMapOf<String, Any?>("ok" to true, "alerts" to listOf(
                linkedMapOf<String, Any?>(
                    "name" to "mac-x.mp4", "timeUnixMs" to 5L,
                    "size" to 10, "source" to "mac"))))
        assertTrue(inferred[0].isVideo)
        assertEquals("mac-x.jpg", inferred[0].thumbnailName)
    }

    @Test fun macPairedJpgFoldedAndThumbNeverStandalone() {
        val resp = linkedMapOf<String, Any?>(
            "ok" to true,
            "alerts" to listOf(
                linkedMapOf<String, Any?>(
                    "name" to "mac-a.mp4", "timeUnixMs" to 300L,
                    "size" to 10, "source" to "mac", "type" to "video",
                    "thumbnailName" to "mac-a.jpg"),
                linkedMapOf<String, Any?>(
                    "name" to "mac-a.jpg", "timeUnixMs" to 300L,
                    "size" to 5, "source" to "mac", "type" to "photo"),
                linkedMapOf<String, Any?>(
                    "name" to "mac-b-thumb.jpg", "timeUnixMs" to 200L,
                    "size" to 5, "source" to "mac", "type" to "photo")))
        val alerts = CameraAlertsLogic.parseMacAlerts(resp)
        // Paired jpg folds into the video; orphan thumb dropped.
        assertEquals(1, alerts.size)
        assertEquals("mac-a.mp4", alerts[0].name)
    }

    @Test fun parseAlertVideoBase64() {
        assertEquals("AAAA", CameraAlertsLogic.parseAlertVideo(
            linkedMapOf<String, Any?>("ok" to true,
                "name" to "x.mp4", "type" to "video",
                "videoBase64" to "AAAA")))
        assertNull(CameraAlertsLogic.parseAlertVideo(
            linkedMapOf<String, Any?>("ok" to false,
                "videoBase64" to "AAAA")))
        assertNull(CameraAlertsLogic.parseAlertVideo(
            linkedMapOf<String, Any?>("ok" to true,
                "imageBase64" to "AAAA")))
    }

    @Test fun serverMp4MotionIsVideoAndPairs() {
        assertTrue(CameraAlertsLogic.isServerAlertName(
            "cyberman-motion-20261215-120000.mp4"))
        assertFalse(CameraAlertsLogic.isServerAlertName(
            "holiday.mp4"))
        val json = """{"ok":true,"files":[
            {"name":"cyberman-motion-20261215-120000.mp4",
             "size":2400000,"modified":1700000300},
            {"name":"cyberman-motion-20261215-120000.jpg",
             "size":90000,"modified":1700000300},
            {"name":"cyberman-motion-20261215-110000.mp4",
             "size":2300000,"modified":1700000200},
            {"name":"cyberman-motion-20261215-110000-thumb.jpg",
             "size":80000,"modified":1700000200},
            {"name":"cyberman-motion-20261215-100000-thumb.jpg",
             "size":70000,"modified":1700000100},
            {"name":"coin.jpg","size":1,"modified":1700000400}]}"""
        val alerts = CameraAlertsLogic.parseServerAlerts(json)!!
        // Two video alerts; paired jpg + thumbs never standalone.
        assertEquals(2, alerts.size)
        assertTrue(alerts.all { it.isVideo && it.fromServer })
        assertEquals("cyberman-motion-20261215-120000.jpg",
            alerts[0].thumbnailName)
        assertEquals(
            "cyberman-motion-20261215-110000-thumb.jpg",
            alerts[1].thumbnailName)
    }

    @Test fun localPhoneAlertsPairingThumbExclusion() {
        val files = listOf(
            Triple("cyberman-motion-20261215-120000.mp4", 300L, 10L),
            Triple("cyberman-motion-20261215-120000.jpg", 300L, 5L),
            Triple("cyberman-motion-20261215-110000.mp4", 200L, 10L),
            Triple("cyberman-motion-20261215-110000-thumb.jpg",
                200L, 5L),
            Triple("cyberman-motion-20261215-100000.jpg", 100L, 5L),
            Triple("other.jpg", 400L, 5L))
        val alerts = CameraAlertsLogic.localPhoneAlerts(files)
        assertEquals(3, alerts.size)
        assertTrue(alerts[0].isVideo && alerts[0].fromPhoneLocal)
        assertEquals("cyberman-motion-20261215-120000.jpg",
            alerts[0].thumbnailName)
        assertTrue(alerts[1].isVideo)
        assertFalse(alerts[2].isVideo)
        assertEquals("Phone", alerts[2].sourceLabel)
    }

    @Test fun mergePhoneLocalPrimaryOverServer() {
        val local = CameraAlertsLogic.localPhoneAlerts(listOf(
            Triple("cyberman-motion-a.mp4", 300L, 10L),
            Triple("cyberman-motion-a.jpg", 300L, 5L)))
        val server = listOf(
            CameraAlert("cyberman-motion-a.mp4", 300L, 10L,
                "Phone", true, type = "video",
                thumbnailName = "cyberman-motion-a.jpg"),
            CameraAlert("cyberman-motion-b.jpg", 200L, 5L,
                "Phone", true))
        val merged = CameraAlertsLogic.merge(
            emptyList(), server, local)
        // Server copy of the local clip dropped; older server
        // photo (no local copy) kept.
        assertEquals(2, merged.size)
        assertTrue(merged[0].fromPhoneLocal)
        assertEquals("cyberman-motion-b.jpg", merged[1].name)
    }

    @Test fun saveNameMp4AndSubtitleBadge() {
        val video = CameraAlert("cyberman-motion-a.mp4", 1L, 10L,
            "Phone", false, type = "video", durationSec = 12.0,
            fromPhoneLocal = true)
        assertEquals("cyberman-motion-a.mp4",
            CameraAlertsLogic.saveName(video))
        assertEquals("cyberman-alert.mp4", CameraAlertsLogic.saveName(
            CameraAlert("///", null, 0, "Phone", false,
                type = "video")))
        val now = 1_700_000_000_000L
        val sub = CameraAlertsLogic.subtitle(
            video.copy(timeUnixMs = now), now,
            TimeZone.getTimeZone("UTC"))
        assertTrue(sub, sub.contains("▶ 0:12"))
        assertEquals("0:12", CameraAlertsLogic.durationLabel(12.0))
        assertEquals("1:05", CameraAlertsLogic.durationLabel(65.0))
        assertNull(CameraAlertsLogic.durationLabel(null))
        assertNull(CameraAlertsLogic.durationLabel(0.0))
    }

    @Test fun retentionSelectionKeepsNewest50ClipsOnly() {
        val names = mutableListOf<String>()
        for (i in 1..55) {
            val stamp = "202612%02d-120000".format(i)
            names += "cyberman-motion-$stamp.mp4"
            names += "cyberman-motion-$stamp-thumb.jpg"
            names += "cyberman-motion-$stamp.jpg"
        }
        val deletions = CameraAlertsLogic.retentionDeletions(names)
        // 5 oldest clips + their thumbs; plain jpgs never deleted.
        assertEquals(10, deletions.size)
        assertTrue(deletions.none {
            it.endsWith(".jpg") && !it.endsWith("-thumb.jpg") })
        assertTrue("cyberman-motion-20261201-120000.mp4" in deletions)
        assertTrue(
            "cyberman-motion-20261201-120000-thumb.jpg" in deletions)
        assertFalse(
            "cyberman-motion-20261255-120000.mp4" in deletions)
        assertTrue(CameraAlertsLogic.retentionDeletions(
            names.take(20)).isEmpty())
    }

    @Test fun validLocalAlertNameAndCaps() {
        assertEquals("cyberman-motion-a.jpg",
            CameraAlertsLogic.validLocalAlertName(
                "cyberman-motion-a.jpg"))
        assertEquals("cyberman-motion-a-thumb.jpg",
            CameraAlertsLogic.validLocalAlertName(
                "cyberman-motion-a-thumb.jpg"))
        assertEquals("cyberman-motion-a.mp4",
            CameraAlertsLogic.validLocalAlertName(
                "cyberman-motion-a.mp4"))
        assertNull(CameraAlertsLogic.validLocalAlertName(
            "../cyberman-motion-a.jpg"))
        assertNull(CameraAlertsLogic.validLocalAlertName(
            "cyberman-motion-a/b.jpg"))
        assertNull(CameraAlertsLogic.validLocalAlertName(
            "cyberman-motion-..jpg"))
        assertNull(CameraAlertsLogic.validLocalAlertName(
            "evil.jpg"))
        assertNull(CameraAlertsLogic.validLocalAlertName(
            "cyberman-motion-a.png"))
        assertNull(CameraAlertsLogic.validLocalAlertName(null))
        assertNull(CameraAlertsLogic.validLocalAlertName(""))
        assertEquals(8L * 1024 * 1024,
            CameraAlertsLogic.localAlertCapBytes("x.jpg"))
        assertEquals(32L * 1024 * 1024,
            CameraAlertsLogic.localAlertCapBytes("x.mp4"))
    }

    @Test fun rangeParsing() {
        assertEquals(0L to 99L,
            CameraAlertsLogic.parseRange("bytes=0-99", 1000))
        assertEquals(500L to 999L,
            CameraAlertsLogic.parseRange("bytes=500-", 1000))
        assertEquals(900L to 999L,
            CameraAlertsLogic.parseRange("bytes=-100", 1000))
        assertEquals(0L to 999L,
            CameraAlertsLogic.parseRange("bytes=0-99999", 1000))
        assertNull(CameraAlertsLogic.parseRange(null, 1000))
        assertNull(CameraAlertsLogic.parseRange("bytes=abc", 1000))
        assertNull(CameraAlertsLogic.parseRange(
            "bytes=0-10,20-30", 1000))
        assertNull(CameraAlertsLogic.parseRange("bytes=1000-", 1000))
        assertTrue(CameraAlertsLogic.rangeUnsatisfiable(
            "bytes=1000-", 1000))
        assertFalse(CameraAlertsLogic.rangeUnsatisfiable(
            "bytes=0-99", 1000))
        assertFalse(CameraAlertsLogic.rangeUnsatisfiable(null, 1000))
    }

    @Test fun alertDeleteNamesCoverPhotoVideoThumb() {
        val expected = listOf(
            "cyberman-motion-a.jpg", "cyberman-motion-a.jpeg",
            "cyberman-motion-a.mp4",
            "cyberman-motion-a-thumb.jpg",
            "cyberman-motion-a-thumb.jpeg")
        // Whichever file of the alert is named, the whole set goes.
        assertEquals(expected, CameraAlertsLogic
            .alertDeleteNames("cyberman-motion-a.jpg"))
        assertEquals(expected, CameraAlertsLogic
            .alertDeleteNames("cyberman-motion-a.mp4"))
        assertEquals(expected, CameraAlertsLogic
            .alertDeleteNames("cyberman-motion-a-thumb.jpg"))
        // Traversal / wrong shape: refuse, delete nothing.
        assertNull(CameraAlertsLogic.alertDeleteNames(
            "../cyberman-motion-a.jpg"))
        assertNull(CameraAlertsLogic.alertDeleteNames(
            "cyberman-motion-a/b.jpg"))
        assertNull(CameraAlertsLogic.alertDeleteNames("evil.jpg"))
        assertNull(CameraAlertsLogic.alertDeleteNames(
            "cyberman-motion-a.png"))
        assertNull(CameraAlertsLogic.alertDeleteNames(null))
    }

    @Test fun deleteLocalAlertFilesDeletesWholeAlertOnly() {
        val dir = Files.createTempDirectory("alerts").toFile()
        try {
            for (name in listOf(
                "cyberman-motion-a.jpg", "cyberman-motion-a.mp4",
                "cyberman-motion-a-thumb.jpg",
                "cyberman-motion-b.jpg")) {
                File(dir, name).writeBytes(byteArrayOf(1))
            }
            val result = CameraAlertsLogic.deleteLocalAlertFiles(
                dir, "cyberman-motion-a.mp4")!!
            assertEquals(
                setOf("cyberman-motion-a.jpg",
                    "cyberman-motion-a.mp4",
                    "cyberman-motion-a-thumb.jpg"),
                result.deleted.toSet())
            assertTrue(result.failed.isEmpty())
            assertFalse(File(dir, "cyberman-motion-a.jpg").exists())
            assertFalse(File(dir, "cyberman-motion-a.mp4").exists())
            assertFalse(
                File(dir, "cyberman-motion-a-thumb.jpg").exists())
            // The other alert is untouched.
            assertTrue(File(dir, "cyberman-motion-b.jpg").exists())
            // Second delete: valid name, nothing there (404 case).
            val again = CameraAlertsLogic.deleteLocalAlertFiles(
                dir, "cyberman-motion-a.mp4")!!
            assertTrue(again.deleted.isEmpty())
            assertTrue(again.failed.isEmpty())
            // Invalid name: null, and nothing is touched.
            assertNull(CameraAlertsLogic.deleteLocalAlertFiles(
                dir, "../cyberman-motion-b.jpg"))
            assertTrue(File(dir, "cyberman-motion-b.jpg").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun deleteLocalAlertFilesRefusesSymlinkEscape() {
        val dir = Files.createTempDirectory("alerts").toFile()
        val outside = Files.createTempFile("outside", ".jpg").toFile()
        try {
            outside.writeBytes(byteArrayOf(1))
            Files.createSymbolicLink(
                File(dir, "cyberman-motion-a.jpg").toPath(),
                outside.toPath())
            val result = CameraAlertsLogic.deleteLocalAlertFiles(
                dir, "cyberman-motion-a.jpg")!!
            assertTrue(result.deleted.isEmpty())
            assertEquals(listOf("cyberman-motion-a.jpg"),
                result.failed)
            assertTrue(outside.exists())
        } finally {
            dir.deleteRecursively(); outside.delete()
        }
    }

    @Test fun alertImageCacheRemove() {
        val cache = AlertImageCache()
        cache.put("k", byteArrayOf(1, 2, 3))
        cache.remove("k")
        assertNull(cache.get("k"))
        assertEquals(0, cache.size())
    }

    @Test fun alertWireMapsShape() {
        val maps = CameraAlertsLogic.alertWireMaps(listOf(
            CameraAlert("cyberman-motion-a.mp4", 300L, 10L,
                "Phone", false, type = "video",
                thumbnailName = "cyberman-motion-a.jpg",
                durationSec = 12.0, fromPhoneLocal = true),
            CameraAlert("cyberman-motion-b.jpg", 200L, 5L,
                "Phone", false, fromPhoneLocal = true)))
        assertEquals("video", maps[0]["type"])
        assertEquals("phone", maps[0]["source"])
        assertEquals("cyberman-motion-a.jpg",
            maps[0]["thumbnailName"])
        assertEquals(12.0, maps[0]["durationSec"])
        assertEquals("photo", maps[1]["type"])
        assertFalse(maps[1].containsKey("thumbnailName"))
        assertFalse(maps[1].containsKey("durationSec"))
    }

    @Test fun remoteDeleteNamesPairAndValidation() {
        val mac = CameraAlert("mac-motion-a.mp4", 1L, 2L, "Mac",
            false, type = "video",
            thumbnailName = "mac-motion-a.jpg")
        assertEquals(
            listOf("mac-motion-a.mp4", "mac-motion-a.jpg",
                "mac-motion-a.jpeg", "mac-motion-a-thumb.jpg",
                "mac-motion-a-thumb.jpeg"),
            CameraAlertsLogic.remoteDeleteNames(mac))
        val server = CameraAlert("cyberman-motion-b.jpg", 1L, 2L,
            "Phone", true)
        assertEquals("cyberman-motion-b.jpg",
            CameraAlertsLogic.remoteDeleteNames(server).first())
        assertEquals("CybermanServer",
            CameraAlertsLogic.deleteSourceLabel(server))
        assertEquals("your Mac (Command Center)",
            CameraAlertsLogic.deleteSourceLabel(mac))
        for (bad in listOf("../evil.jpg", "a/b.jpg", ".hidden.jpg",
                "x.txt", "mac-motion-a-thumb.jpg", "")) {
            val a = CameraAlert(bad, 1L, 2L, "Mac", false)
            assertTrue(bad, CameraAlertsLogic
                .remoteDeleteNames(a).isEmpty())
        }
    }
}
