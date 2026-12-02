package com.noop

import android.os.Looper

/**
 * Test-only [NoopApplication] subclass pinning BLE execution to [Looper.getMainLooper] for
 * Robolectric tests that exercise full application construction.
 */
open class TestBleApplication : NoopApplication() {
    override fun bleExecutionLooper(): Looper = Looper.getMainLooper()
}
