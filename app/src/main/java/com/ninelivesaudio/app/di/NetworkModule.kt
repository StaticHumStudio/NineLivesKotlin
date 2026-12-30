package com.ninelivesaudio.app.di

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.ninelivesaudio.app.BuildConfig
import com.ninelivesaudio.app.data.remote.AudiobookshelfApi
import com.ninelivesaudio.app.data.remote.AuthInterceptor
import com.ninelivesaudio.app.data.remote.DynamicBaseUrlInterceptor
import com.ninelivesaudio.app.data.remote.ServerClock
import com.ninelivesaudio.app.data.remote.ServerClockInterceptor
import com.ninelivesaudio.app.data.remote.ServerCoverUrlInterceptor
import com.ninelivesaudio.app.data.remote.SessionRefreshInterceptor
import com.ninelivesaudio.app.data.remote.SessionRefresher
import com.ninelivesaudio.app.data.remote.SelfSignedCertTrustManager.configureSelfSignedCerts
import com.ninelivesaudio.app.service.SettingsManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        authInterceptor: AuthInterceptor,
        dynamicBaseUrlInterceptor: DynamicBaseUrlInterceptor,
        settingsManager: SettingsManager,
        serverClockInterceptor: ServerClockInterceptor = ServerClockInterceptor(ServerClock(settingsManager)),
        sessionRefresher: SessionRefresher = SessionRefresher(authInterceptor, settingsManager),
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .addInterceptor(dynamicBaseUrlInterceptor)
            // After the base URL step, before auth: a cover stored with an old
            // server address goes to the current one and gets its token.
            .addInterceptor(ServerCoverUrlInterceptor { settingsManager.currentSettings.serverUrl })
            // Once the address is final, so a token is only renewed for a
            // request to the server it belongs to.
            .addInterceptor(SessionRefreshInterceptor(authInterceptor, sessionRefresher))
            .addNetworkInterceptor(authInterceptor)
            // Every response from the server tells how far the phone's clock
            // is from its own (#118).
            .addNetworkInterceptor(serverClockInterceptor)

        // Only log HTTP requests in debug builds to prevent token/URL leakage in production
        if (BuildConfig.DEBUG) {
            val logging = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BASIC
            }
            builder.addInterceptor(logging)
        }

        return builder
            .configureSelfSignedCerts(settingsManager)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
            .also(sessionRefresher::attach)
    }

    @Provides
    @Singleton
    fun provideRetrofit(
        okHttpClient: OkHttpClient,
        json: Json,
    ): Retrofit {
        val contentType = "application/json".toMediaType()
        return Retrofit.Builder()
            .baseUrl(DynamicBaseUrlInterceptor.PLACEHOLDER_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory(contentType))
            .build()
    }

    @Provides
    @Singleton
    fun provideAudiobookshelfApi(retrofit: Retrofit): AudiobookshelfApi =
        retrofit.create(AudiobookshelfApi::class.java)
}
