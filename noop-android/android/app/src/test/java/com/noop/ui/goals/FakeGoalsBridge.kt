package com.noop.ui.goals

import com.noop.core.CoreGoalEditor
import com.noop.core.CoreGoalOnboarding
import com.noop.core.CoreGoals
import com.noop.core.CoreLongTermGoals
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject

/** Synthetic `goals.*` answers in the shapes `CoreGoals.swift` / `CoreLongTermGoals.swift` encode; all values invented. */
object GoalsFixtures {
    val SNAPSHOT = """{
      "period":[{"id":"p1","metric":"workouts","period":"week","status":"active","target":4,"periodStart":"2026-12-07",
        "periodDays":["2026-12-07","2026-12-08"],"todayIndex":1,"daysLeft":5,"current":2,"periodTarget":4,"fraction":0.5,
        "paceFraction":0.3,"remaining":2,"requiredPerDay":1,"state":"onTrack","history":[{"periodStart":"2026-11-30","target":4,"value":4,"outcome":"achieved"},
        {"periodStart":"2026-11-23","target":4,"value":2,"outcome":"missed"}],"counted":[{"id":"w1","day":"2026-12-07",
        "title":"Morning run","value":1,"isManual":false}],"aggregation":"count","step":1,"rangeLow":1,"rangeHigh":14,
        "currentStreak":2,"bestStreak":5}],
      "longTerm":[{"id":"00000000-0000-0000-0000-000000000001","title":"Run a 10k","status":"active","health":"onTrack",
        "progress":0.4,"reason":"Three runs a week keeps it on course.","nextAction":"Long run on Sunday","kind":"run"}],
      "today":[{"id":"a1","actionId":"water","title":"Drink 2 litres","kind":"check","day":"2026-12-08","isCompleted":false}],
      "week":[],
      "spotlight":{"dailyTotal":2,"dailyDone":1,"weekOnCourse":1,"weekTotal":1,"monthOnCourse":0,"monthTotal":0},
      "daily":[{"slot":"steps","values":[6000,8000,10000],"defaultValue":8000,"value":8000,"runs":"ongoing","weekdays":[1,2,3,4,5,6,7],"showsAsRing":true}],
      "periodLimit":6,"motivationEnabled":true,
      "motivation":{"badges":[{"id":"b1","family":"steps","familyTitle":"Steps","title":"First 10k day","shortValue":"10k","earned":true}],
        "earnedIds":["b1"],"unseenIds":[],"longestStepStreak":3,"streaks":{}},
      "past":[{"id":"old","title":"Sleep 7 h","status":"achieved","closedOn":"2026-10-01"}]
    }"""

    val SETUP = CoreGoals.Setup(
        metrics = listOf(
            CoreGoals.MetricChoice("workouts", "count", null, true, 3.0, 1.0, 1.0, 14.0, 12.0, 1.0, 4.0, 60.0, null),
            CoreGoals.MetricChoice("distance", "sum", "No distance yet", false, 10.0, 1.0, 1.0, 100.0, 40.0, 5.0, 5.0, 400.0, null),
        ),
        openCount = 1, periodLimit = 6,
    )

    val CATALOG = CoreLongTermGoals.Catalog(
        areas = listOf("fitness"),
        templates = listOf(
            CoreLongTermGoals.Template("run10k", "fitness", "Run a 10k", "Build to 10 km", true, null, emptyList()),
            CoreLongTermGoals.Template("vo2", "fitness", "Raise VO₂max", "Needs a VO₂max", false, "No VO₂max yet", emptyList()),
        ),
    )

    fun draft(state: CoreLongTermGoals.State, requiresReason: Boolean = false) = CoreLongTermGoals.Draft(
        state = state, shape = "level", metric = "distance", weeklyMetric = "workouts", currentLevel = 5.0,
        collectedSoFar = 0.0, hasMeasuredStart = true, levelStep = 1.0, levelLow = 1.0, levelHigh = 42.0,
        perWeekStep = 1.0, perWeekLow = 1.0, perWeekHigh = 7.0, sumStep = 1.0, weeklyMetricOfGoal = "workouts",
        risky = requiresReason, requiresReason = requiresReason, rate = "About 1 km a week",
    )

