package com.ninelivesaudio.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ninelivesaudio.app.data.local.AppDatabase
import com.ninelivesaudio.app.data.local.converter.toDomain
import com.ninelivesaudio.app.data.local.converter.toEntity
import com.ninelivesaudio.app.data.local.dao.DownloadItemDao
import com.ninelivesaudio.app.data.local.entity.AudioBookEntity
import com.ninelivesaudio.app.data.local.entity.DownloadItemEntity
import com.ninelivesaudio.app.data.local.entity.PlaybackProgressEntity
import com.ninelivesaudio.app.data.remote.ApiService
import com.ninelivesaudio.app.data.remote.AudiobookshelfApi
import com.ninelivesaudio.app.data.remote.AuthInterceptor
import com.ninelivesaudio.app.data.remote.dto.ApiAudioFile
import com.ninelivesaudio.app.data.remote.dto.ApiLibraryItem
import com.ninelivesaudio.app.data.remote.dto.ApiMedia
import com.ninelivesaudio.app.domain.model.AppSettings
import com.ninelivesaudio.app.domain.model.DownloadItem
import com.ninelivesaudio.app.domain.model.DownloadStatus
import com.ninelivesaudio.app.entitlement.EntitlementCachePrefs
import com.ninelivesaudio.app.entitlement.EntitlementPrefs
import com.ninelivesaudio.app.entitlement.EntitlementRepository
import com.ninelivesaudio.app.entitlement.WorkManagerTrialReminderScheduler
import com.ninelivesaudio.app.service.DownloadManager.QueueResult
import com.ninelivesaudio.app.service.DownloadManager.ResumeResult
import com.ninelivesaudio.app.service.download.DownloadEngine
import com.ninelivesaudio.app.service.download.DownloadNotifications
import com.ninelivesaudio.app.service.download.DownloadOwnership
import com.ninelivesaudio.app.service.download.DownloadSlotStore
import com.ninelivesaudio.app.service.download.DrainRun
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real [DownloadManager] on a free install, over its own database and
 * settings, with a server whose answers the test holds back.
 */
@RunWith(AndroidJUnit4::class)
class DownloadManagerRowsInstrumentedTest {

    private val context = FixtureContext(InstrumentationRegistry.getInstrumentation().targetContext)
    private lateinit var database: AppDatabase
    private lateinit var connectivity: ConnectivityMonitor
    private lateinit var rows: HookedRows
    private lateinit var manager: DownloadManager

