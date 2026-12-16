package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.7: SMS parsing, contact matching, confirmation state machine. */
class SmsTest {

    private val contacts = listOf(
        SmsCandidate("Mom", "+1 555-123-4567"),
        SmsCandidate("John Smith", "555-222-3333"),
        SmsCandidate("John Jones", "555-444-5555"),
        SmsCandidate("Tiffany Long", "555-666-7777")
    )

    // --- CommandParser ---

    @Test fun textAndTextsParse() {
        val t = CommandParser.parse("Text, Mom on my way!")
        assertEquals(Command.TEXT, t.command)
        assertEquals("Mom on my way!", t.argument)
        assertEquals(Command.TEXTS, CommandParser.parse("texts").command)
        assertEquals("Mom", CommandParser.parse("Texts, Mom.").argument)
        // Existing notification reply is untouched.
        assertEquals(Command.REPLY, CommandParser.parse("reply hello").command)
    }

    // --- ContactMatcher ---

    @Test fun matcherExactAndFirstName() {
        val one = ContactMatcher.resolve(contacts, "Mom")
        assertTrue(one is ContactMatcher.Resolution.One)
        assertEquals("Mom", (one as ContactMatcher.Resolution.One).candidate.name)
        val full = ContactMatcher.resolve(contacts, "john smith")
        assertEquals("John Smith",
            (full as ContactMatcher.Resolution.One).candidate.name)
    }

    @Test fun matcherAmbiguousFirstName() {
        val r = ContactMatcher.resolve(contacts, "John")
        assertTrue(r is ContactMatcher.Resolution.Ambiguous)
        assertEquals(2, (r as ContactMatcher.Resolution.Ambiguous).candidates.size)
    }

    @Test fun matcherNoneAndFuzzy() {
        assertEquals(ContactMatcher.Resolution.None,
            ContactMatcher.resolve(contacts, "Zebra"))
        // One-edit dictation typo still finds Tiffany.
        val r = ContactMatcher.resolve(contacts, "Tiffani")
        assertTrue(r is ContactMatcher.Resolution.One)
    }

    @Test fun matcherDedupesSameNumber() {
        val dup = contacts + SmsCandidate("Mom", "5551234567")
        val r = ContactMatcher.resolve(dup, "Mom")
        assertTrue(r is ContactMatcher.Resolution.One)
    }

    // --- SmsCommandParse ---

    @Test fun parseNameMessage() {
        val p = SmsCommandParse.parse("Mom on my way", contacts)
        assertTrue(p is SmsCommandParse.Parsed.Target)
        p as SmsCommandParse.Parsed.Target
        assertEquals("Mom", p.candidate.name)
        assertEquals("on my way", p.message)
    }

    @Test fun parseLongestNameWins() {
        val p = SmsCommandParse.parse("John Smith running late", contacts)
        assertEquals("John Smith",
            (p as SmsCommandParse.Parsed.Target).candidate.name)
        assertEquals("running late", p.message)
        // Short name + message mentioning another contact still splits right.
        val q = SmsCommandParse.parse("Mom call John Smith please", contacts)
        assertEquals("Mom", (q as SmsCommandParse.Parsed.Target).candidate.name)
        assertEquals("call John Smith please", q.message)
    }

    @Test fun parseAmbiguousChoice() {
        val p = SmsCommandParse.parse("John see you at 5", contacts)
        assertTrue(p is SmsCommandParse.Parsed.Choice)
        assertEquals(2, (p as SmsCommandParse.Parsed.Choice).candidates.size)
        assertEquals("see you at 5", p.message)
    }

    @Test fun parseNumberForms() {
        val a = SmsCommandParse.parse("5551234567 hello there", contacts)
        assertTrue(a is SmsCommandParse.Parsed.Target)
        // Known number resolves to the contact name.
        assertEquals("Mom", (a as SmsCommandParse.Parsed.Target).candidate.name)
        val b = SmsCommandParse.parse("555 999 8888 hello there", contacts)
        b as SmsCommandParse.Parsed.Target
        assertEquals("…8888", b.candidate.name)
        assertEquals("hello there", b.message)
        val c = SmsCommandParse.parse("+1-555-999-8888 hi", contacts)
        assertEquals("hi", (c as SmsCommandParse.Parsed.Target).message)
    }

    @Test fun parseQuotedName() {
        val p = SmsCommandParse.parse("\"John Smith\" running late", contacts)
        assertEquals("John Smith",
            (p as SmsCommandParse.Parsed.Target).candidate.name)
    }

    @Test fun parseErrors() {
        assertTrue(SmsCommandParse.parse("", contacts)
            is SmsCommandParse.Parsed.Error)
        assertTrue(SmsCommandParse.parse("Mom", contacts)
            is SmsCommandParse.Parsed.Error)
        assertTrue(SmsCommandParse.parse("Zebra hello", contacts)
            is SmsCommandParse.Parsed.Error)
        assertTrue(SmsCommandParse.parse("123 hi", contacts)
            is SmsCommandParse.Parsed.Error)
    }

