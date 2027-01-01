package com.noop.ui.twin

import androidx.compose.runtime.Immutable

/**
 * What the page draws for the twin when it places the goose itself (`TodayHeroTwinHost(pagePlacesWhisperAndCoach =
 * true)`): the whisper the twin is showing, and its coach toggle. The twin still times both; the page only draws them.
 * [None] when the twin draws them itself.
 */
@Immutable
internal data class TwinPageExtras(
    /** The whisper's words while one shows, else null. */
    val whisper: String? = null,
    /** A combo whisper (caption style, up to two lines in the twin) rather than the honk line. */
    val whisperIsCombo: Boolean = false,
    /** The coach toggle, exactly when the twin would show it; null when it would not. */
    val coach: TwinPageCoach? = null,
) {
    companion object {
        val None = TwinPageExtras()
    }
}

/** The three arguments `GooseTwinCoachBubblePill` takes. */
@Immutable
internal data class TwinPageCoach(
    val expanded: Boolean,
    val hasConfounderAlert: Boolean,
    val onToggle: () -> Unit,
)
