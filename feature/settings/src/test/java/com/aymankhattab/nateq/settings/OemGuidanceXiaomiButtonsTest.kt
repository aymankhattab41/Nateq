package com.aymankhattab.nateq.settings

import android.app.Application
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.feature.settings.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OemGuidanceXiaomiButtonsTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.setTheme(
            com.google.android.material.R.style
                .Theme_MaterialComponents_DayNight
        )
    }

    @Test
    fun oemVendor_detectsXiaomiVariants() {
        assertEquals(OemVendor.XIAOMI, OemVendor.detect("Xiaomi"))
        assertEquals(OemVendor.XIAOMI, OemVendor.detect("Redmi"))
        assertEquals(OemVendor.XIAOMI, OemVendor.detect("POCO"))
        assertEquals(OemVendor.XIAOMI, OemVendor.detect("blackshark"))
    }

    @Test
    fun fragmentLayout_containsXiaomiGuidanceButtonsWithDescriptions() {
        val inflater = LayoutInflater.from(app)
        val view = inflater.inflate(R.layout.fragment_voice_selection, null)

        val btnAlarm = view.findViewById<Button>(R.id.btn_xiaomi_exact_alarm)
        val btnNotif =
            view.findViewById<Button>(R.id.btn_xiaomi_notification_access)
        val btnBattery =
            view.findViewById<Button>(R.id.btn_xiaomi_battery_optimization)

        assertNotNull(btnAlarm)
        assertNotNull(btnNotif)
        assertNotNull(btnBattery)

        assertTrue(btnAlarm.text.toString().isNotBlank())
        assertTrue(btnNotif.text.toString().isNotBlank())
        assertTrue(btnBattery.text.toString().isNotBlank())

        assertTrue(btnAlarm.contentDescription.toString().isNotBlank())
        assertTrue(btnNotif.contentDescription.toString().isNotBlank())
        assertTrue(btnBattery.contentDescription.toString().isNotBlank())
    }
}
