package com.noop.ui.goose

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Permanent `N = 0` Forge / Classic burn-down CI gate.
 *
 * Enforces four invariants against `docs/architecture/forge_escape_allowlist.json`:
 * 1. `utility_routes` is permanently empty (`N == 0`) and `shell_bridge_symbols` is `{}`.
 * 2. `com/noop/ui/forge/` directory and `com/noop/ui/GooseLegacyBridge.kt` do not exist.
 * 3. Every Kotlin file under `com/noop/ui/goose/` stays strictly at 0 Forge/Classic/Bridge references.
 * 4. Every `core6_forbidden_files` entry exists on disk under `com/noop/ui/goose/`.
 */
class GooseForgeSurfaceInventoryTest {

    private val surfaceTokenRegex = Regex(
        """\b(Forge[A-Z][A-Za-z0-9_]*|LocalForge[A-Za-z0-9_]*|HostedClassicSubpage|GooseLegacyBridge|GooseUtilityHost|SmartAlarmScreen|DevicesScreen|DataSourcesScreen|BackupSyncScreen|SettingsScreen|TestCentreScreen)\b"""
    )

    private fun locateRepoRoot(): File {
        val candidates = listOf(
            File("."),
            File(".."),
            File("../.."),
            File("../../.."),
        ).map { it.canonicalFile }
        val root = candidates.firstOrNull {
            File(it, "docs/architecture/forge_escape_allowlist.json").isFile &&
                File(it, "noop-android/android/app/src/main/java/com/noop/ui/goose").isDirectory
        }
        assertNotNull(
            "Unable to locate repository root containing docs/architecture/forge_escape_allowlist.json",
            root,
        )
        return root!!
    }

    /** Strips Kotlin block comments, line comments, and string literals so only code identifiers are scanned. */
    private fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (source[i] == '/' && i + 1 < n && source[i + 1] == '*') {
                            depth++; i += 2
                        } else if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                            depth--; i += 2
                        } else {
                            if (source[i] == '\n') out.append('\n')
                            i++
                        }
                    }
                }
                c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"' -> {
                    i += 3
                    while (i < n) {
                        if (source[i] == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                            i += 3; break
                        }
                        if (source[i] == '\n') out.append('\n')
                        i++
                    }
                }
                c == '"' -> {
                    i++
                    while (i < n && source[i] != '"') {
                        if (source[i] == '\\' && i + 1 < n) i += 2 else i++
                    }
                    if (i < n) i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun scanSurfaceSymbols(file: File): Set<String> {
        val stripped = stripCommentsAndStrings(file.readText(Charsets.UTF_8))
        val found = sortedSetOf<String>()
        for (match in surfaceTokenRegex.findAll(stripped)) {
            found.add(match.groupValues[1])
        }
        return found
    }

    @Test
    fun monotonicForgeAndClassicBurnDownIsLockedAtZero() {
        val repoRoot = locateRepoRoot()
        val allowlistFile = File(repoRoot, "docs/architecture/forge_escape_allowlist.json")
        val gooseDir = File(repoRoot, "noop-android/android/app/src/main/java/com/noop/ui/goose")
        val forgeDir = File(repoRoot, "noop-android/android/app/src/main/java/com/noop/ui/forge")
        val bridgeFile = File(repoRoot, "noop-android/android/app/src/main/java/com/noop/ui/GooseLegacyBridge.kt")

        // 1. Amputated Forge tree & legacy bridge must stay permanently absent.
        assertFalse("Legacy ui/forge directory must remain deleted (N = 0)", forgeDir.exists())
        assertFalse("Legacy GooseLegacyBridge.kt must remain deleted (N = 0)", bridgeFile.exists())

        val json = JSONObject(allowlistFile.readText(Charsets.UTF_8))

        // 2. Allowlist must stay locked at N = 0 utility routes and empty shell_bridge_symbols.
        val routesArray = json.getJSONArray("utility_routes")
        assertEquals("utility_routes must remain empty (N = 0)", 0, routesArray.length())

        val symbolsObj = json.getJSONObject("shell_bridge_symbols")
        assertEquals("shell_bridge_symbols must remain empty (N = 0)", 0, symbolsObj.length())

        // 3. Verify all core6_forbidden_files exist and scan every file across Goose and Area packages.
        val uiDir = File(repoRoot, "noop-android/android/app/src/main/java/com/noop/ui")
        val core6Array = json.getJSONArray("core6_forbidden_files")
        val core6Forbidden = (0 until core6Array.length()).map { core6Array.getString(it) }.toSet()

        val rootGooseFiles = listOf("GooseRoot.kt", "GooseDrilldownRouter.kt", "GooseCore6StateMachines.kt", "GooseUi.kt")
            .map { File(uiDir, it) }
            .filter { it.isFile }
        val areaDirs = listOf("goose", "today", "sleep", "twin").map { File(uiDir, it) }.filter { it.isDirectory }
        val scannedFiles = rootGooseFiles + areaDirs.flatMap { dir ->
            dir.listFiles { f -> f.isFile && f.extension == "kt" }?.sortedBy { it.name }.orEmpty()
        }
        assertTrue("Expected Goose Kotlin files under ${gooseDir.path}", scannedFiles.isNotEmpty())

        val missingCore6 = core6Forbidden.filterNot { entry ->
            val target = if ('/' in entry) File(uiDir, entry) else File(gooseDir, entry).takeIf { it.isFile } ?: File(uiDir, entry)
            target.isFile
        }
        assertTrue(
            "Stale core6_forbidden_files entries not found under com/noop/ui/: $missingCore6",
            missingCore6.isEmpty(),
        )

        val areaFiles = listOf("recovery", "strain", "trends", "device", "biohack", "nutrition").flatMap { area ->
            File(repoRoot, "noop-android/android/app/src/main/java/com/noop/ui/$area")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .toList()
        }

        val violations = mutableListOf<String>()
        for (file in scannedFiles + areaFiles) {
            val actualSymbols = scanSurfaceSymbols(file)
            if (actualSymbols.isNotEmpty()) {
                violations += "FORGE/CLASSIC REGRESSION in ${file.relativeTo(uiDir).invariantSeparatorsPath}: forbidden symbols $actualSymbols"
            }
        }

        assertTrue(
            "Forge N=0 inventory check failed:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }
}
