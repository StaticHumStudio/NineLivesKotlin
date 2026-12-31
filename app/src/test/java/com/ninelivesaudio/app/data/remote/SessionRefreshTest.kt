package com.ninelivesaudio.app.data.remote

import com.ninelivesaudio.app.data.remote.FakeAudiobookshelf.Companion.API_KEY
import com.ninelivesaudio.app.data.remote.FakeAudiobookshelf.Companion.API_KEY_USER
import com.ninelivesaudio.app.data.remote.FakeAudiobookshelf.Companion.LEGACY_TOKEN
import com.ninelivesaudio.app.data.remote.Generation.BOTH
import com.ninelivesaudio.app.data.remote.Generation.LEGACY
import com.ninelivesaudio.app.data.remote.Generation.RENEWABLE_ONLY
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Password sign-in on every Audiobookshelf generation, through the app's real
 * client, settings and API service. Renewing a token must be invisible to the
 * app, must never lose the sign-in to a bad network, and must lose to a
 * sign-out or another sign-in.
 */
class SessionRefreshTest {

    private fun withServer(generation: Generation, block: suspend (FakeAudiobookshelf) -> Unit) =
        FakeAudiobookshelf(generation).use { runBlocking { block(it) } }

    private suspend fun signedIn(server: FakeAudiobookshelf, app: SignedInApp = SignedInApp()): SignedInApp {
        assertEquals(app.api.lastError, CredentialLoginResult.SUCCESS, app.api.login(server.url, "reader", "pw"))
        return app
    }

    private suspend fun restarted(app: SignedInApp): SignedInApp =
        SignedInApp(app.prefs.reopened()).also { it.api.initializeFromSettings() }

    private suspend fun SignedInApp.refreshToken() = settings.getAuthToken()?.let { settings.getSessionTokens(it) }?.refreshToken

    // ─── The three generations ───────────────────────────────────────────

    @Test
    fun `password sign-in works on every generation`() {
        for (generation in Generation.entries) withServer(generation) { server ->
            val app = signedIn(server)
            assertEquals(200, app.get("${server.url}/audio/track"))
            assertEquals(generation.name, TokenValidationResult.VALID, app.api.validateTokenDetailed())
            assertEquals("user-1", app.settings.getAuthUserId())
            assertEquals(generation != LEGACY, app.refreshToken() != null)
        }
    }

    @Test
    fun `an old server's token is used as before and never refreshed`() = withServer(LEGACY) { server ->
        val app = signedIn(server)
        assertEquals(LEGACY_TOKEN, app.settings.getAuthToken())
        app.wallMs += 400L * 24 * 3_600_000
        assertEquals(200, app.get("${server.url}/audio/track"))
        assertEquals(LEGACY_TOKEN, server.requests("/audio/track").single().bearer)
        assertTrue(server.requests("/auth/refresh").isEmpty())
    }

    @Test
    fun `a sign-in made on 2_39 carries on when the server moves to 3_0`() = withServer(BOTH) { server ->
        val app = signedIn(server)
        server.generation = RENEWABLE_ONLY
        server.expireAccessTokens()
        assertEquals(200, app.get("${server.url}/audio/track"))
        assertEquals(TokenValidationResult.VALID, app.api.validateTokenDetailed(forceRefresh = true))
    }

    @Test
    fun `an upgraded install keeps its stored legacy token until the server drops it`() = withServer(BOTH) { server ->
        // What a 2.2.1 install has on disk, before renewable tokens existed.
        val prefs = MemoryPrefs()
        prefs.edit().putString("auth_token", LEGACY_TOKEN).putString("auth_token_server_url", server.url)
            .putString("auth_user_id", "user-1")
            .putString("app_settings", """{"serverUrl":"${server.url}","username":"reader"}""").commit()
        prefs.edit().putString("current_playback_book_id", "book-9").commit()
        val app = SignedInApp(prefs).also { it.api.initializeFromSettings() }

        assertEquals(200, app.get("${server.url}/audio/track"))
        assertEquals(TokenValidationResult.VALID, app.api.validateTokenDetailed())

        server.generation = RENEWABLE_ONLY
        assertEquals(401, app.get("${server.url}/audio/track"))
        val validation = app.api.validateStoredTokenSession(forceRefresh = true)!!
        assertEquals(TokenValidationResult.INVALID, validation.result)
        assertTrue(app.api.logoutIfCurrentSession(validation.session))
        assertTrue(server.requests("/auth/refresh").isEmpty())

        // Signing in again picks up as the same user with the same book open.
        assertEquals("book-9", app.settings.getCurrentPlaybackBookId())
        signedIn(server, app)
        assertEquals("user-1", app.settings.getAuthUserId())
        assertEquals("book-9", app.settings.getCurrentPlaybackBookId())
        assertEquals(200, app.get("${server.url}/audio/track"))
    }

