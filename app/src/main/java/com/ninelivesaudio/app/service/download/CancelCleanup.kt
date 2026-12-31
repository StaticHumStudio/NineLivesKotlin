package com.ninelivesaudio.app.service.download

import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.DownloadStatus
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

// ─── Cancelled download cleanup (decision is unit-testable) ───────────────
//
// A cancelled download used to leave its partial folder on disk for good
// (#51). Cleaning it up deletes user files, so every rule here leans toward
// keeping them. Any doubt at all is a Keep.

/** Where a book's download folder sits and whether the app alone owns the root. */
internal data class DownloadLocation(
    val root: File,
    val folder: File,
    /**
     * True when the root is the app's own storage, which nothing else can
     * write to on API 30+. False for a user-configured download path, which
     * may hold the user's own audiobooks.
     */
    val rootIsAppOwned: Boolean,
)

/**
 * Pick the download root the same way the engine does, without creating it.
 *
 * A configured path wins when it resolves and stays out of system dirs.
 * Otherwise [defaultRoot] (the app's own storage). The root only counts as app
 * owned when it really is [defaultRoot], so a user who typed that same path in
 * by hand still gets the full cleanup. On fallback the [defaultRoot] instance
 * itself comes back, which the engine uses to log a rejected path.
 */
internal fun resolveDownloadRoot(configuredPath: String, defaultRoot: File): Pair<File, Boolean> {
    val trimmed = configuredPath.trim()
    if (trimmed.isNotEmpty()) {
        val candidate = runCatching { File(trimmed).canonicalFile }.getOrNull()
        if (candidate != null && FORBIDDEN_DOWNLOAD_ROOTS.none { candidate.absolutePath.startsWith(it) }) {
            val defaultCanonical = runCatching { defaultRoot.canonicalFile }.getOrNull()
            return candidate to (candidate == defaultCanonical)
        }
    }
    return defaultRoot to true
}

/**
 * The folder [book]'s download writes to under [root] (#49).
 *
 * New downloads get their own "Author - Title [id]" folder. A download that
 * started before that naming ([startedWriting]: its row has bytes on record)
 * and has not written into its own folder keeps going in its old shared
 * "Author - Title" folder, so its finished tracks are not stranded. The engine
 * creates the folder it picks before writing a byte, so once a download has
 * started here its own folder exists and wins from then on. Delete and cancel
 * use this same rule to find the folder another download may be writing.
 *
 * A download sent to its full id folder, because another edition held the
 * short one (see [pickDownloadFolder]), finds that folder first whenever it
 * exists, so resume, cancel and delete go where it really wrote.
 */
internal fun bookDownloadFolder(root: File, book: AudioBook, startedWriting: Boolean): File {
    val full = File(root, fullItemDownloadFolderName(book.author, book.title, book.id))
    if (full.isDirectory) return full
    val own = File(root, itemDownloadFolderName(book.author, book.title, book.id))
    if (!startedWriting || own.exists()) return own
    val legacy = File(root, downloadFolderName(book.author, book.title, book.id))
    return if (legacy.isDirectory) legacy else own
}

/** System dirs a configured download path may never point into. */
internal val FORBIDDEN_DOWNLOAD_ROOTS = listOf("/system", "/data/data", "/data/user", "/proc", "/dev")

/**
 * Whether the engine is provably off this download, so its folder can be
 * touched at all.
 *
 * A Downloading row only qualifies once the stop was confirmed (the stop gives
 * up after a timeout and the engine may still be streaming). Paused and Failed
 * rows are never picked by the drain. A Queued row can be picked at any
 * moment, and a Completed row is a finished download that cancel must leave
 * exactly as it was, so both keep their files.
 */
internal fun cancelMayTouchFiles(status: Int, wasDownloading: Boolean, stopConfirmed: Boolean): Boolean =
    when {
        wasDownloading -> stopConfirmed
        status == DownloadStatus.Paused.ordinal -> true
        status == DownloadStatus.Failed.ordinal -> true
        else -> false
    }

internal enum class CancelKeepReason {
    /**
     * The root is a user-picked download folder. Other tools can write there
     * (a `.part` file from a browser or a sync app looks just like ours), so
     * cancel only takes half downloaded tracks whose note names this book.
     */
    USER_FOLDER,

