package local.oss.chronicle.injection.modules

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Context.MODE_PRIVATE
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.work.WorkManager
import com.facebook.cache.common.CacheKey
import com.facebook.imagepipeline.backends.okhttp3.OkHttpImagePipelineConfigFactory
import com.facebook.imagepipeline.cache.DefaultCacheKeyFactory
import com.facebook.imagepipeline.request.ImageRequest
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.tonyodev.fetch2.Fetch
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.NetworkType
import dagger.Module
import dagger.Provides
import kotlinx.coroutines.CoroutineExceptionHandler
import local.oss.chronicle.data.local.*
import local.oss.chronicle.data.sources.plex.*
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlayingSingleton
import local.oss.chronicle.features.player.MediaPlayerService
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.features.player.PlaybackStateController
import local.oss.chronicle.features.player.ProgressConflictStore
import local.oss.chronicle.features.update.UpdateTransport
import local.oss.chronicle.features.update.UrlConnectionUpdateTransport
import local.oss.chronicle.views.UrlQueryCacheKey
import local.oss.chronicle.architecture.PlexConnectionManager
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Named
import javax.inject.Singleton

@Module
class AppModule(private val app: Application) {
    companion object {
        const val OKHTTP_CLIENT_MEDIA = "Media"
        const val OKHTTP_CLIENT_LOGIN = "Login"
    }

    @Provides
    @Singleton
    fun provideContext(): Context = app.applicationContext

    @Provides
    @Singleton
    fun provideMediaServiceConnection(applicationContext: Context): MediaServiceConnection =
        MediaServiceConnection(
            applicationContext = applicationContext,
            serviceComponent = ComponentName(applicationContext, MediaPlayerService::class.java),
        )

    @Provides
    @Singleton
    fun provideSharedPrefs(): SharedPreferences = app.getSharedPreferences(PREFERENCES_FILE_NAME, MODE_PRIVATE)

    @Provides
    @Singleton
    fun providePlexPrefsRepo(prefsImpl: SharedPreferencesPlexPrefsRepo): PlexPrefsRepo = prefsImpl

    @Provides
    @Singleton
    fun providePlexAccountSession(session: PlexAccountSessionRepository): local.oss.chronicle.architecture.PlexAccountSession = session

    @Provides
    @Singleton
    fun providePlexServerRepository(repository: PlexServerRepositoryImpl): local.oss.chronicle.architecture.PlexServerRepository = repository

    @Provides
    @Singleton
    fun providePlexConnectionManager(manager: PlexConnectionManagerImpl): PlexConnectionManager = manager

    @Provides
    @Singleton
    fun providePlexConnectionClock(clock: SystemPlexConnectionClock): PlexConnectionClock = clock

    @Provides
    @Singleton
    fun providePlexRequestContextProvider(
        provider: PlexRequestContextProviderImpl,
    ): local.oss.chronicle.architecture.PlexRequestContextProvider = provider

    @Provides
    @Singleton
    fun providePrefsRepo(prefsImpl: SharedPreferencesPrefsRepo): PrefsRepo = prefsImpl

    @Provides
    @Singleton
    fun updateTransport(): UpdateTransport = UrlConnectionUpdateTransport()

    @Provides
    @Singleton
    fun provideTrackDatabase(): TrackDatabase = getTrackDatabase(app.applicationContext)

    @Provides
    @Singleton
    fun provideProgressSyncDatabase(): ProgressSyncDatabase =
        ProgressSyncDatabase.getInstance(app.applicationContext)

    @Provides
    @Singleton
    fun provideProgressSyncStateDao(database: ProgressSyncDatabase): ProgressSyncStateDao =
        database.progressSyncStateDao()

    @Provides
    @Singleton
    fun provideProgressConflictLedgerDao(database: ProgressSyncDatabase): ProgressConflictLedgerDao =
        database.progressConflictLedgerDao()

    @Provides
    @Singleton
    fun provideProgressConflictStore(
        stateStore: ProgressSyncStateStore,
    ): ProgressConflictStore = ProgressConflictStore(stateStore)

    @Provides
    @Singleton
    fun provideTrackDao(trackDatabase: TrackDatabase): TrackDao = trackDatabase.trackDao

    @Provides
    @Singleton
    fun provideTrackRepo(trackRepository: TrackRepository): ITrackRepository = trackRepository

    @Provides
    @Singleton
    fun provideBookDatabase(): BookDatabase = getBookDatabase(app.applicationContext)

