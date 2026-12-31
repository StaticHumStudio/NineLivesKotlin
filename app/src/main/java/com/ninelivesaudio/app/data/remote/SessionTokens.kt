package com.ninelivesaudio.app.data.remote

import com.ninelivesaudio.app.data.remote.dto.ApiUser
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * The bearer tokens of a password sign-in on Audiobookshelf 2.26 and later.
 *
 * [accessToken] goes on every request and expires within hours.
 * [refreshToken] gets the next pair from POST /auth/refresh, works once (newer
 * servers allow a few minutes' grace), and is null once the server has refused
 * it. [legacyToken] is the never expiring token 2.x servers still hand out
 * beside the pair. It is only used when the refresh token is refused, which on
 * 2.x can happen to a phone that did nothing wrong: 2.26 refresh tokens last
 * 7 days, and until 2.35 one lost answer spoiled them. 3.0 has none.
 */
data class SessionTokens(
    val accessToken: String,
    val refreshToken: String?,
    val legacyToken: String? = null,
    /** How long the access token was issued for, 0 when it does not say. */
    val lifetimeMs: Long = 0L,
    /** When it runs out by this phone's clock, 0 when it does not say. */
    val expiresAtMs: Long = 0L,
) {
    // Never the tokens: this ends up in logs through string templates.
    override fun toString(): String = "SessionTokens(renewable=${refreshToken != null})"
}

/** Where renewed tokens are kept across restarts. */
interface SessionTokenStore {
    /**
     * Writes [tokens] to disk if [sessionId] is still the signed-in session.
     * False when it is not. Throws when the write failed.
     */
    suspend fun saveRenewedTokens(sessionId: String, tokens: SessionTokens): Boolean
}

/**
 * The renewable tokens in a login or refresh answer, or null when it has no
 * access token. [requestedAtMs] is the phone's time just before asking. The
 * expiry is counted from there, so a phone clock that is off does not matter.
 */
internal fun ApiUser.sessionTokens(requestedAtMs: Long): SessionTokens? {
    val access = accessToken?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val lifetimeMs = accessTokenLifetimeMs(access)
    return SessionTokens(
        accessToken = access,
        refreshToken = refreshToken?.trim()?.takeIf { it.isNotEmpty() },
        legacyToken = token?.trim()?.takeIf { it.isNotEmpty() },
        lifetimeMs = lifetimeMs,
        expiresAtMs = if (lifetimeMs > 0) requestedAtMs + lifetimeMs else 0L,
    )
}

/** A JWT's exp minus iat, or 0 when it cannot be read. */
internal fun accessTokenLifetimeMs(jwt: String): Long = try {
    val payload = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(jwt.split('.')[1]))).jsonObject
    val issued = payload["iat"]?.jsonPrimitive?.longOrNull
    val expires = payload["exp"]?.jsonPrimitive?.longOrNull
    if (issued != null && expires != null) ((expires - issued) * 1000).coerceAtLeast(0L) else 0L
} catch (_: Exception) {
    0L
}
