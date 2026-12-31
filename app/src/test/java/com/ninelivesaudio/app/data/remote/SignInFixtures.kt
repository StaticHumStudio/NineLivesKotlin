package com.ninelivesaudio.app.data.remote

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.ninelivesaudio.app.di.NetworkModule
import com.ninelivesaudio.app.service.SettingsManager
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request

/** The three ways Audiobookshelf has handed out tokens. */
internal enum class Generation {
    /** Before 2.26: one token that never expires, and no refresh route. */
    LEGACY,

    /** 2.26 to 2.39: both kinds. */
    BOTH,

    /** 3.0: the renewable pair only, and the legacy token is refused. */
    RENEWABLE_ONLY,
}

/** A loopback server that answers the sign-in routes the way each [generation] does. */
internal class FakeAudiobookshelf(@Volatile var generation: Generation) : Closeable {
    class Seen(val path: String, val bearer: String?, val refreshToken: String?, val body: String, val method: String)

    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { exchange -> exchange.use(::handle) }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"
    val seen = CopyOnWriteArrayList<Seen>()

    private val serial = AtomicInteger()
    private val liveAccess: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val liveRefresh: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Stands in for /auth/refresh when set. Null from it means answer normally. */
    @Volatile var onRefresh: (() -> Pair<Int, String>?)? = null
    /** Runs with the renewed answer ready but not sent yet. */
    @Volatile var beforeRefreshAnswer: () -> Unit = {}

    /** Where /audio/away sends the caller. */
    @Volatile var redirectTo = ""
    /** Runs before /api/authorize is answered. */
    @Volatile var beforeAuthorizeAnswer: () -> Unit = {}
    /** Stands in for /api/authorize when set, whatever the bearer. Null from it means answer normally. */
    @Volatile var onAuthorize: (() -> Pair<Int, String>?)? = null
    /** Runs before /api/me is answered. */
    @Volatile var beforeMeAnswer: () -> Unit = {}
    /** Runs before /ping is answered. */
    @Volatile var beforePingAnswer: () -> Unit = {}

    /** Answers for the offline session sync, by book. A book not listed is taken. */
    val sessionFailures = ConcurrentHashMap<String, String>()
    /** Answers for single sessions by id, before [sessionFailures]. Null from it means answer normally. */
    @Volatile var onSession: ((id: String) -> String?)? = null
    /** The books each offline session sync carried, in order. */
    val sessionSyncs = CopyOnWriteArrayList<String>()
    /** Stands in for reads (GET) and writes (PATCH) of one book's progress when set. */
    @Volatile var onProgress: ((method: String, itemId: String) -> Pair<Int, String>)? = null

    fun requests(path: String) = seen.filter { it.path == path }
    fun expireAccessTokens() = liveAccess.clear()
    fun forgetSessions() = liveRefresh.clear()
    fun isLive(refreshToken: String?) = refreshToken in liveRefresh

    private fun mintAccess(): String {
        val payload = """{"type":"access","iat":1000,"exp":4600,"jti":"${serial.incrementAndGet()}"}"""
        return "h.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.s".also { liveAccess += it }
    }

