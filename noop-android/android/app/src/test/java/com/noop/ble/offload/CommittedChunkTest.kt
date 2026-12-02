package com.noop.ble.offload

import com.noop.protocol.DeviceFamily
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

class CommittedChunkTest {

    private val owner = HistoryAttemptIdentity(1L, 1, 1, DeviceFamily.WHOOP5)
    private val validToken = checkNotNull(
        EndToken.parse(
            com.noop.ble.SyntheticStrapHistory.buildMetadataFrame(
                com.noop.protocol.MetadataType.HISTORY_END, 1, 1_760_000_000L,
                byteArrayOf(0xE8.toByte(), 0x03, 0x00, 0x00, 0x01, 0x00, 0xA5.toByte(), 0xA5.toByte()),
            ),
            com.noop.protocol.DeviceFamily.WHOOP5,
        ),
    )

    private val rawReceipt = RawArchiveReceipt(
        batchId = "hist-my-whoop-1000-abcdef01",
        sha256 = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
        frames = 5,
        bytes = 620,
    )

    private fun allDurableReceipts(
        rawResult: StepResult = StepResult.Durable,
        rejectedResult: StepResult = StepResult.NotApplicable,
        decodedResult: StepResult = StepResult.Durable,
        ledgerResult: StepResult = StepResult.Durable,
        cursorResult: StepResult = StepResult.Durable,
        raw: RawArchiveReceipt? = rawReceipt,
    ) = DurabilityReceipts(
        results = mapOf(
            DurabilityStep.DECODED_ROWS to decodedResult,
            DurabilityStep.REJECTED_ARCHIVE to rejectedResult,
            DurabilityStep.RAW_ARCHIVE to rawResult,
            DurabilityStep.LEDGER_ROW to ledgerResult,
            DurabilityStep.END_CURSOR to cursorResult,
        ),
        raw = raw,
    )

    @Test
    fun committedAndWithheldAndAckPayloadHavePrivateConstructorsAndNoCopy() {
        for (cls in listOf(CommittedChunk::class.java, WithheldChunk::class.java, Ack23Payload::class.java)) {
            val nonSyntheticPublic = cls.constructors.filterNot { it.isSynthetic }
            assertTrue(
                "${cls.simpleName} must have zero non-synthetic public constructors, found $nonSyntheticPublic",
                nonSyntheticPublic.isEmpty(),
            )
            val nonSyntheticDeclared = cls.declaredConstructors.filterNot { it.isSynthetic }
            assertTrue(
                "${cls.simpleName} must have at least one private constructor",
                nonSyntheticDeclared.isNotEmpty() && nonSyntheticDeclared.all { Modifier.isPrivate(it.modifiers) },
            )
            val syntheticCtors = cls.declaredConstructors.filter { it.isSynthetic }
            assertTrue(
                "${cls.simpleName} synthetic constructors must only be Kotlin DefaultConstructorMarker bridges",
                syntheticCtors.all { ctor ->
                    ctor.parameterTypes.lastOrNull()?.name == "kotlin.jvm.internal.DefaultConstructorMarker"
                },
            )
            assertFalse(
                "${cls.simpleName} must not expose copy()",
                cls.declaredMethods.any { it.name == "copy" },
            )
        }
    }

    @Test
    fun allFiveStepsDurableMintsCommittedChunkAndBuildsExactNineBytePositiveAck() {
        val owner = HistoryAttemptIdentity(7L, 3, 12, DeviceFamily.WHOOP5)
        val result = ChunkCommitter.commit(
            owner = owner,
            activeOwner = owner,
            activeGeneration = 3,
            chunkIndex = 1,
            token = validToken,
            frameCount = 5,
            rejectedCount = 0,
            receipts = allDurableReceipts(),
        )
        assertTrue(result is CommittedChunk)
        val committed = result as CommittedChunk
        val ack = HistoryAck23.positive(committed)
        assertEquals(Ack23Payload.Kind.POSITIVE, ack.kind)
        assertTrue(ack.owner === owner && committed.owner === owner)
        assertEquals(7L, ack.attemptId)
        assertEquals(3, ack.generation)
        assertEquals(9, ack.bytes.size)
        assertEquals(0x01.toByte(), ack.bytes[0])
        assertArrayEquals(validToken.rawBytes, ack.bytes.copyOfRange(1, 9))
    }

