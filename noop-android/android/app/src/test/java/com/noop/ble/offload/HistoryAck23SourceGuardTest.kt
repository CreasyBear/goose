package com.noop.ble.offload

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Multi-module static source guard (`RC-H4 Wave 2`) proving across `:app` and ALL 7 `:ble-*` modules:
 * 1. Only `WhoopHistoryAckSender.kt` (wire owner) and `WhoopCommandSender.kt` (symbolic generic
 *    refusal) reference `CommandNumber.HISTORICAL_DATA_RESULT` outside `Enums.kt`,
 *    `CommandSendPolicy.kt`, and `CommandNames.kt`, and legacy `ackHistoricalChunk` is deleted.
 * 2. `HistoryAck23.failure` has ZERO production callers across all modules.
 * 3. `CommittedChunk`, `WithheldChunk`, and `Ack23Payload` have `private constructor` and are not `data class`.
 * 4. `WhoopCommandSender` unconditionally refuses direct `HISTORICAL_DATA_RESULT`, and ONLY
 *    `WhoopHistoryAckSender` frames/submits opcode 23.
 */
class HistoryAck23SourceGuardTest {

    private fun mainJavaRoot(): File =
        File(checkNotNull(System.getProperty("noop.mainJavaRoot"))).also { check(it.isDirectory) }

    private fun allProductionSourceRoots(): List<Pair<String, File>> {
        val appMainJava = mainJavaRoot()
        val androidRoot = appMainJava.parentFile?.parentFile?.parentFile?.parentFile
            ?: error("Cannot resolve android root from $appMainJava")
        val modules = listOf(
            "app",
            "ble-clock",
            "ble-native",
            "ble-gatt",
            "ble-os",
            "ble-link",
            "ble-offload",
            "ble-control",
        )
        val roots = mutableListOf<Pair<String, File>>()
        for (mod in modules) {
            val modDir = File(androidRoot, mod)
            assertTrue("Expected Gradle module directory $mod at $modDir", modDir.isDirectory)
            val srcDir = File(modDir, "src")
            if (!srcDir.isDirectory) continue
            srcDir.listFiles()?.filter {
                it.isDirectory && it.name != "test" && it.name != "androidTest" &&
                    !it.name.startsWith("test") && !it.name.startsWith("androidTest")
            }?.forEach { variant ->
                for (lang in listOf("java", "kotlin")) {
                    val langDir = File(variant, lang)
                    if (langDir.isDirectory) {
                        roots += "$mod/${variant.name}/$lang" to langDir
                    }
                }
            }
        }
        return roots
    }

