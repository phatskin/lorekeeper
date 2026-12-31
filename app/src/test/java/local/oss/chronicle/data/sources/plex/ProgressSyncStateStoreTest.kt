package local.oss.chronicle.data.sources.plex

import local.oss.chronicle.data.local.ProgressConflictLedgerDao
import local.oss.chronicle.data.local.ProgressConflictLedgerEntity
import local.oss.chronicle.data.local.ProgressSyncStateDao
import local.oss.chronicle.data.local.ProgressSyncStateEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressSyncStateStoreTest {
    @Test
    fun `intent revisions remain monotonic across store recreation`() = runTest {
        val stateDao = FakeStateDao()
        val ledgerDao = FakeLedgerDao()
        val firstStore = ProgressSyncStateStore(stateDao, ledgerDao)
        val first = firstStore.persistIntent(
            serverId = "server",
            accountId = "account",
            libraryId = "library",
            bookId = "book",
            trackId = "track",
            localPositionMs = 100L,
            localBookPositionMs = 100L,
            localActivityAtMs = 1L,
            playbackState = "paused",
            writeSource = "TEST",
            verifyAfterWrite = true,
        )

        val restartedStore = ProgressSyncStateStore(stateDao, ledgerDao)
        val second = restartedStore.persistIntent(
            serverId = "server",
            accountId = "account",
            libraryId = "library",
            bookId = "book",
            trackId = "track",
            localPositionMs = 0L,
            localBookPositionMs = 0L,
            localActivityAtMs = 2L,
            playbackState = "paused",
            writeSource = "TEST_REWIND",
            verifyAfterWrite = true,
        )

        assertTrue(second.intentRevision > first.intentRevision)
        assertFalse(restartedStore.isCurrent(first.syncKey, first.intentRevision))
        assertTrue(restartedStore.isCurrent(second.syncKey, second.intentRevision))
        assertNotEquals(first.pendingPositionMs, second.pendingPositionMs)
    }

    private class FakeStateDao : ProgressSyncStateDao {
        private val rows = linkedMapOf<String, ProgressSyncStateEntity>()

        override suspend fun get(syncKey: String) = rows[syncKey]

        override suspend fun getRecoveryCandidates() = rows.values.toList()

        override suspend fun getByLibraryAndTrack(libraryId: String, trackId: String) =
            rows.values.lastOrNull { it.libraryId == libraryId && it.trackId == trackId }

        override suspend fun upsert(state: ProgressSyncStateEntity) {
            rows[state.syncKey] = state
        }
    }

    private class FakeLedgerDao : ProgressConflictLedgerDao {
        private val rows = linkedMapOf<String, ProgressConflictLedgerEntity>()

        override suspend fun get(identity: String) = rows[identity]

        override suspend fun upsert(entry: ProgressConflictLedgerEntity) {
            rows[entry.identity] = entry
        }
    }
}