    @Provides
    @Singleton
    fun provideBookDao(bookDatabase: BookDatabase): BookDao = bookDatabase.bookDao

    @Provides
    @Singleton
    fun provideBookmarkDatabase(): BookmarkDatabase = getBookmarkDatabase(app.applicationContext)

    @Provides
    @Singleton
    fun provideBookmarkDao(bookmarkDatabase: BookmarkDatabase): BookmarkDao = bookmarkDatabase.bookmarkDao

    @Provides
    @Singleton
    fun provideBookRepo(bookRepository: BookRepository): IBookRepository = bookRepository

    @Provides
    @Singleton
    fun provideCollectionsDao(): CollectionsDao =
        getCollectionsDatabase(
            app.applicationContext,
        ).collectionsDao

    @Provides
    @Singleton
    fun provideChapterDatabase(): ChapterDatabase = getChapterDatabase(app.applicationContext)

    @Provides
    @Singleton
    fun provideChapterDao(chapterDatabase: ChapterDatabase): ChapterDao = chapterDatabase.chapterDao

    @Provides
    @Singleton
    fun provideChapterRepo(chapterRepository: ChapterRepository): IChapterRepository = chapterRepository

    @Provides
    @Singleton
    fun provideAccountDao(): AccountDao = AccountDatabase.getInstance(app.applicationContext).accountDao()

    @Provides
    @Singleton
    fun provideLibraryDao(): LibraryDao = AccountDatabase.getInstance(app.applicationContext).libraryDao()

    @Provides
    @Singleton
    fun provideInternalDeviceDirs(): File = app.applicationContext.filesDir

    @Provides
    @Singleton
    fun provideExternalDeviceDirs(): List<File> =
        ContextCompat.getExternalFilesDirs(
            app.applicationContext,
            null,
        ).toList()

    @Provides
    @Singleton
    fun loginRepo(plexLoginRepo: PlexLoginRepo): IPlexLoginRepo = plexLoginRepo

    @Provides
    @Singleton
    fun workManager(): WorkManager = WorkManager.getInstance(app)

    @Provides
    @Singleton
    fun fetchConfig(
        appContext: Context,
        @Named(OKHTTP_CLIENT_MEDIA) okHttpClient: OkHttpClient,
    ): FetchConfiguration =
        FetchConfiguration.Builder(appContext)
            .setDownloadConcurrentLimit(3)
            // Chronicle requests are valid on Wi-Fi and cellular/WAN routes. Make the
            // policy explicit instead of relying on Fetch's GLOBAL_OFF sentinel.
            .setGlobalNetworkType(NetworkType.ALL)
            .enableRetryOnNetworkGain(true)
            .createDownloadFileOnEnqueue(false)
            // Enqueueing is the download start operation for Chronicle. Leaving this disabled
            // creates durable QUEUED rows without ever handing them to Fetch's downloader.
            .enableAutoStart(true)
            // Avoid pre-allocating a large audiobook before Fetch reports its first start event.
            .preAllocateFileOnCreation(false)
            .setAutoRetryMaxAttempts(1)
            // TODO: this was broken when I set up Fetch, maybe figure it out at some point?
//            .setHttpDownloader(OkHttpDownloader(okHttpClient))
            // Fetch's logger serializes DownloadInfo, including request headers. Chronicle keeps
            // the real auth header on the request but must not enable that unsafe logger.
            .enableLogging(false)
            .build()

    @Provides
    @Singleton
    fun fetch(fetchConfig: FetchConfiguration): Fetch = Fetch.Impl.getInstance(fetchConfig)

    @Provides
    @Singleton
    fun loggingInterceptor(): HttpLoggingInterceptor =
        // Never enable BODY/HEADERS logging: Plex resources and other responses can contain
        // credentials, and request URLs may contain query tokens. Safe onboarding milestones are
        // emitted separately by OnboardingDiagnostics.
        HttpLoggingInterceptor().setLevel(HttpLoggingInterceptor.Level.NONE)

