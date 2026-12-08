package com.aymankhattab.nateq.core.audio.providers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aymankhattab.nateq.core.audio.enginehost.AcapelaHostSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class AcapelaLibraryLoadOrderTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AcapelaModuleProvider.resetLoadedLibrariesForTesting(context)
        AcapelaModuleStorage.uninstallLocalModule(context)
        AcapelaHostSession.installLibraryLoaderForTests(null)
    }

    @After
    fun tearDown() {
        AcapelaHostSession.installLibraryLoaderForTests(null)
        AcapelaModuleProvider.resetLoadedLibrariesForTesting(context)
        AcapelaModuleStorage.uninstallLocalModule(context)
        File(
            context.cacheDir,
            AcapelaVoiceDiagnostics.ACAPELA_FULL_DIAGNOSTIC_FILE
        ).delete()
    }

    @Test
    fun ensureSupportLibsLoaded_loadsCxxOnly_neverAlclog_andKeepsFileOnDisk() {
        val abi = AcapelaModuleStorage.processAbi()
        val libDir = AcapelaModuleStorage.nativeLibDir(context, abi).apply {
            mkdirs()
        }
        val cxx = File(libDir, AcapelaModuleStorage.LIB_CXX).apply {
            writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        }
        val alclog = File(libDir, AcapelaModuleStorage.LIB_LOG).apply {
            writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        }
        File(libDir, AcapelaModuleStorage.LIB_EXTENDED).apply {
            writeBytes(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
        }

        val loadedPaths = mutableListOf<String>()
        AcapelaModuleProvider.ensureSupportLibsLoaded(context) { path ->
            loadedPaths.add(path)
        }

        assertEquals(listOf(cxx.absolutePath), loadedPaths)
        assertFalse(
            "ممنوع تحميل libalclog.so نهائياً",
            loadedPaths.any { it.contains("alclog") }
        )
        assertTrue(
            "يجب بقاء libalclog.so في الوحدة دون حذف",
            alclog.isFile
        )
        assertEquals(
            listOf(AcapelaModuleStorage.LIB_CXX),
            AcapelaModuleProvider.loadedLibrariesInOrder(context)
        )
    }

    @Test
    fun loadedLibrariesOrder_recordsAllowedLibsOnly_andShowsInDiagnostics() {
        AcapelaModuleProvider.recordLoadedLibrary(
            AcapelaModuleStorage.LIB_CXX,
            context
        )
        AcapelaModuleProvider.recordLoadedLibrary(
            AcapelaModuleStorage.LIB_LOG,
            context
        )
        AcapelaModuleProvider.recordLoadedLibrary(
            AcapelaModuleStorage.LIB_EXTENDED,
            context
        )
        AcapelaModuleProvider.recordLoadedLibrary(
            AcapelaModuleStorage.LIB_CLASSIC,
            context
        )

        val expectedOrder = listOf(
            AcapelaModuleStorage.LIB_CXX,
            AcapelaModuleStorage.LIB_EXTENDED,
            AcapelaModuleStorage.LIB_CLASSIC
        )
        assertEquals(
            expectedOrder,
            AcapelaModuleProvider.loadedLibrariesInOrder(context)
        )

        val expectedLine =
            "المكتبات المحمّلة فعلاً بالترتيب: " +
                "libc++_shared.so -> libttsacattsandroidextended.so -> " +
                "libacattsandroid.so"
        assertEquals(
            expectedLine,
            AcapelaModuleProvider.formatLoadedLibrariesLine(context)
        )

        AcapelaHostSession.installLibraryLoaderForTests { }
        val section = AcapelaVoiceDiagnostics.nativeLibrariesSection(context)
        assertTrue(section.contains(expectedLine))

        val fullReport = AcapelaVoiceDiagnostics.buildAcapelaFullReport(context)
        assertTrue(fullReport.contains(expectedLine))
    }
}