    @Test
    fun missingOrFailedAnyOfFiveStepsReturnsWithheldChunk() {
        for (step in DurabilityStep.entries) {
            val missing = allDurableReceipts().results.toMutableMap().apply { remove(step) }
            val rMissing = ChunkCommitter.commit(
                owner = owner, activeOwner = owner, activeGeneration = 1,
                chunkIndex = 1, token = validToken, frameCount = 5, rejectedCount = 0,
                receipts = DurabilityReceipts(missing, rawReceipt),
            )
            assertTrue("missing $step must withhold", rMissing is WithheldChunk)
            assertEquals(step, (rMissing as WithheldChunk).failedStep)

            val failed = allDurableReceipts().results.toMutableMap().apply {
                put(step, StepResult.Failed("disk-full"))
            }
            val rFailed = ChunkCommitter.commit(
                owner = owner, activeOwner = owner, activeGeneration = 1,
                chunkIndex = 1, token = validToken, frameCount = 5, rejectedCount = 0,
                receipts = DurabilityReceipts(failed, rawReceipt),
            )
            assertTrue("failed $step must withhold", rFailed is WithheldChunk)
            assertEquals(step, (rFailed as WithheldChunk).failedStep)
        }
    }

    @Test
    fun rawArchiveNotConfiguredWithholdsWhenFramesPresentButAllowsEmptyMetadataEnd() {
        val nonEmpty = ChunkCommitter.commit(
            owner = owner, activeOwner = owner, activeGeneration = 1,
            chunkIndex = 1, token = validToken, frameCount = 1, rejectedCount = 0,
            receipts = allDurableReceipts(rawResult = StepResult.NotConfigured, raw = null),
        )
        assertTrue(nonEmpty is WithheldChunk)
        assertEquals(DurabilityStep.RAW_ARCHIVE, (nonEmpty as WithheldChunk).failedStep)

        val emptyEnd = ChunkCommitter.commit(
            owner = owner, activeOwner = owner, activeGeneration = 1,
            chunkIndex = 1, token = validToken, frameCount = 0, rejectedCount = 0,
            receipts = allDurableReceipts(rawResult = StepResult.NotApplicable, raw = null),
        )
        assertTrue(emptyEnd is CommittedChunk)
    }

    @Test
    fun rejectedArchiveRequiredWhenRejectedCountPositive() {
        val disallowed = ChunkCommitter.commit(
            owner = owner, activeOwner = owner, activeGeneration = 1,
            chunkIndex = 1, token = validToken, frameCount = 2, rejectedCount = 1,
            receipts = allDurableReceipts(rejectedResult = StepResult.NotApplicable),
        )
        assertTrue(disallowed is WithheldChunk)
        assertEquals(DurabilityStep.REJECTED_ARCHIVE, (disallowed as WithheldChunk).failedStep)

        val durable = ChunkCommitter.commit(
            owner = owner, activeOwner = owner, activeGeneration = 1,
            chunkIndex = 1, token = validToken, frameCount = 2, rejectedCount = 1,
            receipts = allDurableReceipts(rejectedResult = StepResult.Durable, raw = rawReceipt.copy(frames = 2)),
        )
        assertTrue(durable is CommittedChunk)
    }

    @Test
    fun staleGenerationOrNullTokenWithholdsAndCanBuildFailureAckPayload() {
        val staleGen = ChunkCommitter.commit(
            owner = owner, activeOwner = owner, activeGeneration = 2,
            chunkIndex = 1, token = validToken, frameCount = 2, rejectedCount = 0,
            receipts = allDurableReceipts(),
        )
        assertTrue(staleGen is WithheldChunk)
        assertNull((staleGen as WithheldChunk).failedStep)

        val replacement = HistoryAttemptIdentity(owner.id, owner.generation, owner.session + 1, owner.family)
        val retired = ChunkCommitter.commit(owner, replacement, owner.generation, 1, validToken, 5, 0, allDurableReceipts())
        assertTrue(retired is WithheldChunk)

        val failAck = HistoryAck23.failure(staleGen)
        assertEquals(Ack23Payload.Kind.FAILURE, failAck.kind)
        assertArrayEquals(byteArrayOf(0x00, 0x00), failAck.bytes)

        val nullToken = ChunkCommitter.commit(
            owner = owner, activeOwner = owner, activeGeneration = 1,
            chunkIndex = 1, token = null, frameCount = 2, rejectedCount = 0,
            receipts = allDurableReceipts(),
        )
        assertTrue(nullToken is WithheldChunk)
        assertNotNull((nullToken as WithheldChunk).reason)
    }
}
