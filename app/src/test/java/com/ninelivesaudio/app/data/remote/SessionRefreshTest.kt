package com.ninelivesaudio.app.data.remote

import com.ninelivesaudio.app.data.remote.FakeAudiobookshelf.Companion.API_KEY
import com.ninelivesaudio.app.data.remote.FakeAudiobookshelf.Companion.LEGACY_TOKEN
import com.ninelivesaudio.app.data.remote.Generation.BOTH
import com.ninelivesaudio.app.data.remote.Generation.LEGACY
import com.ninelivesaudio.app.data.remote.Generation.RENEWABLE_ONLY
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Request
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
    fun `the server refusing the refresh ends the session and is asked once`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        server.forgetSessions()

        assertEquals(401, app.get("${server.url}/audio/track"))
        assertEquals(401, app.get("${server.url}/audio/track"))
        val validation = app.api.validateStoredTokenSession(forceRefresh = true)!!
        assertEquals(TokenValidationResult.INVALID, validation.result)
        assertEquals(1, server.requests("/auth/refresh").size)

        val next = restarted(app)
        assertEquals(401, next.get("${server.url}/audio/track"))
        assertEquals(1, server.requests("/auth/refresh").size)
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
        assertEquals(1, server.requests("/auth/refresh").size)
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

    @Test
    fun `a renewed token that did not reach the disk is not used, and is saved first`() = withServer(RENEWABLE_ONLY) { server ->
        val app = signedIn(server)
        server.expireAccessTokens()
        app.prefs.failCommits = true
        assertThrows(IOException::class.java) { app.get("${server.url}/audio/track") }
        assertEquals(1, server.requests("/audio/track").size)

        app.prefs.failCommits = false
        app.elapsedMs += 60_000
        assertEquals(200, app.get("${server.url}/audio/track"))
        // The pair already issued was saved. The spent token was not sent again.
        assertEquals(1, server.requests("/auth/refresh").size)
        assertEquals(200, restarted(app).get("${server.url}/audio/track"))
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