    /** The book row is marked downloaded, so this is a finished download. */
    BOOK_DOWNLOADED,

    /** The folder is missing, so there is nothing to clean. */
    NO_FOLDER,

    /** The folder is not a plain direct child of the download root. */
    OUTSIDE_ROOT,

    /** Another book row or download points at this folder (#49). */
    SHARED,

    /** The folder holds something the engine never writes. */
    UNEXPECTED_CONTENTS,

    /** A path could not be resolved, so overlap cannot be ruled out. */
    UNRESOLVABLE,

    /**
     * A delete in a user-picked root has no track list to name this book's
     * files by, so none of them can be told from the user's own.
     */
    NO_TRACK_LIST,

    /**
     * A delete was allowed but one of this book's files would not go (storage
     * turned read only, a permission changed), so the record stays with them.
     */
    REMOVE_FAILED,
}

internal sealed interface CancelCleanupDecision {
    data class Keep(val reason: CancelKeepReason) : CancelCleanupDecision

    /**
     * Delete exactly [files] (all directly inside the canonical [folder]), then
     * [folder] itself once it is empty.
     */
    data class Delete(
        val folder: File,
        val files: List<File>,
    ) : CancelCleanupDecision
}

/**
 * Decide what a cancelled download may delete from [location].
 *
 * Kept, in this order, when:
 * - the root is a user-picked download folder rather than the app's own storage,
 * - the book row says the book is downloaded,
 * - the folder is not a real direct child of the root (a symlink, the root
 *   itself, `..`, or anything that resolves elsewhere),
 * - the folder does not exist,
 * - any [otherBookPaths] entry (another book's stored localPath) is the
 *   folder, sits inside it, or contains it, or cannot be resolved,
 * - any [otherDownloadFolders] entry (where another download row would
 *   write) is the folder,
 * - the folder holds a subdirectory, a symlink, or anything not a plain file.
 *
 * Otherwise every file goes and then the empty folder. That only ever happens
 * in the app's own storage, which nothing else can write to. After a Keep the
 * caller still removes this book's own half downloaded tracks, see
 * [removeOwnPartials].
 *
 * Content URIs in [otherBookPaths] are skipped. They come from the Storage
 * Access Framework, which cannot reach app storage on API 30+, and a
 * user-configured root is never touched at all.
 */
internal fun decideCancelCleanup(
    location: DownloadLocation,
    bookIsDownloaded: Boolean,
    otherBookPaths: List<String>,
    otherDownloadFolders: List<File>,
): CancelCleanupDecision {
    if (!location.rootIsAppOwned) return CancelCleanupDecision.Keep(CancelKeepReason.USER_FOLDER)
    if (bookIsDownloaded) return CancelCleanupDecision.Keep(CancelKeepReason.BOOK_DOWNLOADED)

    val folder = when (val contained = containedFolder(location)) {
        is Containment.Inside -> contained.folder
        is Containment.Refused -> return CancelCleanupDecision.Keep(contained.reason)
    }

    for (raw in otherBookPaths) {
        val other = bookPathAsFile(raw) ?: continue
        val otherCanonical = canonicalOrNull(other)
            ?: return CancelCleanupDecision.Keep(CancelKeepReason.UNRESOLVABLE)
        if (pathsOverlap(folder, otherCanonical)) {
            return CancelCleanupDecision.Keep(CancelKeepReason.SHARED)
        }
    }
    for (other in otherDownloadFolders) {
        val otherCanonical = canonicalOrNull(other)
            ?: return CancelCleanupDecision.Keep(CancelKeepReason.UNRESOLVABLE)
        if (otherCanonical == folder) return CancelCleanupDecision.Keep(CancelKeepReason.SHARED)
    }

    val children = listChildren(folder)
        ?: return CancelCleanupDecision.Keep(CancelKeepReason.UNRESOLVABLE)
    if (children.any { !Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }) {
        return CancelCleanupDecision.Keep(CancelKeepReason.UNEXPECTED_CONTENTS)
    }

    return CancelCleanupDecision.Delete(folder, children.map(Path::toFile))
}

