package com.noop.ui.goose

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel

internal enum class GooseShortcut { Food, Dose, Ecg, Today }

internal fun parseGooseShortcut(uri: String?): GooseShortcut? = when (uri) {
    "goose://shortcut/food" -> GooseShortcut.Food
    "goose://shortcut/dose" -> GooseShortcut.Dose
    "goose://shortcut/ecg" -> GooseShortcut.Ecg
    "goose://shortcut/today" -> GooseShortcut.Today
    else -> null
}

internal class GooseDeepLinkBus(private val savedState: SavedStateHandle) : ViewModel() {
    private companion object {
        const val PENDING = "pendingGooseShortcut"
    }

    val pending = savedState.getStateFlow<GooseShortcut?>(PENDING, null)

    fun accept(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val shortcut = parseGooseShortcut(intent.dataString) ?: return
        savedState[PENDING] = shortcut
    }

    fun consume(shortcut: GooseShortcut): Boolean {
        if (pending.value != shortcut) return false
        savedState[PENDING] = null
        return true
    }
}
