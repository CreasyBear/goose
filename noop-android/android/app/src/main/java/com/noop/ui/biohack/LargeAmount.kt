package com.noop.ui.biohack

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.biohack.DoseEvent
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.timesUsual
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreDoseRules
import com.noop.core.CoreGoose
import com.noop.core.runCatchingCancellable
import com.noop.data.GooseStoreGateway
import com.noop.domain.GooseSessionClocks
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseCustomModal
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An amount about to be stored, as a dose or in a program. [onForm] is false for a dose in the tray of Log dose. */
internal data class WeighedDose(
    val spec: PkCompoundSpec, val quantity: DoseQuantity, val name: String = formatConsumerCompoundName(spec.id, spec.name), val onForm: Boolean = true,
)

/** One that is far above the wearer's [usual], by the core's rule. */
internal data class LargeAmount(val compound: String, val typed: DoseQuantity, val usual: DoseQuantity, val times: Double, val onForm: Boolean)

/**
 * Those of [doses] the core calls far above the usual, against the wearer's [recent] doses. Every path that stores an amount
 * asks here. One with nothing to compare it with is not large, and neither is one the core could not answer for: the app
 * asks when it can, and never refuses.
 */
internal suspend fun largeAmounts(doses: List<WeighedDose>, recent: List<DoseEvent>): List<LargeAmount> = doses.mapNotNull { dose ->
    runCatchingCancellable {
        val check = CoreDoseRules.checkAmount(
            dose.spec.id, dose.quantity, recentAmounts(dose.spec.id, recent),
            listOf(dose.spec).filter { ClinicalCatalog.findByIdOrAlias(it.id) == null },
        )
        val unit = check.usualUnit
        val usual = check.usualAmount
        val times = check.multiple
        if (!check.isLarge || unit == null || usual == null || times == null) null
        else LargeAmount(dose.name, dose.quantity, DoseQuantity(usual, DoseUnit.valueOf(unit.name)), times, dose.onForm)
    }.getOrNull()
}

/** The doses of the last 45 days, as Log dose reads them. Empty when they cannot be read. */
private suspend fun recentDoses(context: Context): List<DoseEvent> = withContext(Dispatchers.IO) {
    val now = GooseSessionClocks.current().nowSec()
    runCatchingCancellable { GooseStoreGateway.biohackStoreBlocking(context, "the recent amounts")?.dosesForWindow(now - 45L * 86_400L, now + 86_400L) }.getOrNull().orEmpty()
}

/** Holds a save back while the wearer is asked about its amounts. For every form but Log dose, which keeps its own draft. */
@Stable
internal class AmountQuestion(private val scope: CoroutineScope, private val recent: suspend () -> List<DoseEvent>) {
    var large by mutableStateOf<List<LargeAmount>>(emptyList())
        private set
    private var weighing = false
    private var held: (() -> Unit)? = null

    /** Runs [save] at once when nothing in [doses] is far above the usual, else when the wearer says so. */
    fun beforeSaving(doses: List<WeighedDose>, save: () -> Unit) {
        if (weighing || large.isNotEmpty()) return
        if (doses.isEmpty() || !CoreGoose.available) return save()
        weighing = true
        scope.launch {
            val found = try { largeAmounts(doses, recent()) } finally { weighing = false }
            if (found.isEmpty()) save() else {
                held = save
                large = found
            }
        }
    }

    fun saveAnyway() {
        val save = held
        change()
        save?.invoke()
    }

    fun change() {
        held = null
        large = emptyList()
    }
}

/** The question of one form. [saveLabel] is the words of the button that was tapped, and [onChange] goes back to the amount. */
@Composable
internal fun rememberAmountQuestion(saveLabel: String, onChange: () -> Unit = {}): AmountQuestion {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val question = remember(scope, context) { AmountQuestion(scope) { recentDoses(context) } }
    AskAboutLargeAmounts(question.large, saves = null, logLabel = saveLabel, onLog = question::saveAnyway, onChange = { question.change(); onChange() })
    return question
}

private fun DoseQuantity.typedText(): String = GooseFormatter.amount(amount, unit).text

/**
 * Asked before a dose far above the usual is saved (DOSES-006). It never refuses: [onLog] saves it as it is. Changing it is
 * the main button, and tapping outside does the same. [saves] is the line that says what will be stored.
 */
@Composable
internal fun AskAboutLargeAmounts(large: List<LargeAmount>, saves: String?, logLabel: String, onLog: () -> Unit, onChange: () -> Unit) {
    if (large.isEmpty()) return
    val colors = GooseTheme.colors
    GooseCustomModal(onDismissRequest = onChange) {
        large.forEach { dose ->
            CoreText(dose.compound, role = GooseType.Caption, color = colors.contentSecondary)
            CoreText(GooseFormatter.timesUsual(GooseFormatter.amount(dose.typed.amount, dose.typed.unit), dose.times), role = GooseType.SectionHeading, color = colors.contentPrimary)
            GooseCoreNavRow(title = "Usual", valueText = dose.usual.typedText())
            GooseCoreNavRow(title = "This dose", valueText = dose.typed.typedText())
        }
        saves?.let { CoreText(it, role = GooseType.Caption, color = colors.contentSecondary) }
        CaptureSecondary(logLabel, onClick = onLog, modifier = Modifier.fillMaxWidth())
        CapturePrimary("Change amount", onClick = onChange, modifier = Modifier.fillMaxWidth())
    }
}
