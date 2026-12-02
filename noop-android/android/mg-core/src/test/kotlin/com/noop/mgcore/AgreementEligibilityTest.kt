package com.noop.mgcore

import org.junit.Assert.*
import org.junit.Test

class AgreementEligibilityTest {
    private val beats = (1..8).map { BeatInterval(it*1000.0,1000.0) }

    @Test fun ambiguousWholeSecondBinsWithMultipleBeatsStayUnmatched() {
        val sameBin = listOf(BeatInterval(500.0,450.0),BeatInterval(500.0,500.0))
        val ecg = listOf(BeatInterval(250.0,480.0),BeatInterval(750.0,500.0))
        val result = EcgAgreement.compare("a",ecg,sameBin,500.0,true)
        assertEquals(0,result.matched)
        assertEquals(1.0,result.unmatchedRate!!,0.0)
        assertFalse(result.eligible)
    }

    @Test fun droppedOpticalBeatBreaksSuccessorChainEvenWhenEcgIsContinuous() {
        val left = beats.take(4)
        // At the final endpoint the optical interval started between the ECG beats.
        val right = left.dropLast(1) + left.last().copy(ms=400.0)
        for (bins in listOf(false,true)) {
            assertTrue(EcgAgreement.compare("a",left,left,20.0,bins).eligible)
            assertFalse(EcgAgreement.compare("a",left,right,20.0,bins).eligible)
        }
        assertFalse(EcgAgreement.compare("a",right,left,20.0).eligible)
    }

    @Test fun emptyOpticalSecondBreaksChainEvenAtOppositeBinEdges() {
        val ecg = listOf(999.0,1999.0,2999.0,4001.0).mapIndexed { i,t -> BeatInterval(t,if(i==3) 1002.0 else 1000.0) }
        val optical = ecg.zip(listOf(500.0,1500.0,2500.0,4500.0)) { rr,t -> rr.copy(endMs=t) }
        val result = EcgAgreement.compare("mg",ecg,optical,500.0,true)
        assertEquals(4,result.matched)
        assertEquals(2,result.successivePairs)
        assertFalse(result.eligible)
    }

    @Test fun sparseOrNonfiniteInputsCannotEnterTenReadingPool() {
        val good = EcgAgreement.compare("a",beats,beats,0.0)
        assertTrue(good.eligible)
        assertFalse(EcgAgreement.compare("sparse",beats,beats.take(5),0.0).eligible)
        for (bad in listOf(Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY)) {
            assertFalse(EcgAgreement.compare("a",beats,beats + BeatInterval(bad,600.0),0.0).eligible)
            assertFalse(EcgAgreement.compare("a",beats + BeatInterval(0.0,bad),beats,0.0).eligible)
            assertEquals(0,EcgAgreement.pool(listOf(good.copy(rmssdDifferenceMs=bad))).n)
        }
        assertFalse(EcgAgreement.compare("a",beats,beats + BeatInterval(0.0,0.0),0.0).eligible)
        val nine = (1..9).map { good.copy(id=it.toString()) }
        val tooFew = EcgAgreement.pool(nine + nine + good.copy(matched=1))
        assertEquals(9,tooFew.n)
        assertNull(tooFew.standardErrorMs)
        assertEquals(0.0,EcgAgreement.pool(nine + good).standardErrorMs!!,0.0)
    }
}
