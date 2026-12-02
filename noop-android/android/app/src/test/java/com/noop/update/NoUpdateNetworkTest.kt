package com.noop.update

import android.app.Application
import android.content.Context
import com.noop.prefs.NoopPrefs
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * wo-net-update: the update checker never reaches the network. The fake client is the JVM's ProxySelector,
 * which every java.net URL connection consults before it connects; it records and refuses any call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class NoUpdateNetworkTest {
    private val calls = mutableListOf<URI>()
    private lateinit var saved: ProxySelector

    @Before
    fun install() {
        saved = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<java.net.Proxy> { calls += uri; throw IOException("network call: $uri") }
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        })
    }

    @After
    fun restore() = ProxySelector.setDefault(saved)

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun `fresh install has the automatic check off`() {
        assertFalse(UpdateWatch.isEnabled(ctx()))
    }

    @Test
    fun `manual check makes no request and reports failure`() = runBlocking {
        assertEquals(UpdateCheck.Result.Failed, UpdateCheck.check("1.0"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `startup check with the toggle forced on makes no request and stamps nothing`() = runBlocking {
        val c = ctx()
        UpdateWatch.setEnabled(c, true)
        UpdateWatch.runIfDue(c, "1.0", nowMs = 10L * UpdateAvailability.CHECK_INTERVAL_MS)
        assertTrue(calls.isEmpty())
        val p = c.getSharedPreferences(NoopPrefs.NAME, Context.MODE_PRIVATE)
        assertFalse(p.contains(UpdateWatch.KEY_LAST_CHECKED_AT))
        assertFalse(p.contains(UpdateWatch.KEY_LAST_POSTED_VERSION))
    }
}
