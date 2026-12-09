package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.DoseEvent
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.PkSnapshotLoader
import com.noop.core.runCatchingCancellable
import java.time.LocalDate
import java.time.ZoneId

/** Caffeine at bedtime from the PK snapshot: null while loading, [Unavailable] when the read fails. */
internal sealed interface CaffeineRead {
    data class Ready(val assessment: com.noop.biohack.CaffeineBedtimeAssessment) : CaffeineRead
    data object Unavailable : CaffeineRead
}

@Composable
internal fun rememberCaffeineAtBedtime(
    day: LocalDate,
    zone: ZoneId,
    extraDoses: List<DoseEvent>,
    vararg keys: Any?,
): CaffeineRead? {
    val context = LocalContext.current
    val state = produceState<CaffeineRead?>(null, day, zone, extraDoses, keys.toList()) {
        value = null
        value = runCatchingCancellable {
            PkSnapshotLoader.create(context).load24hSnapshot(day, zone, extraDoses = extraDoses)
        }.fold(
            // No caffeine in the snapshot is a true zero, not a failed read.
            onSuccess = { snap ->
                CaffeineRead.Ready(
                    snap.caffeineBedtime?.base
                        ?: Pharmacokinetics.assessCaffeineAtBedtimeBateman(emptyList(), snap.plannedBedtimeEpochSec ?: 0L).base,
                )
            },
            onFailure = { CaffeineRead.Unavailable },
        )
    }
    return state.value
}