    /** One entry per track list request. Complete it with the answer, or null to make that request fail. */
    private val fetches = Channel<CompletableDeferred<ApiLibraryItem?>>(Channel.UNLIMITED)

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        rows = HookedRows(database.downloadItemDao())
        val settings = SettingsManager(context)
        settings.saveSettings(AppSettings(serverUrl = "https://rows-fixture.invalid"))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("".toResponseBody()).build()
        }.build()
        connectivity = ConnectivityMonitor(context, client, settings)
        connectivity.startMonitoring()
        assertTrue("the test needs a device with a network", connectivity.checkServerReachable())

        val api = heldBackApi()
        val ownership = DownloadOwnership()
        val books = database.audioBookDao()
        val cache = EntitlementCachePrefs(context)
        val entitlements =
            EntitlementRepository(EntitlementPrefs(context), cache, WorkManagerTrialReminderScheduler(context))
        manager = DownloadManager(
            context = context,
            downloadItemDao = rows,
            audioBookDao = books,
            engine = DownloadEngine(context, rows, books, api, settings, ownership, database, client),
            ownership = ownership,
            slotStore = DownloadSlotStore(rows, books, database.playbackProgressDao(), entitlements, cache),
            settingsManager = settings,
            connectivityMonitor = connectivity,
            apiService = ApiService(api, AuthInterceptor(), settings),
        )
        for (id in listOf("A", "B", "C")) books.upsert(AudioBookEntity(id = id, libraryId = "lib", title = id))
    }

    @After
    fun tearDown() {
        connectivity.stopMonitoring()
        database.close()
        context.clear()
    }

    @Test
    fun aCancelledFetchThatFailsLaterLeavesNoRow() = runBlocking {
        val tap = async(Dispatchers.Default) { manager.queueDownload(book("A")) }
        val fetch = nextFetch()
        manager.cancelDownload(rows.getAll().single().id)

        fetch.complete(null)
        tap.await()

        assertEquals(emptyList<DownloadItemEntity>(), rows.getAll())
    }

    @Test
    fun aCancelledFetchThatSucceedsLaterIsNotTheFreeLimit() = runBlocking {
        val tap = async(Dispatchers.Default) { manager.queueDownload(book("A")) }
        val fetch = nextFetch()
        manager.cancelDownload(rows.getAll().single().id)

        fetch.complete(ApiLibraryItem(id = "A", media = ApiMedia(audioFiles = listOf(ApiAudioFile(ino = "ino")))))

        assertEquals(QueueResult.Withdrawn, tap.await())
        assertEquals(emptyList<DownloadItemEntity>(), rows.getAll())
    }

    @Test
    fun aCancelledFetchDoesNotTouchTheNextTapsRow() = runBlocking {
        val first = async(Dispatchers.Default) { manager.queueDownload(book("A")) }
        val firstFetch = nextFetch()
        manager.cancelDownload(rows.getAll().single().id)
        val second = async(Dispatchers.Default) { manager.queueDownload(book("A")) }
        val secondFetch = nextFetch()
        val secondId = rows.getAll().single().id

        firstFetch.complete(null)
        first.await()
        assertEquals(mapOf(secondId to DownloadStatus.Preparing), statuses())

        secondFetch.complete(null)
        second.await()
        assertEquals(mapOf(secondId to DownloadStatus.Failed), statuses())
    }

    @Test
    fun aTapDropsTheDuplicatesAnOlderVersionLeft() = runBlocking {
        put("old", "A", DownloadStatus.Paused, startedAt = 1)
        put("new", "A", DownloadStatus.Paused, startedAt = 2)

        manager.queueDownload(book("A"))

        assertEquals(mapOf("new" to DownloadStatus.Queued), statuses())
    }

    @Test
    fun aBookThatFailsWhileItStandsDownStaysFailed() = runBlocking {
        put("a", "A", DownloadStatus.Queued, startedAt = 1)
        put("b", "B", DownloadStatus.Queued, startedAt = 2)
        rows.afterRead = { id ->
            if (id == "a") put("a", "A", DownloadStatus.Failed, startedAt = 1)
        }

        manager.resolveSlotAfterEntitlementDrop()

        assertEquals(mapOf("a" to DownloadStatus.Failed, "b" to DownloadStatus.Queued), statuses())
    }

    @Test
    fun aRestartAfterStreamingAPausedBookKeepsTheWaitingOne() = runBlocking {
        put("a", "A", DownloadStatus.Paused, startedAt = 1)
        put("b", "B", DownloadStatus.Queued, startedAt = 2)
        database.playbackProgressDao().upsert(
            PlaybackProgressEntity(audioBookId = "A", updatedAt = "2026-12-31T06:00:00Z"),
        )

        manager.resolveSlotAfterEntitlementDrop()

        assertEquals(mapOf("a" to DownloadStatus.Paused, "b" to DownloadStatus.Queued), statuses())
        assertEquals(ResumeResult.BLOCKED_BY_FREE_SLOT, manager.resumeDownload("a"))
    }

    @Test
    fun eitherOfTwoPausedBooksResumesButNeverBoth() = runBlocking {
        for (first in listOf("a", "b")) {
            put("a", "A", DownloadStatus.Paused, startedAt = 1)
            put("b", "B", DownloadStatus.Paused, startedAt = 2)
            manager.resolveSlotAfterEntitlementDrop()

            assertEquals(ResumeResult.RESUMED, manager.resumeDownload(first))
            assertEquals(ResumeResult.BLOCKED_BY_FREE_SLOT, manager.resumeDownload(if (first == "a") "b" else "a"))
        }
        repeat(20) {
            put("a", "A", DownloadStatus.Paused, startedAt = 1)
            put("b", "B", DownloadStatus.Paused, startedAt = 2)

            val results = listOf("a", "b").map { async(Dispatchers.Default) { manager.resumeDownload(it) } }.awaitAll()

            assertEquals(setOf(ResumeResult.RESUMED, ResumeResult.BLOCKED_BY_FREE_SLOT), results.toSet())
            assertEquals(1, statuses().values.count { it == DownloadStatus.Queued })
        }
    }

    @Test
    fun aFinishedBookStillBlocksAPausedOne() = runBlocking {
        val copy = File(context.filesDir, "C").apply { mkdirs() }
        database.audioBookDao().upsert(
            AudioBookEntity(id = "C", libraryId = "lib", title = "C", isDownloaded = 1, localPath = copy.path),
        )
        put("c", "C", DownloadStatus.Completed, startedAt = 1)
        put("a", "A", DownloadStatus.Paused, startedAt = 2)
        put("b", "B", DownloadStatus.Paused, startedAt = 3)
        manager.resolveSlotAfterEntitlementDrop()

        for (id in listOf("a", "b")) assertEquals(ResumeResult.BLOCKED_BY_FREE_SLOT, manager.resumeDownload(id))
    }

    @Test
    fun theNotificationCancelsTheBookItNames() = runBlocking {
        put("older", "A", DownloadStatus.Downloading, startedAt = 1)
        put("shown", "B", DownloadStatus.Downloading, startedAt = 2)

        manager.cancelFromNotification("shown")

        assertEquals(listOf("older"), rows.getAll().map { it.id })
    }

    @Test
    fun thePausedNotificationMovesToTheBookThatIsLeftAndThenGoes() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        DownloadNotifications.ensureChannel(context)
        put("first", "A", DownloadStatus.Queued, startedAt = 1)
        put("second", "B", DownloadStatus.Queued, startedAt = 2)
        manager.pauseQueue()
        awaitPausedText("A")

        manager.cancelFromNotification("first")
        awaitPausedText("B")

        manager.cancelFromNotification("second")
        awaitPausedText(null)
    }

    /** The pause stopped waiting for a drain, and the last book finished after it (#132). */
    @Test
    fun aLateDrainStopClearsThePausedNotificationOfAFinishedBook() = runBlocking {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        DownloadNotifications.ensureChannel(context)
        put("only", "A", DownloadStatus.Queued, startedAt = 1)
        manager.pauseQueue()
        awaitPausedText("A")

        put("only", "A", DownloadStatus.Completed, startedAt = 1)
        manager.onDrainStopped(DrainRun(UUID.randomUUID(), 0))

        awaitPausedText(null)
    }

    /** Posting and removing a notification take effect a moment after the call. */
    private suspend fun awaitPausedText(expected: String?) = withTimeout(5_000) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        fun shown() = notifications.activeNotifications
            .firstOrNull { it.id == DownloadNotifications.PAUSED_NOTIFICATION_ID }
            ?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        while (shown() != expected) delay(50)
    }

    private suspend fun nextFetch() = withTimeout(5_000) { fetches.receive() }

    private suspend fun book(id: String) = database.audioBookDao().getById(id)!!.toDomain()

    private suspend fun put(id: String, book: String, status: DownloadStatus, startedAt: Long) =
        database.downloadItemDao().upsert(
            DownloadItem(
                id = id,
                audioBookId = book,
                title = book,
                status = status,
                startedAt = startedAt,
                filesToDownload = listOf("ino"),
            ).toEntity(),
        )

    private suspend fun statuses() = rows.getAll().map { it.toDomain() }.associate { it.id to it.status }

    private fun heldBackApi(): AudiobookshelfApi {
        val rest = Proxy.newProxyInstance(
            AudiobookshelfApi::class.java.classLoader,
            arrayOf(AudiobookshelfApi::class.java),
        ) { _, method, _ -> error("Unexpected server call: ${method.name}") } as AudiobookshelfApi
        return object : AudiobookshelfApi by rest {
            override suspend fun getItem(itemId: String, expanded: Int): retrofit2.Response<ApiLibraryItem> {
                val held = CompletableDeferred<ApiLibraryItem?>()
                fetches.send(held)
                return retrofit2.Response.success(held.await() ?: throw IOException("timeout"))
            }
        }
    }

    /** The real rows, with a moment right after a read for something else to change them. */
    private class HookedRows(private val real: DownloadItemDao) : DownloadItemDao by real {
        var afterRead: suspend (String) -> Unit = {}

        override suspend fun getById(id: String): DownloadItemEntity? = real.getById(id).also { afterRead(id) }
    }

    /** Settings and files of its own, so the app's stay untouched. */
    private class FixtureContext(base: Context) : ContextWrapper(base) {
        private val names = linkedSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            names += name
            return baseContext.getSharedPreferences("$PREFIX$name", mode)
        }

        override fun deleteSharedPreferences(name: String): Boolean =
            baseContext.deleteSharedPreferences("$PREFIX$name")

        override fun getFilesDir(): File = File(baseContext.cacheDir, "${PREFIX}files").apply { mkdirs() }

        fun clear() {
            names.toList().forEach(::deleteSharedPreferences)
            filesDir.deleteRecursively()
        }

        private companion object {
            const val PREFIX = "download-rows-test-"
        }
    }
}