    @Test
    fun `an API key is never refreshed, and a refused one is still a refusal`() {
        for (generation in Generation.entries) withServer(generation) { server ->
            val app = SignedInApp()
            assertTrue(app.api.loginWithToken(server.url, API_KEY))
            assertEquals(200, app.get("${server.url}/audio/track"))
            assertEquals(API_KEY, server.requests("/audio/track").single().bearer)
        }
        withServer(RENEWABLE_ONLY) { server ->
            val app = signedIn(server)
            assertFalse(app.api.loginWithToken(server.url, "revoked-key"))
            assertEquals("Invalid API token", app.api.lastError)
            assertTrue(server.requests("/auth/refresh").isEmpty())
            // The password sign-in that was there before is back, refresh token included.
            server.expireAccessTokens()
            assertEquals(200, app.get("${server.url}/audio/track"))
        }
    }

    // ─── Checking the sign-in ────────────────────────────────────────────

    @Test
    fun `checking the sign-in is one POST that also tells who it is`() {
        for (generation in Generation.entries) withServer(generation) { server ->
            val app = SignedInApp()
            assertTrue(app.api.loginWithToken(server.url, API_KEY))
            assertEquals(API_KEY_USER, app.settings.getAuthUserId())
            assertEquals(listOf("POST"), server.requests("/api/authorize").map { it.method })
            assertTrue(server.requests("/api/me").isEmpty())
        }
    }

    @Test
    fun `without the authorize route the profile answers instead, id included`() {
        for (status in listOf(404, 405)) withServer(BOTH) { server ->
            server.onAuthorize = { status to "" }
            val app = SignedInApp()
            assertTrue(app.api.loginWithToken(server.url, API_KEY))
            assertEquals(API_KEY_USER, app.settings.getAuthUserId())
            assertEquals(1, server.requests("/api/me").size)
        }
    }

    @Test
    fun `an answer that lands after another sign-in never names that one`() {
        for (fallback in listOf(false, true)) withServer(BOTH) { server ->
            FakeAudiobookshelf(RENEWABLE_ONLY).use { other ->
                val app = SignedInApp()
                assertTrue(app.api.loginWithToken(server.url, API_KEY))
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val hold = { entered.countDown(); release.await(10, TimeUnit.SECONDS); Unit }
                if (fallback) {
                    server.onAuthorize = { 404 to "" }
                    server.beforeMeAnswer = hold
                } else {
                    server.beforeAuthorizeAnswer = hold
                }
                runBlocking {
                    val check = async(Dispatchers.IO) { app.api.validateTokenDetailed(forceRefresh = true) }
                    try {
                        assertTrue(entered.await(10, TimeUnit.SECONDS))
                        signedIn(other, app)
                    } finally {
                        release.countDown()
                    }
                    assertEquals(TokenValidationResult.UNREACHABLE, check.await())
                }
                assertEquals("user-1", app.settings.getAuthUserId())
            }
        }
    }

    // ─── A token sign-in that gets no verdict ────────────────────────────

    private suspend fun assertSignInKept(app: SignedInApp, server: FakeAudiobookshelf) {
        for (kept in listOf(app, restarted(app))) {
            assertEquals(server.url, kept.settings.currentSettings.serverUrl)
            assertEquals("reader", kept.settings.currentSettings.username)
            assertFalse(kept.settings.currentSettings.useApiToken)
            assertEquals("user-1", kept.settings.getAuthUserId())
            assertTrue(kept.api.isAuthenticated)
            assertTrue(server.isLive(kept.refreshToken()))
            assertEquals(200, kept.get("${server.url}/audio/track"))
        }
        server.expireAccessTokens()
        assertEquals(200, restarted(app).get("${server.url}/audio/track"))
    }

    @Test
    fun `an unreachable token sign-in puts the working one back`() = withServer(RENEWABLE_ONLY) { server ->
        val closed = FakeAudiobookshelf(BOTH).also { it.close() }
        FakeAudiobookshelf(BOTH).use { failing ->
            failing.onAuthorize = { 503 to "" }
            for (address in listOf(closed.url, failing.url)) {
                val app = signedIn(server)
                assertFalse(app.api.loginWithToken(address, API_KEY))
                assertEquals(
                    "Could not reach the server to check the token. Your previous sign-in was kept.",
                    app.api.lastError,
                )
                assertSignInKept(app, server)
            }
        }
    }

    @Test
    fun `a first token sign-in made while unreachable completes later`() = withServer(BOTH) { server ->
        server.onAuthorize = { 503 to "" }
        val app = SignedInApp()
        assertFalse(app.api.loginWithToken(server.url, API_KEY))
        assertFalse("previous" in app.api.lastError.orEmpty())
        assertEquals(API_KEY, app.settings.getAuthToken())
        assertNull(app.settings.getAuthUserId())

        server.onAuthorize = null
        val next = restarted(app)
        assertTrue(next.api.isAuthenticated)
        assertEquals(TokenValidationResult.VALID, next.api.validateTokenDetailed())
        assertEquals(API_KEY_USER, next.settings.getAuthUserId())
    }

