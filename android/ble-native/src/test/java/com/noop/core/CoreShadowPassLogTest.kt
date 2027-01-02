package com.noop.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoreShadowPassLogTest {
    @After
    fun tearDown() {
        CoreShadow.resetScopeForTest()
    }

    @Test
    fun flushPassLogDrainsLinesToConfiguredSinkWhenStarted() {
        val received = mutableListOf<String>()
        CoreShadow.resetScopeForTest(started = true, activeId = "my-whoop")
        CoreRuntime.passLogSink = { received += it }

        val count = CoreShadow.flushPassLog(
            invoker = { op, args ->
                assertEquals("analysis.passLog", op)
                assertEquals("{}", args)
                """{"lines":["re-score: cost cpu=1.2s elapsed=2.0s cpuShare=60%","re-score: done"]}"""
            },
        )

        assertEquals(2, count)
        assertEquals(
            listOf("re-score: cost cpu=1.2s elapsed=2.0s cpuShare=60%", "re-score: done"),
            received,
        )
    }

    @Test
    fun flushPassLogNoOpsWhenNotStartedOrWithoutSink() {
        var calls = 0
        CoreShadow.resetScopeForTest(started = false, activeId = "my-whoop")
        CoreRuntime.passLogSink = { _ -> }
        assertEquals(0, CoreShadow.flushPassLog(invoker = { _, _ -> calls++; """{"lines":["a"]}""" }))
        assertEquals(0, calls)

        CoreShadow.resetScopeForTest(started = true, activeId = "my-whoop")
        assertNull(CoreRuntime.passLogSink)
        assertEquals(0, CoreShadow.flushPassLog(invoker = { _, _ -> calls++; """{"lines":["a"]}""" }))
        assertEquals(0, calls)
    }

    @Test
    fun flushPassLogHandlesMalformedPayloadGracefully() {
        val received = mutableListOf<String>()
        CoreShadow.resetScopeForTest(started = true, activeId = "my-whoop")
        CoreRuntime.passLogSink = { received += it }

        assertEquals(0, CoreShadow.flushPassLog(invoker = { _, _ -> "not-json" }))
        assertEquals(0, CoreShadow.flushPassLog(invoker = { _, _ -> null }))
        assertEquals(emptyList<String>(), received)
    }
}
