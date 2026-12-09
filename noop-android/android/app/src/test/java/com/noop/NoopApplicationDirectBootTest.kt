package com.noop

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.UserManager
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A1: before the first unlock a directBootAware receiver can start this process. Credential-encrypted prefs
 * throw then, so neither attachBaseContext nor onCreate may read them, and the app start waits for the unlock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class NoopApplicationDirectBootTest {
    private val host: Application get() = RuntimeEnvironment.getApplication()
    private val users get() = shadowOf(host.getSystemService(UserManager::class.java))

    /** The platform's locked behaviour: any credential-encrypted prefs read throws. */
    private class LockedBase(base: Context) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            throw IllegalStateException("SharedPreferences in credential encrypted storage are not available until after user is unlocked")
    }

    private class Probe : NoopApplication() {
        fun attach(base: Context) = attachBaseContext(base)
    }

    // Probe's attach sets the process-wide NoopApplication.instance; put back what was there.
    private val instanceField = Class.forName("com.noop.NoopApplication").getDeclaredField("instance").apply { isAccessible = true }
    private val priorInstance: Any? = instanceField.get(null)

    @After fun restore() {
        users.setUserUnlocked(true)
        instanceField.set(null, priorInstance)
    }

    @Test fun aLockedStartReadsNoCredentialStorageAndDefersTheAppStart() {
        users.setUserUnlocked(false)
        val base = LockedBase(host.baseContext)
        val app = Probe()

        app.attach(base)
        app.onCreate()

        assertSame("the base is attached unwrapped: no language pref read", base, app.baseContext)
        val started = NoopApplication::class.java.getDeclaredField("started").apply { isAccessible = true }
            .get(app) as java.util.concurrent.atomic.AtomicBoolean
        assertFalse("no unlocked start work before ACTION_USER_UNLOCKED", started.get())
    }
}
