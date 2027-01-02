package com.noop

import android.app.Application
import android.content.Context
import android.os.UserManager
import androidx.compose.runtime.snapshots.Snapshot
import com.noop.core.CoreCompoundPlaces
import com.noop.widget.DoseWidgetState
import com.noop.widget.DosesWidgetLive
import com.noop.widget.DosesWidgetModel
import com.noop.widget.WidgetRevision
import java.util.concurrent.CompletableFuture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * doses-134: the app ended at its start. A read of the journal in the background was the first to touch
 * [CoreCompoundPlaces] while the first page was being composed, and that page then read state made after it began.
 *
 * Each test plays that order twice in a process that has touched nothing yet: without the app's start, where the page
 * fails as it did on the phone, and with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ProcessComposeStateTest {
    private val host: Application get() = RuntimeEnvironment.getApplication()
    private val users get() = shadowOf(host.getSystemService(UserManager::class.java))

    /** On a locked phone the app's start stops after the part that every process runs, before any store or radio. */
    @Before fun lockThePhone() {
        users.setUserUnlocked(false)
    }

    @After fun unlockThePhone() {
        users.setUserUnlocked(true)
    }

    @Test fun `a page reads the compounds' places while the journal is read for the first time`() =
        aPageBegunBeforeTheFirstWriteCanRead(PLACES, before = emptyMap<String, Int>(), after = mapOf("caffeine" to 0))

    @Test fun `the doses widget draws while its first model is published`() =
        aPageBegunBeforeTheFirstWriteCanRead(DOSES_WIDGET, before = 1L, after = 2L)

    @Test fun `the other widgets draw while the first push comes in`() =
        aPageBegunBeforeTheFirstWriteCanRead(OTHER_WIDGETS, before = 0, after = 1)

    private fun aPageBegunBeforeTheFirstWriteCanRead(holder: String, before: Any, after: Any) {
        val error = assertThrows(IllegalStateException::class.java) { readInThePageAndAfterIt(holder, appStarted = false) }
        assertTrue(
            "another failure: $error",
            error.message.orEmpty().startsWith("Reading a state that was created after the snapshot was taken"),
        )

        assertEquals("in the page, and after it", listOf(before, after), readInThePageAndAfterIt(holder, appStarted = true))
    }

    private fun readInThePageAndAfterIt(holder: String, appStarted: Boolean): List<Any?> {
        val loader = NewProcessLoader(checkNotNull(javaClass.classLoader))
        val phone = loader.loadClass(NewProcess::class.java.name).getDeclaredConstructor().newInstance() as Phone
        phone.attach(host.baseContext)
        if (appStarted) phone.start()

        val page = Snapshot.takeMutableSnapshot()
        try {
            CompletableFuture.runAsync { phone.write(holder) }.get()
            val inThePage = page.enter { phone.read(holder) }
            return listOf(inThePage, phone.read(holder))
        } finally {
            page.dispose()
        }
    }

    /** What the test asks of a process. The one type of the app's that both sides share, so it names no other. */
    interface Phone {
        fun attach(base: Context)
        fun start()
        fun write(holder: String)
        fun read(holder: String): Any?
    }

    /** Loaded by [NewProcessLoader], so each name in it is a class that nothing has touched. */
    class NewProcess : Phone {
        class App : NoopApplication() {
            fun attach(base: Context) = attachBaseContext(base)
        }

        private val app = App()

        override fun attach(base: Context) = app.attach(base)

        override fun start() = app.onCreate()

        override fun write(holder: String) {
            when (holder) {
                PLACES -> CoreCompoundPlaces.load(generation = 1L, revision = 1L) { """{"places":{"caffeine":0}}""" }
                DOSES_WIDGET -> DosesWidgetLive.publish(model(atMs = 2L))
                OTHER_WIDGETS -> WidgetRevision.bump()
                else -> error(holder)
            }
        }

        override fun read(holder: String): Any? = when (holder) {
            PLACES -> CoreCompoundPlaces.current
            DOSES_WIDGET -> DosesWidgetLive.newest(model(atMs = 1L)).atMs
            OTHER_WIDGETS -> WidgetRevision.read { WidgetRevision.value.intValue }
            else -> error(holder)
        }

        private fun model(atMs: Long) = DosesWidgetModel(
            DoseWidgetState.NONE, tight = "", line1 = "", line2 = "", lineA = "", lineB = "", tapUri = "", atMs = atMs,
        )
    }

    /** Loads the app's own classes again, untouched, as a new process does. Android, Kotlin and Compose stay shared. */
    private class NewProcessLoader(private val shared: ClassLoader) : ClassLoader(shared) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (!name.startsWith("com.noop.") || name == Phone::class.java.name) return super.loadClass(name, resolve)
            return synchronized(this) { findLoadedClass(name) ?: loadAgain(name) }
        }

        private fun loadAgain(name: String): Class<*> {
            val file = shared.getResourceAsStream(name.replace('.', '/') + ".class") ?: throw ClassNotFoundException(name)
            val bytes = file.use { it.readBytes() }
            return defineClass(name, bytes, 0, bytes.size)
        }
    }

    private companion object {
        const val PLACES = "places"
        const val DOSES_WIDGET = "doses widget"
        const val OTHER_WIDGETS = "other widgets"
    }
}
