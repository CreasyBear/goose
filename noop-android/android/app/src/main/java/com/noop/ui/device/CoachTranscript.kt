package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.noop.ai.ChatMsg
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.buildCoachChartTracePoints
import com.noop.ui.today.formatEvidenceSummary
import java.util.Locale

@Composable
internal fun CoachTurnItem(
    msg: ChatMsg,
    isLastAssistant: Boolean,
    sending: Boolean,
    canDeepen: Boolean,
    followUps: List<String>,
    onStop: () -> Unit,
    onRegenerate: () -> Unit,
    onDeepen: () -> Unit,
    onFollowUp: (String) -> Unit,
    onConfirmReceipt: (String) -> Unit,
    onEditReceipt: (ChatMsg.Saved) -> Unit,
    onForgetReceipt: (String) -> Unit,
) {
    if (msg.role == "user") {
        CoachUserTurn(text = msg.text)
    } else {
        CoachAssistantTurn(
            msg = msg,
            isLastAssistant = isLastAssistant,
            sending = sending,
            canDeepen = canDeepen,
            followUps = followUps,
            onStop = onStop,
            onRegenerate = onRegenerate,
            onDeepen = onDeepen,
            onFollowUp = onFollowUp,
            onConfirmReceipt = onConfirmReceipt,
            onEditReceipt = onEditReceipt,
            onForgetReceipt = onForgetReceipt,
        )
    }
}

@Composable
private fun CoachUserTurn(text: String) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S12)) {
        Text("YOU", style = GooseType.Overline.copy(color = tokens.contentTertiary))
        Spacer(Modifier.height(GooseSpacing.S4))
        Text(text = text, style = GooseType.Body.copy(color = tokens.contentPrimary))
    }
    GooseHairlineDivider()
}

@Composable
private fun CoachAssistantTurn(
    msg: ChatMsg,
    isLastAssistant: Boolean,
    sending: Boolean,
    canDeepen: Boolean,
    followUps: List<String>,
    onStop: () -> Unit,
    onRegenerate: () -> Unit,
    onDeepen: () -> Unit,
    onFollowUp: (String) -> Unit,
    onConfirmReceipt: (String) -> Unit,
    onEditReceipt: (ChatMsg.Saved) -> Unit,
    onForgetReceipt: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var evidenceExpanded by remember(msg.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge),
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            Text(
                text = (msg.gotInTouch?.takeIf { it.isNotBlank() } ?: "Private Coach").uppercase(Locale.US),
                style = GooseType.Overline.copy(color = tokens.contentTertiary),
            )
            if (msg.text.isNotBlank()) {
                CoachMarkdownText(text = msg.text)
            } else if (isLastAssistant && sending) {
                Text("Thinking…", style = GooseType.Caption.copy(color = tokens.contentTertiary))
            }
        }

        msg.chart?.let { CoachInlineTrace(chart = it) }
        msg.card?.let { CoachInlineSummary(card = it) }

        if (msg.saved.isNotEmpty()) {
            GooseSection(title = "Memory receipt", showBottomRule = false) {
                msg.saved.forEachIndexed { idx, saved ->
                    if (idx > 0) GooseHairlineDivider()
                    Text(
                        text = saved.line.ifBlank { saved.text },
                        style = GooseType.Caption.copy(color = tokens.contentPrimary),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        if (!saved.confirmed) {
                            GooseTextDoor(text = "Confirm", onClick = { onConfirmReceipt(saved.id) })
                        }
                        GooseTextDoor(text = "Edit", onClick = { onEditReceipt(saved) })
                        GooseTextDoor(text = "Forget", onClick = { onForgetReceipt(saved.id) })
                    }
                }
            }
        }

        if (msg.evidence.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge)) {
                GooseRecordRow(
                    title = formatEvidenceSummary(msg.evidence, msg.evidenceHeader),
                    expanded = evidenceExpanded,
                    onClick = { evidenceExpanded = !evidenceExpanded },
                )
                if (evidenceExpanded) {
                    Text(
                        text = msg.evidence.joinToString(" · "),
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                }
            }
        }

        if (isLastAssistant) {
            Row(
                modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (sending) {
                    GooseTextDoor(text = "Stop", onClick = onStop)
                } else {
                    GooseTextDoor(text = "Regenerate", onClick = onRegenerate)
                    if (canDeepen) GooseTextDoor(text = "Closer look", onClick = onDeepen)
                }
            }
            if (followUps.isNotEmpty()) {
                GooseSection(title = "Follow up", showBottomRule = false) {
                    followUps.forEachIndexed { idx, prompt ->
                        if (idx > 0) GooseHairlineDivider()
                        GooseRecordRow(title = prompt, subtitleMaxLines = 2, onClick = { onFollowUp(prompt) })
                    }
                }
            }
        }
    }
    GooseHairlineDivider()
}

