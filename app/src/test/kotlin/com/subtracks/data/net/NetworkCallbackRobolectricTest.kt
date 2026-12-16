@file:Suppress("DEPRECATION")

package com.subtracks.data.net

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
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
