package com.aymankhattab.nateq

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.util.NetworkMetering
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * حوارس الفشل المغلق في [NetworkMetering.isMetered]:
 * لا يُنزَّل تحديث على بيانات الهاتف إلا بعد تأكيد
 * [NetworkCapabilities.NET_CAPABILITY_NOT_METERED].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class NetworkMeteringTest {

    private lateinit var context: Context
    private lateinit var cm: ConnectivityManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cm = context.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as ConnectivityManager
        shadowOf(cm).clearAllNetworks()
        shadowOf(cm).setActiveNetworkInfo(null)
        shadowOf(cm).setDefaultNetworkActive(false)
    }

    /** شبكة Wi-Fi بقدرات [caps]، أو بلا قدرات إن كانت null. */
    @Suppress("DEPRECATION")
    private fun setActiveWifi(caps: NetworkCapabilities?) {
        val info = ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI,
            0,
            true,
            android.net.NetworkInfo.State.CONNECTED
        )
        val network = ShadowNetwork.newInstance(1)
        shadowOf(cm).setActiveNetworkInfo(info)
        shadowOf(cm).setDefaultNetworkActive(true)
        shadowOf(cm).addNetwork(network, info)
        if (caps != null) shadowOf(cm).setNetworkCapabilities(network, caps)
    }

    private fun capsWith(vararg caps: Int): NetworkCapabilities {
        val nc = NetworkCapabilities()
        for (c in caps) shadowOf(nc).addCapability(c)
        return nc
    }

    @Test
    fun noActiveNetwork_isMetered() {
        assertTrue(NetworkMetering.isMetered(context))
    }

    @Test
    fun activeNetworkWithoutCapabilities_isMetered() {
        setActiveWifi(null)
        assertTrue(NetworkMetering.isMetered(context))
    }

    @Test
    fun networkWithoutNotMeteredCapability_isMetered() {
        setActiveWifi(
            capsWith(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        )
        assertTrue(NetworkMetering.isMetered(context))
    }

    @Test
    fun notMeteredCapability_returnsFalse() {
        setActiveWifi(
            capsWith(
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_NOT_METERED
            )
        )
        assertFalse(NetworkMetering.isMetered(context))
    }
}