    @Provides
    @Singleton
    @Named(OKHTTP_CLIENT_MEDIA)
    fun mediaOkHttpClient(
        plexConfig: PlexConfig,
        loggingInterceptor: HttpLoggingInterceptor,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_1_1, Protocol.QUIC))
            .eventListenerFactory(PlexConnectionEventListener.FACTORY)
            .addInterceptor(plexConfig.plexMediaInterceptor)
            .addInterceptor(loggingInterceptor)
            .build()

    @Provides
    @Singleton
    @Named(OKHTTP_CLIENT_LOGIN)
    fun loginOkHttpClient(
        plexConfig: PlexConfig,
        loggingInterceptor: HttpLoggingInterceptor,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(plexConfig.plexLoginInterceptor)
            .addInterceptor(loggingInterceptor)
            .build()

    @Provides
    @Named(OKHTTP_CLIENT_MEDIA)
    @Singleton
    fun mediaRetrofit(
        @Named(OKHTTP_CLIENT_MEDIA) okHttpClient: OkHttpClient,
        moshi: Moshi,
    ): Retrofit =
        Retrofit.Builder()
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .client(okHttpClient)
            .baseUrl(PLACEHOLDER_URL) // this will be replaced by PlexInterceptor as needed
            .build()

    @Provides
    @Named(OKHTTP_CLIENT_LOGIN)
    @Singleton
    fun loginRetrofit(
        @Named(OKHTTP_CLIENT_LOGIN) okHttpClient: OkHttpClient,
        moshi: Moshi,
    ): Retrofit =
        Retrofit.Builder()
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .client(okHttpClient)
            .baseUrl(PLACEHOLDER_URL) // this will be replaced by PlexInterceptor as needed
            .build()

    @Provides
    @Singleton
    fun moshi(): Moshi =
        Moshi.Builder()
            // Use Kotlin reflection adapter for Moshi since codegen is disabled
            .add(KotlinJsonAdapterFactory())
            .build()

    @Provides
    @Singleton
    fun plexMediaService(
        @Named(OKHTTP_CLIENT_MEDIA) mediaRetrofit: Retrofit,
    ): PlexMediaService = mediaRetrofit.create(PlexMediaService::class.java)

    @Provides
    @Singleton
    fun plexLoginService(
        @Named(OKHTTP_CLIENT_LOGIN) loginRetrofit: Retrofit,
    ): PlexLoginService = loginRetrofit.create(PlexLoginService::class.java)

    @Provides
    @Singleton
    fun exceptionHandler(): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, e ->
            Timber.e("Caught unhandled exception! $e")
        }

    @Provides
    @Singleton
    fun provideCachedFileManager(cacheManager: CachedFileManager): ICachedFileManager = cacheManager

    @Provides
    @Singleton
    fun provideCurrentlyPlaying(playbackStateController: PlaybackStateController): CurrentlyPlaying =
        CurrentlyPlayingSingleton(playbackStateController)

    @Provides
    @Singleton
    fun frescoConfig(
        @Named(OKHTTP_CLIENT_MEDIA)
        okHttpClient: OkHttpClient,
    ) = OkHttpImagePipelineConfigFactory
        .newBuilder(app, okHttpClient)
        .setCacheKeyFactory(
            object : DefaultCacheKeyFactory() {
                override fun getEncodedCacheKey(
                    request: ImageRequest,
                    sourceUri: Uri,
                    callerContext: Any?,
                ): CacheKey = UrlQueryCacheKey(sourceUri)

                override fun getEncodedCacheKey(
                    request: ImageRequest,
                    callerContext: Any?,
                ): CacheKey = UrlQueryCacheKey(request.sourceUri)

                override fun getBitmapCacheKey(
                    request: ImageRequest,
                    callerContext: Any?,
                ): CacheKey = UrlQueryCacheKey(request.sourceUri)

                override fun getPostprocessedBitmapCacheKey(
                    request: ImageRequest,
                    callerContext: Any?,
                ): CacheKey = UrlQueryCacheKey(request.sourceUri)

                protected override fun getCacheKeySourceUri(sourceUri: Uri): Uri {
                    return sourceUri.query?.toUri() ?: "".toUri()
                }
            },
        )
//        .setRequestListeners(
//            if (BuildConfig.DEBUG) {
//                Collections.singleton(
//                    object : BaseRequestListener() {
//                        override fun onRequestSuccess(
//                            request: ImageRequest?,
//                            requestId: String?,
//                            isPrefetch: Boolean,
//                        ) {
//                            Timber.i("Image load success: $request")
//                            super.onRequestSuccess(request, requestId, isPrefetch)
//                        }
//
//                        override fun onRequestFailure(
//                            request: ImageRequest?,
//                            requestId: String?,
//                            throwable: Throwable?,
//                            isPrefetch: Boolean,
//                        ) {
//                            Timber.i("Image load failure: $request, $throwable")
//                            super.onRequestFailure(request, requestId, throwable, isPrefetch)
//                        }
//                    },
//                ).toSet()
//            } else {
//                emptySet()
//            },
//        )
        .build()
}
