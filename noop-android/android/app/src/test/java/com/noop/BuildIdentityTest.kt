package com.noop

import android.app.Application
import com.noop.ble.ledger.LinkLedgerExport
import com.noop.data.HrTimedRow
import com.noop.data.RrTimedRow
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionRows
import com.noop.testcentre.AndroidDiagnostics
import com.noop.testcentre.TestBundleAssembler
import com.noop.testcentre.TestDomain
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The build stamp (#47): what the strap log, diagnostics summary, and export archives say about which build they came from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BuildIdentityTest {

    @Test
    fun stampedBuildShowsVersionAndStamp() {
        assertEquals("13.0.0 · 7b8d2d9 2026-11-14", BuildIdentity.uiVersion("13.0.0", "7b8d2d9 2026-11-14"))
    }

    @Test
    fun unstampedBuildShowsTheVersionAlone() {
        assertEquals("13.0.0-debug", BuildIdentity.uiVersion("13.0.0-debug", null))
    }

    @Test
    fun logLineNamesVersionTierCodeStampAndApplicationId() {
        assertEquals(
            "App:     13.0.0 (full) build 1 · 7b8d2d9 2026-11-14 · io.github.dx23876.noop",
            BuildIdentity.logLine("13.0.0", "full", 1, "io.github.dx23876.noop", "7b8d2d9 2026-11-14"),
        )
    }

    @Test
    fun logLineSaysWhenThereIsNoStamp() {
        assertEquals(
            "App:     13.0.0-debug (demo) build 1 · no build stamp · io.github.dx23876.noop.demo",
            BuildIdentity.logLine("13.0.0-debug", "demo", 1, "io.github.dx23876.noop.demo", null),
        )
    }

    private fun exportManifestAppVersion(appVersion: String): String = runBlocking {
        val out = ByteArrayOutputStream()
        val emptyRows = object : AcquisitionRows {
            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> = emptyList()
            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> = emptyList()
        }
        AcquisitionExport.writeZip(
            out = out,
            rows = emptyRows,
            toS = 1_800_000_000L,
            linkLedgerJson = { LinkLedgerExport.toRedactedJson(emptyList()) },
            offloadLedgerJson = null,
            appVersion = appVersion,
            coverage = { emptyList() },
        )
        var manifestJson = ""
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == AcquisitionExport.FILE_MANIFEST) {
                    manifestJson = zis.readBytes().toString(Charsets.UTF_8)
                    break
                }
            }
        }
        JSONObject(manifestJson).getString("app_version")
    }

    @Test
    fun packagedBuildIdentityAppearsInDiagnosticsAndExport() {
        val ctx = RuntimeEnvironment.getApplication()
        // Live packaged identity agrees across BuildIdentity, AndroidDiagnostics, and export manifest.
        assertEquals(BuildIdentity.logLine, AndroidDiagnostics.appIdentityLine)
        val report = TestBundleAssembler.assemble(ctx, TestDomain.CONNECTION, "Synthetic connection")
            .single { it.first == "report.txt" }.second.decodeToString().lines()
        assertEquals(listOf(BuildIdentity.logLine), report.filter { it.startsWith("App:") })
        assertEquals(AndroidDiagnostics.summaryLines(ctx).first(), report[report.indexOf(BuildIdentity.logLine) + 1])
        assertEquals(BuildIdentity.uiVersion, exportManifestAppVersion(BuildIdentity.uiVersion))

        // Supplying a fixed build stamp at the formatting boundary and changing only the build number
        // updates UI version, diagnostics header, and export manifest in lockstep.
        fun projection(buildCode: Int) = Triple(
            BuildIdentity.uiVersion("13.2.0", "7b8d2d9#$buildCode"),
            BuildIdentity.logLine("13.2.0", "full", buildCode, "io.github.dx23876.noop", "7b8d2d9#$buildCode"),
            exportManifestAppVersion(BuildIdentity.uiVersion("13.2.0", "7b8d2d9#$buildCode")),
        )

        val build42 = projection(42)
        assertEquals("13.2.0 · 7b8d2d9#42", build42.first)
        assertTrue(build42.second.contains("13.2.0 (full) build 42 · 7b8d2d9#42"))
        assertEquals(build42.first, build42.third)

        val build43 = projection(43)
        assertNotEquals(build42.first, build43.first)
        assertNotEquals(build42.second, build43.second)
        assertNotEquals(build42.third, build43.third)
        assertTrue(build43.second.contains("13.2.0 (full) build 43 · 7b8d2d9#43"))
        assertEquals(build43.first, build43.third)
    }

    @Test
    fun theStrapLogHeaderGoesThroughBuildIdentity() {
        val syntheticEvent = "2026-12-29T08:00:00Z [BLE] connected WHOOP 5/MG link=1"
        fun archiveStrapLog(version: String, buildCode: Int, stamp: String): List<String> {
            val header = BuildIdentity.logLine(
                version = version,
                tier = "full",
                versionCode = buildCode,
                applicationId = "io.github.dx23876.noop",
                stamp = stamp,
            )
            val archiveBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zip ->
                    zip.putNextEntry(ZipEntry("strap-log.txt"))
                    zip.write("$header\n$syntheticEvent\n".toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                baos.toByteArray()
            }
            ZipInputStream(ByteArrayInputStream(archiveBytes)).use { zis ->
                val entry = checkNotNull(zis.nextEntry)
                assertEquals("strap-log.txt", entry.name)
                return zis.readBytes().toString(Charsets.UTF_8).trimEnd().lines()
            }
        }

        val firstArchiveLines = archiveStrapLog("13.2.0", 7, "7b8d2d9 2026-12-29")
        assertEquals(2, firstArchiveLines.size)
        assertEquals(
            "App:     13.2.0 (full) build 7 · 7b8d2d9 2026-12-29 · io.github.dx23876.noop",
            firstArchiveLines[0],
        )
        assertEquals(syntheticEvent, firstArchiveLines[1])

        // Negative control: use another build pair with the exact same strap event; only the header identity changes.
        val secondArchiveLines = archiveStrapLog("13.3.0", 8, "9f0e1d2 2026-12-30")
        assertEquals(2, secondArchiveLines.size)
        assertNotEquals(firstArchiveLines[0], secondArchiveLines[0])
        assertTrue(secondArchiveLines[0].contains("13.3.0 (full) build 8 · 9f0e1d2 2026-12-30"))
        assertEquals(firstArchiveLines[1], secondArchiveLines[1])
    }
}
