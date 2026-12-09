package com.noop.ui.designsystem

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import kotlin.math.roundToInt

/** A dismissed popup no longer receives the second tap. Keep its old button hit area on the activity. */
internal class UndoTouchGuard(private val anchor: View, private val content: FrameLayout?) {
    private val bounds = Rect()
    private var claimedAt = -1L

    val position = Modifier.onGloballyPositioned { coordinates ->
        val window = coordinates.boundsInWindow()
        val onScreen = IntArray(2).also(anchor::getLocationOnScreen)
        val inWindow = IntArray(2).also(anchor::getLocationInWindow)
        val parent = IntArray(2)
        content?.getLocationOnScreen(parent)
        val dx = onScreen[0] - inWindow[0] - parent[0]
        val dy = onScreen[1] - inWindow[1] - parent[1]
        bounds.set(window.left.roundToInt() + dx, window.top.roundToInt() + dy,
            window.right.roundToInt() + dx, window.bottom.roundToInt() + dy)
    }

    fun claim(action: () -> Unit) {
        val now = android.os.SystemClock.uptimeMillis()
        val interval = ViewConfiguration.getDoubleTapTimeout().toLong()
        if (claimedAt >= 0 && now - claimedAt <= interval) return
        claimedAt = now
        val parent = content
        if (parent != null && !bounds.isEmpty) {
            val shield = View(parent.context)
            var pressed = false
            shield.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            shield.setOnTouchListener { _, event ->
                pressed = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
                if (!pressed && android.os.SystemClock.uptimeMillis() - now >= interval) parent.removeView(shield)
                true
            }
            val layout = FrameLayout.LayoutParams(bounds.width(), bounds.height(), android.view.Gravity.TOP or android.view.Gravity.LEFT)
            layout.leftMargin = bounds.left
            layout.topMargin = bounds.top
            parent.addView(shield, layout)
            shield.postDelayed({ if (!pressed) parent.removeView(shield) }, interval)
        }
        action()
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

@Composable
internal fun rememberUndoTouchGuard(receiptId: String): UndoTouchGuard {
    val anchor = LocalView.current
    val content = LocalContext.current.findHostActivity()?.findViewById<FrameLayout>(android.R.id.content)
    return remember(receiptId, anchor, content) { UndoTouchGuard(anchor, content) }
}