    /** The wizard's answer for [d], as `CoreGoalOnboarding.swift` words it (5 steps). */
    /** An active goal of the same kind, as the core words the gate (`limit == "kind"`). */
    private fun kindGate(on: Boolean) = if (!on) "" else """"limit":"kind","replaceId":"old-id","limitText":"You already have an active Run goal.","""

    private const val CHOICE = """"replaceTitle":"Replace your existing goal?","replace":"Replace it","keepBoth":"Keep both","""

    /** `"hasRoom":…,` or nothing at all when [hasRoom] is null (an answer that omits the field). */
    private fun room(hasRoom: Boolean?) = hasRoom?.let { """"hasRoom":$it,""" } ?: ""

    fun onboarding(d: CoreGoalOnboarding.Draft, saved: Boolean = false, limitKind: Boolean = false, hasRoom: Boolean? = true) = CoreGoalOnboarding.parse(JSONObject("""{
        "draft":{"step":${d.step},"kind":"${d.kind}","title":"${d.title}","baseline":"${d.baseline}","target":"${d.target}",
          "hasTargetDate":true,"targetDateTouched":false,"targetDate":1800000000,"motivation":"","tags":[],"share":false,"reason":""},
        "steps":5,"stepTitle":"Step title ${d.step}","stepLabel":"Step ${d.step + 1} of 5",
        "canAdvance":${d.step != 2 || d.title.isNotBlank()},"rangeIsUsable":true,
        "kinds":[{"id":"run","label":"Run","blurb":"Distance","quantified":true,"unit":"km","placeholder":"5"},
                 {"id":"feel","label":"Feel better","blurb":"Unmeasured","quantified":false,"unit":"","placeholder":""}],
        "tags":[{"id":"health","label":"Health"}],"goalTitle":"${d.title}","summary":"Run goal · target 10 km",
        "veryAggressive":false,"requiresReason":false,${room(hasRoom)}"offer":false,"saved":$saved,${kindGate(limitKind)}
        "labels":{$CHOICE"next":"Next","back":"Back","skip":"Skip","set":"Set my goal","goal":"Goal","welcome":"A few quick questions."}
    }"""))

    fun editor(d: CoreGoalEditor.Draft, saved: Boolean = false, limitKind: Boolean = false, hasRoom: Boolean? = true) = CoreGoalEditor.parse(JSONObject("""{
        "found":true,"draft":{"kind":"${d.kind}","title":"${d.title}","baseline":"${d.baseline}","target":"${d.target}",
          "hasTargetDate":true,"targetDateTouched":true,"targetDate":1800000000,"motivation":"","tags":[],"share":false,"reason":""},
        "kinds":[],"tags":[],"quantified":true,"placeholder":"","rangeIsUsable":true,"canSave":${d.title.isNotBlank()},
        "veryAggressive":false,"needsReason":false,${room(hasRoom)}"saved":$saved,${kindGate(limitKind)}"labels":{$CHOICE"goal":"Goal","from":"From (km)","to":"To (km)"}
    }"""))
}

/** Answers like the core, records every write. */
class FakeGoalsBridge : GoalsBridge {
    val calls = mutableListOf<String>()
    var snapshots = 0
    var output: CoreGoals.Output? = CoreGoals.parse(GoalsFixtures.SNAPSHOT)
    var lastLtState: CoreLongTermGoals.State? = null
    var lastEditorDraft: CoreGoalEditor.Draft? = null
    /** A catalog create on a measure another goal already tracks answers `sameMeasure` until replaced or kept. */
    var sameMeasure = false
    /** The guided setup and the editor report an active goal of the same kind. */
    var limitKind = false
    /** The core's `hasRoom` beside that gate: false when the active-goal ceiling is reached. */
    var hasRoom = true
    private val ok = CoreGoals.Change(true, null)

    override suspend fun snapshot(): CoreGoals.Output? { snapshots++; return output }
    override suspend fun setup() = GoalsFixtures.SETUP
    override suspend fun addPeriodGoal(metric: String, period: String, target: Double, threshold: Double?) =
        ok.also { calls += "addPeriod:$metric:$period:$target" }
    /** While set, a period write holds here after it is stored, so the page's re-read has not landed yet. */
    var writeGate: CompletableDeferred<Unit>? = null

