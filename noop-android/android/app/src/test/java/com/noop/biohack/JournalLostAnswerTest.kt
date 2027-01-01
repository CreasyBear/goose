package com.noop.biohack

import android.app.Application
import com.noop.core.CoreBiohack
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class JournalLostAnswerTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @After
    fun forget() {
        BiohackStoreProvider.startOver()
        CoreBiohack.callSeam = null
    }

    /** An answer that was lost is no word about the file (`data-18`). Whoever asks next opens it, and the card goes. */
    @Test
    fun aJournalWhoseAnswerWasLostIsAskedAgainByItself() {
        FakeCoreBiohackSeam.install()
        val core = checkNotNull(CoreBiohack.callSeam)
        var isLost = true
        CoreBiohack.callSeam = { op, args ->
            when {
                op == "biohack.ensureSchema" && isLost -> """{"cut":"off"}"""
                op == "biohack.journalHold" ->
                    """{"page":"Dose journal","title":"Journal not opened","message":"","choices":[],"outsideTitle":"","outsideMessage":""}"""
                else -> core(op, args)
            }
        }
        val shut = BiohackStoreProvider.door(app)
        assertEquals("Journal not opened", (shut as JournalDoor.Shut).hold.title)
        assertTrue(shut.hold.opensByItself)

        isLost = false
        assertTrue(BiohackStoreProvider.door(app) is JournalDoor.Open)
        assertNull(BiohackStoreProvider.journalHold.value)
    }
}
