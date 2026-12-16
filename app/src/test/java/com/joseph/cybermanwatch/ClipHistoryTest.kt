package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** v1.8 Clipboard Time Machine: history store logic, search,
 *  restore parsing, pick/clear session, follow-up priority. */
class ClipHistoryTest {

    private fun entries(vararg texts: String): List<ClipEntry> {
        var list = emptyList<ClipEntry>()
        texts.forEachIndexed { i, t ->
            list = ClipHistoryLogic.add(list, t, ClipSource.PHONE, 1000L + i)
        }
        return list
    }

    @Test fun addIsNewestFirstWithSourceAndTime() {
        var list = ClipHistoryLogic.add(emptyList(), "first", ClipSource.PHONE, 100)
        list = ClipHistoryLogic.add(list, "second", ClipSource.MAC, 200)
        assertEquals(2, list.size)
        assertEquals("second", list[0].text)
        assertEquals(ClipSource.MAC, list[0].source)
        assertEquals(200L, list[0].atMs)
        assertEquals("first", ClipHistoryLogic.entryAt(list, 2)?.text)
        assertNull(ClipHistoryLogic.entryAt(list, 3))
        assertNull(ClipHistoryLogic.entryAt(list, 0))
    }

    @Test fun consecutiveDuplicatesCollapseAndRefresh() {
        var list = ClipHistoryLogic.add(emptyList(), "same", ClipSource.MAC, 100)
        list = ClipHistoryLogic.add(list, "same", ClipSource.PHONE, 300)
        assertEquals(1, list.size)
        assertEquals(300L, list[0].atMs)
        assertEquals(ClipSource.PHONE, list[0].source)
        // Non-consecutive duplicate is a new entry (restore moves to top).
        list = ClipHistoryLogic.add(list, "other", ClipSource.PHONE, 400)
        list = ClipHistoryLogic.add(list, "same", ClipSource.PHONE, 500)
        assertEquals(listOf("same", "other", "same"), list.map { it.text })
    }

    @Test fun capAtFiftyAndBlankIgnored() {
        var list = emptyList<ClipEntry>()
        for (i in 1..60) {
            list = ClipHistoryLogic.add(list, "clip$i", ClipSource.PHONE, i.toLong())
        }
        assertEquals(ClipHistoryLogic.MAX_ENTRIES, list.size)
        assertEquals("clip60", list.first().text)
        assertEquals("clip11", list.last().text)
        assertEquals(list, ClipHistoryLogic.add(list, "   ", ClipSource.PHONE, 999))
    }

    @Test fun storedTextCappedEmojiSafe() {
        val long = "a".repeat(5000)
        val list = ClipHistoryLogic.add(emptyList(), long, ClipSource.MAC, 1)
        assertEquals(ClipHistoryLogic.MAX_TEXT_CHARS, list[0].text.length)
        val emoji = "a".repeat(3999) + "😀" + "b".repeat(100)
        val capped = ClipHistoryLogic.normalize(emoji)!!
        assertTrue(capped.length <= ClipHistoryLogic.MAX_TEXT_CHARS)
        assertFalse(Character.isHighSurrogate(capped.last()))
    }

    @Test fun searchKeepsOriginalNumbers() {
        val list = entries("apple pie", "banana", "Apple sauce", "cherry")
        // newest first: cherry(1) Apple sauce(2) banana(3) apple pie(4)
        val hits = ClipHistoryLogic.search(list, "apple")
        assertEquals(listOf(2, 4), hits.map { it.first })
        assertEquals("Apple sauce", hits[0].second.text)
        assertTrue(ClipHistoryLogic.search(list, "zzz").isEmpty())
        // Blank query = latest 10 with numbers.
        val latest = ClipHistoryLogic.search(list, "")
        assertEquals(listOf(1, 2, 3, 4), latest.map { it.first })
    }

    @Test fun listCapsAtTen() {
        var list = emptyList<ClipEntry>()
        for (i in 1..20) list = ClipHistoryLogic.add(list, "match$i", ClipSource.PHONE, i.toLong())
        assertEquals(10, ClipHistoryLogic.search(list, "").size)
        assertEquals(10, ClipHistoryLogic.search(list, "match").size)
    }