    // --- SmsSession confirmation state machine ---

    @Test fun confirmRequiresYesOnce() {
        val s = SmsSession()
        val mom = contacts[0]
        s.offerConfirm(mom, "hi", 1_000)
        assertTrue(s.isActive(2_000))
        val confirmed = s.confirmYes(3_000)
        assertEquals(mom, confirmed!!.first)
        assertEquals("hi", confirmed.second)
        // Exactly once: a second yes sends nothing.
        assertNull(s.confirmYes(4_000))
        assertFalse(s.isActive(4_000))
    }

    @Test fun confirmExpires() {
        val s = SmsSession(ttlMs = 1_000)
        s.offerConfirm(contacts[0], "hi", 0)
        assertNull(s.confirmYes(2_000))
        assertFalse(s.isActive(2_000))
    }

    @Test fun choiceThenConfirm() {
        val s = SmsSession()
        s.offerChoice(listOf(contacts[1], contacts[2]), "see you", 0)
        // Yes before choosing sends nothing.
        assertNull(s.confirmYes(100))
        val picked = s.choose(2, 200)
        assertEquals("John Jones", picked!!.name)
        assertEquals("see you", s.pendingMessage())
        assertEquals("John Jones", s.confirmYes(300)!!.first.name)
    }

    @Test fun chooseOutOfRangeKeepsPending() {
        val s = SmsSession()
        s.offerChoice(listOf(contacts[1], contacts[2]), "hi", 0)
        assertNull(s.choose(9, 100))
        assertTrue(s.isActive(100))
        s.cancel()
        assertFalse(s.isActive(100))
    }

    // --- Masking / truncation / format ---

    @Test fun maskShowsLast4Only() {
        assertEquals("…4567", SmsText.mask("+1 (555) 123-4567"))
        assertFalse(SmsText.confirmPrompt(contacts[0], "hi").contains("555"))
        assertTrue(SmsText.confirmPrompt(contacts[0], "hi").contains("…4567"))
        assertTrue(SmsText.confirmPrompt(contacts[0], "hi").contains("yes"))
    }

    @Test fun sameNumberSuffix() {
        assertTrue(SmsText.sameNumber("+1 555-123-4567", "5551234567"))
        assertFalse(SmsText.sameNumber("555-123-4567", "555-123-9999"))
    }

    @Test fun truncateEmojiSafe() {
        val body = "a".repeat(299) + "😀" + "b".repeat(50)
        val out = SmsText.truncate(body)
        assertTrue(out.endsWith("…"))
        assertFalse(Character.isHighSurrogate(out[out.length - 2]))
        assertEquals("short", SmsText.truncate("short"))
    }

    @Test fun formatInboxAndThread() {
        val inbox = SmsFormat.inbox(listOf(
            SmsItem("Mom", "12:30", "call me"),
            SmsItem("…9999", "11:00", "your code is 123456")
        ))
        assertTrue(inbox.contains("Mom (12:30): call me"))
        assertTrue(inbox.contains("text reply"))
        val thread = SmsFormat.thread("Mom", listOf(
            SmsItem("Mom", "12:30", "call me"),
            SmsItem("Mom", "12:31", "ok", outgoing = true)
        ))
        assertTrue(thread.contains("You (12:31): ok"))
        assertTrue(SmsFormat.inbox(emptyList()).contains("No text"))
    }

    @Test fun replyEligibilityExactSenderOnly() {
        assertTrue(SmsReply.replyable("+1 555-010-1234"))
        assertTrue(SmsReply.replyable("40404")) // short code
        assertFalse(SmsReply.replyable(""))
        assertFalse(SmsReply.replyable("5550101234;5550109999")) // group
        assertFalse(SmsReply.replyable("BANK-ALERTS")) // sender ID
        assertTrue(SmsReply.disabledReason("BANK-ALERTS")!!
            .contains("can't receive"))
        assertTrue(SmsReply.disabledReason("")!!.contains("No sender"))
    }

    // --- Menu appends (existing numbering untouched) ---

    @Test fun menuAppendsTexts() {
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "texts"),
            Menu.resolveNumber(MenuScreen.MAIN, 9))
        assertEquals(MenuChoice.Action(MenuScreen.PHONE, "texts"),
            Menu.resolveNumber(MenuScreen.PHONE, 10))
        assertEquals(MenuChoice.Action(MenuScreen.MAIN, "photo"),
            Menu.resolveNumber(MenuScreen.MAIN, 7))
        assertEquals(MenuChoice.Action(MenuScreen.PHONE, "battery"),
            Menu.resolveNumber(MenuScreen.PHONE, 9))
    }
}
