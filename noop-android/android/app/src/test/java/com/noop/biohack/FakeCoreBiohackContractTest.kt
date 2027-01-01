package com.noop.biohack

import java.time.ZoneOffset
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Runs the shared [BiohackStoreContract] suite against [FakeCoreBiohackSeam] on the JVM,
 * paired with `CoreStoreContractIT` running the exact same contract against real `libgoose_core.so`.
 */
class FakeCoreBiohackContractTest {

    @Before
    fun setUp() {
        FakeCoreBiohackSeam.install()
    }

    @After
    fun tearDown() {
        FakeCoreBiohackSeam.uninstall()
    }

    @Test
    fun fakeCoreSatisfiesSharedBiohackStoreContract() {
        val store = CoreBiohackStore(
            BiohackStoreHandle(
                mode = BiohackStoreMode.LIVE,
                dbPath = "mem://fake_contract_test.sqlite",
                zoneId = ZoneOffset.UTC,
                generation = 1L,
                ownerContext = null,
            ),
        )
        try {
            BiohackStoreContract.runAll(store)
        } finally {
            store.close()
        }
    }
}