    @Test fun previewCollapsesAndTruncates() {
        assertEquals("a b c", ClipHistoryLogic.preview("a\n  b\tc"))
        val p = ClipHistoryLogic.preview("x".repeat(200))
        assertEquals(ClipHistoryLogic.PREVIEW_CHARS + 1, p.length)
        assertTrue(p.endsWith("…"))
    }

    @Test fun formatListShowsNumberTimeSourcePreview() {
        val tz = TimeZone.getTimeZone("UTC")
        val noon = 1_700_000_000_000L // fixed instant
        val list = listOf(
            ClipEntry("hello world", ClipSource.MAC, noon),
            ClipEntry("older", ClipSource.PHONE, noon - 60_000)
        )
        val text = ClipHistoryLogic.formatList(
            ClipHistoryLogic.search(list, ""), noon)
        assertTrue(text.contains("1. "))
        assertTrue(text.contains("· mac · hello world"))
        assertTrue(text.contains("2. "))
        assertTrue(text.contains("· phone · older"))
        assertTrue(text.contains("Reply with a number"))
        // timeLabel sanity in a fixed zone
        assertTrue(ClipHistoryLogic.timeLabel(noon, noon, tz)
            .matches(Regex("""\d{2}:\d{2}""")))
        assertTrue(ClipHistoryLogic.timeLabel(noon - 86_400_000, noon, tz)
            .startsWith("yest "))
    }

    @Test fun formatListEmptyStates() {
        assertTrue(ClipHistoryLogic.formatList(emptyList(), 0)
            .contains("No clips saved yet"))
        assertTrue(ClipHistoryLogic.formatList(emptyList(), 0, "zzz")
            .contains("No saved clip matches"))
    }

    @Test fun codecRoundTripAndGarbage() {
        val list = listOf(
            ClipEntry("with \"quotes\" and \n newline 😀", ClipSource.MAC, 123),
            ClipEntry("plain", ClipSource.PHONE, 456)
        )
        assertEquals(list, ClipHistoryLogic.decode(ClipHistoryLogic.encode(list)))
        assertTrue(ClipHistoryLogic.decode("").isEmpty())
        assertTrue(ClipHistoryLogic.decode("not json").isEmpty())
        assertTrue(ClipHistoryLogic.decode("{}").isEmpty())
        assertTrue(ClipHistoryLogic.decode("[{\"x\":1}]").isEmpty())
    }

    @Test fun clipsParsing() {
        assertTrue(ClipCommandParse.parseClips("") is ClipCommandParse.Clips.List)
        assertTrue(ClipCommandParse.parseClips("clear")
            is ClipCommandParse.Clips.ClearRequest)
        assertTrue(ClipCommandParse.parseClips("Clear.")
            is ClipCommandParse.Clips.ClearRequest)
        assertTrue(ClipCommandParse.parseClips("clear yes")
            is ClipCommandParse.Clips.ClearConfirmed)
        val search = ClipCommandParse.parseClips("Bob Dylan")
        assertTrue(search is ClipCommandParse.Clips.Search)
        assertEquals("Bob Dylan", (search as ClipCommandParse.Clips.Search).query)
    }

    @Test fun restoreParsing() {
        assertEquals(3, ClipCommandParse.parseRestore("restore 3"))
        assertEquals(3, ClipCommandParse.parseRestore("Restore 3."))
        assertEquals(-1, ClipCommandParse.parseRestore("restore"))
        assertEquals(-1, ClipCommandParse.parseRestore("restore 0"))
        assertEquals(-1, ClipCommandParse.parseRestore("restore 99"))
        assertEquals(-1, ClipCommandParse.parseRestore("restore abc"))
        assertNull(ClipCommandParse.parseRestore("hello world"))
        assertNull(ClipCommandParse.parseRestore("restored 3"))
    }

