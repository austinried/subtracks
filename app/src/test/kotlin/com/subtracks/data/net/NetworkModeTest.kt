package com.subtracks.data.net

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkModeTest {
    @Test
    fun meteredIsMobileAndUnmeteredIsWifi() {
        assertEquals(NetworkMode.Mobile, networkModeFor(true, NetworkMode.Wifi))
        assertEquals(NetworkMode.Wifi, networkModeFor(false, NetworkMode.Mobile))
    }

    @Test
    fun noActiveNetworkKeepsTheLastMode() {
        assertEquals(NetworkMode.Wifi, networkModeFor(null, NetworkMode.Wifi))
        assertEquals(NetworkMode.Mobile, networkModeFor(null, NetworkMode.Mobile))
    }

    @Test
    fun downloadsWaitWhileNoNetworkIsAvailable() {
        assertFalse(allowed(NetworkMode.Wifi, available = false, allowMetered = true))
        assertTrue(allowed(NetworkMode.Wifi, available = true, allowMetered = false))
        assertFalse(allowed(NetworkMode.Mobile, available = true, allowMetered = false))
        assertTrue(allowed(NetworkMode.Mobile, available = true, allowMetered = true))
    }

    private fun allowed(
        mode: NetworkMode,
        available: Boolean,
        allowMetered: Boolean,
    ): Boolean = runBlocking { downloadsAllowed(flowOf(NetworkState(mode, available)), flowOf(allowMetered)).first() }
}