    @Test
    fun `a corrected token sign-in is not undone in favour of one that never worked`() = withServer(BOTH) { server ->
        val typo = FakeAudiobookshelf(BOTH).also { it.close() }.url
        server.onAuthorize = { 503 to "" }
        for (restart in listOf(false, true)) for (leave in listOf(false, true)) {
            var app = SignedInApp()
            assertFalse(app.api.loginWithToken(typo, "typo"))
            if (restart) app = restarted(app)
            if (leave) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                server.beforeAuthorizeAnswer = { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
                runBlocking {
                    val attempt = launch(Dispatchers.IO) { app.api.loginWithToken(server.url, API_KEY) }
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    attempt.cancelAndJoin()
                }
                release.countDown()
                server.beforeAuthorizeAnswer = {}
            } else {
                assertFalse(app.api.loginWithToken(server.url, API_KEY))
                assertFalse("was kept" in app.api.lastError.orEmpty())
            }
            val next = restarted(app)
            assertEquals(API_KEY, next.settings.getAuthToken())
            assertEquals(server.url, next.settings.currentSettings.serverUrl)
            assertEquals(200, next.get("${server.url}/audio/track"))
        }
    }

    @Test
    fun `a kept token counts as working once any answer accepted it`() {
        val accepted: List<suspend (SignedInApp) -> Unit> = listOf(
            { assertEquals(TokenValidationResult.VALID, it.api.validateTokenDetailed()) },
            { assertTrue(it.api.fetchAllUserProgressOrNull() != null) },
        )
        for (accept in accepted) withServer(BOTH) { server ->
            server.onAuthorize = { 503 to "" }
            val first = SignedInApp()
            assertFalse(first.api.loginWithToken(server.url, API_KEY))
            // An answer that names nobody is a verdict too.
            server.onAuthorize = { 200 to "{}" }
            val app = restarted(first).also { accept(it) }

            server.onAuthorize = { 503 to "" }
            val later = restarted(app)
            assertFalse(later.api.loginWithToken(server.url, "typo"))
            assertTrue("was kept" in later.api.lastError.orEmpty())
            assertEquals(API_KEY, restarted(later).settings.getAuthToken())
        }
    }

    @Test
    fun `a sign-in without the mark counts as working`() = withServer(BOTH) { server ->
        // An older install with a token and no user id, and a password sign-in over a kept token.
        val prefs = MemoryPrefs()
        prefs.edit().putString("auth_token", API_KEY).putString("auth_token_server_url", server.url)
            .putString("app_settings", """{"serverUrl":"${server.url}"}""").commit()
        val old = SignedInApp(prefs).also { it.api.initializeFromSettings() }
        server.onAuthorize = { 503 to "" }
        assertFalse(old.api.loginWithToken(server.url, "typo"))
        assertEquals(API_KEY, restarted(old).settings.getAuthToken())

        val app = SignedInApp()
        assertFalse(app.api.loginWithToken(server.url, LEGACY_TOKEN))
        signedIn(server, app)
        val session = app.settings.getAuthToken()
        assertFalse(app.api.loginWithToken(server.url, "typo"))
        assertEquals(session, restarted(app).settings.getAuthToken())
    }

