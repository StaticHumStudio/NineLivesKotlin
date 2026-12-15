package com.ninelivesaudio.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Local files often carry their track number in the title. The chapter list
 * prints its own number, so a title that repeats that same number drops it
 * instead of reading "72. 072 - Madame de Saint Meran".
 */
class ChapterLabelTest {

    @Test
    fun `a zero padded track number matching the chapter is dropped`() {
        assertEquals("72. Madame de Saint Meran", chapterListLabel(71, "072 - Madame de Saint Meran"))
        assertEquals("72. Madame de Saint Meran", chapterListLabel(71, "72 - Madame de Saint Meran"))
        assertEquals("72. Madame de Saint Meran", chapterListLabel(71, "0072 - Madame de Saint Meran"))
    }

    @Test
    fun `every separator is recognised`() {
        val expected = "5. Arrival"
        assertEquals(expected, chapterListLabel(4, "05 - Arrival"))
        assertEquals(expected, chapterListLabel(4, "05-Arrival"))
        assertEquals(expected, chapterListLabel(4, "05 – Arrival"))
        assertEquals(expected, chapterListLabel(4, "05–Arrival"))
        assertEquals(expected, chapterListLabel(4, "05 — Arrival"))
        assertEquals(expected, chapterListLabel(4, "05—Arrival"))
        assertEquals(expected, chapterListLabel(4, "05. Arrival"))
        assertEquals(expected, chapterListLabel(4, "05.Arrival"))
        assertEquals(expected, chapterListLabel(4, "05: Arrival"))
        assertEquals(expected, chapterListLabel(4, "05 : Arrival"))
        assertEquals(expected, chapterListLabel(4, "05) Arrival"))
        assertEquals(expected, chapterListLabel(4, "05_Arrival"))
        assertEquals(expected, chapterListLabel(4, "05 _ Arrival"))
    }

    @Test
    fun `a word before the number is left alone`() {
        assertEquals("72. Chapter 72", chapterListLabel(71, "Chapter 72"))
    }

    @Test
    fun `a number that is part of the title is left alone`() {
        assertEquals("1. 1984", chapterListLabel(0, "1984"))
        assertEquals("1. 1984 - Part One", chapterListLabel(0, "1984 - Part One"))
        assertEquals("3. 1984 - Part One", chapterListLabel(2, "1984 - Part One"))
    }

    @Test
    fun `a leading number that is not this chapter's number is left alone`() {
        assertEquals("6. 3 - Arrival", chapterListLabel(5, "3 - Arrival"))
    }

    @Test
    fun `a title that is only a number is never emptied`() {
        assertEquals("72. 072", chapterListLabel(71, "072"))
        assertEquals("72. 072 - ", chapterListLabel(71, "072 - "))
        assertEquals("72. 072.", chapterListLabel(71, "072."))
    }

    @Test
    fun `a decimal or time after the number is not a separator`() {
        assertEquals("1. 1.5 Interlude", chapterListLabel(0, "1.5 Interlude"))
        assertEquals("1. 1:30 Train", chapterListLabel(0, "1:30 Train"))
    }

    @Test
    fun `ordinary server chapter names are unchanged`() {
        assertEquals("1. Opening Credits", chapterListLabel(0, "Opening Credits"))
        assertEquals("2. Chapter 1", chapterListLabel(1, "Chapter 1"))
        assertEquals("12. The Return", chapterListLabel(11, "The Return"))
    }

    @Test
    fun `the bare title drops only the matching number`() {
        assertEquals("Madame de Saint Meran", chapterTitleAfterOwnNumber(72, "072 - Madame de Saint Meran"))
        assertEquals("3 - Arrival", chapterTitleAfterOwnNumber(6, "3 - Arrival"))
        assertEquals("072", chapterTitleAfterOwnNumber(72, "072"))
    }
}
