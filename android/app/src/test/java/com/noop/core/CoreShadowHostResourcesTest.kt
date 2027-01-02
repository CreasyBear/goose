package com.noop.core

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import com.noop.domain.GooseSessionClocks
import com.noop.domain.ReadContext
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Behavioral verification of [CoreShadowHost] resource unpacking:
 * - Parse the packaged protocol and food assets here. The installed Android test checks complete unpack and JNI startup.
 * - Omitting one required fixture aborts initialisation before marking `.installed` or opening a partially seeded store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoreShadowHostResourcesTest {

    @get:Rule val temp = TemporaryFolder()

    private fun invokeInstallResources(context: Context): Boolean {
        val reading = ReadContext(Instant.parse("2026-11-14T09:00:00Z"), ZoneId.of("UTC"), isSample = false)
        val method = CoreShadowHost::class.java.getDeclaredMethod(
            "installResources",
            Context::class.java,
            CoreShadowHost.OpenConfig::class.java,
            ReadContext::class.java,
        ).apply { isAccessible = true }
        return method.invoke(CoreShadowHost, context, CoreShadowHost.OpenConfig.LIVE, reading) as Boolean
    }

    @Test
    fun everyResourceTheCoreHostUnpacksIsPackagedAsAnAsset() {
        val base = RuntimeEnvironment.getApplication()
        val fixedClock = GooseSessionClocks.fixed(Instant.parse("2026-11-14T09:00:00Z"), ZoneId.of("UTC"))

        GooseSessionClocks.withScoped(fixedClock) {
            // A complete install calls SwiftCore directly, which requires the Android JNI host.
            val required = setOf("whoop_protocol.json", "food-bls.json", "food-bls.tsv", "food-usda.json", "food-usda.tsv")
            assertTrue(CoreShadowHost.RESOURCES.containsAll(required))
            for (name in CoreShadowHost.RESOURCES) {
                base.assets.open(name).use { assertTrue("Expected nonempty asset $name", it.read() != -1) }
            }
            fun jsonAsset(name: String) = base.assets.open(name).bufferedReader().use { JSONObject(it.readText()) }

            val protocolJson = jsonAsset("whoop_protocol.json")
            assertEquals(1, protocolJson.getInt("version"))
            assertEquals(
                "COMMAND_RESPONSE",
                protocolJson.getJSONObject("enums").getJSONObject("PacketType").getString("36"),
            )

            val blsMeta = jsonAsset("food-bls.json")
            assertEquals(1, blsMeta.getInt("tableFormat"))
            assertEquals("bls", blsMeta.getString("source"))
            assertTrue(blsMeta.getInt("rows") > 0)

            val usdaMeta = jsonAsset("food-usda.json")
            assertEquals(1, usdaMeta.getInt("tableFormat"))
            assertEquals("usda", usdaMeta.getString("source"))
            assertTrue(usdaMeta.getInt("rows") > 0)

            for (tsvName in listOf("food-bls.tsv", "food-usda.tsv")) {
                val header = base.assets.open(tsvName).bufferedReader().use { reader ->
                    val first = reader.readLine().orEmpty()
                    val second = reader.readLine().orEmpty()
                    assertTrue("$tsvName must include at least one data row", second.contains('\t'))
                    first
                }
                assertTrue("$tsvName must carry expected TSV columns", header.startsWith("id\tsource\tname\t"))
            }

            // Negative control: omit the last required fixture ("food-usda.json") from an isolated asset bundle.
            //    Initialisation fails closed (`false`), writes no `.installed` stamp, and never opens a store.
            val omittedName = "food-usda.json"
            val incompletePack = temp.newFile("incomplete-assets.ap_")
            ZipOutputStream(FileOutputStream(incompletePack)).use { zip ->
                for (name in CoreShadowHost.RESOURCES) {
                    if (name == omittedName) continue
                    zip.putNextEntry(ZipEntry("assets/$name"))
                    base.assets.open(name).use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            val isolatedAssets = AssetManager::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                .invoke(isolatedAssets, incompletePack.absolutePath)

            val negativeFilesDir = temp.newFolder("core-host-incomplete")
            val incompleteContext = object : ContextWrapper(base) {
                override fun getFilesDir(): File = negativeFilesDir
                override fun getAssets(): AssetManager = isolatedAssets
            }

            val started = invokeInstallResources(incompleteContext)
            assertFalse("Host initialisation must fail when a required resource is missing", started)
            for (name in CoreShadowHost.RESOURCES.takeWhile { it != omittedName }) {
                assertArrayEquals(
                    name, base.assets.open(name).use { it.readBytes() },
                    File(negativeFilesDir, "core-resources/$name").readBytes(),
                )
            }
            assertFalse(File(negativeFilesDir, "core-resources/$omittedName").exists())
            assertFalse(
                "Missing resource must never mark core-resources as installed",
                File(negativeFilesDir, "core-resources/.installed").exists(),
            )
            assertFalse(
                "Missing resource must never create core-home or open a partially seeded store",
                File(negativeFilesDir, "core-home").exists() || File(negativeFilesDir, "core/noop-core.sqlite").exists(),
            )
        }
    }
}