    private fun userJson(): String {
        val fields = mutableListOf(""""id":"user-1","username":"reader"""")
        if (generation != Generation.RENEWABLE_ONLY) fields += """"token":"$LEGACY_TOKEN""""
        if (generation != Generation.LEGACY) {
            val refresh = "refresh-${serial.incrementAndGet()}".also { liveRefresh += it }
            fields += """"accessToken":"${mintAccess()}","refreshToken":"$refresh""""
        }
        return """{"user":{${fields.joinToString(",")},"mediaProgress":[]},"serverSettings":{}}"""
    }

    private fun accepts(bearer: String?): Boolean = when (bearer) {
        null -> false
        API_KEY -> true
        LEGACY_TOKEN -> generation != Generation.RENEWABLE_ONLY
        else -> bearer in liveAccess
    }

    /** The API key is another account than the password sign-in. */
    private fun userId(bearer: String?) = if (bearer == API_KEY) API_KEY_USER else "user-1"

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val bearer = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
        val refresh = exchange.requestHeaders.getFirst("x-refresh-token")
        val body = exchange.requestBody.readBytes().decodeToString()
        seen += Seen(path, bearer, refresh, body, exchange.requestMethod)
        if (path == "/api/authorize") beforeAuthorizeAnswer()
        if (path == "/api/me") beforeMeAnswer()
        if (path == "/ping") beforePingAnswer()
        val standIn = if (path == "/api/authorize") onAuthorize?.invoke() else null
        val (status, answer) = when {
            standIn != null -> standIn
            path == "/login" && "wrong" in body -> 401 to "Unauthorized"
            path == "/login" -> {
                val asked = exchange.requestHeaders.getFirst("x-return-tokens") == "true"
                200 to userJson().let { if (asked) it else it.replace(Regex(""""refreshToken":"[^"]*""""), """"refreshToken":null""") }
            }
            path == "/auth/refresh" && generation == Generation.LEGACY -> 404 to "Not Found"
            path == "/auth/refresh" -> onRefresh?.invoke() ?: if (refresh != null && liveRefresh.remove(refresh)) {
                (200 to userJson()).also { beforeRefreshAnswer() }
            } else {
                401 to REFUSED
            }
            path == "/logout" -> { liveRefresh.remove(refresh); 200 to """{"redirect_url":null}""" }
            !accepts(bearer) -> 401 to "Unauthorized"
            // Every version has POST here, and answers GET with 404 once the bearer is good.
            path == "/api/authorize" && exchange.requestMethod != "POST" -> 404 to "Not Found"
            path == "/api/authorize" ->
                200 to """{"user":{"id":"${userId(bearer)}","username":"reader","mediaProgress":[]},"serverSettings":{}}"""
            path == "/api/session/local-all" -> {
                val sent = Regex(""""id":"([^"]+)","libraryItemId":"([^"]+)"""").findAll(body).map { it.groupValues[1] to it.groupValues[2] }.toList()
                val items = sent.map { it.second }
                sessionSyncs += items.distinct()
                200 to sent.joinToString(",", """{"results":[""", "]}") { (id, item) ->
                    onSession?.invoke(id) ?: sessionFailures[item] ?: """{"id":"s","success":true,"progressSynced":true}"""
                }
            }
            path.startsWith("/api/me/progress/") && onProgress != null ->
                onProgress!!.invoke(exchange.requestMethod, path.substringAfterLast('/'))
            path == "/api/me" -> 200 to """{"id":"${userId(bearer)}","mediaProgress":[],"bookmarks":[]}"""
            path == "/audio/away" -> { exchange.responseHeaders.add("Location", redirectTo); 302 to "" }
            path == "/audio/moved" -> { exchange.responseHeaders.add("Location", "/audio/track"); 302 to "" }
            else -> 200 to "ok"
        }
        val bytes = answer.toByteArray()
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
    }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }

    companion object {
        const val LEGACY_TOKEN = "legacy-token"
        const val API_KEY = "api-key"
        const val API_KEY_USER = "user-2"
        const val REFUSED = """{"error":"Invalid refresh token"}"""
    }
}

/** The app's real settings, client and API service over [prefs]. A second one over the same prefs is a restart. */
internal class SignedInApp(val prefs: MemoryPrefs = MemoryPrefs(), files: File = newFilesDir()) {
    @Volatile var wallMs = 1_000_000L
    @Volatile var elapsedMs = 1_000_000L

    val settings = SettingsManager(FilesOnlyContext(files)) { prefs }
    val auth = AuthInterceptor()
    val refresher = SessionRefresher(auth, settings, { wallMs }, { elapsedMs }, confirmRefusalAfterMs = 100, firstSaveRetryMs = 50)
    val client: OkHttpClient = NetworkModule.provideOkHttpClient(
        authInterceptor = auth,
        dynamicBaseUrlInterceptor = DynamicBaseUrlInterceptor(settings),
        settingsManager = settings,
        sessionRefresher = refresher,
    )
    val api = ApiService(
        NetworkModule.provideAudiobookshelfApi(NetworkModule.provideRetrofit(client, NetworkModule.provideJson())),
        auth,
        settings,
        refresher,
    )

    /** A media request the way the player makes one: a full address and no token. */
    fun get(url: String): Int = client.newCall(Request.Builder().url(url).build()).execute().use { it.code }

    private companion object {
        fun newFilesDir(): File = Files.createTempDirectory("sign-in").toFile().apply { deleteOnExit() }
    }
}

private class FilesOnlyContext(private val files: File) : ContextWrapper(null) {
    override fun getFilesDir(): File = files
    override fun getExternalFilesDir(type: String?): File = files
}

/** What reached the disk is [stored]. [failCommits] keeps a write in memory only, as Android does. */
internal class MemoryPrefs : SharedPreferences {
    private val values = ConcurrentHashMap<String, Any>()
    @Volatile var stored: Map<String, Any> = emptyMap()
        private set
    @Volatile var failCommits = false
    /** Fails one write only. */
    @Volatile var failNextCommit = false
    /** Runs with a value read but not handed over yet. */
    @Volatile var afterRead: (String) -> Unit = {}

    fun reopened() = MemoryPrefs().also { it.values.putAll(stored); it.stored = stored }

    override fun getAll(): MutableMap<String, *> = HashMap(values)
    override fun getString(key: String, defValue: String?): String? =
        (values[key] as String? ?: defValue).also { afterRead(key) }
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String, defValue: Int): Int = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long): Long = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
    override fun contains(key: String): Boolean = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private fun put(key: String, value: Any?) = apply { changes[key] = value }
        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, value: MutableSet<String>?) = put(key, value)
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String) = put(key, null)
        override fun clear() = apply { values.keys.forEach { changes[it] = null } }
        override fun apply() { commit() }
        override fun commit(): Boolean {
            changes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
            if (failCommits || failNextCommit) {
                failNextCommit = false
                return false
            }
            stored = HashMap(values)
            return true
        }
    }
}
