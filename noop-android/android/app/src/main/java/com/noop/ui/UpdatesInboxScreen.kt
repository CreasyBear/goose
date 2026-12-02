package com.noop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.core.ActivitySuggestions
import com.noop.core.activityReaderScopes

/**
 * Shared activity-suggestion snapshot and submission helpers retained in `com.noop.ui`
 * for native Goose activity confirmation flows after retiring legacy `UpdatesInboxScreen`.
 */
@Composable
internal fun ActivitySuggestions.collectCurrentSnapshot(resumes: Int = 0): ActivitySuggestions.Snapshot? {
    val lifecycleOwner = LocalLifecycleOwner.current
    val live by activityReaderScopes.collectAsStateWithLifecycle(initialValue = null, lifecycleOwner = lifecycleOwner)
    val snapshot by result.collectAsStateWithLifecycle(lifecycleOwner = lifecycleOwner)
    LaunchedEffect(this, lifecycleOwner, live, resumes) {
        reloadActivitySuggestionsWhenStarted(
            lifecycle = lifecycleOwner.lifecycle,
            hasScope = live != null,
            reload = ::reload,
        )
    }
    return snapshot?.takeIf { it.scope == live }
}

internal suspend fun reloadActivitySuggestionsWhenStarted(
    lifecycle: Lifecycle,
    hasScope: Boolean,
    reload: suspend () -> Unit,
) {
    if (!hasScope) return
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        reload()
    }
}

internal class ActivitySubmission {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    suspend fun submit(onSaved: () -> Unit, write: suspend () -> ActivitySuggestions.Outcome) {
        if (busy) return
        busy = true
        error = null
        try {
            val outcome = write()
            if (outcome.accepted) onSaved() else error = outcome.message
        } finally {
            busy = false
        }
    }
}
