package com.noop.prefs

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The purge of rows with impossible times is done only when a pass after another start of the phone finds none. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class TsHealMarkTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun aPurgeIsLookedAtAgainAfterTheNextStartOfThePhone() {
        assertTrue("a new store", NoopPrefs.tsHealDue(ctx, boot = 7))
        NoopPrefs.noteTsHeal(ctx, purged = 40, boot = 7)
        assertFalse("once in each start", NoopPrefs.tsHealDue(ctx, boot = 7))
        assertTrue("the phone died before the store was synced, or not: nobody knows", NoopPrefs.tsHealDue(ctx, boot = 8))
        NoopPrefs.noteTsHeal(ctx, purged = 0, boot = 8)
        assertFalse(NoopPrefs.tsHealDue(ctx, boot = 9))
    }

    @Test fun aStrapWithAWanderingClockAsksForAnotherPassAtOnce() {
        NoopPrefs.noteTsHeal(ctx, purged = 0, boot = 3)
        NoopPrefs.setTsHealPending(ctx, true)
        assertTrue(NoopPrefs.tsHealDue(ctx, boot = 3))
    }
}
