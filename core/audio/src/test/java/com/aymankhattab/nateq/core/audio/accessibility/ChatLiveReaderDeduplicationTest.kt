package com.aymankhattab.nateq.core.audio.accessibility

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatLiveReaderDeduplicationTest {

    private lateinit var context: Context
    private lateinit var reader: ChatLiveReader
    private lateinit var snapshot: AccessSnapshot

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        reader = ChatLiveReader.getInstance()
        reader.clearHistory()

        val store = A11yStateStore.getInstance(context)!!
        store.setConnected(true)
        store.setPaused(false)

        // البند 12: القارئ لا يقرأ الإعدادات — اللقطة هي مصدر الحقيقة.
        snapshot = AccessSnapshot(
            allowedPackages = null,
            allowAllApps = true,
            enabledFeatures = setOf(
                FeatureFlags.FEATURE_CHAT_LIVE_READING
            ),
            protectedApps = emptyList(),
            readMoreAllowedPackages = emptySet(),
            autoSaveUnlabeledDescriptions = false,
            announcementSpeechRate = 1.0f,
            announcementPitch = 1.0f,
            announcementVolume = 1.0f,
            callKeysSwapped = false,
            loadedAtMs = 0L
        )
        AccessSnapshotStore.installForTest(snapshot)
    }

    @After
    fun tearDown() {
        AccessSnapshotStore.clear()
    }

    @Test
    fun sameMessageWithinValidityWindow_isDeduplicated() {
        val ok1 = reader.processIncomingMessage(
            context = context,
            snapshot = snapshot,
            sender = "أحمد",
            messageBody = "السلام عليكم",
            packageName = "com.whatsapp",
            conversationId = "chat_1"
        )
        assertTrue("أول رسالة يجب قبولها", ok1)

        val ok2 = reader.processIncomingMessage(
            context = context,
            snapshot = snapshot,
            sender = "أحمد",
            messageBody = "السلام عليكم",
            packageName = "com.whatsapp",
            conversationId = "chat_1"
        )
        assertFalse("الرسالة المكررة يجب رفضها", ok2)
    }

    @Test
    fun messageFromDifferentConversation_isNotDeduplicated() {
        val ok1 = reader.processIncomingMessage(
            context = context,
            snapshot = snapshot,
            sender = "أحمد",
            messageBody = "مرحبا",
            packageName = "com.whatsapp",
            conversationId = "chat_1"
        )
        assertTrue(ok1)

        val ok2 = reader.processIncomingMessage(
            context = context,
            snapshot = snapshot,
            sender = "أحمد",
            messageBody = "مرحبا",
            packageName = "com.whatsapp",
            conversationId = "chat_2"
        )
        assertTrue("محادثة مختلفة يجب قبولها", ok2)
    }

    @Test
    fun packageNameAsSender_isSanitizedToNullAndAccepted() {
        // When sender is mistakenly passed as package name, it is sanitized
        val ok = reader.processIncomingMessage(
            context = context,
            snapshot = snapshot,
            sender = "com.whatsapp",
            messageBody = "رسالة جديدة",
            packageName = "com.whatsapp",
            conversationId = "chat_1"
        )
        assertTrue(ok)
    }

    @Test
    fun bidiCharactersAreCleanedAndDeduplicatedAgainstPlain() {
        val ok1 = reader.processIncomingMessage(
            context = context,
            snapshot = snapshot,
            sender = "علي",
            messageBody = "نص عادي",
            packageName = "com.whatsapp",
            conversationId = "chat_1"
        )
        assertTrue(ok1)

        val ok2 = reader.processIncomingMessage(
            context = context,
            snapshot = snapshot,
            sender = "علي",
            messageBody = "\u200Eنص عادي\u200F",
            packageName = "com.whatsapp",
            conversationId = "chat_1"
        )
        assertFalse(
            "الرسالة التي تحتوي رموز اتجاه يجب كشف تكرارها",
            ok2
        )
    }
}
