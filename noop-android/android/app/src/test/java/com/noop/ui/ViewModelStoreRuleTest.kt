package com.noop.ui

import android.app.Application
import com.noop.core.StorePort
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ViewModelStoreRuleTest {
    @Test fun failedFixtureReleasesOnlyItsOwnRegistration() {
        val host = RuntimeEnvironment.getApplication()
        val rule = ViewModelStoreRule()
        val owner = rule.newApplication(host)
        val failure = AssertionError("fixture interrupted")
        val body = object : Statement() {
            override fun evaluate() {
                val registration = StorePort.attach(owner)
                StorePort.detach(host)
                assertSame(registration, StorePort.attach(owner))
                assertThrows(IllegalStateException::class.java) { StorePort.attach(host) }
                throw failure
            }
        }
        assertSame(failure, assertThrows(AssertionError::class.java) {
            rule.apply(body, Description.EMPTY).evaluate()
        })

        try {
            val successor = StorePort.attach(host)
            StorePort.detach(owner)
            assertSame(successor, StorePort.attach(host))
        } finally {
            StorePort.detach(host)
        }
    }
}
