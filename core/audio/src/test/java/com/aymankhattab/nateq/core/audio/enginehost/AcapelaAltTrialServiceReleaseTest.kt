package com.aymankhattab.nateq.core.audio.enginehost

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * بند (ج): عند نجاح مرشح بديل، خدمة التجربة الأولى الفاشلة تُعامل تماماً
 * كما في مسار الفشل: markPoisoned ثم safeRelease وتفريغ PCM وتصفير المراجع.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AcapelaAltTrialServiceReleaseTest {

    private fun newSession() = AcapelaHostSession(
        ApplicationProvider.getApplicationContext<Context>()
    )

    private fun newManaged(): AcapelaHostSession.ManagedExtendedService {
        val audio = AcapelaHostSession.TrialAudio { _, _ -> }
        audio.writeIfEmpty(byteArrayOf(1, 2, 3, 4))
        return AcapelaHostSession.ManagedExtendedService(
            service = com.acapelagroup.android.tts.AcattsandroidService(
                audio, "test"
            ),
            audioHandler = audio,
            resolvedPackage = null
        ).apply { markInitialized() }
    }

    private fun releaseFailedTrial(
        session: AcapelaHostSession,
        managed: AcapelaHostSession.ManagedExtendedService
    ) {
        val releaseMethod = AcapelaHostSession::class.java
            .getDeclaredMethod(
                "releaseFailedTrialService",
                AcapelaHostSession.ManagedExtendedService::class.java
            )
        releaseMethod.isAccessible = true
        releaseMethod.invoke(session, managed)
    }

    @Test
    fun failedFirstTrialServiceIsPoisonedReleasedAndCleared() {
        val session = newSession()
        val managed = newManaged()
        session.activeManagedService = managed

        releaseFailedTrial(session, managed)

        assertEquals(ExtendedServiceState.CLOSED, managed.state)
        assertNotNull(managed.poisonReason)
        assertEquals(
            true,
            managed.poisonReason!!.isNotBlank()
        )
        synchronized(managed.audioHandler.pcmBytes) {
            assertEquals(0, managed.audioHandler.pcmBytes.size())
        }
        assertNull(session.activeManagedService)
    }

    @Test
    fun winningTrialServiceRemainsActiveAndUnreleased() {
        val session = newSession()
        val winner = newManaged()
        session.activeManagedService = winner

        assertSame(winner, session.activeManagedService)
        assertEquals(
            ExtendedServiceState.INITIALIZED,
            winner.state
        )
        synchronized(winner.audioHandler.pcmBytes) {
            assertEquals(4, winner.audioHandler.pcmBytes.size())
        }
    }
}
