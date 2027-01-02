package com.noop.core

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class SwiftCoreActorTest {
    @Test
    fun uiCallbackRunsWhileSwiftLooperIsOccupied() {
        val actor = SwiftCoreActor().apply { start() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ranOnUi = AtomicBoolean()
        val finished = AtomicBoolean()
        try {
            Handler(actor.looper).post {
                ranOnUi.set(Looper.myLooper() == Looper.getMainLooper())
                entered.countDown()
                release.await()
                finished.set(true)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            var receivedFrame = false
            Handler(Looper.getMainLooper()).post { receivedFrame = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(receivedFrame)
            assertFalse(ranOnUi.get())
            assertFalse(finished.get())
        } finally {
            release.countDown()
            actor.quitSafely()
            actor.join(5_000)
        }
        assertTrue(finished.get())
    }
}
