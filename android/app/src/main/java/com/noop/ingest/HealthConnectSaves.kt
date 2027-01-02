package com.noop.ingest

import android.content.Context
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs

/**
 * What goes out to Health Connect, by what it is about, in the order a page names it. [permissions] is all that a group needs. Each
 * lets its own records out, whatever is not allowed beside it, except those in [followers]: they go only after another one.
 */
enum class HealthConnectGroup(internal val permissions: Set<String>, internal val followers: Set<String> = emptySet()) {
    Recovery(HealthConnectWriter.RECOVERY_PERMISSIONS),
    Sleep(HealthConnectWriter.SLEEP_PERMISSIONS),
    Workouts(
        HealthConnectWriter.EXERCISE_PERMISSIONS,
        followers = HealthConnectWriter.EXERCISE_PERMISSIONS - HealthConnectWriter.WORKOUT_PERMISSION,
    ),
    Vo2Max(HealthConnectWriter.VO2MAX_PERMISSIONS),
    Meals(FoodHealthConnect.WRITE),
}

/** How much of one group goes out. */
enum class HealthConnectShare {
    /** Its setting is off. */
    Off,

    /** Its setting is on, and Health Connect allows none of it. */
    NotAllowed,
    Part,
    All,

    /** Its setting is on, and Health Connect gave no answer. The next save asks again and can get through. */
    Unknown;

    val goesOut: Boolean get() = this == Part || this == All || this == Unknown
}

/**
 * What Goose saves to Health Connect now, group by group. The one answer to that: the page shows it, and [FoodHealthConnect.wrote]
 * saves by it. [HealthConnectWriter] tries each kind of record on its own, so Health Connect decides there by the same permissions.
 *
 * Two settings stand behind it: one for the meals, and one for all the rest, "the body".
 */
data class HealthConnectSaves(private val shares: Map<HealthConnectGroup, HealthConnectShare>) {
    operator fun get(group: HealthConnectGroup): HealthConnectShare = shares.getValue(group)

    /** The groups of which something goes out. */
    val going: List<HealthConnectGroup> = HealthConnectGroup.entries.filter { this[it].goesOut }
    val goesOut: Boolean get() = going.isNotEmpty()
    val bodyGoesOut: Boolean get() = going.any { it != HealthConnectGroup.Meals }
    val bodyIsOn: Boolean get() = this[HealthConnectGroup.Recovery] != HealthConnectShare.Off

    /** The groups that are switched on with [share]. VO2 max is not among them: Goose asks for it once and takes no for an answer. */
    fun heldBack(share: HealthConnectShare): List<HealthConnectGroup> =
        HealthConnectGroup.entries.filter { it != HealthConnectGroup.Vo2Max && this[it] == share }

    companion object {
        /** From the two settings and from [allowed], or null when Health Connect gave no answer. That is not the same as nothing. */
        fun of(bodyIsOn: Boolean, mealsAreOn: Boolean, allowed: Set<String>?) = HealthConnectSaves(
            HealthConnectGroup.entries.associateWith { group ->
                val isOn = if (group == HealthConnectGroup.Meals) mealsAreOn else bodyIsOn
                when {
                    !isOn -> HealthConnectShare.Off
                    allowed == null -> HealthConnectShare.Unknown
                    allowed.containsAll(group.permissions) -> HealthConnectShare.All
                    (group.permissions - group.followers).any { it in allowed } -> HealthConnectShare.Part
                    else -> HealthConnectShare.NotAllowed
                }
            },
        )

        /** With the settings as they are stored at this moment. */
        fun of(context: Context, allowed: Set<String>?) =
            of(NoopPrefs.hcWriteback(context), FoodHealthConnect.writeEnabled(context), allowed)

        /** What Health Connect allows at this moment, or null when it gives no answer. */
        suspend fun allowed(context: Context): Set<String>? =
            runCatchingCancellable { HealthConnectImporter.client(context).permissionController.getGrantedPermissions() }.getOrNull()

        suspend fun now(context: Context): HealthConnectSaves = of(context, allowed(context))
    }
}
