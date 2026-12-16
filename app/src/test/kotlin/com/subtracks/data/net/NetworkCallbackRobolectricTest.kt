@file:Suppress("DEPRECATION")

package com.subtracks.data.net

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class NetworkCallbackRobolectricTest {
    private val application: Application = ApplicationProvider.getApplicationContext()
    private val manager = application.getSystemService(ConnectivityManager::class.java)

    @Test
    fun aLostNetworkIsUnavailableEvenWhileActiveNetworkStillReportsIt() =
        runTest(UnconfinedTestDispatcher()) {
            val wifi = activateWifi()
            val seen = mutableListOf<Boolean>()
            backgroundScope.launch { networkAvailable(application).collect { seen += it } }

            callback().onLost(wifi)

            assertEquals(false, seen.last())
        }

    @Test
    fun theModeFollowsTheCapabilitiesTheCallbackReports() =
        runTest(UnconfinedTestDispatcher()) {
            val wifi = activateWifi()
            val seen = mutableListOf<NetworkMode>()
            backgroundScope.launch { networkMode(application).collect { seen += it } }

            callback().onCapabilitiesChanged(wifi, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR))

            assertEquals(NetworkMode.Mobile, seen.last())
        }

    @Test
    fun aBlockedNetworkIsUnavailableUntilUnblocked() =
        runTest(UnconfinedTestDispatcher()) {
            val wifi = activateWifi()
            val seen = mutableListOf<Boolean>()
            backgroundScope.launch { networkAvailable(application).collect { seen += it } }

            callback().onBlockedStatusChanged(wifi, true)
            assertEquals(false, seen.last())

            callback().onBlockedStatusChanged(wifi, false)
            assertEquals(true, seen.last())
        }

    @Test
    fun aMeteredNetworkNeverOpensTheGateWhileMobileDataIsOff() =
        runTest(UnconfinedTestDispatcher()) {
            shadowOf(manager).setActiveNetworkInfo(null)
            val seen = mutableListOf<Boolean>()
            backgroundScope.launch { downloadsAllowed(application, flowOf(false)).collect { seen += it } }
            val cellular = ShadowNetwork.newInstance(2)
            shadowOf(manager).setNetworkCapabilities(cellular, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR))

            shadowOf(manager).networkCallbacks.reversed().forEach {
                it.onAvailable(cellular)
                advanceUntilIdle()
            }

            assertEquals(listOf(false), seen)
        }

    private fun callback() = shadowOf(manager).networkCallbacks.single()

    private fun activateWifi() =
        manager.run {
            shadowOf(this).setActiveNetworkInfo(
                ShadowNetworkInfo.newInstance(
                    NetworkInfo.DetailedState.CONNECTED,
                    ConnectivityManager.TYPE_WIFI,
                    0,
                    true,
                    NetworkInfo.State.CONNECTED,
                ),
            )
            val network = activeNetwork!!
            shadowOf(this).setNetworkCapabilities(
                network,
                capabilities(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            )
            network
        }

    private fun capabilities(
        transport: Int,
        vararg extra: Int,
    ) = ShadowNetworkCapabilities.newInstance().also { capabilities ->
        shadowOf(capabilities).addTransportType(transport)
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        extra.forEach { shadowOf(capabilities).addCapability(it) }
    }
}