/**
 * Carry out a [CancelCleanupDecision.Delete]. Deletes each listed path without
 * following links, then the folder only if it is empty by then. Never recurses.
 * Returns how many files went.
 */
internal fun applyCancelCleanup(decision: CancelCleanupDecision.Delete): Int {
    val folder = decision.folder
    var deleted = 0
    for (file in decision.files) {
        val path = file.toPath()
        // Re-check right before the delete. Only a plain file directly inside
        // this exact folder is ever removed.
        if (file.parentFile != folder) continue
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
        if (runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) deleted++
    }
    // Fails on a non-empty folder, which is the point: anything that showed
    // up since the decision stays.
    runCatching { Files.deleteIfExists(folder.toPath()) }
    return deleted
}

/**
 * Delete [audioBookId]'s half downloaded tracks from [location] and nothing
 * else, then the folder if that emptied it. Their notes prove whose they are
 * (see [partialsOf]), so this is safe where [decideCancelCleanup] keeps the
 * folder: a user-picked root, or a folder another book uses too. Returns how
 * many files went.
 */
internal fun removeOwnPartials(location: DownloadLocation, audioBookId: String): Int {
    val folder = (containedFolder(location) as? Containment.Inside)?.folder ?: return 0
    val files = partialsOf(folder, audioBookId)
    return if (files.isEmpty()) 0 else applyCancelCleanup(CancelCleanupDecision.Delete(folder, files))
}

/**
 * Most ids one book lookup binds. Android 11 ships SQLite 3.28, which refuses a
 * statement with more than 999 bound values, so a single IN over every download
 * row failed (and the cleanup quietly kept the files) past that many rows.
 */
internal const val CLEANUP_LOOKUP_CHUNK = 500

/** Run [lookup] over [ids] in chunks of at most [chunkSize] and join the results. */
internal suspend fun <T> lookUpInChunks(
    ids: List<String>,
    chunkSize: Int = CLEANUP_LOOKUP_CHUNK,
    lookup: suspend (List<String>) -> List<T>,
): List<T> {
    val results = mutableListOf<T>()
    for (chunk in ids.chunked(chunkSize)) {
        results += lookup(chunk)
    }
    return results
}

internal fun canonicalOrNull(file: File): File? = try {
    file.canonicalFile
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

/** A stored localPath as a File: plain paths and file:// URIs. Null for anything else. */
internal fun bookPathAsFile(raw: String): File? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    if (value.startsWith("file:", ignoreCase = true)) {
        val path = runCatching { URI(value).path }.getOrNull()
        // A file URI that will not parse is still a file path of some kind.
        return File(path ?: value.removePrefix("file://"))
    }
    if (value.contains("://")) return null
    return File(value)
}

/** Equal, or one sits inside the other. Both must be canonical. */
private fun pathsOverlap(a: File, b: File): Boolean {
    val pa = a.toPath()
    val pb = b.toPath()
    return pa == pb || pa.startsWith(pb) || pb.startsWith(pa)
}

// ─── Deleting a finished download (#49) ───────────────────────────────────

/** Another book whose stored localPath may be this folder, and the files it owns there. */
internal data class FolderSharer(
    val path: String,
    /** The leaf names its track list resolves to, or null when it has no track list. */
    val fileNames: List<String>?,
)

/**
 * Where a downloaded book's stored localPath sits, for [deleteDownloadFiles].
 *
 * The stored path wins over today's folder name, since the title can change
 * after the download. A folder straight inside the app's own storage counts as
 * app owned even when another root is configured now, so a book downloaded
 * before a path change can still be deleted. Anything else is judged against
 * the configured root, the same way the engine picks it. Null for a blank
 * path or a content URI, which the engine never writes.
 */
internal fun deleteLocationFor(storedPath: String, configuredPath: String, defaultRoot: File): DownloadLocation? {
    val folder = bookPathAsFile(storedPath) ?: return null
    val parent = canonicalOrNull(folder)?.parentFile
    if (parent != null && parent == canonicalOrNull(defaultRoot)) {
        return DownloadLocation(root = defaultRoot, folder = folder, rootIsAppOwned = true)
    }
    val (root, appOwned) = resolveDownloadRoot(configuredPath, defaultRoot)
    return DownloadLocation(root = root, folder = folder, rootIsAppOwned = appOwned)
}