    @Test
    fun soleWireOwnerAndNoProductionFailureAckCaller() {
        val roots = allProductionSourceRoots()
        val ktFiles = roots.flatMap { (prefix, dir) ->
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { f ->
                "$prefix/${f.relativeTo(dir).path}" to f
            }
        }
        assertTrue("Expected Kotlin source files across :app and :ble-* modules", ktFiles.isNotEmpty())

        val ackOpcodeUsers = mutableListOf<String>()
        val failureAckCallers = mutableListOf<String>()
        val legacyAckChunkRefs = mutableListOf<String>()
        val rawAckBuilderRefs = mutableListOf<String>()
        val mintCallers = mutableListOf<String>()

        fun stripComments(src: String): String =
            src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
                .replace(Regex("""//[^\n]*"""), " ")

        for ((rel, file) in ktFiles) {
            val code = stripComments(file.readText())
            if (code.contains("HISTORICAL_DATA_RESULT") &&
                !rel.endsWith("Enums.kt") &&
                !rel.endsWith("CommandSendPolicy.kt") &&
                !rel.endsWith("CommandNames.kt")
            ) {
                ackOpcodeUsers += rel
            }
            if (Regex("""ChunkCommitter\s*\.\s*commit\s*\(""").containsMatchIn(code)) mintCallers += rel
            if (code.contains("HistoryAck23.failure(") && !rel.endsWith("HistoryAck23.kt")) {
                failureAckCallers += rel
            }
            if (code.contains("fun ackHistoricalChunk(")) {
                legacyAckChunkRefs += rel
            }
            if ((Regex("""buildCommand\s*\(\s*CommandNumber\.HISTORICAL_DATA_RESULT""").containsMatchIn(code) ||
                    Regex("""puffinCommandFrame\s*\(\s*(cmd\s*=\s*)?23\b""").containsMatchIn(code)) &&
                !rel.endsWith("WhoopHistoryAckSender.kt")
            ) {
                rawAckBuilderRefs += rel
            }
        }

        val allowedAckRefs = setOf(
            "app/main/java/com/noop/ble/WhoopHistoryAckSender.kt",
            "app/main/java/com/noop/ble/WhoopCommandSender.kt",
        )
        assertTrue(
            "Only WhoopHistoryAckSender.kt (wire owner) and WhoopCommandSender.kt (generic refusal) may reference HISTORICAL_DATA_RESULT, found: $ackOpcodeUsers",
            ackOpcodeUsers.isNotEmpty() && ackOpcodeUsers.all { it in allowedAckRefs },
        )
        assertTrue(
            "WhoopHistoryAckSender.kt must be the sole wire ACK owner",
            "app/main/java/com/noop/ble/WhoopHistoryAckSender.kt" in ackOpcodeUsers,
        )
        assertTrue(
            "HistoryAck23.failure must have ZERO production callers in W3.3, found: $failureAckCallers",
            failureAckCallers.isEmpty(),
        )
        assertTrue(
            "Legacy ackHistoricalChunk must be deleted, found: $legacyAckChunkRefs",
            legacyAckChunkRefs.isEmpty(),
        )
        assertTrue(
            "No production file outside WhoopHistoryAckSender may frame opcode 23: $rawAckBuilderRefs",
            rawAckBuilderRefs.isEmpty(),
        )

        assertTrue(
            "Only Backfiller may mint an ACK chunk: $mintCallers",
            mintCallers.isNotEmpty() && mintCallers.all { it == "app/main/java/com/noop/ble/Backfiller.kt" },
        )

        val root = mainJavaRoot()
        val commandSenderSrc = File(root, "com/noop/ble/WhoopCommandSender.kt").readText()
        assertTrue(
            "WhoopCommandSender must unconditionally refuse direct HISTORICAL_DATA_RESULT",
            commandSenderSrc.contains("Refusing direct HISTORICAL_DATA_RESULT"),
        )
        val clientSrc = File(root, "com/noop/ble/WhoopBleClient.kt").readText()
        assertTrue(
            "WhoopBleClient must expose sendHistoryAck(payload: Ack23Payload)",
            clientSrc.contains("internal suspend fun sendHistoryAck("),
        )
        val ackSenderSrc = File(root, "com/noop/ble/WhoopHistoryAckSender.kt").readText()
        assertTrue(
            "WhoopHistoryAckSender must implement sendHistoryAck",
            ackSenderSrc.contains("fun WhoopClientAssembly.sendHistoryAck("),
        )
    }

    @Test
    fun nonForgeableTypesUsePrivateConstructorAndAreNotDataClasses() {
        val root = mainJavaRoot()
        val committedSrc = File(root, "com/noop/ble/offload/CommittedChunk.kt").readText()
        val ackSrc = File(root, "com/noop/ble/offload/HistoryAck23.kt").readText()

        assertTrue(committedSrc.contains("class CommittedChunk private constructor("))
        assertTrue(committedSrc.contains("class WithheldChunk private constructor("))
        assertTrue(!committedSrc.contains("data class CommittedChunk"))
        assertTrue(!committedSrc.contains("data class WithheldChunk"))

        assertTrue(ackSrc.contains("class Ack23Payload private constructor("))
        assertTrue(!ackSrc.contains("data class Ack23Payload"))
    }
}
