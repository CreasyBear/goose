package com.noop.core

import android.content.Context
import com.noop.biohack.pk.PkBodyContext
import com.noop.prefs.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The wearer's body for the PK engine: the one weight and sex every `biohack.*` call sends, so the alcohol curve is
 * modelled on this person instead of a 75 kg body of unstated sex (PK parity spec §1.1).
 *
 * Only the saturable ethanol model reads it. Widmark's factor `r` is 0.68 male, 0.55 female, 0.615 unspecified; the
 * distribution volume is `weight × r`, so the peak depends on both and the clearance rate on sex alone. For a 92 kg man
 * two drinks peak at 0.029 g/dL instead of 0.041, and he is clear about half an hour earlier.
 *
 * The rule is the one `biohack/PkSnapshotLoader.readBodyContext` intends (and the one `data/JournalStore`'s own copy
 * does not even intend: it falls back to "male" outright, which moves BAC by about 10%). The body is the core's
 * ([CoreWearerBody]), where a sex nobody chose is missing:
 * - weight: the latest measured weigh-in, unless the wearer set a manual override in Settings; else the profile weight;
 *   else 75 kg. A weigh-in that is not finite, or not above [MIN_MEASURED_WEIGHT_KG], is dropped before it is used:
 *   the core's `PkBodyContext` initialiser refuses a non-positive one, and a 15 kg reading is a scale in the wrong
 *   unit rather than this wearer.
 * - sex: the sex the wearer chose; else `"unspecified"`. Never `"male"` by default.
 */
object CoreBodyContext {

    /** What the two body keys of a `biohack.*` op carry (`bodyWeightKg`, `bodySex`). */
    data class Body(
        val weightKg: Double,
        val sex: String,
        /** Nobody gave a weight, and [weightKg] is [STANDARD_WEIGHT_KG]. */
        val isWeightAssumed: Boolean = false,
    ) {
        /** The weight for the core: null when nobody gave one. The core then takes its own standard and says so beside the level. */
        val givenWeightKg: Double? get() = weightKg.takeUnless { isWeightAssumed }

        /** The same body for the phone's own curves. [of] is the way back, and neither loses that the weight was assumed. */
        fun forCurves(): PkBodyContext = PkBodyContext(weightKg, sex, isWeightAssumed)

        companion object {
            fun of(body: PkBodyContext): Body = Body(body.weightKg, body.sex, body.isWeightAssumed)
        }
    }

    /** What the phone's own curves take when the body could not be read. */
    val UNREAD: PkBodyContext = resolve(null, null, manualWeightOverride = false, latestWeighInKg = null).forCurves()

    /** The core's `PkBodyContext.standard`: what every call sent before these keys existed. */
    const val STANDARD_WEIGHT_KG: Double = 75.0

    /**
     * The lowest measured weigh-in taken for this wearer's body, in kg, the floor the iPhone's own weight readers
     * use. A scale read in stone or pounds, a child stepping on it or a pet on the mat all land under it, and a
     * silently wrong weight moves the alcohol curve by the whole ratio of the two bodies; the profile's own weight
     * is the better answer there. A weight the wearer typed in Settings is not filtered by this - it is a
     * statement, not a reading, and `ProfileStore` clamps it to 30 kg already.
     */
    const val MIN_MEASURED_WEIGHT_KG: Double = 20.0
    const val UNSPECIFIED_SEX: String = "unspecified"

    /**
     * The rule itself, over values the caller has already read. Pure: no context, no store, no clock.
     *
     * @param profileWeightKg the wearer's weight in Settings, or null when there is no profile.
     * @param profileSex the wearer's sex in Settings; null or blank gives [UNSPECIFIED_SEX].
     * @param manualWeightOverride true when the wearer typed a weight in Settings, which wins over any weigh-in.
     * @param latestWeighInKg the newest measured weigh-in, or null when there is none (or the core did not answer).
     *   Ignored at or below [MIN_MEASURED_WEIGHT_KG], as the iPhone's own weight readers ignore it.
     */
    fun resolve(
        profileWeightKg: Double?,
        profileSex: String?,
        manualWeightOverride: Boolean,
        latestWeighInKg: Double?,
    ): Body {
        val profileWeight = profileWeightKg?.takeIf { it.isFinite() && it > 0.0 }
        val measured = if (manualWeightOverride) {
            null
        } else {
            latestWeighInKg?.takeIf { it.isFinite() && it > MIN_MEASURED_WEIGHT_KG }
        }
        // With a weight typed in Settings, `measured` is null, so the typed one wins.
        val given = measured ?: profileWeight
        return Body(given ?: STANDARD_WEIGHT_KG, profileSex?.takeIf { it.isNotBlank() } ?: UNSPECIFIED_SEX, isWeightAssumed = given == null)
    }

    /**
     * The same rule over the live sources `PkSnapshotLoader` reads: the wearer's profile, and `body.snapshot`'s weigh-in
     * series for the measured weight (the newest `weighIns` entry, else the newest daily `weight`). Each read is caught:
     * a core that is not running, or is refusing calls while its store latch is set, simply leaves the profile weight.
     *
     * Runs on [Dispatchers.IO]: it touches SharedPreferences and JNI.
     */
    suspend fun forPk(context: Context): Body = forPk(context, ::latestWeighInKg)

    /** The same with the measured weight injected, so a test drives the rule without the core's library. */
    internal suspend fun forPk(context: Context, measuredWeightKg: (Context) -> Double?): Body =
        withContext(Dispatchers.IO) { blocking(context, measuredWeightKg) }

    /** [forPk] for a caller that is off the main thread already. */
    internal fun blocking(context: Context, measuredWeightKg: (Context) -> Double? = ::latestWeighInKg): Body {
        val manualWeightOverride = ProfileStore.from(context).manualWeightOverride
        // The weigh-in is read first: it opens the store that the body is in.
        val measured = if (manualWeightOverride) null else com.noop.core.runCatchingCancellable { measuredWeightKg(context) }.getOrNull()
        com.noop.core.runCatchingCancellable { CoreRead.open(context) }
        val body = CoreWearerBody.read()
        return resolve(body?.weightKg, body?.sex, manualWeightOverride, measured)
    }

    /**
     * The newest weigh-in the core holds, over the same 90-day window `PkSnapshotLoader` asks for.
     *
     * The session is opened first, as the loader's own source does (`AndroidPkTelemetrySource.ensureCoreOpen`): on a
     * cold path where the core is loaded but no session is open, `CoreBody.snapshot` answers null and this resolver
     * would fall back to the profile weight where the loader read the weigh-in - two weights for one wearer on one
     * screen.
     */
    private fun latestWeighInKg(context: Context): Double? {
        runCatching { CoreRead.open(context) }
        val snapshot = CoreBody.snapshot(context, days = 90, comparisonDays = 30) ?: return null
        val latestWeighIn = snapshot.weighIns.maxByOrNull { it.takenAt ?: 0L }?.value
        val latestDayWeight = snapshot.weight.maxByOrNull { it.day }?.value
        return latestWeighIn ?: latestDayWeight
    }
}
