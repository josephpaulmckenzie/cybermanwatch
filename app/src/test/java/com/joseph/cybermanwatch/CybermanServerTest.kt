package com.joseph.cybermanwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.9 CybermanServer wrist commands: parsing + JSON formatting. */
class CybermanServerTest {

    @Test fun serverCommandParsing() {
        assertEquals(Command.SERVER, CommandParser.parse("server").command)
        assertEquals(Command.SERVER,
            CommandParser.parse("server status").command)
        assertEquals("status", CommandParser.parse("server status").argument)
        assertEquals("files", CommandParser.parse("server files").argument)
        // Dictation punctuation/capitalization.
        assertEquals("status",
            CommandParser.parse("Server, status.").argument)
        assertEquals("files",
            CommandParser.parse("Server files!").argument)
        assertEquals(Command.SERVER,
            CommandParser.parse("cybermanserver status").command)
    }

    @Test fun serverSubcommandParsing() {
        assertEquals(ServerCommandParse.Parsed.Status,
            ServerCommandParse.parse(""))
        assertEquals(ServerCommandParse.Parsed.Status,
            ServerCommandParse.parse("status"))
        assertEquals(ServerCommandParse.Parsed.Files,
            ServerCommandParse.parse("files"))
        assertEquals(ServerCommandParse.Parsed.Help,
            ServerCommandParse.parse("help"))
        assertTrue(ServerCommandParse.parse("reboot")
            is ServerCommandParse.Parsed.Invalid)
    }

    @Test fun statusFormatting() {
        val json = """{"ok":true,"name":"CybermanServer","version":"3",""" +
            """"battery":{"percent":100,"charging":true,"health":85,""" +
            """"cycles":805,"text":"charging · health 85% · 805 cycles"},""" +
            """"uptimeSeconds":3600,"uptimeText":"1h 0m 0s",""" +
            """"storage":{"percent":56,"usedBytes":18000000000,""" +
            """"totalBytes":32000000000,"freeBytes":14000000000,""" +
            """"text":"18.0 GB used of 32.0 GB (14.0 GB free)"},""" +
            """"load":[1.19,6.8,14.29],"address":"192.168.254.82",""" +
            """"port":8000,"system":"Darwin 21.6.0","python":"3.9.9",""" +
            """"time":"2026-12-14T17:00:00"}"""
        val text = ServerFormat.status(json)!!
        assertTrue(text, text.contains("CybermanServer ONLINE"))
        assertTrue(text, text.contains("100%"))
        assertTrue(text, text.contains("health 85%"))
        assertTrue(text, text.contains("805 cycles"))
        assertTrue(text, text.contains("Uptime 1h 0m 0s"))
        assertTrue(text, text.contains("Storage 56%"))
        assertTrue(text, text.contains("Load 1.19 6.80 14.29"))
        assertTrue(text, text.contains("192.168.254.82:8000"))
    }

    @Test fun statusFormattingRejectsGarbage() {
        assertNull(ServerFormat.status("not json"))
        assertNull(ServerFormat.status("""{"ok":false}"""))
        assertNull(ServerFormat.status("""<html>dashboard</html>"""))
    }

    @Test fun filesFormatting() {
        val json = """{"ok":true,"files":[""" +
            """{"name":"notes.txt","size":33,"modified":1700000000},""" +
            """{"name":"coin.jpg","size":2500000,"modified":1700000100}]}"""
        val text = ServerFormat.files(json, "192.168.254.82:8000")!!
        assertTrue(text, text.contains("files (2)"))
        assertTrue(text, text.contains("notes.txt (33 B)"))
        assertTrue(text, text.contains("coin.jpg (2.4 MB)"))
        assertTrue(text, text.contains("http://192.168.254.82:8000/files/"))
    }

    @Test fun filesFormattingEmpty() {
        val text = ServerFormat.files(
            """{"ok":true,"files":[]}""", "192.168.254.82:8000")!!
        assertTrue(text, text.contains("No files"))
        assertTrue(text, text.contains("/files/"))
        assertNull(ServerFormat.files("nope", "h:1"))
    }

    @Test fun humanSizes() {
        assertEquals("0 B", ServerFormat.humanSize(0))
        assertEquals("512 B", ServerFormat.humanSize(512))
        assertEquals("1.0 KB", ServerFormat.humanSize(1024))
        assertEquals("1.0 MB", ServerFormat.humanSize(1024 * 1024))
        assertEquals("1.0 GB", ServerFormat.humanSize(1024L * 1024 * 1024))
    }
}
