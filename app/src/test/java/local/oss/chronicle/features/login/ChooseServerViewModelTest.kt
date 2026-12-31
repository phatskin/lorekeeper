package local.oss.chronicle.features.login

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import local.oss.chronicle.architecture.PlexServerRepository
import local.oss.chronicle.architecture.PlexServerIdentity
import local.oss.chronicle.data.model.LoadingStatus
import local.oss.chronicle.data.sources.plex.PlexLoginRepo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChooseServerViewModelTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val dispatcher = StandardTestDispatcher()
    private lateinit var repository: PlexServerRepository
    private lateinit var viewModel: ChooseServerViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = mockk(relaxed = true)
        every { repository.servers } returns MutableStateFlow(emptyList())
        every { repository.selectedServer } returns MutableStateFlow(null)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `successful discovery publishes content and exits loading`() = runTest(dispatcher) {
        coEvery { repository.refreshServers() } returns Result.success(listOf(server()))
        viewModel = createViewModel()

        // The constructor starts discovery immediately; this assertion models a fresh install.
        advanceUntilIdle()

        assertEquals(LoadingStatus.DONE, viewModel.loadingStatus.value)
        assertEquals(listOf("Synthetic Server"), viewModel.servers.value?.map { it.name })
    }

    @Test
    fun `zero-server discovery publishes empty terminal state`() = runTest(dispatcher) {
        coEvery { repository.refreshServers() } returns Result.success(emptyList())
        viewModel = createViewModel()

        advanceUntilIdle()

        assertEquals(LoadingStatus.EMPTY, viewModel.loadingStatus.value)
        assertEquals(emptyList<Any>(), viewModel.servers.value)
    }

    @Test
    fun `discovery failure publishes error terminal state`() = runTest(dispatcher) {
        coEvery { repository.refreshServers() } returns Result.failure(IllegalStateException("synthetic"))
        viewModel = createViewModel()

        advanceUntilIdle()

        assertEquals(LoadingStatus.ERROR, viewModel.loadingStatus.value)
    }

    @Test
    fun `retry transitions from error to content`() = runTest(dispatcher) {
        coEvery { repository.refreshServers() } returnsMany
            listOf(
                Result.failure(IllegalStateException("synthetic-first-failure")),
                Result.success(listOf(server())),
            )
        viewModel = createViewModel()

        advanceUntilIdle()
        assertEquals(LoadingStatus.ERROR, viewModel.loadingStatus.value)

        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(LoadingStatus.DONE, viewModel.loadingStatus.value)
        assertEquals(1, viewModel.servers.value?.size)
    }

    private fun createViewModel() =
        ChooseServerViewModel(repository, mockk<PlexLoginRepo>(relaxed = true))

    private fun server() =
        PlexServerIdentity(
            serverId = "synthetic-server-id",
            name = "Synthetic Server",
            candidates =
                listOf(
                    local.oss.chronicle.architecture.PlexConnectionCandidate(
                        uri = "https://synthetic.example.invalid:32400",
                        protocol = "https",
                        local = false,
                        relay = false,
                        address = "synthetic.example.invalid",
                        port = 32400,
                        iPv6 = false,
                    ),
                ),
        )
}
