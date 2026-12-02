package com.noop.mgcore

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImuSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun partialTrailingBlockRecoversOnlyIntactSeconds() {
        val file = File(tmp.root, "session.imus")
        ImuPayload.create(file, 60)
        ImuPayload(file).use { it.append(61, 61234, ShortArray(600) { it.toShort() }) }
        val digest = ImuPayload.sha256(file)
        RandomAccessFile(file, "rw").use { it.seek(it.length()); it.writeInt(1) }
        assertThrows(java.io.EOFException::class.java) { ImuPayload.scan(file, false) }
        assertEquals(1, ImuPayload.scan(file, true))
        assertEquals(digest, ImuPayload.sha256(file))
    }

    @Test fun pruneRequiresVerifiedReceiptForSealedDigest() {
        val digest = "ab".repeat(32)
        assertFalse(ImuLedger.permits(ImuStage.OPEN, ImuStage.PRUNED, digest, digest))
        assertFalse(ImuLedger.permits(ImuStage.SEALED, ImuStage.PRUNED, digest, digest))
        assertFalse(ImuLedger.permits(ImuStage.EXPORTED, ImuStage.PRUNED, digest, null))
        assertTrue(ImuLedger.permits(ImuStage.EXPORTED, ImuStage.PRUNED, digest, digest))
    }

    @Test fun timerBatteryAndDiskStopAtSpecifiedBoundaries() {
        assertNull(ImuSafety.reason(1799, 30, 15, 15, 200_000_000))
        assertNotNull(ImuSafety.reason(1800, 30, 15, 15, 200_000_000))
        assertNotNull(ImuSafety.reason(0, 360, 14, null, 200_000_000))
        assertNotNull(ImuSafety.reason(0, 360, null, 14, 200_000_000))
        assertNotNull(ImuSafety.reason(0, 360, null, null, 199_999_999))
    }

    @Test fun quietWindowRequiresBothCurrentLinkOffRepliesAndResetsOnPackets() {
        val latch = ImuCaptureStopLatch()
        latch.stop(4)
        latch.dispatched(4, 82, 1)
        latch.dispatched(4, 106, 2)
        latch.reply(3, 82, 1, true, 10)
        latch.reply(4, 106, 2, true, 10)
        assertFalse(latch.quiet(4, 10000))
        latch.reply(4, 82, 1, true, 11)
        latch.packet(4, 1600)
        latch.packet(3, 3999)
        assertFalse(latch.quiet(4, 3500))
        assertFalse(latch.quiet(5, 4000))
        assertTrue(latch.quiet(4, 4000))
    }

    @Test fun rateWindowIncludesSilenceAndCrewLoadUsesCalibratedAcceleration() {
        val meter = ImuInstrument(0)
        val cols = ShortArray(600)
        for (i in 0 until 100) cols[200+i] = if (i in 25..49) 8192 else 4096
        for (i in 0 until 10) {
            meter.received(1000L*i+5)
            meter.frame(1000L*i+5,100L+i,cols)
        }
        val reading = meter.read(10000)
        assertEquals(List(10) { 100 },reading.rates)
        assertEquals(250.0,reading.enmoMg!!,0.0)
        assertEquals(60.0,reading.cadencePerMin!!,0.0)
        assertEquals(0,meter.read(12000).rates.last())
        assertNull(meter.read(12000).enmoMg)
    }

    @Test fun historyEcgAndImuCannotShareTransfer() {
        val lease = CaptureTransferLease()
        assertTrue(lease.beginHistory(3))
        assertEquals(CaptureTransferLease.Owner.HISTORY, lease.owner)
        assertNull(lease.beginImu("strap"))
        lease.endHistory()
        val token = lease.beginImu("strap")!!
        assertEquals(CaptureTransferLease.Owner.IMU_SESSION, lease.owner)
        assertFalse(lease.beginHistory(4))
        assertFalse(lease.beginEcg("strap"))
        lease.endImu("other", token)
        lease.endImu("strap", token + 1)
        lease.endImu("strap", null)
        assertFalse(lease.beginHistory(4))
        assertTrue(lease.holdsImu("strap", token))
        lease.endImu("strap", token)
        assertTrue(lease.beginEcg("strap"))
        assertNull(lease.beginImu("strap"))
    }

    @Test fun imuOwnerTokenFromAnEarlierAcquisitionNeverMatchesALaterOne() {
        val lease = CaptureTransferLease()
        val first = lease.beginImu("strap")!!
        lease.endImu("strap", first)
        val second = lease.beginImu("strap")!!
        assertNotEquals(first, second)
        assertFalse(lease.holdsImu("strap", first))
        assertFalse(lease.holdsImu("strap", 0))
        lease.endImu("strap", first)
        assertTrue(lease.holdsImu("strap", second))
    }

    private fun stopped(latch: ImuCaptureStopLatch, link: Int, now: Long) {
        assertEquals(listOf(82, 106), latch.stop(link))
        latch.dispatched(link, 82, 1); latch.dispatched(link, 106, 2)
        latch.reply(link, 82, 1, true, now); latch.reply(link, 106, 2, true, now)
    }

    @Test fun cessationCommitsOnlyUnderAReceiptThatNoLaterEvidenceAttemptOrLinkHasMadeStale() {
        val changes = listOf<(ImuCaptureStopLatch) -> Unit>(
            { it.packet(4, 2500) }, { it.reply(4, 82, 1, true, 2500) }, { it.stop(4) }, { it.stop(5) })
        for (change in changes) {
            val latch = ImuCaptureStopLatch()
            stopped(latch, 4, 100)
            assertNull(latch.verified(4, 2099))
            val receipt = latch.verified(4, 2100)!!
            assertEquals(ImuPhase.STOP_PENDING, latch.phase)
            change(latch)
            assertFalse(latch.commit(receipt))
            assertEquals(ImuPhase.STOP_PENDING, latch.phase)
            assertTrue(latch.imuMayBeRunning)
        }
        val latch = ImuCaptureStopLatch()
        stopped(latch, 4, 100)
        val receipt = latch.verified(4, 2100)!!
        assertFalse(latch.commit(receipt.copy(generation = 5)))
        assertFalse(latch.commit(receipt.copy(attempt = receipt.attempt + 1)))
        // A reply that correlates with nothing is not evidence and leaves the receipt current.
        latch.reply(4, 82, 99, true, 2500)
        assertTrue(latch.commit(receipt))
        assertEquals(ImuPhase.IDLE, latch.phase)
        assertFalse("a spent receipt committed twice", latch.commit(receipt))
    }

    @Test fun stopPendingGoesStraightToIdleWithNoProvisionalPhaseBetween() {
        assertEquals(listOf("IDLE", "ARMING", "RECORDING", "STOP_PENDING"), ImuPhase.entries.map { it.name })
        val latch = ImuCaptureStopLatch()
        stopped(latch, 4, 100)
        val receipt = latch.verified(4, 2100)!!
        // Taking a receipt changes nothing: the phase is abortable until the one commit, and final after it.
        assertEquals(ImuPhase.STOP_PENDING, latch.phase)
        assertNotNull(latch.verified(4, 2100))
        assertTrue(latch.commit(receipt))
        assertFalse(latch.imuMayBeRunning)
        latch.packet(4, 2600)
        assertEquals("a packet after the commit reopened the stop", ImuPhase.IDLE, latch.phase)
        assertNull(latch.verified(4, 9000))
    }

    @Test fun recoveredLatchStaysStopPendingUntilAFreshVerifiedStop() {
        val latch = ImuCaptureStopLatch(recovered = true)
        assertEquals(ImuPhase.STOP_PENDING, latch.phase)
        assertNull(latch.verified(4, 60_000))
        assertFalse(latch.commit(ImuStopReceipt(0, 4, 0)))
        latch.packet(4, 100)
        assertEquals(ImuPhase.STOP_PENDING, latch.phase)
        stopped(latch, 4, 200)
        assertTrue(latch.commit(latch.verified(4, 2200)!!))
        assertEquals(ImuPhase.IDLE, latch.phase)
    }

    @Test fun stopRetryOwesOnlyMissingRepliesAndHonoursEarlierAcceptedWrites() {
        val latch = ImuCaptureStopLatch()
        assertEquals(listOf(82, 106), latch.stop(7))
        latch.dispatched(7, 82, 1); latch.dispatched(7, 106, 2)
        latch.reply(7, 82, 1, true, 50)
        assertEquals(listOf(106), latch.stop(7))
        latch.dispatched(7, 106, 9)
        latch.reply(7, 106, 2, true, 60)
        assertNotNull(latch.verified(7, 2060))
        // A full pair that never went quiet proves nothing, so the next attempt starts again.
        latch.packet(7, 2100)
        assertEquals(listOf(82, 106), latch.stop(7))
        assertNull(latch.verified(7, 9000))
        assertEquals(listOf(82, 106), latch.stop(8))
    }

    @Test fun rateReadingsStopAtTheTraceCeiling() {
        val meter = ImuInstrument(0)
        repeat(2) { meter.received(1500) }
        meter.received(2500)
        assertEquals(listOf(0, ImuReading.CEILING_HZ, 100), meter.read(3000).rates)
    }

    private fun payload(seconds: Int): File {
        val file = File(tmp.root, "session.imus")
        ImuPayload.create(file, 60)
        ImuPayload(file).use { out -> repeat(seconds) { out.append(61L + it, 61234, ShortArray(600) { i -> i.toShort() }) } }
        return file
    }

    @Test fun fixedLengthCorruptTrailingBlockRecoversIntactPrefixAndKeepsTheCutBytes() {
        val badZlib = java.nio.ByteBuffer.allocate(12 + 40).putInt(1).putInt(1220).putInt(40).array()
        val badMetadata = java.nio.ByteBuffer.allocate(12 + 40).putInt(0).putInt(1220).putInt(40).array()
        for (tail in listOf(badZlib, badMetadata)) {
            val file = payload(2)
            val digest = ImuPayload.sha256(file)
            file.appendBytes(tail)
            assertThrows(Exception::class.java) { ImuPayload.scan(file, false) }
            assertEquals(2, ImuPayload.scan(file, true))
            assertEquals(digest, ImuPayload.sha256(file))
            assertArrayEquals(tail, File(file.path + ".tail").readBytes())
            assertEquals(2, ImuPayload.scan(file, false))
            file.delete()
        }
    }

    @Test fun unreadableHeaderIsReportedAsCorruptAndNeverTruncated() {
        for (damage in listOf<(File) -> Unit>({ it.writeBytes(ByteArray(8)) },
            { f -> RandomAccessFile(f, "rw").use { it.seek(3); it.write(0) } })) {
            val file = payload(1)
            damage(file)
            val bytes = file.readBytes()
            assertThrows(ImuHeaderCorrupt::class.java) { ImuPayload.scan(file, true) }
            assertThrows(ImuHeaderCorrupt::class.java) { ImuPayload.scan(file, false) }
            assertArrayEquals(bytes, file.readBytes())
            file.delete()
        }
    }
}
