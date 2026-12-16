package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** v1.7.1 play-by-artist parsing + natural volume phrases. */
class PlaySearchTest {

    @Test fun playArtistIsSearch() {
        val p = CommandParser.parse("play Bob Dylan")
        assertEquals(Command.PLAY_SEARCH, p.command)
        assertEquals("Bob Dylan", p.argument)
    }

    @Test fun playArtistDictationPunctuation() {
        val p = CommandParser.parse("Play, Bob Dylan.")
        assertEquals(Command.PLAY_SEARCH, p.command)
        assertEquals("Bob Dylan", p.argument)
    }

    @Test fun playSomeArtistStripsSome() {
        assertEquals("Bob Dylan", CommandParser.parse("play some Bob Dylan").argument)
        assertEquals("Bob Dylan", CommandParser.parse("play me some Bob Dylan").argument)
    }

    @Test fun playKeepsLeadingTheForBandNames() {
        val p = CommandParser.parse("play The Beatles")
        assertEquals(Command.PLAY_SEARCH, p.command)
        assertEquals("The Beatles", p.argument)
    }

    @Test fun barePlayAndFillerResume() {
        assertEquals(Command.PLAY, CommandParser.parse("play").command)
        assertEquals(Command.PLAY, CommandParser.parse("play my music").command)
        assertEquals(Command.PLAY, CommandParser.parse("Play my music.").command)
        assertEquals(Command.PLAY, CommandParser.parse("play it").command)
        assertEquals(Command.PLAY, CommandParser.parse("play music").command)
        assertEquals(Command.PLAY, CommandParser.parse("play pandora").command)
        assertEquals(Command.PLAY, CommandParser.parse("resume").command)
    }

    @Test fun listenToArtistIsSearch() {
        val p = CommandParser.parse("listen to Bob Dylan")
        assertEquals(Command.PLAY_SEARCH, p.command)
        assertEquals("Bob Dylan", p.argument)
    }

    @Test fun playQueryFillerIsNull() {
        assertNull(PlayQuery.parse(""))
        assertNull(PlayQuery.parse("my music"))
        assertEquals("Bob Dylan", PlayQuery.parse("Bob Dylan please"))
    }

    @Test fun volumeUpDownPhrases() {
        assertEquals(Command.VOL_UP, CommandParser.parse("volume up").command)
        assertEquals(Command.VOL_DOWN, CommandParser.parse("volume down").command)
        assertEquals(Command.VOL_UP, CommandParser.parse("turn it up").command)
        assertEquals(Command.VOL_DOWN, CommandParser.parse("Turn it down.").command)
        assertEquals(Command.VOL_UP, CommandParser.parse("turn the music up").command)
    }

    @Test fun turnLightsNotHijacked() {
        assertEquals(Command.UNKNOWN, CommandParser.parse("turn lights off").command)
        assertEquals(Command.UNKNOWN, CommandParser.parse("volume").command)
    }
}