    @Test fun commandParserClipsAndClip() {
        assertEquals(Command.CLIPS, CommandParser.parse("clips").command)
        assertEquals("dylan", CommandParser.parse("Clips, dylan.").argument
            .lowercase().trim('.', ','))
        assertEquals(Command.CLIP, CommandParser.parse("clip restore 2").command)
        assertEquals("restore 2", CommandParser.parse("clip restore 2").argument)
        assertEquals(Command.CLIP, CommandParser.parse("clip hello").command)
    }

    @Test fun macClipRestoreParsing() {
        val a = MacCommandParser.parse("clip restore 4")
        assertTrue(a is MacCommandParser.MacAction.ClipboardRestore)
        assertEquals(4, (a as MacCommandParser.MacAction.ClipboardRestore).number)
        assertTrue(MacCommandParser.parse("clip restore")
            is MacCommandParser.MacAction.Invalid)
        assertTrue(MacCommandParser.parse("clip hello")
            is MacCommandParser.MacAction.ClipboardSet)
        assertTrue(MacCommandParser.parse("clipboard")
            is MacCommandParser.MacAction.ClipboardGet)
    }

    @Test fun pickSessionOnlyShownNumbersRestore() {
        val s = ClipPickSession()
        s.offerPick(listOf(2, 4), nowMs = 1000)
        assertTrue(s.isActive(1000))
        assertNull(s.choose(1, 1000)) // not shown; state stays open
        assertTrue(s.isActive(1000))
        assertEquals(4, s.choose(4, 1000))
        assertFalse(s.isActive(1000)) // consumed
        assertNull(s.choose(2, 1000))
    }

    @Test fun pickSessionExpires() {
        val s = ClipPickSession(ttlMs = 1000)
        s.offerPick(listOf(1), nowMs = 0)
        assertTrue(s.isActive(1000))
        assertFalse(s.isActive(1001))
        assertNull(s.choose(1, 1001))
    }

    @Test fun clearSessionConfirmOnce() {
        val s = ClipPickSession()
        s.offerClear(nowMs = 0)
        assertTrue(s.isConfirmClear(0))
        assertNull(s.choose(1, 0)) // numbers don't clear
        assertTrue(s.confirmClear(0))
        assertFalse(s.confirmClear(0)) // exactly once
        assertFalse(s.isActive(0))
    }

    @Test fun followupPrioritySmsBeatsClipsBeatsMenu() {
        // Bare number with everything open -> SMS.
        assertEquals(FollowupPriority.Target.SMS,
            FollowupPriority.decide(true, true, "3", isBareNumber = true))
        // Yes with SMS + clips open -> SMS.
        assertEquals(FollowupPriority.Target.SMS,
            FollowupPriority.decide(true, true, "yes", isBareNumber = false))
        // Number with only clips open -> clips, not menu.
        assertEquals(FollowupPriority.Target.CLIPS,
            FollowupPriority.decide(false, true, "3", isBareNumber = true))
        // Yes for clips clear.
        assertEquals(FollowupPriority.Target.CLIPS,
            FollowupPriority.decide(false, true, "yes", isBareNumber = false))
        // Number with nothing open -> menu.
        assertEquals(FollowupPriority.Target.MENU,
            FollowupPriority.decide(false, false, "3", isBareNumber = true))
        // Ordinary command -> none (pending states get cancelled).
        assertEquals(FollowupPriority.Target.NONE,
            FollowupPriority.decide(true, true, "lights", isBareNumber = false))
        assertEquals(FollowupPriority.Target.NONE,
            FollowupPriority.decide(false, false, "yes", isBareNumber = false))
    }

    @Test fun macMenuAppendsClipHistory() {
        val entries = Menu.numberedEntries(MenuScreen.MAC)
        assertEquals("mac clipboard", Menu.parseCallback(entries[6].callbackData)
            .let { (it as MenuCallback.Action).commandText })
        assertEquals("clips", Menu.parseCallback(entries[7].callbackData)
            .let { (it as MenuCallback.Action).commandText })
        assertEquals(8, entries.size)
    }

    @Test fun botCommandsIncludeClips() {
        assertTrue(BotCommands.list.any { it.first == "clips" })
        assertTrue(BotCommands.json().contains("\"clips\""))
    }
}