@Composable
private fun CoachInlineTrace(chart: ChatMsg.Chart) {
    val tokens = GooseTheme.tokens
    val tracePoints = remember(chart.points) { buildCoachChartTracePoints(chart.points) }
    val minVal = remember(chart.lo, tracePoints) {
        (chart.lo.takeIf { it.isFinite() } ?: tracePoints.minOfOrNull { it.second } ?: 0.0).toFloat()
    }
    val maxVal = remember(chart.hi, tracePoints, minVal) {
        val raw = (chart.hi.takeIf { it.isFinite() } ?: tracePoints.maxOfOrNull { it.second } ?: (minVal + 1f).toDouble()).toFloat()
        raw.coerceAtLeast(minVal + 1f)
    }
    val traceColor = when (chart.kind.lowercase(Locale.US)) {
        "charge", "recovery" -> tokens.signalRecoveryHigh
        "effort", "strain" -> tokens.signalStrain
        "sleep", "rest" -> tokens.signalSleep
        else -> tokens.contentPrimary
    }
    GooseSection(
        title = chart.title.ifBlank { "Metric trace" },
        trailingDoor = if (tracePoints.isNotEmpty()) "${tracePoints.size} pts" else null,
        showBottomRule = false,
    ) {
        if (tracePoints.size >= 2) {
            GooseLiveWaveform(
                samples = tracePoints.map { it.second.toFloat() },
                color = traceColor,
                capacity = tracePoints.size,
                range = minVal..maxVal,
            )
        } else {
            Text("Insufficient points to plot", style = GooseType.Caption.copy(color = tokens.contentTertiary))
        }
    }
}

@Composable
private fun CoachInlineSummary(card: ChatMsg.Card) {
    val tokens = GooseTheme.tokens
    GooseSection(
        title = card.title.ifBlank { "Metric summary" },
        trailingDoor = card.value.takeIf { it.isNotBlank() },
        showBottomRule = false,
    ) {
        card.caption?.takeIf { it.isNotBlank() }?.let { caption ->
            Text(caption, style = GooseType.Caption.copy(color = tokens.contentSecondary))
            if (card.rows.isNotEmpty()) Spacer(Modifier.height(GooseSpacing.S8))
        }
        card.rows.forEachIndexed { idx, (label, value) ->
            GooseKeyValueRow(key = label, value = value, showRule = idx < card.rows.lastIndex)
        }
    }
}

private sealed class CoachMarkdownBlock {
    data object Blank : CoachMarkdownBlock()
    data class Heading(val text: AnnotatedString, val small: Boolean) : CoachMarkdownBlock()
    data class Bullet(val text: AnnotatedString) : CoachMarkdownBlock()
    data class Paragraph(val text: AnnotatedString) : CoachMarkdownBlock()
}

@Composable
private fun CoachMarkdownText(text: String) {
    val tokens = GooseTheme.tokens
    val blocks = remember(text, tokens.contentPrimary) {
        text.replace("\r\n", "\n").split("\n").map { raw ->
            val line = raw.trimEnd()
            when {
                line.isBlank() -> CoachMarkdownBlock.Blank
                line.startsWith("### ") -> CoachMarkdownBlock.Heading(formatCoachInlineMarkdown(line.removePrefix("### "), tokens), small = true)
                line.startsWith("## ") -> CoachMarkdownBlock.Heading(formatCoachInlineMarkdown(line.removePrefix("## "), tokens), small = false)
                line.startsWith("# ") -> CoachMarkdownBlock.Heading(formatCoachInlineMarkdown(line.removePrefix("# "), tokens), small = false)
                line.startsWith("- ") || line.startsWith("* ") -> CoachMarkdownBlock.Bullet(formatCoachInlineMarkdown(line.drop(2), tokens))
                else -> CoachMarkdownBlock.Paragraph(formatCoachInlineMarkdown(line, tokens))
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        blocks.forEach { block ->
            when (block) {
                CoachMarkdownBlock.Blank -> Spacer(Modifier.height(GooseSpacing.S4))
                is CoachMarkdownBlock.Heading -> Text(
                    text = block.text,
                    style = (if (block.small) GooseType.RowTitle else GooseType.HeaderTitle).copy(color = tokens.contentPrimary),
                )
                is CoachMarkdownBlock.Bullet -> Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    Text("•", style = GooseType.Body.copy(color = tokens.contentSecondary))
                    Text(block.text, style = GooseType.Body.copy(color = tokens.contentPrimary), modifier = Modifier.weight(1f))
                }
                is CoachMarkdownBlock.Paragraph -> Text(block.text, style = GooseType.Body.copy(color = tokens.contentPrimary))
            }
        }
    }
}

private fun formatCoachInlineMarkdown(line: String, tokens: GooseTokens): AnnotatedString = buildAnnotatedString {
    var i = 0
    val n = line.length
    while (i < n) {
        when {
            line.startsWith("**", i) -> {
                val end = line.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = tokens.contentPrimary)) { append(line.substring(i + 2, end)) }
                    i = end + 2
                } else {
                    append(line[i]); i++
                }
            }
            line[i] == '`' -> {
                val end = line.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontFamily = GooseType.TabularSmall.fontFamily, color = tokens.contentPrimary)) { append(line.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    append(line[i]); i++
                }
            }
            line[i] == '*' && (i == 0 || line[i - 1].isWhitespace()) -> {
                val end = line.indexOf('*', i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = tokens.contentPrimary)) { append(line.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    append(line[i]); i++
                }
            }
            else -> {
                append(line[i])
                i++
            }
        }
    }
}
