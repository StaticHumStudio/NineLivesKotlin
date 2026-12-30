# Google Play Store Listing: Nine Lives Audio

> **This file is a MIRROR, not a source.**
>
> The canonical copy lives in the marketing package
> (`reference/play-store-listing.txt`) and is what is actually live on Play.
> Sync this file FROM there before editing it, never the other way round, and
> never patch it in place from memory. Doing that is how the previous version of
> this file drifted into describing a server-only app roughly a month after the
> listing had been rewritten local-first.
>
> **No prices in this copy.** Prices vary by region and the unlock price will
> move as features land. The in-app product page states the real number in the
> user's own currency, so naming one here can only ever be wrong somewhere.
>
> **The short description is deliberately unchanged in 2.1.0.** It currently
> leads with Audiobookshelf, and post-flip the widest funnel is local-file
> listeners, so a change is probably right. It ships as a store-listing
> experiment AFTER the flip settles, one hypothesis at a time. Changing it
> alongside a new build and a price flip would make the result unreadable.

---

## App Name
Nine Lives Audiobook Player

## Short Description (80 chars max)
Your vault, your 9 lives. Local Audiobooks & Audiobookshelf Client

## Full Description (4,000 chars max)

Nine Lives is an audiobook player for Android ... for the books already on your phone and the ones on your own server.

Play audiobooks straight from folders on your device. No account, no subscription, no cloud. Point Nine Lives at a folder and it builds a library from your files. Or connect your own self-hosted Audiobookshelf server and carry your whole collection across devices. Your choice, your data.

LOCAL LIBRARY
Pick any folder of audio on your device and Nine Lives turns it into a browsable library, reading cover art and embedded chapters and metadata. Everything stays on your device ... no server, no login, nothing uploaded.

ARCHIVE SHELF
Remove a folder and Nine Lives keeps the cover and your listening history on an Archive shelf, so a book you finished never just vanishes. Re-add the folder and it comes right back, or delete it for good whenever you want.

PLAYBACK
Background audio that keeps playing with the screen off. Full media notification with play/pause, skip, seek bar, and cover art. Lock-screen controls and audio focus that pauses for calls. Every playback speed from 0.5x to 3.0x is free. The unlock adds silence skipping, volume boost for quiet recordings, a 5-band equalizer, and Android Auto.

CHAPTERS & PROGRESS
Navigate by chapter with a chapter-level seek bar and markers. Your position is saved locally; with a server it syncs both ways, backed by an offline queue that flushes automatically when you reconnect.

SLEEP TIMER
A countdown with a motion-sensing grace window ... if you're still awake when it expires, it notices movement and extends. Shake to reset. Optional auto-rewind so you never lose your place.

LIBRARY
Browse with sorting, tab filters (All, In Progress, Completed, Downloaded), and grouping by series, author, or genre. Search by title, author, narrator, or series.

OFFLINE DOWNLOADS (SERVER MODE)
Download books from your Audiobookshelf server for complete offline playback. Free keeps one downloaded book at a time. The unlock removes the limit and adds the queue you can pause and resume. Either way the app auto-switches to downloaded-only when the server is unreachable.

THEMES
Four looks, including a true-black AMOLED theme. The vault is free. The lighting is part of the unlock.

LISTENING ANALYTICS
The Nightwatch Dossier tracks total time, session counts, per-book breakdowns, top narrators and authors, and shareable summary cards.

BOOKMARKS
Mark any position with a custom title.

NO AI, NOTHING PHONES HOME
No AI features, no chatbot, no summarizer, and nothing that ships your listening anywhere to build one. Nine Lives reads your files and plays them. That is the whole product.

FREE AND UNLOCKED
Nine Lives is free to use: full playback at any speed, your local folders, your Audiobookshelf server, chapters, bookmarks, sleep timer. The free version keeps one downloaded book at a time and a 30-minute sleep timer. A single one-time unlock removes those limits forever ... unlimited offline books, full timer control. No subscription, no ads either way. If you bought Nine Lives when it was a paid app, you already have everything. Nothing is taken away.

PRIVACY FIRST
No analytics, no tracking, no ads. Local libraries never leave your device. In server mode, your data stays between you and your server ... Static Hum Studio runs no servers of its own. Crash reports and feedback are opt-in and go through your email client. Credentials are encrypted with AES-256-GCM.

Audiobookshelf is optional ... Nine Lives works fully with local files alone. When connected, it's a third-party client and is not affiliated with the Audiobookshelf project (https://www.audiobookshelf.org/).

Android 11+ (API 30).

## What's New (Release Notes)

v2.2.2

Works with Audiobookshelf 3.0, and older servers work as before. If you use a password and your server moves to 3.0, you may need to sign in once more.

Fixed: a book Android Auto can't load no longer marks the one you're playing as finished. Very long downloads no longer crash on Android 15 and up. Losing access to a book no longer deletes listening that hasn't synced yet.

Also: a new app icon.

v2.2.1

Every playback speed is now free, and the picker goes up to 3.0x. No unlock needed. Your speed is remembered when you close the app, and a trial ending no longer changes the speed you are listening at.

The paid unlock still opens the full sleep timer, unlimited offline Audiobookshelf books, silence skipping, the equalizer, auto-rewind, grouping, two more themes, and the Archive Shelf. Nothing was taken from anyone who already bought it.

Chapter lists no longer repeat the chapter number.

v2.2.0

Progress now syncs the way Audiobookshelf's own apps do. An older spot never overwrites a newer one from another device, and offline listening reaches your server. New: Find a cover for local books from audiobookcovers.com, Open Library or your photos. Android Auto reaches every book. A failed Play says why. Also: finished books reopen at the end, Previous Chapter restarts your chapter, switching books is faster, and a quick Back no longer crashes.

v2.1.7

Built for big libraries. The Library opens right away with your saved books, and sync fetches changes instead of your whole library. New: search ignores accents and capitals, series list in reading order, co-written server books show under each author, a letter rail for long lists, and a Download on Wi-Fi only setting. Also: your library catches up when your server returns, offline starts are fast, deleting a download never touches another book's files, and finished books stay finished.

v2.1.4

Nine Lives is now free. Point it at a folder of audiobooks or your Audiobookshelf server and start listening. One optional unlock opens every speed, unlimited offline books, and the full sleep timer. Paid-app owners are grandfathered. New: silence skipping.

Fixed: nested folders and multi-disc sets scan correctly, moved or deleted folders leave no ghosts, downloads keep their track details, reconnecting after a network drop works, and switching between local files and server keeps your place.

v2.0.0

Local playback is here. You can now load audiobooks straight from your device and listen with no Audiobookshelf server required.

- New Local mode: play audiobooks stored on your device, no server needed
- Import a folder of books and start listening right away
- Local bookmarks and listening history kept on device
- Friendlier first-run welcome screen to help you get set up
- Audiobookshelf server mode, sync, and Android Auto are unchanged

---

## Category
Books & Reference

## Tags (up to 5)
audiobook, audiobookshelf, audiobook player, offline audiobooks, self-hosted
