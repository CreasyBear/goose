package com.noop.ui.goals

import android.content.Context
import com.noop.core.CoreGoalEditor
import com.noop.core.CoreGoalOnboarding
import com.noop.core.CoreGoals
import com.noop.core.CoreLongTermGoals
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Every goal read and write the Goals page makes, one call per core op. The page only talks to the core through
 * this seam, so a test can hand it synthetic core answers; [CoreGoalsBridge] runs each blocking JNI call on IO.
 */
interface GoalsBridge {
    suspend fun snapshot(): CoreGoals.Output?
    suspend fun setup(): CoreGoals.Setup?
    suspend fun addPeriodGoal(metric: String, period: String, target: Double, threshold: Double?): CoreGoals.Change
    suspend fun changePeriodGoal(id: String, action: String, target: Double? = null): CoreGoals.Change
    suspend fun saveDaily(slot: CoreGoals.DailySlot, value: Double, showsAsRing: Boolean): CoreGoals.Change
    suspend fun turnOffDaily(slot: String): CoreGoals.Change
    suspend fun toggleAction(actionId: String, day: String): CoreGoals.Change
    suspend fun setMotivation(enabled: Boolean): CoreGoals.Change
    suspend fun catalog(): CoreLongTermGoals.Catalog?
    suspend fun ltDraft(state: CoreLongTermGoals.State, action: String): CoreLongTermGoals.Draft?
    suspend fun ltCreate(state: CoreLongTermGoals.State, replacing: String?, keepBoth: Boolean, riskReason: String?): CoreLongTermGoals.Created
    suspend fun changeLongTerm(id: String, action: String): CoreGoals.Change
    suspend fun journey(id: String): CoreLongTermGoals.Journey?
    suspend fun onboarding(draft: CoreGoalOnboarding.Draft, op: String? = null, to: String? = null,
                           acknowledging: Boolean = false, replacing: String? = null): CoreGoalOnboarding.State?
    suspend fun editor(id: String, draft: CoreGoalEditor.Draft?, op: String? = null, to: String? = null,
                       acknowledging: Boolean = false, replacing: String? = null): CoreGoalEditor.State?
}

/** The production seam: the shared core, off the main thread. */
class CoreGoalsBridge(private val context: Context) : GoalsBridge {
    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
    private suspend fun dismissed() = dismissedTrainingWorkouts(context)
    private fun weightKg() = ProfileStore.from(context).weightKg

    override suspend fun snapshot() = io { CoreGoals.snapshot(context, dismissed()) }
    override suspend fun setup() = io { CoreGoals.setup(context, dismissed()) }
    override suspend fun addPeriodGoal(metric: String, period: String, target: Double, threshold: Double?) =
        io { CoreGoals.addPeriodGoal(metric, period, target, threshold) }
    override suspend fun changePeriodGoal(id: String, action: String, target: Double?) =
        io { CoreGoals.changePeriodGoal(id, action, target) }
    override suspend fun saveDaily(slot: CoreGoals.DailySlot, value: Double, showsAsRing: Boolean) =
        io { CoreGoals.saveDaily(slot.slot, value, slot.runs ?: "ongoing", slot.endsOn, slot.weekdays, showsAsRing) }
    override suspend fun turnOffDaily(slot: String) = io { CoreGoals.turnOffDaily(slot) }
    override suspend fun toggleAction(actionId: String, day: String) = io { CoreGoals.toggleAction(actionId, day) }
    override suspend fun setMotivation(enabled: Boolean) = io { CoreGoals.changeMotivation(enabled = enabled) }
    override suspend fun catalog() = io { CoreLongTermGoals.catalog(context, dismissed()) }
    override suspend fun ltDraft(state: CoreLongTermGoals.State, action: String) =
        io { CoreLongTermGoals.draft(context, dismissed(), state, action) }
    override suspend fun ltCreate(state: CoreLongTermGoals.State, replacing: String?, keepBoth: Boolean, riskReason: String?) =
        io { CoreLongTermGoals.create(context, dismissed(), state, replacing, keepBoth, riskReason) }
    override suspend fun changeLongTerm(id: String, action: String) = io { CoreLongTermGoals.change(id, action) }
    override suspend fun journey(id: String) = io { CoreLongTermGoals.journey(context, dismissed(), id) }
    override suspend fun onboarding(draft: CoreGoalOnboarding.Draft, op: String?, to: String?, acknowledging: Boolean, replacing: String?) =
        io { CoreGoalOnboarding.run(draft, weightKg(), op, to, acknowledging, replacing) }
    override suspend fun editor(id: String, draft: CoreGoalEditor.Draft?, op: String?, to: String?, acknowledging: Boolean, replacing: String?) =
        io { CoreGoalEditor.run(id, draft, weightKg(), op, to, acknowledging, replacing) }
}
