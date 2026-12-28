package com.subtracks.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsCodecTest {
    @Test
    fun encodesSyncedLyricsAsLrc() {
        val text =
            LyricsCodec.encode(
                Lyrics(
                    synced = true,
                    lang = "xxx",
                    offsetMs = 0,
                    lines =
                        listOf(
                            LyricsLine("First", 0),
                            LyricsLine("Second", 2_000),
                            LyricsLine("Third", 61_250),
                        ),
                ),
            )

        assertEquals("[0:00.00]First\n[0:02.00]Second\n[1:01.25]Third", text)
    }

    @Test
    fun encodesUnsyncedLyricsAsPlainText() {
        val text =
            LyricsCodec.encode(
                Lyrics(
                    synced = false,
                    lang = null,
                    lines = listOf(LyricsLine("First"), LyricsLine("Second")),
                ),
            )

        assertEquals("First\nSecond", text)
    }

    @Test
    fun decodesSyncedLrcBackToLines() {
        val lyrics =
            LyricsCodec.decode(
                SongLyrics(
                    sourceId = 1,
                    songId = "s1",
                    synced = true,
                    lang = "xxx",
                    offsetMs = 500,
                    text = "[0:00.00]First\n[0:02.00]Second\n[1:01.25]Third",
                ),
            )!!

        assertEquals(true, lyrics.synced)
        assertEquals("xxx", lyrics.lang)
        assertEquals(500L, lyrics.offsetMs)
        assertEquals(listOf(0L, 2_000L, 61_250L), lyrics.lines.map { it.startMs })
        assertEquals(listOf("First", "Second", "Third"), lyrics.lines.map { it.text })
    }

    @Test
    fun decodesTimestampsWithoutFractions() {
        val lyrics =
            LyricsCodec.decode(
                SongLyrics(1, "s1", synced = true, lang = null, offsetMs = 0, text = "[1:02]Alone"),
            )!!

        assertEquals(62_000L, lyrics.lines.single().startMs)
        assertEquals("Alone", lyrics.lines.single().text)
    }

    @Test
    fun keepsUnmarkedLinesWithinSyncedLyrics() {
        val lyrics =
            LyricsCodec.decode(
                SongLyrics(1, "s1", synced = true, lang = null, offsetMs = 0, text = "[0:01]First\nBridge"),
            )!!

        assertNull(lyrics.lines[1].startMs)
        assertEquals("Bridge", lyrics.lines[1].text)
    }

    @Test
    fun dropsBlankLinesAndRejectsEmptyText() {
        assertNull(LyricsCodec.decode(SongLyrics(1, "s1", synced = false, lang = null, offsetMs = 0, text = "\n \n")))
    }

    @Test
    fun findsTheActiveLineByPosition() {
        val lines =
            listOf(
                LyricsLine("a", 0),
                LyricsLine("b", 2_000),
                LyricsLine("c", 4_000),
            )

        assertEquals(-1, LyricsCodec.activeLine(lines, 0, -1))
        assertEquals(0, LyricsCodec.activeLine(lines, 0, 0))
        assertEquals(0, LyricsCodec.activeLine(lines, 0, 1_999))
        assertEquals(1, LyricsCodec.activeLine(lines, 0, 2_000))
        assertEquals(2, LyricsCodec.activeLine(lines, 0, 99_999))
    }

    @Test
    fun shiftsTheActiveLineByTheOffset() {
        val lines = listOf(LyricsLine("a", 1_000), LyricsLine("b", 3_000))

        assertEquals(0, LyricsCodec.activeLine(lines, 2_000, 0))
        assertEquals(1, LyricsCodec.activeLine(lines, 2_000, 1_000))
        assertEquals(-1, LyricsCodec.activeLine(lines, -2_000, 1_500))
        assertEquals(0, LyricsCodec.activeLine(lines, -2_000, 3_000))
    }
}
