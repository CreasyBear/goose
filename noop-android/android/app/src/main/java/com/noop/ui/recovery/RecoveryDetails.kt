package com.noop.ui.recovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import com.noop.ui.glossary.GooseMethodWorking
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.logicalDayNow
import java.time.LocalDate

/** `Thu 3 Dec`, with the year when it is more than six months from [today]. */
internal fun formatGrammarDay(day: LocalDate, today: LocalDate = logicalDayNow()): String = GooseFormatter.shortDate(day, today)

@Composable
internal fun RecoveryExpandable(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    leadingDotColor: Color? = null,
    trailingText: String? = null,
    initiallyOpen: Boolean = false,
    insideSlab: Boolean = false,
    content: @Composable () -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(initiallyOpen) }
    LaunchedEffect(initiallyOpen) { if (initiallyOpen) open = true }
    Column(
        modifier = if (insideSlab) modifier else modifier.padding(horizontal = GooseSpacing.PageEdge),
    ) {
        GooseRow(
            model = RowSpec(
                mode = RowSpec.Mode.Standard,
                title = title,
                subtitle = subtitle,
                accessory = trailingText?.let { RowSpec.Accessory.Value(it) }
                    ?: RowSpec.Accessory.Value(if (open) "−" else "+"),
            ),
            leading = {},
            trailing = {},
        ) { open = !open }
        if (open) Column(Modifier.fillMaxWidth()) { content() }
    }
}

@Composable
internal fun MethodWorkingDisclosure(working: GooseMethodWorking, modifier: Modifier = Modifier, title: String = working.title) {
    RecoveryExpandable(title = title, subtitle = null, modifier = modifier) {
        GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
            Column(
                Modifier.fillMaxWidth().padding(GooseSpacing.S12),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
            ) {
                CoreText(working.summary, size = 12, color = GooseTheme.tokens.contentSecondary)
                working.rows.forEach { (key, value) ->
                    GooseRow(RowSpec(RowSpec.Mode.Compact, key, accessory = RowSpec.Accessory.Value(value)), {}, {}) {}
                }
            }
        }
    }
}
