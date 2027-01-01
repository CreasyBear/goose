package com.noop.ui

import android.app.Application
import android.app.Instrumentation
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.ViewModelStore
import com.noop.TestBleApplication
import org.junit.rules.ExternalResource
import org.robolectric.Shadows

/**
 * Owns every [ViewModelStore] a test creates and clears them when the test ends, so each `AppViewModel`'s
 * `viewModelScope` is cancelled with its test. A store left uncleared keeps that scope's sync, sample and PK
 * coroutines running into the next tests of the same JVM, where they write global snapshot state from worker threads
 * and a later test's `waitForIdle` never settles (`AppNotIdle`).
 *
 * Also applies pending global snapshot notifications and drains the main looper after clearing, because cancelling
 * `viewModelScope` or disposing state inside `after()` can enqueue `AndroidUiDispatcher` work after `@After` ran.
 */
class ViewModelStoreRule : ExternalResource() {
    private val stores = mutableListOf<ViewModelStore>()
    private var application: TestBleApplication? = null

    /** Instrumentation attaches a second application without running start-up. Robolectric
     * only terminates the host, so this rule must release the repository owner itself. */
    fun newApplication(host: Application): TestBleApplication {
        check(application == null)
        return (Instrumentation.newApplication(TestBleApplication::class.java, host) as TestBleApplication)
            .also { application = it }
    }

    fun newStore(): ViewModelStore = ViewModelStore().also { synchronized(stores) { stores += it } }

    fun clearAll() {
        val owned = synchronized(stores) { stores.toList().also { stores.clear() } }
        owned.forEach { runCatching { it.clear() } }
    }

    override fun after() {
        try {
            clearAll()
            runCatching {
                Snapshot.sendApplyNotifications()
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
        } finally {
            application?.onTerminate()
            application = null
        }
    }
}
