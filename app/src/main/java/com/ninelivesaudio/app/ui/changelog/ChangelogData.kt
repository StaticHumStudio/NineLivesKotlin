package com.ninelivesaudio.app.ui.changelog

data class ChangelogRelease(
    val version: String,
    val dateLabel: String,
    val sections: List<ChangelogSection>,
)

data class ChangelogSection(
    val header: String,
    val entries: List<String>,
)

object ChangelogData {
    const val ARCHIVE_SUBTITLE = "The Archive remembers every change."

    val releases = listOf(
        ChangelogRelease(
            version = "2.2.2",
            dateLabel = "Current",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Works with Audiobookshelf 3.0. Older servers work as before.",
                        "A new app icon, with a themed version for home screens that use one.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Picking a book in Android Auto that can't load no longer marks the one you're playing as finished.",
                        "Very long downloads no longer crash on Android 15 and up.",
                        "Downloads Android stopped in the background start again when you open the app.",
                        "Losing access to a book on your server no longer deletes listening that hasn't synced yet.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "2.2.1",
            dateLabel = "December 15, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Every playback speed is free. No unlock needed.",
                        "The speed picker goes up to 3.0x.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Your speed is remembered after you close the app.",
                        "A trial ending no longer changes the speed you are listening at.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Chapter lists no longer repeat the chapter number.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "2.2.0",
            dateLabel = "November 17, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Find a cover for local books, from audiobookcovers.com, Open Library or your own photos.",
                        "Android Auto reaches every book, with letter folders for big libraries.",
                        "A failed Play now tells you why.",
                        "Event whispers. The Archive now speaks up when something happens, not only at launch.",
                        "Local books use their own chapter titles.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Progress syncs the way Audiobookshelf's own apps do. An older spot never overwrites a newer one from another device.",
                        "Opening a book picks your most recent spot, so a rewind on another device sticks.",
                        "Offline listening reaches your server and counts in its stats.",
                        "A finished book reopens at the end. Press Play to start it over.",
                        "Previous Chapter restarts the chapter you're in, and goes back one from its start.",
                        "The Author view groups books by who wrote them, so \"Smith, John\" is one person.",
                        "Downloads remember their tracks, so offline play keeps the right order and chapters.",
                        "Books downloaded before 2.1.6 learn their track order the next time they play online.",
                        "Moving a local book's folder keeps its bookmarks and listening history.",
                        "The Dossier loads your whole history and shares the whole card.",
                        "Switching books is quicker, even when the server is slow to answer.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Switching books never shows or plays the wrong book.",
                        "A quick Back no longer crashes the app.",
                        "A cancelled or paused download stays that way, and a sync never undoes a download.",
                        "A restarted book resumes where you left it.",
                        "A sleep timer that ends while you're paused leaves your place alone.",
                        "A phone clock that is hours off no longer wins over your other devices.",
                        "The Whispers switch in Settings now does what it says.",
                        "A different book in an old book's folder starts fresh instead of taking its place.",
                        "Deleting the book that is playing stops it cleanly.",
                        "The bottom bar no longer flashes the wrong tab.",
                        "Purchases that fail to confirm are retried, so they are never refunded by mistake.",
                        "A cover edited on the server refreshes in the app.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "2.1.7",
            dateLabel = "October 23, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Search finds books whatever their accents or capitals.",
                        "A letter rail jumps through long lists sorted by title or author.",
                        "Download on Wi-Fi only, on by default, with a Use mobile data button for one book.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Books in a series list in reading order.",
                        "Co-written server books show under each author.",
                        "TalkBack reads each Library book as one sentence.",
                        "New downloads get their own folder, so two editions never share files.",
                        "Long chapter lists and the Dossier's Show all open fast.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Deleting a download never takes another book's files.",
                        "Pausing in the last second of a book keeps it finished.",
                        "A renamed server library shows its new name in Settings.",
                        "The grouped Library no longer crashes during a sync.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "2.1.6",
            dateLabel = "October 4, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Big libraries open right away with your saved books and refresh quietly behind them.",
                        "Coming back to the Library no longer downloads it again.",
                        "Sync fetches changes instead of your whole library, and stops checking when the app is closed.",
                        "Automatic big refreshes wait for Wi-Fi once your library is saved.",
                        "Big Series and Author views start collapsed.",
                        "Home, Dossier, and Android Auto stay quick with thousands of books.",
                        "Playback saves your place every 10 seconds, easier on the battery.",
                        "Covers load as lighter thumbnails.",
                        "Book details show chapters for server books that have them.",
                        "Failed downloads stay on the Downloads screen with Retry.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Your library catches up by itself when your server comes back.",
                        "Starting offline shows your saved books instead of a long spinner.",
                        "Downloaded books start right away when your server is unreachable.",
                        "Switching books no longer hangs while your server is down.",
                        "Play right after a download uses the downloaded copy.",
                        "A deleted download can be downloaded again.",
                        "Pause, cancel, and delete stick while a book is downloading.",
                        "The self-signed certificate setting works without a restart.",
                        "Cancelled downloads clean up their files.",
                        "Downloads keep their chapters and track order offline.",
                        "Downloaded books no longer vanish from Downloads.",
                        "A folder scan finishes even if you leave Settings.",
                        "Tabs no longer pile up after first setup.",
                        "Home no longer asks for a folder you already added.",
                        "The app reconnects on its own after a network change in the background.",
                        "One slow server check no longer empties your shelf.",
                        "Covers keep working after switching between home and VPN addresses.",
                        "Usernames with spaces can be typed.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "2.1.4",
            dateLabel = "September 29, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "The app is now free, with one optional unlock.",
                        "Try everything free for 14 days, once.",
                        "Skip silence in audiobooks.",
                        "Nine Lives can ask for a Google Play review after you have used it for a while.",
                        "Try one offline server book for free.",
                        "Download every server book with the unlock.",
                        "Locked features stay visible, so you can see exactly what the unlock includes.",
                        "Use every sorting option for free.",
                        "Use Bright and Noir themes for free.",
                        "Use the Nightwatch Dossier for 30 days for free.",
                        "Use the five-band equalizer and volume boost with the unlock.",
                        "The sleep timer waits while you are still moving, with the unlock.",
                        "Tap the Home connection status to reconnect after a loss.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Android Auto can sign in, browse, play, and show cover art.",
                        "Downloaded books with several audio files resume properly.",
                        "Library menus open beside the control you selected.",
                        "Downloads now start reliably.",
                        "Progress and resume positions are kept more reliably.",
                        "The unlock price reappears after a connection problem.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Books in nested folders now show up when you scan.",
                        "Books split across numbered discs now appear as one book.",
                        "Disc and chapter folders with matching names now stay together as one book.",
                        "The app gives a clear reason when a download cannot start.",
                        "Switching back to Audiobookshelf reconnects automatically.",
                        "Downloaded Only turns off after you reconnect.",
                        "A moved or deleted book folder no longer leaves a ghost on your shelf.",
                        "Downloaded books keep their track details through a library refresh.",
                        "Switching between local files and your server keeps your place.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "2.0.1",
            dateLabel = "July 1, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Choose a different Audiobookshelf library while offline.",
                        "Downloads continue after you close the app.",
                        "Pause, resume, or cancel downloads from notifications.",
                        "Choose Bright, AMOLED, or Candlelight themes.",
                        "Keep removed local books in an archive with their cover and listening history.",
                        "Permanently delete archived local books when you no longer need them.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Book covers stay available when you are offline.",
                        "The app notices an offline server faster.",
                        "Android Auto shows cover art for downloaded books.",
                        "Download progress on a book page moves more smoothly.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Local mode no longer shows books from your server.",
                        "Offline progress keeps the length of a completed chapter.",
                        "Downloaded audiobooks keep playing when the app closes.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "2.0.0",
            dateLabel = "June 10, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Listen to audiobooks stored on this device.",
                        "Choose folders that hold your local audiobooks.",
                        "Find titles, authors, and chapter details in local folders.",
                        "Play tracks from local folders in their natural order.",
                        "See chapters for local audiobooks.",
                        "Save bookmarks in local audiobooks.",
                        "Keep listening history and Dossier reports for local audiobooks.",
                        "Switch between local books and Audiobookshelf books.",
                        "See a Local status while listening to local books.",
                        "Choose Local or Audiobookshelf when you first open the app.",
                        "Follow setup guides for local folders and Audiobookshelf.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Local listening progress stays on your device.",
                        "Clearing the cache keeps your local setup.",
                        "Opening the app no longer signs you out unexpectedly.",
                        "Playback, downloads, and syncing recover more reliably after startup.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "1.0.1",
            dateLabel = "April 17, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "The equalizer labels all five bands correctly.",
                        "Voice searches work in Android Auto.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Unsafe server certificates are rejected.",
                        "System bars display correctly on modern phones.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "1.0",
            dateLabel = "April 7, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Read open source licenses inside the app.",
                        "Review and reset the saved certificate for your server.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Remember your preferred library.",
                        "Use a flatter library, downloads, and Settings layout.",
                        "Check your server connection faster.",
                        "Book covers use less memory while loading.",
                        "The equalizer shows the number of bands on your device.",
                        "The contact address is correct.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Only trusted apps can control your playback.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "0.95",
            dateLabel = "February 25, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "Resume playback with an automatic rewind.",
                        "Let the sleep timer wait while you are moving.",
                        "Reset the sleep timer by shaking your phone.",
                        "Choose how far playback rewinds when the timer ends.",
                        "Refresh your server connection from Settings.",
                        "See the app version and studio link in Settings.",
                        "Send an optional crash or feedback email.",
                        "Choose from six time periods in the Nightwatch Dossier.",
                        "Skip chapters from Android Auto.",
                        "See vintage placeholders when a book has no cover.",
                        "Choose among multiple libraries and keep your selection.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "The Nightwatch Dossier uses the library you selected.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Android Auto shows chapter lengths and cover art.",
                        "Reports leave out private account details.",
                        "Listening reports share reliably.",
                        "Finished books recover their playback and chapter position.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "0.9",
            dateLabel = "February 23, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "See book, narrator, genre, and listening time patterns in the Nightwatch Dossier.",
                        "Share a listening report as an image.",
                        "Make quiet audiobooks louder.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Starting playback no longer crashes the app.",
                        "Android Auto opens the book you selected.",
                        "The app reconnects after your phone sleeps or returns from the background.",
                    ),
                ),
            ),
        ),
        ChangelogRelease(
            version = "0.6",
            dateLabel = "February 20, 2026",
            sections = listOf(
                ChangelogSection(
                    header = "New",
                    entries = listOf(
                        "See your listening history.",
                        "Connect to servers with self-signed certificates.",
                        "Filter and group your library.",
                        "Browse and search your library in Android Auto.",
                        "See download progress in the app.",
                        "See chapter progress in playback notifications.",
                    ),
                ),
                ChangelogSection(
                    header = "Improved",
                    entries = listOf(
                        "Recently Played uses the right order.",
                        "Library lists use a more compact layout.",
                        "Book covers show a fluorescent progress border.",
                        "Book descriptions keep their formatting.",
                    ),
                ),
                ChangelogSection(
                    header = "Fixed",
                    entries = listOf(
                        "Chapter seeking stays in sync.",
                    ),
                ),
            ),
        ),
    )
}

fun shouldShowChangelogBadge(currentVersion: String, lastSeenVersion: String): Boolean =
    currentVersion.isNotBlank() && currentVersion != lastSeenVersion

/**
 * Improved and Fixed render as one block. The data keeps them separate so
 * each entry stays tagged by what it actually was, and only the presentation
 * collapses them.
 */
fun displaySections(sections: List<ChangelogSection>): List<ChangelogSection> {
    val (mergeable, keep) = sections.partition { it.header == "Improved" || it.header == "Fixed" }
    if (mergeable.size < 2) return sections
    return keep + ChangelogSection(
        header = "Improved and fixed",
        entries = mergeable.flatMap { it.entries },
    )
}