/**
 * Decide what deleting a downloaded book may remove from [location], then
 * remove it. Uses the same rules as cancel cleanup and never recurses.
 *
 * Kept whole when:
 * - the folder is not a real direct child of the root (a symlink, the root
 *   itself, `..`, or anything that resolves elsewhere),
 * - the folder does not exist,
 * - a [sharers] path sits above or inside the folder, or will not resolve,
 * - a [sharers] entry is this exact folder but has no track list, so its
 *   files cannot be told apart from this book's,
 * - an [otherDownloadFolders] entry (where a live download row writes) is the
 *   folder.
 *
 * When another downloaded book shares this exact folder (two editions with the
 * same author and title), only [ownFileNames] that no sharer also claims go,
 * with their `.part` leftovers. The cover stays for the other book. When
 * nobody shares it and it holds only plain files, every file goes and then the
 * folder. A subfolder or link inside is never followed, so with one present
 * only this book's own files and its cover go.
 *
 * A user-picked root may hold the user's own files, so there only this book's
 * own named files, their `.part` leftovers and its cover go, never anything
 * else, and the folder only once that leaves it empty. The root itself is
 * never touched.
 */
internal fun deleteDownloadFiles(
    location: DownloadLocation,
    ownFileNames: List<String>,
    sharers: List<FolderSharer>,
    otherDownloadFolders: List<File>,
): CancelCleanupDecision {
    val decision = decideDownloadDelete(location, ownFileNames, sharers, otherDownloadFolders)
    if (decision !is CancelCleanupDecision.Delete) return decision
    applyCancelCleanup(decision)
    // A file that is still there after the delete keeps the book's record, so
    // its audio never sits on disk with nothing pointing at it.
    val left = decision.files.any { Files.exists(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
    return if (left) CancelCleanupDecision.Keep(CancelKeepReason.REMOVE_FAILED) else decision
}

/**
 * Whether a delete has to leave the book marked downloaded: its files stayed
 * because they could not be proven this book's, and dropping the record would
 * strand them out of reach. A missing folder, or a path the engine never wrote
 * (null), leaves nothing behind.
 */
internal fun deleteKeepsLocalCopy(decision: CancelCleanupDecision?): Boolean =
    decision is CancelCleanupDecision.Keep && decision.reason != CancelKeepReason.NO_FOLDER

private fun decideDownloadDelete(
    location: DownloadLocation,
    ownFileNames: List<String>,
    sharers: List<FolderSharer>,
    otherDownloadFolders: List<File>,
): CancelCleanupDecision {
    val folder = when (val contained = containedFolder(location)) {
        is Containment.Inside -> contained.folder
        is Containment.Refused -> return CancelCleanupDecision.Keep(contained.reason)
    }

    // Other books stored at exactly this folder. One above or inside it means
    // the layout is not ours to judge, so everything stays.
    val sameFolder = mutableListOf<FolderSharer>()
    for (sharer in sharers) {
        val other = bookPathAsFile(sharer.path) ?: continue
        val otherCanonical = canonicalOrNull(other)
            ?: return CancelCleanupDecision.Keep(CancelKeepReason.UNRESOLVABLE)
        if (otherCanonical == folder) {
            sameFolder += sharer
        } else if (pathsOverlap(folder, otherCanonical)) {
            return CancelCleanupDecision.Keep(CancelKeepReason.SHARED)
        }
    }
    for (other in otherDownloadFolders) {
        val otherCanonical = canonicalOrNull(other)
            ?: return CancelCleanupDecision.Keep(CancelKeepReason.UNRESOLVABLE)
        if (otherCanonical == folder) return CancelCleanupDecision.Keep(CancelKeepReason.SHARED)
    }
    if (sameFolder.any { it.fileNames == null }) {
        return CancelCleanupDecision.Keep(CancelKeepReason.SHARED)
    }

    val children = listChildren(folder)
        ?: return CancelCleanupDecision.Keep(CancelKeepReason.UNRESOLVABLE)
    val plainFiles = children.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.map(Path::toFile)

    if (location.rootIsAppOwned && sameFolder.isEmpty() && plainFiles.size == children.size) {
        return CancelCleanupDecision.Delete(folder, plainFiles)
    }
    // In a user-picked root only named files go, so with no names nothing is ours to take.
    if (!location.rootIsAppOwned && ownFileNames.isEmpty()) {
        return CancelCleanupDecision.Keep(CancelKeepReason.NO_TRACK_LIST)
    }

    val claimedByOthers = sameFolder.flatMapTo(HashSet()) { it.fileNames.orEmpty() }
    val own = ownFileNames.filterNot { it in claimedByOthers }
    val targets = buildSet {
        own.forEach { add(it); add(partFileName(it)); add(partialNoteName(it)) }
        if (sameFolder.isEmpty()) add(COVER_FILE_NAME)
    }
    return CancelCleanupDecision.Delete(folder, plainFiles.filter { it.name in targets })
}

/** One download row, as the ownership check needs it. */
internal data class DownloadOwnerRow(
    val audioBookId: String,
    val status: Int,
    /** Bytes on record. Above zero, the download has started writing (see [bookDownloadFolder]). */
    val downloadedBytes: Long = 0,
) {
    /** Still in the user's downloads: waiting, running, paused or failed. */
    val isUnfinished: Boolean
        get() = status != DownloadStatus.Completed.ordinal && status != DownloadStatus.Cancelled.ordinal
}

/**
 * Books other than [excludeBookId] that may still be writing to their folder,
 * so a delete must treat that folder as taken (see `otherDownloadFolders` on
 * [deleteDownloadFiles]).
 *
 * Any row short of Completed counts. So does a Completed row whose book is not
 * in [booksWithLocalCopy] (marked downloaded with a stored localPath). The
 * engine writes both in one step now, but a row left that way by an older
 * build or a process death between the two writes still has audio on disk and
 * no stored path that would make it a sharer. Any doubt keeps the files. The
 * folder the engine is writing right now is protected separately, see
 * [DownloadOwnership].
 */
internal fun unfinishedDownloadOwners(
    rows: List<DownloadOwnerRow>,
    booksWithLocalCopy: Set<String>,
    excludeBookId: String,
): List<String> =
    rows
        .filter { row ->
            row.status != DownloadStatus.Completed.ordinal || row.audioBookId !in booksWithLocalCopy
        }
        .map { it.audioBookId }
        .filter { it != excludeBookId }
        .distinct()

/** The cover the engine saves next to the audio. */
private const val COVER_FILE_NAME = "cover.jpg"

private sealed interface Containment {
    data class Inside(val folder: File) : Containment
    data class Refused(val reason: CancelKeepReason) : Containment
}

/**
 * The canonical book folder when it is a real directory sitting directly in
 * the canonical root. A symlink, the root itself, `..`, a deeper folder, or
 * anything that resolves elsewhere is refused. Shared by cancel and delete so
 * both stay inside the same fence.
 */
private fun containedFolder(location: DownloadLocation): Containment {
    val root = canonicalOrNull(location.root)
        ?: return Containment.Refused(CancelKeepReason.UNRESOLVABLE)
    if (Files.isSymbolicLink(location.folder.toPath())) {
        return Containment.Refused(CancelKeepReason.OUTSIDE_ROOT)
    }
    val folder = canonicalOrNull(location.folder)
        ?: return Containment.Refused(CancelKeepReason.UNRESOLVABLE)
    if (folder == root || folder.parentFile != root) {
        return Containment.Refused(CancelKeepReason.OUTSIDE_ROOT)
    }
    if (!Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        return Containment.Refused(CancelKeepReason.NO_FOLDER)
    }
    return Containment.Inside(folder)
}

/** Everything directly inside [folder], or null when it cannot be listed. */
private fun listChildren(folder: File): List<Path>? = try {
    // DirectoryStream, not Files.list(...).toList(): Stream.toList needs API 34.
    Files.newDirectoryStream(folder.toPath()).use { stream -> stream.toList() }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}
