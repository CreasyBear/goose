package com.noop.ui.goose

import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.biohack.IntakeUndoHost
import com.noop.ui.biohack.UndoableCommitReceipt
import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.YearMonth

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class DoseCorrectionStateTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val compose = createComposeRule()

    @Test fun undoSecondTapStaysOnToday() {
        val receipt = UndoableCommitReceipt("R", "2026-12-02", System.currentTimeMillis(),
            summaryLabel = "Logged caffeine", insertedDoseIds = listOf("D"), insertedFoodIds = emptyList())
        var count = 4
        var underlying = 0
        lateinit var root: View
        compose.setContent {
            root = LocalView.current.rootView
            var offered by remember { mutableStateOf(true) }
            GooseTheme {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().clickable { underlying++ }) { Text("Daytime Stress") }
                    if (offered) IntakeUndoHost(receipt, false, onUndo = { count--; offered = false }, onExpired = {})
                }
            }
        }
        val center = compose.onNodeWithText("UNDO").fetchSemanticsNode().boundsInWindow.center
        fun tap() = compose.runOnIdle {
            val t = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(t, t, action, center.x, center.y, 0)
                root.dispatchTouchEvent(event)
                event.recycle()
            }
        }
        tap()
        tap()
        compose.runOnIdle { assertEquals(3, count); assertEquals(0, underlying) }
        org.robolectric.shadows.ShadowLooper.idleMainLooper(ViewConfiguration.getDoubleTapTimeout().toLong() + 1,
            java.util.concurrent.TimeUnit.MILLISECONDS)
        tap()
        compose.runOnIdle { assertEquals(1, underlying) }
    }
}
