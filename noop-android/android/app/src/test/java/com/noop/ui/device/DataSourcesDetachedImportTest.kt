package com.noop.ui.device

import android.app.Application
import com.noop.data.ImportSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** REAL-NOOPBAK A6: leaving Data Sources mid-import no longer cancels the import (it advances change tokens). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class DataSourcesDetachedImportTest {

    @Test
    fun `an import started from the screen finishes after the screen is disposed`() = runBlocking {
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val screenScope = CoroutineScope(Job() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val done = CompletableDeferred<ImportSummary>()
        val summary = ImportSummary.failure("health-connect", "fixture")

        // The screen starts it, the way rememberDataSourcesState's handlers do.
        screenScope.launch {
            launchDetachedImport(appScope, RuntimeEnvironment.getApplication(), block = {
                started.complete(Unit)
                release.await()
                summary
            }) { done.complete(it) }
        }
        withTimeout(5_000) { started.await() }
        screenScope.cancel() // the page leaves composition mid-import
        release.complete(Unit)

        assertEquals(summary, withTimeout(5_000) { done.await() })
        appScope.cancel()
    }

    @Test
    fun `a thrown import still reports a summary`() = runBlocking {
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val done = CompletableDeferred<ImportSummary>()
        launchDetachedImport(appScope, RuntimeEnvironment.getApplication(), block = { error("provider died") }) { done.complete(it) }
        val s = withTimeout(5_000) { done.await() }
        assertTrue(s.totalRows == 0)
        appScope.cancel()
    }
}