    @Test
    fun `a refused token gives back who was signed in`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        assertFalse(app.api.loginWithToken(server.url, "revoked-key"))
        assertSignInKept(app, server)
    }

    @Test
    fun `an unreachable token sign-in gives back the tokens renewed meanwhile`() = withServer(RENEWABLE_ONLY) { server ->
        FakeAudiobookshelf(BOTH).use { other ->
            val app = signedIn(server)
            server.expireAccessTokens()
            val refreshing = CountDownLatch(1)
            val attemptStored = CountDownLatch(1)
            server.beforeRefreshAnswer = { refreshing.countDown(); attemptStored.await(10, TimeUnit.SECONDS) }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val waiting = pool.submit<Int> { app.get("${server.url}/audio/track") }
                assertTrue(refreshing.await(10, TimeUnit.SECONDS))
                other.onAuthorize = {
                    attemptStored.countDown()
                    waiting.get(10, TimeUnit.SECONDS)
                    503 to ""
                }
                assertFalse(app.api.loginWithToken(other.url, API_KEY))
            } finally {
                attemptStored.countDown()
                pool.shutdownNow()
            }
            assertEquals(1, server.requests("/auth/refresh").size)
            assertSignInKept(app, server)
        }
    }

    @Test
    fun `leaving the screen during a token sign-in puts the working one back`() = withServer(RENEWABLE_ONLY) { server ->
        FakeAudiobookshelf(BOTH).use { other ->
            val app = signedIn(server)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            other.beforeAuthorizeAnswer = { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
            runBlocking {
                val attempt = launch(Dispatchers.IO) { app.api.loginWithToken(other.url, API_KEY) }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                attempt.cancelAndJoin()
            }
            release.countDown()
            assertSignInKept(app, server)
        }
    }

    @Test
    fun `settings that will not save do not cost the working sign-in`() = withServer(RENEWABLE_ONLY) { server ->
        FakeAudiobookshelf(BOTH).use { other ->
            val app = signedIn(server)
            other.onAuthorize = { app.prefs.failNextCommit = true; 503 to "" }
            assertFalse(app.api.loginWithToken(other.url, API_KEY))
            assertFalse("nothing to promise here", "was kept" in app.api.lastError.orEmpty())
            assertSignInKept(restarted(app), server)
        }
    }

    /** The tried account's profile can arrive once the sign-in it was asked under is back. */
    @Test
    fun `the tried account's id never lands on the sign-in put back`() = withServer(LEGACY) { server ->
        val app = signedIn(server)
        val tokenRead = CountDownLatch(1)
        val attemptInUse = CountDownLatch(1)
        val profileAsked = CountDownLatch(1)
        val signInBack = CountDownLatch(1)
        app.prefs.afterRead = { key ->
            if (key == "auth_token") {
                app.prefs.afterRead = {}
                tokenRead.countDown()
                attemptInUse.await(10, TimeUnit.SECONDS)
            }
        }
        server.onAuthorize = {
            attemptInUse.countDown()
            profileAsked.await(10, TimeUnit.SECONDS)
            503 to ""
        }
        server.beforeMeAnswer = { profileAsked.countDown(); signInBack.await(10, TimeUnit.SECONDS) }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val profile = pool.submit { runBlocking { app.api.fetchAllUserProgressOrNull() } }
            assertTrue(tokenRead.await(10, TimeUnit.SECONDS))
            assertFalse(app.api.loginWithToken(server.url, API_KEY))
            signInBack.countDown()
            profile.get(10, TimeUnit.SECONDS)
        } finally {
            listOf(attemptInUse, profileAsked, signInBack).forEach { it.countDown() }
            pool.shutdownNow()
        }
        assertEquals(API_KEY, server.requests("/api/me").single().bearer)
        assertEquals("user-1", app.settings.getAuthUserId())
    }

    // ─── Renewal is invisible to the app ─────────────────────────────────

    @Test
    fun `an expired token is renewed without looking like a new sign-in`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        val session = app.api.currentAuthSession()!!
        val firstRefreshToken = app.refreshToken()
        server.expireAccessTokens()

        assertEquals(200, app.get("${server.url}/audio/track"))

        assertEquals(1, server.requests("/auth/refresh").size)
        assertEquals(2, server.requests("/audio/track").map { it.bearer }.distinct().size)
        assertNotEquals(firstRefreshToken, app.refreshToken())
        assertTrue(app.api.isCurrentAuthSession(session))
        assertTrue(app.auth.matches(session.token, server.url))
        // An answer to a call made before the renewal still counts as this user's.
        app.settings.saveAuthUserIdIfCurrent(session.token, "user-1b")
        assertEquals("user-1b", app.settings.getAuthUserId())
    }

    @Test
    fun `a token about to run out is renewed before it is refused`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        val tokens = app.settings.getSessionTokens(app.settings.getAuthToken()!!)!!
        assertEquals(3_600_000L, tokens.lifetimeMs)

        app.wallMs = tokens.expiresAtMs - 10 * 60_000
        app.get("${server.url}/audio/track")
        assertTrue(server.requests("/auth/refresh").isEmpty())

        app.wallMs = tokens.expiresAtMs - 60_000
        assertEquals(200, app.get("${server.url}/audio/track"))
        assertEquals(1, server.requests("/auth/refresh").size)
        assertEquals(2, server.requests("/audio/track").size)
    }

    @Test
    fun `requests refused together share one refresh`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        server.beforeRefreshAnswer = { Thread.sleep(300) }
        val pool = Executors.newFixedThreadPool(12)
        try {
            val codes = (1..12).map { pool.submit<Int> { app.get("${server.url}/audio/track") } }
                .map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(List(12) { 200 }, codes)
            assertEquals(1, server.requests("/auth/refresh").size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `cancelling the request that asked does not cancel the renewal`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.beforeRefreshAnswer = { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
        val call: Call = app.client.newCall(Request.Builder().url("${server.url}/audio/track").build())
        val pool = Executors.newSingleThreadExecutor()
        try {
            val waiting = pool.submit<Throwable?> { runCatching { call.execute().close() }.exceptionOrNull() }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            call.cancel()
            assertTrue(waiting.get(10, TimeUnit.SECONDS) is IOException)
            release.countDown()
            assertEquals(200, app.get("${server.url}/audio/track"))
            assertEquals(1, server.requests("/auth/refresh").size)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `a renewed token survives a restart`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        assertEquals(200, app.get("${server.url}/audio/track"))

        val next = restarted(app)
        assertTrue(next.settings.hasAuthToken.value)
        assertEquals(200, next.get("${server.url}/audio/track"))
        server.expireAccessTokens()
        assertEquals(200, next.get("${server.url}/audio/track"))
    }

    // ─── What ends a session and what does not ───────────────────────────

    @Test
    fun `no verdict on a refresh keeps the session and never reads as a refusal`() {
        val answers = listOf(
            500 to "", 502 to "<html>Bad gateway</html>", 429 to "Too many", 403 to "", 404 to "",
            200 to "<html>Sign in to the proxy</html>", 200 to """{"user":{"id":"user-1"}}""",
            401 to "<html>Proxy sign in</html>",
        )
        for ((status, body) in answers) withServer(RENEWABLE_ONLY) { server ->
            val app = signedIn(server)
            val before = app.refreshToken()
            server.expireAccessTokens()
            server.onRefresh = { status to body }

            assertThrows("$status $body", IOException::class.java) { app.get("${server.url}/audio/track") }
            assertEquals(TokenValidationResult.UNREACHABLE, app.api.validateTokenDetailed(forceRefresh = true))
            assertEquals("the pause must hold back a second try", 1, server.requests("/auth/refresh").size)
            assertEquals(before, app.refreshToken())

            server.onRefresh = null
            app.elapsedMs += 11 * 60_000
            assertEquals(200, app.get("${server.url}/audio/track"))
        }
    }

    @Test
    fun `offline during a refresh keeps the session across a restart`() {
        val server = FakeAudiobookshelf(RENEWABLE_ONLY)
        val app = runBlocking { signedIn(server) }
        server.close()
        assertThrows(IOException::class.java) { app.get("${server.url}/audio/track") }
        runBlocking {
            assertEquals(TokenValidationResult.UNREACHABLE, app.api.validateTokenDetailed(forceRefresh = true))
            val next = restarted(app)
            assertTrue(next.api.isAuthenticated)
            assertTrue(next.refreshToken() != null)
        }
    }

    @Test
    fun `the server refusing the refresh twice ends the session promptly`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        server.forgetSessions()

        val started = System.nanoTime()
        assertEquals(401, app.get("${server.url}/audio/track"))
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 5)
        assertEquals(401, app.get("${server.url}/audio/track"))
        val validation = app.api.validateStoredTokenSession(forceRefresh = true)!!
        assertEquals(TokenValidationResult.INVALID, validation.result)
        assertEquals(2, server.requests("/auth/refresh").size)

        val next = restarted(app)
        assertEquals(401, next.get("${server.url}/audio/track"))
        assertEquals(2, server.requests("/auth/refresh").size)
    }

    /** 3.0 answers any error inside its refresh route with the same 401 as a real refusal. */
    @Test
    fun `one false refusal does not end the session`() = withServer(RENEWABLE_ONLY) { server ->
        for (second in listOf(null, 500 to "")) {
            val app = signedIn(server)
            server.expireAccessTokens()
            val asked = AtomicInteger()
            server.onRefresh = { if (asked.incrementAndGet() == 1) 401 to FakeAudiobookshelf.REFUSED else second }
            val first = runCatching { app.get("${server.url}/audio/track") }
            if (second == null) assertEquals(200, first.getOrThrow()) else assertTrue(first.exceptionOrNull() is IOException)
            assertEquals(2, asked.get())

            server.onRefresh = null
            app.elapsedMs += 60_000
            assertEquals(200, app.get("${server.url}/audio/track"))
        }
    }

    // ─── The refresh route is out of reach, the old token works ──────────

    private val noVerdicts = listOf(
        302 to "", 403 to "", 404 to "Not Found", 500 to "", 401 to "<html>Proxy sign in</html>",
        200 to "<html>Sign in to the proxy</html>",
    )

    @Test
    fun `with the refresh route blocked on 2_x the old token carries every request`() {
        for ((status, body) in noVerdicts) withServer(BOTH) { server ->
            val app = signedIn(server)
            val refreshToken = app.refreshToken()
            server.expireAccessTokens()
            server.onRefresh = { status to body }

            repeat(4) { assertEquals("$status $body", 200, app.get("${server.url}/audio/track")) }
            assertEquals(TokenValidationResult.VALID, app.api.validateTokenDetailed(forceRefresh = true))
            assertEquals(1, server.requests("/auth/refresh").size)
            // Once refused, the spent bearer is not tried again each time.
            assertEquals(1, server.requests("/audio/track").count { it.bearer != LEGACY_TOKEN })
            app.elapsedMs += 60_000
            app.get("${server.url}/audio/track")
            assertEquals(1, server.requests("/auth/refresh").size)

            // The refresh token was kept, and is used once the route opens.
            assertEquals(refreshToken, app.refreshToken())
            server.onRefresh = null
            app.elapsedMs += 11 * 60_000
            assertEquals(200, app.get("${server.url}/audio/track"))
            assertNotEquals(LEGACY_TOKEN, server.requests("/audio/track").last().bearer)
        }
    }

    @Test
    fun `an expired token with the refresh route blocked goes straight to the old token`() = withServer(BOTH) { server ->
        val app = signedIn(server)
        val tokens = app.settings.getSessionTokens(app.settings.getAuthToken()!!)!!
        server.expireAccessTokens()
        server.onRefresh = { 403 to "" }
        app.wallMs = tokens.expiresAtMs + 1
        assertEquals(200, app.get("${server.url}/audio/track"))
        assertEquals(listOf(LEGACY_TOKEN), server.requests("/audio/track").map { it.bearer })
    }

    @Test
    fun `an old token the server refuses too is no verdict, and the refresh is tried again soon`() = withServer(BOTH) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        server.onRefresh = { 502 to "" }
        assertEquals(200, app.get("${server.url}/audio/track"))

        server.generation = RENEWABLE_ONLY
        assertThrows(IOException::class.java) { app.get("${server.url}/audio/track") }
        assertEquals(TokenValidationResult.UNREACHABLE, app.api.validateTokenDetailed(forceRefresh = true))
        server.onRefresh = null
        app.elapsedMs += 10_000
        assertEquals(200, app.get("${server.url}/audio/track"))
    }

    @Test
    fun `the old token only goes to its own server`() = withServer(BOTH) { server ->
        FakeAudiobookshelf(BOTH).use { other ->
            val app = signedIn(server)
            server.expireAccessTokens()
            server.onRefresh = { 404 to "" }
            assertEquals(200, app.get("${server.url}/audio/track"))
            server.redirectTo = "${other.url}/audio/track"
            assertEquals(401, app.get("${server.url}/audio/away"))
            assertEquals(LEGACY_TOKEN, server.requests("/audio/away").last().bearer)
            assertTrue(other.seen.all { it.bearer == null && it.refreshToken == null })
        }
    }

    /** 2.26 refresh tokens last 7 days. The app used to stay signed in for good there. */
    @Test
    fun `a refused refresh on 2_x falls back to the token that does not expire`() = withServer(BOTH) { server ->
        val app = signedIn(server)
        val session = app.api.currentAuthSession()!!
        server.expireAccessTokens()
        server.forgetSessions()

        assertEquals(200, app.get("${server.url}/audio/track"))
        assertEquals(LEGACY_TOKEN, server.requests("/audio/track").last().bearer)
        assertTrue(app.api.isCurrentAuthSession(session))
        assertEquals(TokenValidationResult.VALID, app.api.validateTokenDetailed(forceRefresh = true))
        assertEquals(200, restarted(app).get("${server.url}/audio/track"))
        // Asked twice before it is believed, and never again.
        assertEquals(2, server.requests("/auth/refresh").size)
    }

    /** Dropping to the old token for good would sign the user out once the server moves to 3.0. */
    @Test
    fun `one false refusal on 2_x keeps the renewable sign-in`() = withServer(BOTH) { server ->
        for (second in listOf(null, 500 to "")) {
            val app = signedIn(server)
            server.expireAccessTokens()
            val asked = AtomicInteger()
            server.onRefresh = { if (asked.incrementAndGet() == 1) 401 to FakeAudiobookshelf.REFUSED else second }
            assertEquals(200, app.get("${server.url}/audio/track"))
            assertEquals(2, asked.get())
            assertTrue(server.isLive(app.refreshToken()))

            server.onRefresh = null
            app.elapsedMs += 11 * 60_000
            server.generation = RENEWABLE_ONLY
            server.expireAccessTokens()
            assertEquals(200, app.get("${server.url}/audio/track"))
            server.generation = BOTH
        }
    }

    @Test
    fun `a 401 that a new token does not fix is not refreshed again and again`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        // Takes no access token at all, as a proxy in front of the API might.
        server.beforeRefreshAnswer = { server.expireAccessTokens() }
        server.expireAccessTokens()

        repeat(5) { assertEquals(401, app.get("${server.url}/audio/track")) }
        assertEquals(1, server.requests("/auth/refresh").size)
        assertEquals(TokenValidationResult.UNREACHABLE, app.api.validateTokenDetailed(forceRefresh = true))
    }

    @Test
    fun `a wrong password never spends the refresh token`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        assertEquals(CredentialLoginResult.REJECTED, app.api.login(server.url, "reader", "wrong"))
        assertTrue(server.requests("/auth/refresh").isEmpty())
        assertEquals(200, app.get("${server.url}/audio/track"))
    }

    /** The old refresh token is spent by then, so holding the new pair back would only cut the user off. */
    @Test
    fun `a renewed token works while the disk is full, and is saved when it can be`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        app.prefs.failCommits = true
        repeat(2) {
            app.elapsedMs += 3_600_000
            server.expireAccessTokens()
            assertEquals(200, app.get("${server.url}/audio/track"))
        }
        assertEquals(2, server.requests("/auth/refresh").size)
        assertFalse(server.isLive(app.prefs.stored["auth_refresh_token"] as String))

        app.prefs.failCommits = false
        // On its own, with no further request to prompt it.
        repeat(400) { if (!server.isLive(app.prefs.stored["auth_refresh_token"] as String)) Thread.sleep(25) }
        assertTrue(server.isLive(app.prefs.stored["auth_refresh_token"] as String))
        assertEquals(200, restarted(app).get("${server.url}/audio/track"))
        assertEquals(2, server.requests("/auth/refresh").size)
    }

    @Test
    fun `a request body is sent whole again after a renewal`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        assertTrue(app.api.syncSessionProgress("s1", currentTime = 90.5, duration = 3_600.0, timeListened = 12.0))
        val sent = server.requests("/api/session/s1/sync")
        assertEquals(2, sent.size)
        assertTrue("90.5" in sent[0].body)
        assertEquals(sent[0].body, sent[1].body)
        assertEquals(2, sent.map { it.bearer }.distinct().size)
    }

    /** OkHttp runs 5 at once per host. All of them waiting must not starve the refresh. */
    @Test
    fun `many queued calls to one host get through a refresh`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        server.beforeRefreshAnswer = { Thread.sleep(300) }
        val done = CountDownLatch(40)
        val codes = CopyOnWriteArrayList<Int>()
        repeat(40) {
            app.client.newCall(Request.Builder().url("${server.url}/audio/track").build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { codes += -1; done.countDown() }
                override fun onResponse(call: Call, response: Response) { response.use { codes += it.code }; done.countDown() }
            })
        }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertEquals(List(40) { 200 }, codes.toList())
        assertEquals(1, server.requests("/auth/refresh").size)
    }

    // ─── A sign-out or another sign-in wins ──────────────────────────────

    /** Runs [during] while a refresh for an expired token is held at the server. */
    private suspend fun duringRefresh(server: FakeAudiobookshelf, app: SignedInApp, during: suspend () -> Unit): Result<Int> {
        server.expireAccessTokens()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.beforeRefreshAnswer = { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val waiting = pool.submit<Result<Int>> { runCatching { app.get("${server.url}/audio/track") } }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            during()
            release.countDown()
            return waiting.get(20, TimeUnit.SECONDS)
        } finally {
            server.beforeRefreshAnswer = {}
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `signing out during a refresh stays signed out`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        val result = duringRefresh(server, app) { app.api.logout() }

        assertEquals(401, result.getOrThrow())
        assertFalse(app.auth.hasToken())
        assertFalse(app.settings.hasAuthToken.value)
        assertNull(app.settings.getAuthToken())
        assertTrue(app.prefs.stored.keys.none { it.startsWith("auth_") })

        // The token the server issued last is the one it is told to retire.
        val logout = awaitRequest(server, "/logout")
        assertNotEquals(server.requests("/auth/refresh").single().refreshToken, logout.refreshToken)
        assertFalse(server.isLive(logout.refreshToken))
    }

    @Test
    fun `another sign-in during a refresh keeps its own tokens`() = withServer(RENEWABLE_ONLY) { server ->
        FakeAudiobookshelf(RENEWABLE_ONLY).use { other ->
            val app = signedIn(server)
            duringRefresh(server, app) { signedIn(other, app) }

            val stored = app.refreshToken()
            assertTrue(other.isLive(stored))
            assertEquals(200, app.get("${other.url}/audio/track"))
            assertEquals(1, server.requests("/audio/track").size)
        }
    }

    @Test
    fun `a sign-in that fails after a refresh landed gives back the renewed tokens`() = withServer(RENEWABLE_ONLY) { server ->
        FakeAudiobookshelf(RENEWABLE_ONLY).use { other ->
            val app = signedIn(server)
            server.expireAccessTokens()
            val refreshing = CountDownLatch(1)
            val badKeyStored = CountDownLatch(1)
            server.beforeRefreshAnswer = { refreshing.countDown(); badKeyStored.await(10, TimeUnit.SECONDS) }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val waiting = pool.submit<Int> { app.get("${server.url}/audio/track") }
                assertTrue(refreshing.await(10, TimeUnit.SECONDS))
                other.beforeAuthorizeAnswer = {
                    badKeyStored.countDown()
                    assertEquals(401, waiting.get(10, TimeUnit.SECONDS))
                }
                assertFalse(app.api.loginWithToken(other.url, "revoked-key"))
            } finally {
                badKeyStored.countDown()
                pool.shutdownNow()
            }
            assertTrue(server.isLive(app.refreshToken()))
            assertEquals(200, app.get("${server.url}/audio/track"))
            assertEquals(200, restarted(app).get("${server.url}/audio/track"))
            assertEquals(1, server.requests("/auth/refresh").size)
        }
    }

    @Test
    fun `a rollback waiting on the store writes the tokens renewed meanwhile`() = withServer(RENEWABLE_ONLY) { server ->
        FakeAudiobookshelf(RENEWABLE_ONLY).use { other ->
            val app = signedIn(server)
            server.expireAccessTokens()
            val refreshing = CountDownLatch(1)
            val answerRefresh = CountDownLatch(1)
            val badKeyStored = CountDownLatch(1)
            val refuseBadKey = CountDownLatch(1)
            server.beforeRefreshAnswer = { refreshing.countDown(); answerRefresh.await(10, TimeUnit.SECONDS) }
            other.beforeAuthorizeAnswer = { badKeyStored.countDown(); refuseBadKey.await(10, TimeUnit.SECONDS) }
            val pool = Executors.newFixedThreadPool(2)
            try {
                val waiting = pool.submit<Int> { app.get("${server.url}/audio/track") }
                assertTrue(refreshing.await(10, TimeUnit.SECONDS))
                val badLogin = pool.submit<Boolean> { runBlocking { app.api.loginWithToken(other.url, "revoked-key") } }
                assertTrue(badKeyStored.await(10, TimeUnit.SECONDS))
                // With the store busy, the renewed pair queues for it first and the rollback second.
                app.settings.withAuthTokenLocked {
                    answerRefresh.countDown()
                    Thread.sleep(400)
                    refuseBadKey.countDown()
                    Thread.sleep(400)
                }
                waiting.get(10, TimeUnit.SECONDS)
                assertFalse(badLogin.get(10, TimeUnit.SECONDS))
            } finally {
                listOf(answerRefresh, refuseBadKey).forEach { it.countDown() }
                pool.shutdownNow()
            }
            assertTrue(server.isLive(app.prefs.stored["auth_refresh_token"] as String))
            assertEquals(200, restarted(app).get("${server.url}/audio/track"))
        }
    }

    /** A rollback that takes the store right after this write must find the renewed pair, or it stores the spent one. */
    @Test
    fun `a renewed pair is known before it is stored and used only after`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        val scope = app.auth.currentScope!!
        server.expireAccessTokens()
        val whileStoring = mutableListOf<Boolean>()
        val store = object : SessionTokenStore {
            override suspend fun saveRenewedTokens(sessionId: String, tokens: SessionTokens): Boolean {
                whileStoring += app.auth.newestTokens(sessionId, null) == tokens
                whileStoring += app.auth.currentScope?.bearer == scope.bearer
                return true
            }
        }
        val refresher = SessionRefresher(app.auth, store, { app.wallMs }, { app.elapsedMs }).apply { attach(app.client) }
        assertEquals(RenewalOutcome.RENEWED, refresher.renew(scope) { false })
        assertEquals(listOf(true, true), whileStoring)
        assertNotEquals(scope.bearer, app.auth.currentScope?.bearer)
    }

    @Test
    fun `a request that waited is not sent as the next account on the same server`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        // Due by the clock, so the wait comes before the request goes out.
        app.wallMs = app.settings.getSessionTokens(app.settings.getAuthToken()!!)!!.expiresAtMs
        val result = duringRefresh(server, app) { assertTrue(app.api.loginWithToken(server.url, API_KEY)) }
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(server.requests("/audio/track").isEmpty())
        assertEquals(API_KEY, app.settings.getAuthToken())
        assertNull(app.refreshToken())
    }

    // ─── Signing out ─────────────────────────────────────────────────────

    private fun awaitRequest(server: FakeAudiobookshelf, path: String): FakeAudiobookshelf.Seen {
        repeat(200) {
            server.requests(path).firstOrNull()?.let { return it }
            Thread.sleep(25)
        }
        throw AssertionError("$path was never called")
    }

    @Test
    fun `signing out ends the server session, and works without the server`() = withServer(BOTH) { server ->
        val app = signedIn(server)
        val refreshToken = app.refreshToken()
        app.api.logout()
        assertEquals(refreshToken, awaitRequest(server, "/logout").refreshToken)

        val offline = FakeAudiobookshelf(BOTH)
        val other = signedIn(offline, SignedInApp())
        offline.close()
        other.api.logout()
        assertFalse(other.settings.hasAuthToken.value)
    }

    // ─── Where the refresh token may go ──────────────────────────────────

    @Test
    fun `the refresh token only goes to the server it came from`() = withServer(RENEWABLE_ONLY) { server ->
        FakeAudiobookshelf(RENEWABLE_ONLY).use { other ->
            val app = signedIn(server)
            server.expireAccessTokens()
            // A 401 from another host, and settings pointing at one, say nothing about this session.
            assertEquals(401, app.get("${other.url}/audio/track"))
            app.settings.updateSettings { it.copy(serverUrl = other.url) }
            assertEquals(200, app.get("${server.url}/audio/track"))
            assertEquals(1, server.requests("/auth/refresh").size)
            assertTrue(other.seen.all { it.refreshToken == null && it.bearer == null })
            assertTrue(server.seen.filter { it.path != "/auth/refresh" }.all { it.refreshToken == null })
        }
    }

    @Test
    fun `a redirect on the same server is renewed too`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        assertEquals(200, app.get("${server.url}/audio/moved"))
        assertEquals(1, server.requests("/auth/refresh").size)
    }

    @Test
    fun `tokens never show in text`() {
        val tokens = SessionTokens("secret-a", "secret-r", "secret-l")
        val auth = AuthInterceptor().apply { setToken("session-1", "https://a.example", tokens) }
        assertFalse("secret" in "$tokens ${auth.currentScope}")
    }
}
