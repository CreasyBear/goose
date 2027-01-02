package com.noop.ui.device

import android.app.Application
import android.app.Instrumentation
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** One wake time for the phone and the strap. Up to Android 11 alarms at an exact time need no permission. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = Application::class)
class WakeAlarmTest {
    @get:Rule val viewModels = ViewModelStoreRule()
    private lateinit var vm: AppViewModel
    private val wake get() = WakeAlarm(vm)
    private val buzzes get() = WakeAlarm.buzzes(vm.smartAlarmEnabled.value, vm.buzzWhoop4Enabled.value, vm.phoneAlarmEnabled.value)

    @Before fun start() {
        val app = Instrumentation.newApplication(TestBleApplication::class.java, RuntimeEnvironment.getApplication()) as NoopApplication
        vm = ViewModelProvider(viewModels.newStore(), object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        })[AppViewModel::class.java]
        vm.setPhoneAlarmTargetMinutes(6 * 60 + 15)
        vm.setPhoneAlarmWeekdays(setOf(2, 3))
    }

    @Test fun withoutThePhonesAlarmTheStrapBuzzesAtTheWakeTime() {
        wake.turnStrap(true)
        assertTrue(buzzes)
        assertEquals(6 * 60 + 15, vm.smartAlarmMinutes.value)
        assertEquals(setOf(2, 3), vm.smartAlarmWeekdays.value)
    }

    @Test fun theStrapGoesOnBuzzingWhenThePhonesAlarmGoes() {
        assertTrue(wake.turnPhone(true))
        wake.turnStrap(true)
        wake.turnPhone(false)
        assertTrue(buzzes)
        assertEquals(6 * 60 + 15, vm.smartAlarmMinutes.value)
        wake.turnStrap(false)
        assertFalse(buzzes)
    }

    @Test fun thePhonesAlarmDoesNotBringTheStrapsAlong() {
        vm.setBuzzWhoop4Enabled(true)
        assertFalse(buzzes)
        wake.turnPhone(true)
        assertFalse("it stood as off", buzzes)
    }

    @Test fun aDayThatChangesIsTheSameForBoth() {
        wake.turnStrap(true)
        wake.change { vm.setPhoneAlarmDayOverride(2, 5 * 60) }
        assertEquals(mapOf(2 to 5 * 60), vm.smartAlarmDayOverrides.value)
    }
}
