package com.aymankhattab.nateq.core.audio.accessibility

import android.app.Application
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class XiaomiHyperOsGuidanceTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun openScheduleExactAlarm_launchesAlarmOrDetailsIntent() {
        val launched = XiaomiHyperOsGuidance.openScheduleExactAlarm(app)
        assertTrue(launched)
        val nextIntent = shadowOf(app).nextStartedActivity
        assertNotNull(nextIntent)
        assertTrue(
            nextIntent.action ==
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM ||
                nextIntent.action ==
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS
        )
    }

    @Test
    fun openNotificationListener_launchesNotificationListenerIntent() {
        val launched = XiaomiHyperOsGuidance.openNotificationListener(app)
        assertTrue(launched)
        val nextIntent = shadowOf(app).nextStartedActivity
        assertNotNull(nextIntent)
        assertTrue(
            nextIntent.action ==
                Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
        )
    }

    @Test
    fun openBatteryOptimization_launchesBatteryIntent() {
        val launched = XiaomiHyperOsGuidance.openBatteryOptimization(app)
        assertTrue(launched)
        val nextIntent = shadowOf(app).nextStartedActivity
        assertNotNull(nextIntent)
        assertTrue(
            nextIntent.action ==
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ||
                nextIntent.action ==
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS ||
                nextIntent.action ==
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS
        )
    }

    @Test
    fun openAppDetails_launchesApplicationDetailsIntent() {
        val launched = XiaomiHyperOsGuidance.openAppDetails(app)
        assertTrue(launched)
        val nextIntent = shadowOf(app).nextStartedActivity
        assertNotNull(nextIntent)
        assertTrue(
            nextIntent.action ==
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS
        )
    }
}
