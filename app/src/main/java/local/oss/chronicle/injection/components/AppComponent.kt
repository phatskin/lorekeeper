package local.oss.chronicle.injection.components

import android.content.Context
import android.content.SharedPreferences
import androidx.work.WorkManager
import com.facebook.imagepipeline.core.ImagePipelineConfig
import com.squareup.moshi.Moshi
import com.tonyodev.fetch2.Fetch
import dagger.Component
import kotlinx.coroutines.CoroutineExceptionHandler
import local.oss.chronicle.application.ChronicleApplication
import local.oss.chronicle.application.ChronicleBillingManager
import local.oss.chronicle.data.local.*
import local.oss.chronicle.data.sources.plex.*
import local.oss.chronicle.architecture.PlexAccountSession
import local.oss.chronicle.architecture.PlexConnectionManager
import local.oss.chronicle.architecture.PlexServerRepository
import local.oss.chronicle.architecture.PlexRequestContextProvider
import local.oss.chronicle.features.account.AccountManager
import local.oss.chronicle.features.account.ActiveLibraryProvider
import local.oss.chronicle.features.currentlyplaying.CurrentlyPlaying
import local.oss.chronicle.features.player.ProgressConflictStore
import local.oss.chronicle.features.login.ChooseLibraryFragment
import local.oss.chronicle.features.login.ChooseServerFragment
import local.oss.chronicle.features.login.ChooseUserFragment
import local.oss.chronicle.features.login.LoginFragment
import local.oss.chronicle.features.login.PlexOAuthDialogFragment
import local.oss.chronicle.features.update.UpdateCoordinator
import local.oss.chronicle.features.update.UpdateRepository
import local.oss.chronicle.injection.modules.AppModule
import java.io.File
import javax.inject.Singleton

@Singleton
@Component(modules = [AppModule::class])
interface AppComponent {
    fun applicationContext(): Context

    fun internalFilesDir(): File

    fun externalDeviceDirs(): List<File>

    fun sharedPrefs(): SharedPreferences

    fun trackDao(): TrackDao

    fun bookDao(): BookDao

    fun bookmarkDao(): BookmarkDao

    fun progressSyncStateStore(): ProgressSyncStateStore

    fun collectionsDao(): CollectionsDao

    fun moshi(): Moshi

    fun plexLoginRepo(): IPlexLoginRepo

    fun plexPrefs(): PlexPrefsRepo

    fun plexAccountSession(): PlexAccountSession

    fun plexServerRepository(): PlexServerRepository

    fun plexConnectionManager(): PlexConnectionManager

    fun plexRequestContextProvider(): PlexRequestContextProvider

    fun prefsRepo(): PrefsRepo

    fun downloadedMediaLocator(): DownloadedMediaLocator

    fun trackRepo(): ITrackRepository

    fun librarySyncRepo(): LibrarySyncRepository

    fun collectionsRepo(): CollectionsRepository

    fun bookRepo(): IBookRepository

    fun bookRepos(): BookRepository

    fun workManager(): WorkManager

    fun progressSyncScheduler(): local.oss.chronicle.data.sources.plex.ProgressSyncScheduler

    fun unhandledExceptionHandler(): CoroutineExceptionHandler

    fun plexConfig(): PlexConfig

    fun plexLoginService(): PlexLoginService

    fun plexMediaService(): PlexMediaService

    fun cachedFileManager(): ICachedFileManager

    fun currentlyPlaying(): CurrentlyPlaying

    fun playbackStateController(): local.oss.chronicle.features.player.PlaybackStateController

    fun mediaServiceConnection(): local.oss.chronicle.features.player.MediaServiceConnection

    fun fetch(): Fetch

    fun frescoConfig(): ImagePipelineConfig

    //    fun plexMediaSource(): PlexMediaSource
    fun billingManager(): ChronicleBillingManager

    fun accountManager(): AccountManager

    fun activeLibraryProvider(): ActiveLibraryProvider

    fun libraryRepository(): LibraryRepository

    fun accountRepository(): AccountRepository

    fun connectionRefreshCoordinator(): ConnectionRefreshCoordinator

    fun progressReporter(): PlexProgressReporter

    fun progressConflictStore(): ProgressConflictStore

    fun scopedPlexServiceFactory(): ScopedPlexServiceFactory

    fun playbackUrlResolver(): PlaybackUrlResolver

    fun updateRepository(): UpdateRepository

    fun updateCoordinator(): UpdateCoordinator

    // Inject
    fun inject(chronicleApplication: ChronicleApplication)

    fun inject(loginFragment: LoginFragment)

    fun inject(plexOAuthDialogFragment: PlexOAuthDialogFragment)

    fun inject(chooseLibraryFragment: ChooseLibraryFragment)

    fun inject(chooseUserFragment: ChooseUserFragment)

    fun inject(chooseServerActivity: ChooseServerFragment)
}
