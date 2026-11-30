package com.aymankhattab.nateq.core.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** حارس ترميز التطبيقات المحمية بعد الهجرة إلى NateqJson. */
class ProtectedAppCodecTest {

    @Test
    fun encodeDecodeProtectedApps_preservesPackageLabelAndMode() {
        val apps = listOf(
            ProtectedApp(
                packageName = "com.bank",
                label = "بنك مصر",
                mode = ProtectedApp.MODE_FULL_DISABLE
            ),
            ProtectedApp(
                packageName = "com.chat",
                label = "واتساب",
                mode = ProtectedApp.MODE_PARTIAL_SUSPEND
            )
        )

        val encoded = encodeProtectedApps(apps)
        assertEquals(
            "[{\"packageName\":\"com.bank\",\"label\":\"بنك مصر\"," +
                "\"mode\":\"full_disable\"}," +
                "{\"packageName\":\"com.chat\",\"label\":\"واتساب\"," +
                "\"mode\":\"partial_suspend\"}]",
            encoded
        )
        assertEquals(apps, decodeProtectedApps(encoded))
    }

    @Test
    fun decodeProtectedApps_missingLabelAndMode_usesDefaults() {
        val raw = "[{\"packageName\":\"com.bank\"}]"
        assertEquals(
            listOf(
                ProtectedApp(
                    packageName = "com.bank",
                    label = "com.bank",
                    mode = ProtectedApp.MODE_FULL_DISABLE
                )
            ),
            decodeProtectedApps(raw)
        )
    }

    @Test
    fun decodeProtectedApps_corruptOrNonObjectText_returnsEmptyList() {
        assertEquals(
            emptyList<ProtectedApp>(),
            decodeProtectedApps("not json")
        )
        assertEquals(
            emptyList<ProtectedApp>(),
            decodeProtectedApps("[{\"packageName\":42}]")
        )
        assertEquals(
            emptyList<ProtectedApp>(),
            decodeProtectedApps("[null]")
        )
    }
}
