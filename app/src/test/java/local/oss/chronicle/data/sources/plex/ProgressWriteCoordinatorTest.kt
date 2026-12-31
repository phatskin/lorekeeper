package local.oss.chronicle.data.sources.plex

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressWriteCoordinatorTest {
    @Test
    fun `newer ordering id supersedes an older request for the same remote item`() {
        val key = ProgressWriteCoordinator.key("library:phase-b-test", "plex:track-phase-b")
        val older = ProgressWriteCoordinator.nextOrderingId()
        val newer = ProgressWriteCoordinator.nextOrderingId()

        ProgressWriteCoordinator.markQueued(key, older)
        assertTrue(ProgressWriteCoordinator.isLatest(key, older))
        ProgressWriteCoordinator.markQueued(key, newer)

        assertFalse(ProgressWriteCoordinator.isLatest(key, older))
        assertTrue(ProgressWriteCoordinator.isLatest(key, newer))
    }

    @Test
    fun `different libraries do not share the same ordering key`() =
        runTest {
            val first = ProgressWriteCoordinator.key("library:one", "plex:track")
            val second = ProgressWriteCoordinator.key("library:two", "plex:track")
            var firstCompleted = false
            var secondCompleted = false

            ProgressWriteCoordinator.withLock(first) {
                firstCompleted = true
            }
            ProgressWriteCoordinator.withLock(second) {
                secondCompleted = true
            }

            assertTrue(firstCompleted)
            assertTrue(secondCompleted)
            assertFalse(first == second)
        }
}
