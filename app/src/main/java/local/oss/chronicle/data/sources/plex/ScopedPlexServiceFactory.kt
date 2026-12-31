package local.oss.chronicle.data.sources.plex

import android.os.Build
import com.squareup.moshi.Moshi
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.architecture.PlexConnectionManager
import local.oss.chronicle.architecture.PlexRequestContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Factory for creating library-scoped PlexMediaService instances.
 *
 * Creates Retrofit instances with library-specific base URLs and auth tokens,
 * using properly configured Moshi from dependency injection to avoid deserialization bugs.
 *
 * Caches instances per (serverUrl, authToken) to avoid recreating Retrofit/OkHttp on every request.
 *
 * This centralizes the scoped service creation pattern previously duplicated in
 * PlaybackUrlResolver and PlexProgressReporter, fixing the bare Moshi bug that
 * prevented startMediaSession() from working.
 *
 * @see PlaybackUrlResolver
 * @see PlexProgressReporter
 * @see ServerConnectionResolver
 */
@Singleton
class ScopedPlexServiceFactory
    @Inject
    constructor(
        private val moshi: Moshi,
        private val plexPrefsRepo: PlexPrefsRepo,
        private val connectionManager: PlexConnectionManager? = null,
    ) {

        /**
         * Cache key combining server URL and auth token.
         * Two connections are considered identical if they have the same URL and token.
         */
        private data class ServiceCacheKey(
            val serverId: String,
            val serverUrl: String,
            val authToken: String,
        )

        /**
         * Thread-safe cache of scoped PlexMediaService instances.
         * ConcurrentHashMap handles concurrent reads/writes from multiple threads.
         */
        private val serviceCache = ConcurrentHashMap<ServiceCacheKey, PlexMediaService>()

        /** Creates a client whose route and credential are fixed for the lifetime of the client. */
        fun create(context: PlexRequestContext): PlexMediaService {
            val cacheKey = ServiceCacheKey(
                serverId = context.serverId,
                serverUrl = context.route.uri,
                authToken = context.credential.value(),
            )
            return serviceCache.getOrPut(cacheKey) {
                createService(context)
            }
        }

        /**
         * Clears the service cache.
         * Call when:
         * - User logs out
         * - Auth tokens are invalidated
         * - Server connections change
         */
        fun clearCache() {
            serviceCache.clear()
        }

        /**
         * Creates a new PlexMediaService instance for the given server and token.
         * Uses properly configured Moshi from DI to avoid deserialization bugs.
         *
         * CRITICAL: Uses moshi from DI (with KotlinJsonAdapterFactory) instead of
         * bare MoshiConverterFactory.create() which cannot deserialize Kotlin data classes.
         *
         * @param context Immutable server route and credential scope
         * @return PlexMediaService configured for this server
         */
        private fun createService(context: PlexRequestContext): PlexMediaService {
            // Create OkHttp client with scoped auth interceptor
            val client =
                OkHttpClient.Builder()
                    .addInterceptor(createScopedInterceptor(context))
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    .build()

            // Create Retrofit with library-specific base URL and DI-provided Moshi
            val retrofit =
                Retrofit.Builder()
                    .baseUrl(context.route.uri.ensureTrailingSlash())
                    .client(client)
                    .addConverterFactory(MoshiConverterFactory.create(moshi)) // FIX: Use DI Moshi!
                    .build()

            return retrofit.create(PlexMediaService::class.java)
        }

        /**
         * Creates an OkHttp interceptor with scoped auth token.
         * Headers match PlexInterceptor exactly for proper Plex correlation.
         *
         * CRITICAL: Uses plexPrefsRepo.uuid (NOT plexConfig.sessionIdentifier) for
         * X-Plex-Client-Identifier to ensure consistency with main interceptor and
         * proper play queue → timeline correlation on Plex dashboard.
         *
         * @param authToken The auth token for this specific request
         * @return Interceptor that adds Plex headers to requests
         */
        private fun createScopedInterceptor(context: PlexRequestContext): Interceptor {
            return Interceptor { chain ->
                val request =
                    chain.request().newBuilder()
                        .header("Accept", "application/json")
                        .header("X-Plex-Platform", "Android")
                        .header("X-Plex-Provides", "player")
                        .header("X-Plex-Client-Identifier", plexPrefsRepo.uuid)
                        .header("X-Plex-Version", BuildConfig.VERSION_NAME)
                        .header("X-Plex-Product", APP_NAME)
                        .header("X-Plex-Platform-Version", Build.VERSION.RELEASE)
                        .header("X-Plex-Session-Identifier", plexPrefsRepo.uuid)
                        .header("X-Plex-Client-Name", APP_NAME)
                        .header("X-Plex-Device", Build.MODEL)
                        .header("X-Plex-Device-Name", Build.MODEL)
                        .header("X-Plex-Client-Profile-Extra", PlexInterceptor.CLIENT_PROFILE_EXTRA)
                        .header("X-Plex-Token", context.credential.value())
                        .build()

                try {
                    val response = chain.proceed(request)
                    if (response.isSuccessful) {
                        connectionManager?.recordLiveRequestSuccess(
                            serverId = context.serverId,
                            libraryId = context.libraryId,
                            serverUrl = context.route.uri,
                            candidateType = context.route.candidateType,
                        )
                    }
                    response
                } catch (e: java.io.IOException) {
                    Timber.w(e, "Network error in ScopedPlexServiceFactory interceptor")
                    throw e
                }
            }
        }

        private fun String.ensureTrailingSlash(): String = if (endsWith('/')) this else "$this/"
    }
