package local.oss.chronicle.application

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.IPlexLoginRepo
import local.oss.chronicle.features.currentlyplaying.NowPlayingPresentation
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.features.player.PlaybackState
import local.oss.chronicle.features.player.PlaybackStateController
import local.oss.chronicle.util.Event
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainActivityViewModelTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `mini player presentation follows only controller state`() =
        runTest {
            val controllerState = MutableStateFlow(PlaybackState.EMPTY)
            val controller = mockk<PlaybackStateController>()
            every { controller.state } returns controllerState
            val loginRepo = mockk<IPlexLoginRepo>()
            every { loginRepo.loginEvent } returns MutableLiveData<Event<IPlexLoginRepo.LoginState>>()
            val mediaServiceConnection = mockk<MediaServiceConnection>(relaxed = true)
            val viewModel =
                MainActivityViewModel(
                    loginRepo = loginRepo,
                    mediaServiceConnection = mediaServiceConnection,
                    playbackStateController = controller,
                )
            val observer = Observer<NowPlayingPresentation> {}

            viewModel.nowPlayingPresentation.observeForever(observer)
            advanceUntilIdle()
            assertFalse(viewModel.nowPlayingPresentation.value?.hasMedia ?: true)

            controllerState.value =
                PlaybackState(
                    audiobook =
                        Audiobook(
                            id = "book:1",
                            libraryId = "library:1",
                            source = 1L,
                            title = "Restored book",
                        ),
                    tracks = listOf(MediaItemTrack(id = "track:1", duration = 1_000L)),
                    currentTrackPositionMs = 250L,
                )
            advanceUntilIdle()

            assertTrue(viewModel.nowPlayingPresentation.value?.hasMedia == true)
            viewModel.nowPlayingPresentation.removeObserver(observer)
        }

    @Test
    fun `final owner clearance disconnects the retained media browser`() {
        val controllerState = MutableStateFlow(PlaybackState.EMPTY)
        val controller = mockk<PlaybackStateController>()
        every { controller.state } returns controllerState
        val loginRepo = mockk<IPlexLoginRepo>()
        every { loginRepo.loginEvent } returns MutableLiveData<Event<IPlexLoginRepo.LoginState>>()
        val mediaServiceConnection = mockk<MediaServiceConnection>(relaxed = true)
        val viewModel =
            MainActivityViewModel(
                loginRepo = loginRepo,
                mediaServiceConnection = mediaServiceConnection,
                playbackStateController = controller,
            )

        ViewModelStore().apply { put("main", viewModel) }.clear()

        verify(exactly = 1) { mediaServiceConnection.disconnect() }
    }
}
