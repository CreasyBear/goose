package com.noop.mgcore

import org.junit.Assert.*
import org.junit.Test

class Wave2SafetyTest {
    @Test fun stopPendingBlocksHistoryUntilActualVerification() {
        var s = ClaspSession()
        fun event(e: ClaspEvent) { s = ClaspEcgSessionReducer.reduce(s,e) }
        assertNull(s.pill)
        event(ClaspEvent.Start)
        event(ClaspEvent.Packet(500,100,true,10))
        event(ClaspEvent.Packet(1500,100,false,0))
        event(ClaspEvent.Tick(24))
        assertEquals("ECG · 0:24",s.pill)
        assertEquals(1,s.losses)
        assertEquals(1000L,s.cadenceMs)
        event(ClaspEvent.Stop)
        event(ClaspEvent.AwaitCessation)
        event(ClaspEvent.Persisted(true))
        event(ClaspEvent.Start)
        assertTrue(s.blocksHistory)
        assertEquals("ECG STOP PENDING",s.pill)
        event(ClaspEvent.CessationVerified)
        event(ClaspEvent.Persisted(true))
        assertNull(s.pill)
        assertEquals(CapturePhase.Completed,s.phase)
    }
    @Test fun exactVolatileCommands() {
        assertEquals(listOf(139 to 1,125 to 1,20 to 0,124 to 2),ClaspEcgSessionReducer.startCommands.map { it.opcode to it.argument })
        assertEquals(listOf(124 to 1,125 to 0,139 to 0),ClaspEcgSessionReducer.stopCommands.map { it.opcode to it.argument })
    }
    @Test fun authenticatedReadbacksOnlyAndThreeRowsAfterOptOut() {
        val reads = listOf(ConfigRead(116,"config","00"),ConfigRead(121,"config","03"))
        assertEquals(MgCapabilityLadder.snapshot(reads), MgCapabilityLadder.snapshot(reads.reversed()))
        assertTrue(MgCapabilityLadder.snapshot(reads)!!.startsWith("SNAPSHOT · 1 KEYS · "))
        assertThrows(IllegalArgumentException::class.java) { MgCapabilityLadder.snapshot(listOf(ConfigRead(120,"x","1"))) }
        val rows = MgCapabilityLadder.rows(null,false,true,true)
        assertEquals(3, rows.size)
        assertFalse(rows[1].canStart)
        assertTrue(rows[1].canReturn)
    }
    @Test fun fillRateUsesWriteCursorAcrossWrap() {
        assertEquals(8.0, MgCapabilityLadder.pagesPerHour(RangeSample(10,98,100), RangeSample(1810,2,100))!!,0.0)
        assertNull(MgCapabilityLadder.pagesPerHour(RangeSample(10,98,100), RangeSample(10,2,100)))
    }
    @Test fun motionOnlyInsideSleepAndContiguousSeconds() {
        val gravity = (0L..89).map { WristGravity(it, if(it < 30) 0.0 else .2*(it%2),0.0,1.0) }
        val quiet = BunkModeMotionProxy.summarize(gravity,listOf(SleepEpoch(0,30)))!!
        assertEquals(30,quiet.samples)
        assertEquals("Anchor-like",quiet.classification)
        val moving = BunkModeMotionProxy.summarize(gravity,listOf(SleepEpoch(30,90)))!!
        assertEquals(.1,moving.rmsG,1e-6)
        assertEquals("Underway-like",moving.classification)
        assertEquals(0.0,moving.swellBandRmsG!!,1e-6)
        val swell = (0L until 30L).map { WristGravity(it,.1*kotlin.math.sin(2*Math.PI*it/10),0.0,1.0) }
        assertEquals(.1/kotlin.math.sqrt(2.0),BunkModeMotionProxy.summarize(swell,listOf(SleepEpoch(0,30)))!!.swellBandRmsG!!,1e-6)
        assertNull(BunkModeMotionProxy.summarize(gravity.filter { it.second%2 == 0L },listOf(SleepEpoch(0,30))))
    }
    @Test fun pooledRmssdRequiresTenDistinctPairedReadings() {
        val ecg = (1..8).map { BeatInterval(1000.0*it,1000.0) }
        val optical = ecg.drop(1).mapIndexed { i,v -> v.copy(endMs=v.endMs + i/2*20.0 + i%2*20, ms=v.ms+i%2*20) }
        val a = EcgAgreement.compare("one",ecg,optical,100.0)
        assertEquals(1.0/15,a.unmatchedRate!!,1e-6)
        assertEquals(20.0,a.rmssdDifferenceMs!!,1e-6)
        assertNull(EcgAgreement.pool(List(10){a}).standardErrorMs)
        val ten = (1..10).map { a.copy(id=it.toString()) }
        assertNull(EcgAgreement.pool(ten.drop(1)).standardErrorMs)
        assertEquals(0.0,EcgAgreement.pool(ten).standardErrorMs!!,0.0)
    }
}
