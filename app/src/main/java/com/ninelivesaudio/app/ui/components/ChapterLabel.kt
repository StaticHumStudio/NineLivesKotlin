package com.ninelivesaudio.app.ui.components

/**
 * A leading track number and its separator, as ripped files often carry them:
 * "072 - Madame de Saint Meran", "3. Arrival", "12_Epilogue". A separator that
 * runs straight into a digit ("1.5", "1:30", "1-2") is not a separator.
 */
private val LEADING_NUMBER = Regex("""^\s*(\d+)\s*[-–—.:)_](?!\d)\s*(.*)$""")

/**
 * The chapter title to show beside a number the app prints itself. When the
 * title already starts with that same number ("072 - Madame de Saint Meran" as
 * chapter 72), the number and its separator are dropped so the row does not
 * say it twice. Any other title, including one whose leading number is a
 * different number or one that is nothing but a number, comes back unchanged.
 */
internal fun chapterTitleAfterOwnNumber(number: Int, title: String): String {
    val match = LEADING_NUMBER.matchEntire(title) ?: return title
    val digits = match.groupValues[1].trimStart('0')
    val rest = match.groupValues[2]
    if (digits != number.toString() || rest.isBlank()) return title
    return rest
}

/** "72. Madame de Saint Meran" for the chapter at [index] (zero-based). */
internal fun chapterListLabel(index: Int, title: String): String {
    val number = index + 1
    return "$number. ${chapterTitleAfterOwnNumber(number, title)}"
}
