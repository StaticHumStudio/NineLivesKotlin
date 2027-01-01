package com.ninelivesaudio.app.data.remote

import com.ninelivesaudio.app.data.remote.dto.*
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.Response
import retrofit2.http.*

/**
 * Retrofit interface for the Audiobookshelf REST API.
 * All 23+ endpoints from the C# AudioBookshelfApiService.
 */
interface AudiobookshelfApi {

    // ─── Auth ────────────────────────────────────────────────────────────

    /** The header asks 2.26 and later for a refresh token. Older servers ignore it. */
    @Headers("x-return-tokens: true")
    @POST("login")
    suspend fun login(@Body request: LoginRequest): Response<LoginResponse>

    /** The server's health check. Read here only for its Date header (#118). */
    @GET("ping")
    suspend fun ping(): Response<Unit>

    /** Checks the sign-in and says who it is. The answer is the one a login gets, without new tokens. */
    @POST("api/authorize")
    suspend fun authorize(): Response<LoginResponse>

    // ─── User / Me ───────────────────────────────────────────────────────

    /** Validate token + get user info, all progress, and bookmarks. */
    @GET("api/me")
    suspend fun getMe(): Response<ApiMeResponse>

    /** Get progress for a specific item. */
    @GET("api/me/progress/{itemId}")
    suspend fun getUserProgress(
        @Path("itemId") itemId: String,
        @Tag onlyFor: AuthInterceptor.OnlyForSession? = null,
    ): Response<ApiUserProgress>

    /** Get paginated listening sessions for the authenticated user. */
    @GET("api/me/listening-sessions")
    suspend fun getListeningSessions(
        @Query("itemsPerPage") itemsPerPage: Int = 50,
        @Query("page") page: Int = 0,
    ): Response<ListeningSessionsResponse>

    /** Update progress for a specific item. */
    @PATCH("api/me/progress/{itemId}")
    suspend fun updateProgress(
        @Path("itemId") itemId: String,
        @Body request: UpdateProgressRequest,
        @Tag onlyFor: AuthInterceptor.OnlyForSession? = null,
    ): Response<Unit>

    // ─── Libraries ───────────────────────────────────────────────────────

    @GET("api/libraries")
    suspend fun getLibraries(): Response<LibrariesResponse>

    /**
     * Get paginated library items. [sort] and [desc] are left off the URL
     * when null, which keeps the full download's request exactly as it was.
     * `sort=addedAt` is honoured by every Audiobookshelf 2.x server (the
     * SQL-backed list since 2.4 maps it to the item's createdAt column, the
     * older in-memory list sorts by the item's addedAt field).
     */
    @GET("api/libraries/{libraryId}/items")
    suspend fun getLibraryItems(
        @Path("libraryId") libraryId: String,
        @Query("limit") limit: Int = 100,
        @Query("page") page: Int = 0,
        @Query("minified") minified: Int = 0,
        @Query("sort") sort: String? = null,
        @Query("desc") desc: Int? = null,
    ): Response<LibraryItemsResponse>

    /** Every author in a library, with the ids and names Audiobookshelf groups by. */
    @GET("api/libraries/{libraryId}/authors")
    suspend fun getLibraryAuthors(@Path("libraryId") libraryId: String): Response<LibraryAuthorsResponse>

    // ─── Items ───────────────────────────────────────────────────────────

    /** Get expanded item details (full metadata, audio files, chapters). */
    @GET("api/items/{itemId}")
    suspend fun getItem(
        @Path("itemId") itemId: String,
        @Query("expanded") expanded: Int = 1,
    ): Response<ApiLibraryItem>

    /** Get cover image. */
    @GET("api/items/{itemId}/cover")
    suspend fun getCoverImage(
        @Path("itemId") itemId: String,
        @Query("width") width: Int? = null,
        @Query("height") height: Int? = null,
    ): Response<ResponseBody>

    /**
     * Stream audio file for download. A call rather than a suspend request,
     * so the download engine can cancel it mid-read: cancelling the call is
     * the one thing that frees a read stuck on a stalled server.
     */
    @Streaming
    @GET("api/items/{itemId}/file/{fileIno}")
    fun getAudioFileStream(
        @Path("itemId") itemId: String,
        @Path("fileIno") fileIno: String,
    ): Call<ResponseBody>

    // ─── Playback Session ────────────────────────────────────────────────

    /** Start a new playback session (returns audio tracks with streaming URLs). */
    @POST("api/items/{itemId}/play")
    suspend fun startPlaybackSession(
        @Path("itemId") itemId: String,
        @Body request: StartPlaybackRequest,
    ): Response<ApiPlaybackSession>

    /** Sync session progress (every 12s during playback). */
    @POST("api/session/{sessionId}/sync")
    suspend fun syncSessionProgress(
        @Path("sessionId") sessionId: String,
        @Body request: SyncSessionRequest,
    ): Response<Unit>

    /**
     * Deliver listening made without a server session. The server refuses to
     * move progress that was updated more recently than a session's updatedAt.
     */
    @POST("api/session/local-all")
    suspend fun syncLocalSessions(
        @Body request: LocalSessionsRequest,
        @Tag onlyFor: AuthInterceptor.OnlyForSession? = null,
    ): Response<LocalSessionsResponse>

    /** Close a playback session. */
    @POST("api/session/{sessionId}/close")
    suspend fun closeSession(
        @Path("sessionId") sessionId: String,
        @Body body: Map<String, String> = emptyMap(),
    ): Response<Unit>

    // ─── Bookmarks ───────────────────────────────────────────────────────

    /** One book's bookmarks. Audiobookshelf 2.36.0 and later, older servers answer 404. */
    @GET("api/me/bookmarks/{itemId}")
    suspend fun getItemBookmarks(@Path("itemId") itemId: String): Response<ApiItemBookmarksResponse>

    @POST("api/me/item/{itemId}/bookmark")
    suspend fun createBookmark(
        @Path("itemId") itemId: String,
        @Body request: CreateBookmarkRequest,
    ): Response<Unit>

    @DELETE("api/me/item/{itemId}/bookmark/{time}")
    suspend fun deleteBookmark(
        @Path("itemId") itemId: String,
        @Path("time") time: Double,
    ): Response<Unit>
}
