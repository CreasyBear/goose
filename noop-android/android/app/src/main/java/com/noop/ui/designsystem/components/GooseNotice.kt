package com.noop.ui.designsystem.components

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberUndoTouchGuard
import kotlinx.coroutines.delay

private const val NOTICE_STAYS_MS = 5_000L

/**
 * What just happened, with one Undo for everything that one tap did. The twin of `GooseNotice.swift`.
 *
 * Put it at the bottom of the shell, straight above the dock and as wide as the screen: it brings its own margins, and the
 * page fades to black above it. It covers content and never moves it. Never for an error, never for advice.
 *
 * - [detail]: what changed, and where Undo is after this. The caller gives both, from the formatter.
 * - [undo]: runs once, also when it is tapped twice. When it could not put everything back, show another notice that says
 *   so, with no [undo].
 * - [gone]: called once, 5 seconds after these words appeared, also while an Undo runs.
 *
 * Two taps can give the same words, so give each notice an identity of its own: `key(operation) { GooseNotice(…) }`.
 */
@Composable
fun GooseNotice(
    title: String,
    gone: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    undo: GooseAction? = null,
) {
    val latestGone by rememberUpdatedState(gone)
    // Time since the phone started: no clock setting moves it, and turning the phone does not start it again.
    val since = rememberSaveable(title, detail) { SystemClock.elapsedRealtime() }
    LaunchedEffect(since) {
        delay((since + NOTICE_STAYS_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        latestGone()
    }
    var undone by remember(title, detail) { mutableStateOf(false) }
    // The notice may be gone before the second tap of two lands. The guard keeps that tap off the page under it.
    val guard = rememberUndoTouchGuard(title)
    val page = GooseTheme.tokens.page
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(GooseSpacing.S24).background(Brush.verticalGradient(listOf(page.copy(alpha = 0f), page))))
        Box(
            Modifier
                .fillMaxWidth()
                .background(page)
                .pointerInput(Unit) {}
                .padding(start = GooseSpacing.S16, end = GooseSpacing.S16, bottom = GooseSpacing.S16)
                .then(guard.position),
        ) {
            GooseNoticeBox(
                undo = undo?.let { action ->
                    action.copy(run = {
                        if (!undone) {
                            undone = true
                            guard.claim(action.run)
                        }
                    })
                },
                working = undone,
            ) {
                GooseText(title, GooseType.RowTitle)
                if (detail != null) GooseText(detail, GooseType.Detail)
            }
        }
    }
}

/** The box of a notice: its words, and Undo at the right. */
@Composable
internal fun GooseNoticeBox(
    undo: GooseAction?,
    modifier: Modifier = Modifier,
    working: Boolean = false,
    undoModifier: Modifier = Modifier,
    words: @Composable ColumnScope.() -> Unit,
) {
    val tokens = GooseTheme.tokens
    val shape = RoundedCornerShape(GooseRadius.cardCorner)
    Row(
        modifier
            .fillMaxWidth()
            .shadow(16.dp, shape)
            .background(tokens.pressed, shape)
            // A tap beside Undo stops here and does not reach the page.
            .pointerInput(Unit) {}
            .padding(GooseSpacing.S16),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            content = words,
        )
        if (undo != null) {
            GooseButton(action = undo, kind = GooseButtonKind.Quiet, modifier = undoModifier, icon = GooseIcon.Undo, working = working)
        }
    }
}
