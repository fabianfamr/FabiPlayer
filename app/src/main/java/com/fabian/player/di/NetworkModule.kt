package com.fabian.player.di

import com.fabian.player.BuildConfig
import com.fabian.player.data.listenbrainz.ListenBrainzApiService
import com.fabian.player.data.listenbrainz.ListenBrainzEndpoint
import com.fabian.player.data.network.deezer.DeezerApiService
import com.fabian.player.data.network.lyrics.LrcLibApiService
import com.fabian.player.data.stream.CloudStreamSecurity
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    private fun createLoggingInterceptor(): HttpLoggingInterceptor = HttpLoggingInterceptor().apply {
        level = if (BuildConfig.DEBUG) {
            HttpLoggingInterceptor.Level.HEADERS
        } else {
            HttpLoggingInterceptor.Level.NONE
        }
        redactHeader("Authorization")
        redactHeader("Proxy-Authorization")
        redactHeader("Cookie")
        redactHeader("Set-Cookie")
        redactHeader("X-Emby-Token")
        redactHeader("X-Emby-Authorization")
        redactHeader("X-MediaBrowser-Token")
        redactHeader("x-goog-api-key")
        redactHeader("X-Goog-Api-Key")
    }

    private fun OkHttpClient.Builder.applyHttpsGuardsAndUserAgent(
        acceptJson: Boolean = false
    ): OkHttpClient.Builder =
        addInterceptor { chain ->
            val originalRequest = chain.request()
            val requestUrl = originalRequest.url
            if (!requestUrl.isHttps &&
                !CloudStreamSecurity.isLocalServerHost(requestUrl.host)
            ) {
                throw IOException("Cleartext HTTP is only permitted for local network servers")
            }
            val builder = originalRequest.newBuilder()
                .header("User-Agent", "FabiPlayer/1.0 (Android; Music Player)")
            if (acceptJson) {
                builder.header("Accept", "application/json")
            }
            chain.proceed(builder.build())
        }
        .addNetworkInterceptor { chain ->
            val networkRequest = chain.request()
            val requestUrl = networkRequest.url
            if (!requestUrl.isHttps &&
                !CloudStreamSecurity.isLocalServerHost(requestUrl.host)
            ) {
                throw IOException("Cleartext HTTP redirect is only permitted for local network servers")
            }
            chain.proceed(networkRequest)
        }

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        val connectionPool = ConnectionPool(
            maxIdleConnections = 5,
            keepAliveDuration = 30,
            timeUnit = TimeUnit.SECONDS
        )

        return OkHttpClient.Builder()
            .connectionPool(connectionPool)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .applyHttpsGuardsAndUserAgent(acceptJson = false)
            .addInterceptor(createLoggingInterceptor())
            .build()
    }

    /**
     * Provides an OkHttpClient instance with timeouts for lyrics searches.
     * Includes DNS resolver, modern TLS, connection pool, and connection retry.
     */
    @Provides
    @Singleton
    @FastOkHttpClient
    fun provideFastOkHttpClient(): OkHttpClient {
        val connectionPool = ConnectionPool(
            maxIdleConnections = 5,
            keepAliveDuration = 30,
            timeUnit = TimeUnit.SECONDS
        )

        val dns = Dns { hostname ->
            try {
                Dns.SYSTEM.lookup(hostname)
            } catch (e: Exception) {
                InetAddress.getAllByName(hostname).toList()
            }
        }

        return OkHttpClient.Builder()
            .dns(dns)
            .connectionPool(connectionPool)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS
                )
            )
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .applyHttpsGuardsAndUserAgent(acceptJson = true)
            .addInterceptor(createLoggingInterceptor())
            .build()
    }

    /**
     * Provides a singleton Retrofit instance for the LRCLIB API.
     */
    @Provides
    @Singleton
    @LrcLibRetrofit
    fun provideLrcLibRetrofit(@FastOkHttpClient okHttpClient: OkHttpClient): Retrofit {
        return Retrofit.Builder()
            .baseUrl("https://lrclib.net/")
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    /**
     * Provides a singleton instance of the LRCLIB API service.
     */
    @Provides
    @Singleton
    fun provideLrcLibApiService(@LrcLibRetrofit retrofit: Retrofit): LrcLibApiService {
        return retrofit.create(LrcLibApiService::class.java)
    }

    /**
     * Provides a Retrofit instance for the Deezer API.
     */
    @Provides
    @Singleton
    @DeezerRetrofit
    fun provideDeezerRetrofit(okHttpClient: OkHttpClient): Retrofit {
        return Retrofit.Builder()
            .baseUrl("https://api.deezer.com/")
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    /**
     * Provides the Deezer API service.
     */
    @Provides
    @Singleton
    fun provideDeezerApiService(@DeezerRetrofit retrofit: Retrofit): DeezerApiService {
        return retrofit.create(DeezerApiService::class.java)
    }

    @Provides
    @Singleton
    @ListenBrainzRetrofit
    fun provideListenBrainzRetrofit(
        okHttpClient: OkHttpClient,
        endpoint: ListenBrainzEndpoint
    ): Retrofit {
        val client = okHttpClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val rewritten = endpoint.rewrite(request.url)
                if (rewritten == request.url) {
                    chain.proceed(request)
                } else {
                    chain.proceed(request.newBuilder().url(rewritten).build())
                }
            }
            .build()
        return Retrofit.Builder()
            .baseUrl(ListenBrainzEndpoint.DEFAULT_BASE_URL)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    @Provides
    @Singleton
    fun provideListenBrainzApiService(@ListenBrainzRetrofit retrofit: Retrofit): ListenBrainzApiService {
        return retrofit.create(ListenBrainzApiService::class.java)
    }
}
