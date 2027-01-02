package com.noop.biohack

import com.noop.core.CorePk
import com.noop.biohack.pk.ClinicalCatalog
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D33 F3: the clinical catalog `:app` ships is `Tools/compounds.json`, byte for byte, and it decodes to the 20 specs both
 * through Swift over the pure bridge and through `:app`'s own `BiohackJsonCodec` compound codec
 * (the schema the file is written in). The APK half is `:app:verifyDemoDebugApkCompoundCatalog`, which opens the built
 * demo debug APK and compares the packaged entry with the same file.
 */
class BundledCompoundCatalogTest {
    private val source = File("../../Tools/compounds.json").readText(Charsets.UTF_8)

    private fun appClasspathCatalog(): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(ClinicalCatalog.RESOURCE_PATH)) {
            "no ${ClinicalCatalog.RESOURCE_PATH} on :app's classpath"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun appClasspathCarriesTheToolsCatalogByteForByte() {
        assertEquals(source, appClasspathCatalog())
    }

    @Test
    fun bundledCatalogDecodesToTheTwentySpecsThroughBothCodecs() {
        val loaded = CorePk.loadCatalog(null)
        assertEquals(20, loaded.size)
        assertEquals(20, loaded.map { it.id }.toSet().size)
        assertEquals(ClinicalCatalog.ALL, loaded)

        val root = JSONObject(appClasspathCatalog())
        assertEquals(ClinicalCatalog.CATALOG_FORMAT, root.getInt("catalogFormat"))
        val entries = root.getJSONArray("compounds")
        assertEquals(20, entries.length())
        val viaAppCodec = List(entries.length()) { BiohackJsonCodec.decodeCustomCompound(entries.getJSONObject(it).toString()) }
        assertEquals(loaded, viaAppCodec)
        for (spec in loaded) {
            assertTrue(spec.id, spec.name.isNotBlank() && spec.defaultDose.amount > 0.0)
        }
        assertEquals(ClinicalCatalog.CAFFEINE, loaded.first())
        assertEquals(ClinicalCatalog.OMEGA_3, loaded.last())
    }
}