    /** A `setTarget` is stored, so the next snapshot carries it, as the core's does. */
    override suspend fun changePeriodGoal(id: String, action: String, target: Double?): CoreGoals.Change {
        calls += "changePeriod:$id:$action" + (target?.let { ":$it" } ?: "")
        if (action == "setTarget" && target != null) {
            output = output?.let { o -> o.copy(period = o.period.map { if (it.id == id) it.copy(target = target) else it }) }
        }
        writeGate?.await()
        return ok
    }
    override suspend fun saveDaily(slot: CoreGoals.DailySlot, value: Double, showsAsRing: Boolean) =
        ok.also { calls += "saveDaily:${slot.slot}:$value:$showsAsRing" }
    override suspend fun turnOffDaily(slot: String) = ok.also { calls += "turnOffDaily:$slot" }
    override suspend fun toggleAction(actionId: String, day: String) = ok.also { calls += "toggle:$actionId:$day" }
    override suspend fun setMotivation(enabled: Boolean) = ok.also { calls += "motivation:$enabled" }
    override suspend fun catalog() = GoalsFixtures.CATALOG
    override suspend fun ltDraft(state: CoreLongTermGoals.State, action: String): CoreLongTermGoals.Draft {
        calls += "ltDraft:${state.template}:$action"
        // `suggest` fills the template's title and target, as the shared `LongTermGoalDraft` does.
        val next = if (action == "suggest") state.copy(title = "Run a 10k", target = 10.0) else state
        return GoalsFixtures.draft(next)
    }
    override suspend fun ltCreate(state: CoreLongTermGoals.State, replacing: String?, keepBoth: Boolean, riskReason: String?): CoreLongTermGoals.Created {
        calls += "ltCreate:${state.template}:${state.target}:$replacing:$keepBoth"
        if (sameMeasure && replacing == null && !keepBoth) return CoreLongTermGoals.Created(false, "sameMeasure", null, "old-id", "Run 5k")
        lastLtState = state
        return CoreLongTermGoals.Created(true, null, "new-id", null, null)
    }
    override suspend fun changeLongTerm(id: String, action: String) = ok.also { calls += "changeLongTerm:$id:$action" }
    override suspend fun journey(id: String) = CoreLongTermGoals.Journey(
        id, "Run a 10k", "active", "Week 3 of 12", null, false, false, emptyList(),
        listOf(CoreLongTermGoals.HistoryLine(1_800_000_000.0, "Started")),
    )
    override suspend fun onboarding(draft: CoreGoalOnboarding.Draft, op: String?, to: String?, acknowledging: Boolean, replacing: String?): CoreGoalOnboarding.State {
        op?.let { calls += "onboarding:$it" + (to?.let { t -> ":$t" } ?: "") }
        return when (op) {
            "advance" -> GoalsFixtures.onboarding(draft.copy(step = draft.step + 1), limitKind = limitKind, hasRoom = hasRoom)
            "back" -> GoalsFixtures.onboarding(draft.copy(step = draft.step - 1), limitKind = limitKind, hasRoom = hasRoom)
            "kind" -> GoalsFixtures.onboarding(draft.copy(kind = to ?: draft.kind), limitKind = limitKind, hasRoom = hasRoom)
            "commit" -> GoalsFixtures.onboarding(CoreGoalOnboarding.Draft(), saved = true).also { calls += "committed:${draft.title}:$replacing" }
            else -> GoalsFixtures.onboarding(draft, limitKind = limitKind, hasRoom = hasRoom)
        }
    }
    override suspend fun editor(id: String, draft: CoreGoalEditor.Draft?, op: String?, to: String?, acknowledging: Boolean, replacing: String?): CoreGoalEditor.State {
        op?.let { calls += "editor:$it:$id:$replacing" }
        if (op == "save") lastEditorDraft = draft
        return GoalsFixtures.editor(draft ?: CoreGoalEditor.Draft(title = "Run a 10k", baseline = "5", target = "10"), saved = op == "save", limitKind = limitKind, hasRoom = hasRoom)
    }
}
