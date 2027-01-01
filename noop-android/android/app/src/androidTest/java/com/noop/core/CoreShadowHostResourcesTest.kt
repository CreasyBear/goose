package com.noop.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Complete resource installation crosses the JNI boundary. Run with -e isolatedStore true. */
@RunWith(AndroidJUnit4::class)
class CoreShadowHostResourcesTest {
    @Test
    fun installedCoreStartsWithThePackagedResources() {
        val runner = InstrumentationRegistry.getInstrumentation() as IsolatedStoreRunner
        val context = checkNotNull(runner.fixture) { "Requires -e isolatedStore true" }
        assertTrue("The APK must include the Swift core", CoreRuntime.available)
        assertTrue(CoreShadowHost.openStore(context, "core-dao"))
        assertTrue(CoreShadowHost.running)

        val dir = File(context.filesDir, "core-resources")
        val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
        assertEquals(stamp, File(dir, ".installed").readText())
        for (name in CoreShadowHost.RESOURCES) {
            val unpacked = File(dir, name)
            assertTrue("Expected unpacked resource $name", unpacked.isFile && unpacked.length() > 0L)
            assertArrayEquals(name, context.assets.open(name).use { it.readBytes() }, unpacked.readBytes())
        }
    }
}
