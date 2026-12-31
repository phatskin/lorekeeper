package local.oss.chronicle.data.sources.plex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressReportPolicyTest {
    @Test
    fun `four millisecond timestamp-only change still selects a report`() {
        val queued = ProgressReportSnapshot(30_671_626L, 30_671_626L, 1_791_220_972_342L)
        val current = queued.copy(savedAtMs = queued.savedAtMs + 4L)

        val selected = ProgressReportPolicy.selectLatest(queued, current)

        assertEquals(current, selected.snapshot)
        assertTrue(selected.superseded)
    }

    @Test
    fun `newer equivalent persistence does not lose remote reporting`() {
        val queued = ProgressReportSnapshot(30_671_626L, 30_671_626L, 100L)
        val current = queued.copy(savedAtMs = 101L)

        assertEquals(current, ProgressReportPolicy.selectLatest(queued, current).snapshot)
    }

    @Test
    fun `newer higher local progress supersedes a lower queued snapshot`() {
        val queued = ProgressReportSnapshot(30_671_626L, 30_671_626L, 100L)
        val current = ProgressReportSnapshot(30_671_630L, 30_671_630L, 104L)

        val selected = ProgressReportPolicy.selectLatest(queued, current)

        assertEquals(30_671_630L, selected.snapshot.trackPositionMs)
        assertTrue(selected.superseded)
    }

    @Test
    fun `newer explicit backward seek remains the authoritative value`() {
        val queued = ProgressReportSnapshot(40_000L, 40_000L, 100L)
        val current = ProgressReportSnapshot(20_000L, 20_000L, 104L)

        assertEquals(current, ProgressReportPolicy.selectLatest(queued, current).snapshot)
    }

    @Test
    fun `genuinely older lower snapshot cannot replace newer local value`() {
        val queued = ProgressReportSnapshot(20_000L, 20_000L, 100L)
        val current = ProgressReportSnapshot(40_000L, 40_000L, 200L)

        assertEquals(current, ProgressReportPolicy.selectLatest(queued, current).snapshot)
    }
}
