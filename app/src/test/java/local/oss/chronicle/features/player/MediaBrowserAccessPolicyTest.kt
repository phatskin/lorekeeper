package local.oss.chronicle.features.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaBrowserAccessPolicyTest {
    @Test
    fun `phone browser remains allowed when Android Auto is disabled`() {
        val ownClient =
            MediaBrowserAccessPolicy.isOwnPhoneClient(
                clientPackageName = "local.oss.chronicle",
                clientUid = 10_001,
                ownPackageName = "local.oss.chronicle",
                ownUid = 10_001,
            )

        assertTrue(ownClient)
        assertTrue(
            MediaBrowserAccessPolicy.allowsBrowserAccess(
                isOwnPhoneClient = ownClient,
                isClientLegal = true,
                allowAuto = false,
            ),
        )
    }

    @Test
    fun `external browser is denied when Android Auto is disabled`() {
        assertFalse(
            MediaBrowserAccessPolicy.allowsBrowserAccess(
                isOwnPhoneClient = false,
                isClientLegal = true,
                allowAuto = false,
            ),
        )
    }

    @Test
    fun `illegal caller remains denied even when Android Auto is enabled`() {
        assertFalse(
            MediaBrowserAccessPolicy.allowsBrowserAccess(
                isOwnPhoneClient = false,
                isClientLegal = false,
                allowAuto = true,
            ),
        )
    }

    @Test
    fun `matching package with a different uid is not the phone browser`() {
        assertFalse(
            MediaBrowserAccessPolicy.isOwnPhoneClient(
                clientPackageName = "local.oss.chronicle",
                clientUid = 10_002,
                ownPackageName = "local.oss.chronicle",
                ownUid = 10_001,
            ),
        )
    }
}
