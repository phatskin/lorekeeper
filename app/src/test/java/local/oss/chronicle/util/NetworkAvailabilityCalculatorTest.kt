package local.oss.chronicle.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkAvailabilityCalculatorTest {
    @Test
    fun `disconnected then same wifi restored becomes connected`() {
        val wifi = network("wifi", internet = true, validated = true, isWifi = true, metered = false)

        assertEquals(
            NetworkState.Disconnected,
            NetworkAvailabilityCalculator.assess("wifi", emptyList()).state,
        )
        assertTrue(
            NetworkAvailabilityCalculator.assess("wifi", listOf(wifi)).state is NetworkState.Connected,
        )
    }

    @Test
    fun `stale onLost cannot disconnect while another usable network remains`() {
        val wifi = network("wifi", internet = true, validated = true, isWifi = true, metered = false)
        val cellular = network("cell", internet = true, validated = true, isCellular = true)

        val assessment =
            NetworkAvailabilityCalculator.assess(
                activeNetworkKey = "wifi",
                networks = listOf(wifi, cellular),
                excludedNetworkKey = "cell",
            )

        assertTrue(assessment.state is NetworkState.Connected)
        assertTrue((assessment.state as NetworkState.Connected).isWifi)
    }

    @Test
    fun `wifi to cellular handoff remains connected`() {
        val cellular = network("cell", internet = true, validated = true, isCellular = true)

        val state = NetworkAvailabilityCalculator.assess("cell", listOf(cellular)).state

        assertEquals(NetworkState.Connected(isCellular = true), state)
    }

    @Test
    fun `cellular to wifi handoff remains connected`() {
        val wifi = network("wifi", internet = true, validated = true, isWifi = true, metered = false)

        val state = NetworkAvailabilityCalculator.assess("wifi", listOf(wifi)).state

        assertEquals(NetworkState.Connected(isWifi = true, isMetered = false), state)
    }

    @Test
    fun `initial registration while already online publishes connected assessment`() {
        val ethernet = network("ethernet", internet = true, validated = true)

        val state = NetworkAvailabilityCalculator.assess("ethernet", listOf(ethernet)).state

        assertTrue(state is NetworkState.Connected)
        assertFalse((state as NetworkState.Connected).isWifi)
        assertFalse(state.isCellular)
    }

    @Test
    fun `capability change from unavailable to usable publishes recovery state`() {
        val unavailable = network("wifi", internet = false, validated = false, isWifi = true)
        val usable = unavailable.copy(hasInternetCapability = true, isValidated = true)

        assertEquals(
            NetworkState.Disconnected,
            NetworkAvailabilityCalculator.assess("wifi", listOf(unavailable)).state,
        )
        assertTrue(
            NetworkAvailabilityCalculator.assess("wifi", listOf(unavailable), callbackNetwork = usable)
                .state is NetworkState.Connected,
        )
    }

    @Test
    fun `validated network is usable even when internet capability is absent`() {
        val validated = network("vpn", internet = false, validated = true, isVpn = true)

        val assessment = NetworkAvailabilityCalculator.assess("vpn", listOf(validated))

        assertTrue(assessment.state is NetworkState.Connected)
        assertEquals("VPN", assessment.transport)
    }

    @Test
    fun `equivalent callbacks calculate the same state`() {
        val wifi = network("wifi", internet = true, validated = true, isWifi = true, metered = false)

        val first = NetworkAvailabilityCalculator.assess("wifi", listOf(wifi)).state
        val second = NetworkAvailabilityCalculator.assess("wifi", listOf(wifi)).state

        assertEquals(first, second)
    }

    @Test
    fun `callback network can recover when allNetworks snapshot is temporarily stale`() {
        val wifi = network("wifi", internet = true, validated = true, isWifi = true, metered = false)

        val assessment = NetworkAvailabilityCalculator.assess("wifi", emptyList(), callbackNetwork = wifi)

        assertTrue(assessment.state is NetworkState.Connected)
        assertEquals(1, assessment.usableNetworkCount)
    }

    @Test
    fun `validated wifi wins over stale unvalidated active cellular snapshot`() {
        val cellular = network("cell", internet = true, validated = false, isCellular = true)
        val wifi = network("wifi", internet = true, validated = true, isWifi = true, metered = false)

        val assessment = NetworkAvailabilityCalculator.assess("cell", listOf(cellular, wifi))

        assertTrue(assessment.state is NetworkState.Connected)
        assertEquals("WIFI", assessment.transport)
        assertFalse((assessment.state as NetworkState.Connected).isMetered)
    }

    @Test
    fun `no internet or validated capability is disconnected`() {
        val captive = network("wifi", internet = false, validated = false, isWifi = true)

        val assessment = NetworkAvailabilityCalculator.assess("wifi", listOf(captive))

        assertEquals(NetworkState.Disconnected, assessment.state)
    }

    private fun network(
        key: String,
        internet: Boolean,
        validated: Boolean,
        isWifi: Boolean = false,
        isCellular: Boolean = false,
        isVpn: Boolean = false,
        metered: Boolean = true,
    ) = ObservedNetwork(
        key = key,
        hasInternetCapability = internet,
        isValidated = validated,
        isWifi = isWifi,
        isCellular = isCellular,
        isVpn = isVpn,
        isMetered = metered,
    )
}
