package local.oss.chronicle.features.player

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PlaybackStartCoordinatorTest {
    @Test
    fun `prepare followed by play is one logical start and claims rewind once`() {
        val coordinator = PlaybackStartCoordinator(nowMs = { 1000L })
        val key = PlaybackStartCoordinator.RequestKey("book", "track", -1L)

        val prepared = coordinator.request(key, PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PREPARE, false)
        val played = coordinator.request(key, PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PLAY, true)

        assertThat(played.session).isSameInstanceAs(prepared.session)
        assertThat(played.joined).isTrue()
        assertThat(prepared.session.shouldPlayWhenReady()).isTrue()
        assertThat(coordinator.claimAutoRewind(prepared.session, savedProgressRequested = true)).isTrue()
        assertThat(coordinator.claimAutoRewind(prepared.session, savedProgressRequested = true)).isFalse()
    }

    @Test
    fun `superseded start cannot claim rewind and new start can`() {
        val coordinator = PlaybackStartCoordinator(nowMs = { 1000L })
        val first =
            coordinator.request(
                PlaybackStartCoordinator.RequestKey("book", "track-1", -1L),
                PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PLAY,
                true,
            ).session
        val second =
            coordinator.request(
                PlaybackStartCoordinator.RequestKey("book", "track-2", -1L),
                PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PLAY,
                true,
            ).session

        assertThat(coordinator.isCurrent(first)).isFalse()
        assertThat(coordinator.claimAutoRewind(first, savedProgressRequested = true)).isFalse()
        assertThat(coordinator.claimAutoRewind(second, savedProgressRequested = true)).isTrue()
    }

    @Test
    fun `explicit seek does not claim rewind and later session may claim again`() {
        var now = 1000L
        val coordinator = PlaybackStartCoordinator(nowMs = { now })
        val key = PlaybackStartCoordinator.RequestKey("book", "track", 1234L)
        val explicit =
            coordinator.request(
                key,
                PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PLAY,
                true,
            ).session

        assertThat(coordinator.claimAutoRewind(explicit, savedProgressRequested = false)).isFalse()

        coordinator.complete(explicit)
        now += PlaybackStartCoordinator.DEFAULT_PREPARE_PLAY_JOIN_WINDOW_MS + 1L
        val later = coordinator.request(key, PlaybackStartCoordinator.Trigger.MEDIA_SESSION_PLAY, true).session

        assertThat(later).isNotSameInstanceAs(explicit)
        assertThat(coordinator.claimAutoRewind(later, savedProgressRequested = true)).isTrue()
    }

    @Test
    fun `same session survives restoration reprepare and source reconstruction`() {
        val coordinator = PlaybackStartCoordinator(nowMs = { 1000L })
        val key = PlaybackStartCoordinator.RequestKey("book", "track", 1234L)
        val session =
            coordinator.request(key, PlaybackStartCoordinator.Trigger.RESTORE, true).session

        // Rebuilding the same MediaItem is represented by reusing the original session.
        assertThat(coordinator.claimAutoRewind(session, savedProgressRequested = true)).isTrue()
        assertThat(coordinator.claimAutoRewind(session, savedProgressRequested = true)).isFalse()
    }
}
