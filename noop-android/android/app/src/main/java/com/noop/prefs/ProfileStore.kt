package com.noop.prefs

import android.content.Context
import android.content.SharedPreferences
import com.noop.analytics.UserProfile
import com.noop.biohack.format.GooseAge
import com.noop.biohack.format.GooseBodyNumber
import com.noop.biohack.format.GooseBodyValue
import com.noop.core.WearerBody
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

// MARK: - Profile store (SharedPreferences-backed; the macOS ProfileStore equivalent)

/**
 * What the wearer typed on the Profile page: sex, birth date, height, weight and their own maximum heart rate. A detail
 * nobody entered is null. The core keeps the body the scores stand on; this page sends it there
 * ([com.noop.core.CoreWearerBody]), and every other reader asks the core. `hrMaxOverride == 0` means "not set".
 */
class ProfileStore(private val prefs: SharedPreferences) {

    init {
        moveOldForms()
    }

    /**
     * Takes over, once, what older builds kept in another form. Every page makes a store of its own, so two can come here at the same
     * time, and a user can have saved something in between. So it holds the lock that every write of these keys holds, and what is
     * there in the new form already stays: it is the newer one.
     */
    private fun moveOldForms() {
        synchronized(writing) {
            if (OLD_KEYS.none(prefs::contains)) return
            val hasNothing = BODY_KEYS.none(prefs::contains) && OLD_KEYS.none { it != KEY_BODY_SENT && prefs.contains(it) }
            write {
                if (prefs.contains(KEY_BIRTH_MOMENT) && !prefs.contains(KEY_BIRTH_DATE)) {
                    val day = dayOfOldMoment(prefs.getLong(KEY_BIRTH_MOMENT, 0L), ZoneId.systemDefault())
                    putBirthDate(day, workedOut = prefs.getBoolean(KEY_BIRTH_DATE_WORKED_OUT, false))
                }
                for ((old, new) in listOf(KEY_WEIGHT_FLOAT to KEY_WEIGHT, KEY_HEIGHT_FLOAT to KEY_HEIGHT)) {
                    if (prefs.contains(old) && !prefs.contains(new)) putNumber(new, prefs.getFloat(old, 0f).toDouble())
                }
                // It was set after any body. Only a profile that never had a detail can have sent nothing but an empty one: a highest
                // heart rate that was given back leaves its key, and that one still has to be cleared in the core.
                if (prefs.contains(KEY_BODY_SENT) && !prefs.contains(KEY_SENT_BLANK)) {
                    putBoolean(KEY_SENT_BLANK, hasNothing && prefs.getBoolean(KEY_BODY_SENT, false))
                }
                for (old in OLD_KEYS) remove(old)
            }
        }
    }

    /** Every write of a key that [moveOldForms] can write too. */
    private fun write(change: SharedPreferences.Editor.() -> Unit) = synchronized(writing) { prefs.edit().apply(change).apply() }

    /** The age in whole years, worked out from [dateOfBirth], so it goes on by itself (#146). Null when no birth date was entered. */
    val age: Int?
        get() = dateOfBirth?.let { yearsSince(it).coerceIn(AGE_MIN, AGE_MAX) }

    /**
     * The date of birth: a day in the calendar and not a moment, so it is the same day wherever the phone is. Null when none was
     * entered. An age from before the page asked for a date gives one that is not written.
     */
    var dateOfBirth: LocalDate?
        get() = keptBirthDate
            ?: if (prefs.contains(KEY_AGE)) dayForAge(prefs.getInt(KEY_AGE, AGE_MIN).coerceIn(AGE_MIN, AGE_MAX)) else null
        set(v) = keepBirthDate(v, workedOut = false)

    private val keptBirthDate: LocalDate?
        get() = prefs.getString(KEY_BIRTH_DATE, null)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /**
     * True when nobody gave the day in [dateOfBirth]. It is worked out from an age, one typed before the page asked for a date or one
     * that a backup brought. The age is right. The day and the month are not known, so no page shows them as the user's.
     */
    val birthDateIsWorkedOut: Boolean
        get() = if (keptBirthDate != null) prefs.getBoolean(KEY_BIRTH_DATE_WORKED_OUT, false) else prefs.contains(KEY_AGE)

    /** For an age with no date, such as a backup brings: the day this many years before today, marked as worked out. */
    fun setAge(years: Int) = keepBirthDate(dayForAge(years.coerceIn(AGE_MIN, AGE_MAX)), workedOut = true)

    private fun keepBirthDate(day: LocalDate?, workedOut: Boolean) = write { putBirthDate(day, workedOut) }

    private fun SharedPreferences.Editor.putBirthDate(day: LocalDate?, workedOut: Boolean) {
        if (day == null) remove(KEY_BIRTH_DATE).remove(KEY_AGE)
        else putString(KEY_BIRTH_DATE, day.toString()).putInt(KEY_AGE, yearsSince(day).coerceIn(AGE_MIN, AGE_MAX))
        if (workedOut) putBoolean(KEY_BIRTH_DATE_WORKED_OUT, true) else remove(KEY_BIRTH_DATE_WORKED_OUT)
    }

    /** Fork (DX23876): the wearer's first name for More and the greetings, as iOS `ProfileStore.name`. Local only,
     *  never in a backup (iOS keeps it out of the `.noopbak` whitelist too); blank means none. */
    var name: String
        get() = prefs.getString(KEY_NAME, "") ?: ""
        set(v) { val t = v.trim(); prefs.edit().apply { if (t.isEmpty()) remove(KEY_NAME) else putString(KEY_NAME, t) }.apply() }

    /** "male" | "female" | "nonbinary", or null when the wearer never chose one. */
    var sex: String?
        get() = prefs.getString(KEY_SEX, null)?.takeIf { it.isNotBlank() }
        set(v) = prefs.edit().putString(KEY_SEX, v).apply()

    /**
     * The weight for the page: with the digits and the unit it was typed in, or a number alone when nobody typed it here. Null when
     * there is none. Only the page sets this one.
     */
    var weight: GooseBodyValue?
        get() = GooseBodyNumber.Weight.kept(prefs.getString(KEY_WEIGHT_TYPED, null), weightKg)
        set(v) = keepBody(KEY_WEIGHT, KEY_WEIGHT_TYPED, v?.value, v?.typedText)

    /** The same as the number in kg that the core takes. Whoever has only a number, such as Health Connect or a restore, sets it here. */
    var weightKg: Double?
        get() = number(KEY_WEIGHT)?.coerceIn(WEIGHT_MIN, WEIGHT_MAX)
        set(v) = keepBody(KEY_WEIGHT, KEY_WEIGHT_TYPED, v?.coerceIn(WEIGHT_MIN, WEIGHT_MAX), typed = null)

    /** True when the wearer manually adjusted weight in Settings (prevents HC from overwriting it). */
    var manualWeightOverride: Boolean
        get() = prefs.getBoolean(KEY_MANUAL_WEIGHT_OVERRIDE, false)
        set(v) = prefs.edit().putBoolean(KEY_MANUAL_WEIGHT_OVERRIDE, v).apply()

    /**
     * Opt-in "Use weight from Health Connect", OFF by default. When ON, every Health Connect import
     * copies the newest Health Connect weight into [weightKg] ([com.noop.ingest.HealthConnectWeightSync]).
     * Android only: Apple platforms have no Health Connect. Deliberately NOT in the `.noopbak` whitelist.
     */
    var useHealthConnectWeight: Boolean
        get() = prefs.getBoolean(KEY_USE_HC_WEIGHT, false)
        set(v) = prefs.edit().putBoolean(KEY_USE_HC_WEIGHT, v).apply()

    /**
     * ISO day of the Health Connect reading last copied into [weightKg]; null before the first sync.
     * Provenance for the Settings caption only, never a value input. Not backed up, as above.
     */
    var healthConnectWeightDay: String?
        get() = prefs.getString(KEY_HC_WEIGHT_DAY, null)
        set(v) = prefs.edit().apply {
            if (v == null) remove(KEY_HC_WEIGHT_DAY) else putString(KEY_HC_WEIGHT_DAY, v)
        }.apply()

    /** The height for the page, as [weight]. */
    var height: GooseBodyValue?
        get() = GooseBodyNumber.Height.kept(prefs.getString(KEY_HEIGHT_TYPED, null), heightCm)
        set(v) = keepBody(KEY_HEIGHT, KEY_HEIGHT_TYPED, v?.value, v?.typedText)

    /** The height in cm, as [weightKg]. */
    var heightCm: Double?
        get() = number(KEY_HEIGHT)?.coerceIn(HEIGHT_MIN, HEIGHT_MAX)
        set(v) = keepBody(KEY_HEIGHT, KEY_HEIGHT_TYPED, v?.coerceIn(HEIGHT_MIN, HEIGHT_MAX), typed = null)

    /** The number and what was typed for it, in one edit. */
    private fun keepBody(key: String, typedKey: String, value: Double?, typed: String?) = write {
        if (value == null) remove(key) else putNumber(key, value)
        if (typed == null) remove(typedKey) else putString(typedKey, typed)
    }

    /** Settings have no Double, so its bits are kept. A Float is another number than the one typed. */
    private fun SharedPreferences.Editor.putNumber(key: String, value: Double) = putLong(key, value.toRawBits())
    private fun number(key: String): Double? = if (prefs.contains(key)) Double.fromBits(prefs.getLong(key, 0L)) else null

    /** The body as it was typed here, for the core. */
    fun entered(): WearerBody = WearerBody(weightKg, heightCm, age, sex, hrMaxOverride.takeIf { it > 0 })

    /** The last body that the core took from here had nothing in it ([com.noop.core.CoreWearerBody.send]). */
    internal var sentBlank: Boolean
        get() = prefs.getBoolean(KEY_SENT_BLANK, false)
        set(v) = prefs.edit().putBoolean(KEY_SENT_BLANK, v).apply()

    /**
     * Waist circumference in cm; 0 = unset (the Fitness Age VO₂max estimate is hidden until a waist
     * is entered). Optional — it only unlocks the VO₂max read-out and never moves the headline Fitness
     * Age (the engine's body term cancels). No coercion floor (0 has to remain a sentinel for "unset");
     * the upper bound is clamped so a fat-fingered entry can't run away.
     */
    var waistCm: Double
        get() = prefs.getFloat(KEY_WAIST, 0f).toDouble().coerceIn(0.0, WAIST_MAX)
        set(v) = prefs.edit().putFloat(KEY_WAIST, v.coerceIn(0.0, WAIST_MAX).toFloat()).apply()

    /** Manual max-heart-rate override in bpm; 0 = automatic (the core resolves it, [hrMax]). */
    var hrMaxOverride: Int
        get() = prefs.getInt(KEY_HRMAX, 0).coerceIn(0, HR_MAX)
        set(v) = prefs.edit().putInt(KEY_HRMAX, v.coerceIn(0, HR_MAX)).apply()

    /**
     * Step-calibration divisor (#139/#132): counter ticks per real step for the @57 motion
     * counter. 1.0 = raw pass-through (default — no behavior change). Clamped 0.5–30.0
     * (WHOOP 5/MG motion-counter overcount can reach ~24×, so the ceiling has to be high).
     */
    var stepTicksPerStep: Double
        get() = prefs.getFloat(KEY_STEP_SCALE, 1f).toDouble().coerceIn(STEP_SCALE_MIN, STEP_SCALE_MAX)
        set(v) = prefs.edit()
            .putFloat(KEY_STEP_SCALE, v.coerceIn(STEP_SCALE_MIN, STEP_SCALE_MAX).toFloat())
            .apply()

    /**
     * The analytics [UserProfile] for this store — the ONE place the mapping lives.
     *
     * Every field matters somewhere and a missing one fails silently rather than loudly. Dropping
     * [waistCm] does not blank VO₂max, it swaps the estimator: `FitnessAgeEngine.compute` returns a
     * waist-based Nes value only when a waist is supplied, and `fitnessAgeRows` otherwise falls back to
     * the Uth HR-ratio formula and writes THAT under the same "vo2max_est" key. Two passes built two
     * profiles, one of them lost the waist, and the card alternated between the two estimators with no
     * visible cause — a fit user with a low resting HR saw it swing by ~14 (#1493). Build the profile
     * here so a caller cannot omit a field by writing one out longhand.
     *
     * For energy burned only: what was not entered is the one body the app assumes ([UserProfile]'s own values, the core's
     * `BodyDetails.assumed*`). It must never become a maximum heart rate, a zone or a strain.
     */
    fun toUserProfile(): UserProfile = UserProfile().let { assumed ->
        UserProfile(
            weightKg = weightKg ?: assumed.weightKg,
            heightCm = heightCm ?: assumed.heightCm,
            age = age?.toDouble() ?: assumed.age,
            sex = sex ?: assumed.sex,
            stepTicksPerStep = stepTicksPerStep,
            waistCm = waistCm,
        )
    }

    // ── Steps ESTIMATE calibration (WHOOP 4.0; StepsEstimateEngine) ─────────────────────────────
    // Mirror of the macOS ProfileStore fields: the engine writes the auto-fit each analytics pass and
    // the Settings/Steps screen reads them. [stepsManualCoefficient] is the ONLY user-settable field
    // (0 = auto-fit / null to the engine; > 0 = manual override fed into calibrate()); the other three
    // are fitted outputs surfaced read-only.
    /** Fitted (or manually-set) steps-per-unit-of-motion coefficient last persisted by the engine. */
    var stepsCalibrationCoefficient: Double
        get() = prefs.getFloat(KEY_STEPS_COEFF, 0f).toDouble()
        set(v) = prefs.edit().putFloat(KEY_STEPS_COEFF, v.toFloat()).apply()

    /** How many calibration days fed the last auto-fit (0 when purely manual / not yet fit). */
    var stepsCalibrationSampleDays: Int
        get() = prefs.getInt(KEY_STEPS_SAMPLE_DAYS, 0)
        set(v) = prefs.edit().putInt(KEY_STEPS_SAMPLE_DAYS, v).apply()

    /** 0–1 trust in the last fit (1.0 for a manual coefficient). */
    var stepsCalibrationConfidence: Double
        get() = prefs.getFloat(KEY_STEPS_CONFIDENCE, 0f).toDouble()
        set(v) = prefs.edit().putFloat(KEY_STEPS_CONFIDENCE, v.toFloat()).apply()

    /** True when the persisted coefficient came from the user's manual override, not an auto-fit. */
    var stepsCalibrationManual: Boolean
        get() = prefs.getBoolean(KEY_STEPS_MANUAL_FLAG, false)
        set(v) = prefs.edit().putBoolean(KEY_STEPS_MANUAL_FLAG, v).apply()

    /** User-set manual coefficient. 0 = auto-fit (null to the engine); > 0 = manual override. */
    var stepsManualCoefficient: Double
        get() = prefs.getFloat(KEY_STEPS_MANUAL_COEFF, 0f).toDouble().coerceAtLeast(0.0)
        set(v) = prefs.edit().putFloat(KEY_STEPS_MANUAL_COEFF, v.coerceAtLeast(0.0).toFloat()).apply()

    /** The manual override to feed into `StepsEstimateEngine.calibrate(points, manualOverride)`:
     *  null when 0 (auto-fit), the positive value otherwise. */
    val stepsManualOverride: Double? get() = stepsManualCoefficient.takeIf { it > 0 }

    /**
     * #1816: true when the strap has banked ANY motion (gravity samples → `dayMotionIntensity > 0`)
     * in the calibration scan window. Written by the analytics engine on every pass so it tracks a
     * fresh strap's first sync without a separate query. The Today tile reads this to decide whether
     * "Need N more days where your phone also counted steps" is the honest caption or a lie: a step
     * estimate is `motion * coefficient`, so with the motion half missing neither the estimate nor the
     * fit moves however many phone-counted days the user collects. The caption that names only the
     * phone half is actively misleading. Twin of the Swift `ProfileStore.stepsHasBankedMotion`.
     */
    var stepsHasBankedMotion: Boolean
        get() = prefs.getBoolean(KEY_STEPS_HAS_MOTION, false)
        set(v) = prefs.edit().putBoolean(KEY_STEPS_HAS_MOTION, v).apply()

    /**
     * The HRmax every screen shows and scores with: the core's own resolver (`CoreMath.hrMax`), so Settings, the zones,
     * Training Load and a workout's Strain read the yardstick the day's Strain was scored against.
     */
    val hrMaxResolved: com.noop.core.CoreMath.HrMax?
        // Memory only, safe on Main: the core's answer for this setting and age once [refreshHrMax] has run, null until then.
        get() = resolvedHrMax.value?.takeIf { it.first == hrMaxKey }?.second

    /** The setting and the age the core works the maximum out from; 0 is "not entered". */
    private val hrMaxKey: Pair<Int, Int> get() = hrMaxOverride to (age ?: 0)

    /**
     * Asks the core (JNI and SQLite, blocking: off the main thread only) and caches the answer for [hrMaxResolved]. Null
     * when the core did not answer; what it said before then stands.
     */
    fun refreshHrMax(): com.noop.core.CoreMath.HrMax? {
        val key = hrMaxKey
        val request = nextHrMaxRequest()
        return com.noop.core.CoreMath.hrMax(key.first, key.second)?.also { publishHrMax(request, key, it) }
    }

    /**
     * What the core would use without the wearer's own setting: the level measured in workouts, else the one from the age. Blocking,
     * as [refreshHrMax]. Null when the core did not answer, 0 bpm when it has nothing to work one out from.
     */
    fun estimatedHrMax(): com.noop.core.CoreMath.HrMax? = com.noop.core.CoreMath.hrMax(0, age ?: 0)

    /**
     * Caches [hrMax] only while the setting and age are still [key], and only if no newer request has written yet,
     * so a slower, older refresh never wins, even for the same key (a promoted measured level keeps the key).
     */
    internal fun publishHrMax(request: Long, key: Pair<Int, Int>, hrMax: com.noop.core.CoreMath.HrMax) =
        synchronized(hrMaxRequests) {
            if (request > hrMaxWritten && key == hrMaxKey) {
                hrMaxWritten = request
                resolvedHrMax.value = key to hrMax
            }
        }

    /** Null when nothing gives one: no setting and no birth date. Then there are no zones and no strain. */
    val hrMax: Int? get() = hrMaxResolved?.bpm?.takeIf { it > 0 }

    /** True until the wearer sets a max-HR override, or restores a backup holding one, even if later cleared to 0. */
    val hrMaxNeverManual: Boolean get() = !prefs.contains(KEY_HRMAX)

    /**
     * Five zone starts in BPM that an older build let the wearer set, kept for backups. Nothing reads them as zones.
     * Persisted under [KEY_HR_ZONE_THRESHOLDS]; a stored value failing the shared invariant is treated
     * as absent. Mirrors macOS `Profile.hrZoneThresholds`.
     */
    var hrZoneThresholds: List<Int>?
        get() {
            val values = prefs.getString(KEY_HR_ZONE_THRESHOLDS, null)
                ?.split(",")?.mapNotNull(String::toIntOrNull) ?: return null
            return values.takeIf { validZoneThresholds(it) }
        }
        set(values) {
            if (values == null || !validZoneThresholds(values)) {
                prefs.edit().remove(KEY_HR_ZONE_THRESHOLDS).apply()
            } else {
                prefs.edit().putString(KEY_HR_ZONE_THRESHOLDS, values.joinToString(",")).apply()
            }
        }

    // ── Backup settings snapshot/apply (#1000) ──────────────────────────────────────────────────
    // The profile half of a `.noopbak`'s `settings.json`. Canonical key strings mirror
    // `BackupSettingsCodec.WHITELIST` (and the Apple `BackupSettings.whitelist`) exactly — note
    // canonical `profile.hrMax` maps onto this store's `hr_max_override` pref. Lives on ProfileStore
    // because only it knows its private pref keys; `contains` checks keep never-set fields OUT of the
    // snapshot so restoring on another device doesn't stamp defaults over that device's real values.

    /** The user-SET profile fields, keyed canonically, for the backup exporter. */
    fun backupSnapshot(): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        // #146: the age is worked out from the birth date; it goes out as an Int under the legacy
        // `profile.age` key (the whitelist carries an Int, not a Date). A never-touched profile
        // (neither key set) still stays out of the snapshot.
        age?.let { out["profile.age"] = it }
        sex?.let { out["profile.sex"] = it }
        weightKg?.let { out["profile.weightKg"] = it }
        heightCm?.let { out["profile.heightCm"] = it }
        if (prefs.contains(KEY_WAIST)) out["profile.waistCm"] = waistCm
        if (prefs.contains(KEY_HRMAX)) out["profile.hrMax"] = hrMaxOverride
        if (prefs.contains(KEY_HR_ZONE_THRESHOLDS)) {
            hrZoneThresholds?.let { out["profile.hrZoneThresholds"] = it.joinToString(",") }
        }
        return out
    }

    /**
     * Apply a restored backup's profile fields (canonical keys, already whitelist-filtered by
     * `BackupSettingsCodec.decode`). Missing keys leave the current values alone, and so does an age when the user gave a
     * birth date here. Every write goes through the property setters, so the usual range clamps apply.
     */
    fun applyBackup(values: Map<String, Any>) {
        // A backup carries an age and no date (#146). A day that the user gave on this phone is exact, so nothing worked out
        // from an age takes its place. Without one, the age gives the year, and [birthDateIsWorkedOut] says that nobody gave
        // the day.
        (values["profile.age"] as? Number)?.let {
            synchronized(writing) { if (dateOfBirth == null || birthDateIsWorkedOut) setAge(it.toInt()) }
        }
        (values["profile.sex"] as? String)?.let { sex = it }
        (values["profile.weightKg"] as? Number)?.let { weightKg = it.toDouble() }
        (values["profile.heightCm"] as? Number)?.let { heightCm = it.toDouble() }
        (values["profile.waistCm"] as? Number)?.let { waistCm = it.toDouble() }
        (values["profile.hrMax"] as? Number)?.let { hrMaxOverride = it.toInt() }
        (values["profile.hrZoneThresholds"] as? String)?.let {
            hrZoneThresholds = it.split(",").mapNotNull(String::toIntOrNull)
        }
    }

    companion object {
        internal const val PREFS = "noop_profile"
        /** The day as text, `1996-05-14`, as iOS keeps it. */
        private const val KEY_BIRTH_DATE = "birth_date"
        /** Where older builds kept it, in milliseconds. Read once, by [moveOldForms]. */
        private const val KEY_BIRTH_MOMENT = "date_of_birth"
        /** There, and true, only while the day under [KEY_BIRTH_DATE] was worked out from an age. */
        private const val KEY_BIRTH_DATE_WORKED_OUT = "date_of_birth_worked_out"
        /** The age that builds before #146 asked for. It is still written beside the date, so that such a build finds it. */
        private const val KEY_AGE = "age"
        private const val KEY_SEX = "sex"
        private const val KEY_NAME = "profile_name"
        /** The number, as the bits of a Double, and beside it what was typed, a text that only the formatter writes and reads. */
        private const val KEY_WEIGHT = "weight_kilograms"
        private const val KEY_WEIGHT_TYPED = "weight_typed"
        /** Where older builds kept a Float. Read once, by [moveOldForms]. */
        private const val KEY_WEIGHT_FLOAT = "weight_kg"
        private const val KEY_MANUAL_WEIGHT_OVERRIDE = "manual_weight_override"
        private const val KEY_USE_HC_WEIGHT = "use_health_connect_weight"
        private const val KEY_HC_WEIGHT_DAY = "health_connect_weight_day"
        /** Keys a background Health Connect import may rewrite while Settings is open. */
        internal val HEALTH_CONNECT_WEIGHT_KEYS = setOf(KEY_WEIGHT, KEY_USE_HC_WEIGHT, KEY_HC_WEIGHT_DAY)
        private const val KEY_HEIGHT = "height_centimetres"
        private const val KEY_HEIGHT_TYPED = "height_typed"
        private const val KEY_HEIGHT_FLOAT = "height_cm"
        private const val KEY_WAIST = "waist_cm"
        private const val KEY_HRMAX = "hr_max_override"
        private const val KEY_HR_ZONE_THRESHOLDS = "hr_zone_thresholds"
        private const val KEY_SENT_BLANK = "blank_body_sent_to_core"
        /** What an older build set after any body. Read once, by [moveOldForms]. */
        private const val KEY_BODY_SENT = "body_sent_to_core"
        private val OLD_KEYS = listOf(KEY_BIRTH_MOMENT, KEY_WEIGHT_FLOAT, KEY_HEIGHT_FLOAT, KEY_BODY_SENT)
        /** Held by every write of a key that [moveOldForms] can write, by whichever store. */
        private val writing = Any()
        /** What the core keeps of this page. A change of one is sent to it, and the maximum heart rate is asked for again. */
        internal val BODY_KEYS = setOf(KEY_HRMAX, KEY_BIRTH_DATE, KEY_AGE, KEY_SEX, KEY_WEIGHT, KEY_HEIGHT)

        /** The shared five-boundary invariant (parity with `HRZones.validCustomLowerBounds`). */
        fun validZoneThresholds(values: List<Int>): Boolean =
            values.size == 5 &&
                values.all { it in 30..250 } &&
                values.zipWithNext().all { (a, b) -> a < b }
        private const val KEY_STEP_SCALE = "step_ticks_per_step"
        private const val KEY_STEPS_COEFF = "steps_calibration_coefficient"
        private const val KEY_STEPS_SAMPLE_DAYS = "steps_calibration_sample_days"
        private const val KEY_STEPS_CONFIDENCE = "steps_calibration_confidence"
        private const val KEY_STEPS_MANUAL_FLAG = "steps_calibration_manual"
        private const val KEY_STEPS_MANUAL_COEFF = "steps_manual_coefficient"
        private const val KEY_STEPS_HAS_MOTION = "steps_has_banked_motion"

        // What the Profile page accepts is what is kept here, so both read the same limits.
        private val AGE_MIN = GooseAge.allowed.first
        private val AGE_MAX = GooseAge.allowed.last
        private val WEIGHT_MIN = GooseBodyNumber.Weight.limits.start
        private val WEIGHT_MAX = GooseBodyNumber.Weight.limits.endInclusive
        private val HEIGHT_MIN = GooseBodyNumber.Height.limits.start
        private val HEIGHT_MAX = GooseBodyNumber.Height.limits.endInclusive
        private val HR_MAX = GooseBodyNumber.HeartRate.limits.endInclusive.toInt()
        private const val WAIST_MAX = 200.0
        private const val STEP_SCALE_MIN = 0.5
        private const val STEP_SCALE_MAX = 30.0

        /**
         * Variable step for the calibration stepper so high values stay reachable: fine near the
         * 1.0 default (where most people land), coarse up at the 20s+ a 5/MG needs. A flat 0.1 step
         * from 0.5 to 30 would be ~295 taps — unusable. Mirrors macOS `ProfileStore.stepScaleIncrement`.
         *  - `< 2.0` → 0.1   (precision around the default)
         *  - `2.0–5.0` → 0.5
         *  - `>= 5.0` → 1.0   (ballpark the ~24× overcount in ~19 taps)
         */
        fun stepScaleIncrement(value: Double): Double = when {
            value < 2.0 -> 0.1
            value < 5.0 -> 0.5
            else -> 1.0
        }

        /** Whole years from [day] to today where the phone is. */
        private fun yearsSince(day: LocalDate): Int = GooseAge.years(day, LocalDate.now())

        /**
         * The birth date that an older build kept as [moment]: the midnight that began it where the phone was then. So the moment says
         * itself how far that place was from UTC, and the day is read there, wherever the phone is now. For a moment from 10:00 to 12:00
         * UTC two places fit, and their days are one apart. Then it is the phone's own [zone] when that is one of the two, by its clock
         * at that moment, and else the place nearer to where the phone is [now]. When both are as far, it is the one in the east.
         */
        internal fun dayOfOldMoment(moment: Long, zone: ZoneId, now: Instant = Instant.now()): LocalDate {
            fun offsetAt(time: Instant) = zone.rules.getOffset(time).totalSeconds * 1_000L
            val east = Math.floorMod(-moment, DAY_MS)
            val fits = listOf(east, east - DAY_MS).filter { it in FARTHEST_WEST_MS..FARTHEST_EAST_MS }
            val own = offsetAt(Instant.ofEpochMilli(moment))
            val offset = if (own in fits) own else fits.minBy { abs(it - offsetAt(now)) }
            return LocalDate.ofEpochDay(Math.floorDiv(moment + offset, DAY_MS))
        }

        private const val DAY_MS = 86_400_000L
        private const val FARTHEST_WEST_MS = -12 * 3_600_000L
        private const val FARTHEST_EAST_MS = 14 * 3_600_000L

        /** The day [age] whole years before today, so that the age from it is exactly [age]. */
        internal fun dayForAge(age: Int): LocalDate = LocalDate.now().minusYears(age.toLong())

        /**
         * One increment/decrement of the calibration divisor, snapped to the increment grid and
         * clamped to [STEP_SCALE_MIN]..[STEP_SCALE_MAX]. Decrement uses the increment for the
         * *target* band so the up/down sequence is symmetric at band boundaries (e.g. 5.0 −1 → 4.0,
         * 4.0 +0.5 → 4.5). Mirrors macOS `ProfileStore.steppedStepScale`.
         */
        fun steppedStepScale(value: Double, up: Boolean): Double {
            val delta = if (up) stepScaleIncrement(value) else stepScaleIncrement(value - 0.0001)
            val next = Math.round((value + if (up) delta else -delta) / delta) * delta
            return next.coerceIn(STEP_SCALE_MIN, STEP_SCALE_MAX)
        }

        /**
         * The core's last resolved HRmax and the (setting, age) it was asked for; screens key on it, so a promoted
         * measured level or a changed setting reaches them. Refreshed off main (`AppViewModel`).
         */
        val resolvedHrMax = kotlinx.coroutines.flow.MutableStateFlow<Pair<Pair<Int, Int>, com.noop.core.CoreMath.HrMax>?>(null)
        private val hrMaxRequests = java.util.concurrent.atomic.AtomicLong()
        internal fun nextHrMaxRequest(): Long = hrMaxRequests.incrementAndGet()
        /** The newest [refreshHrMax] request that has written [resolvedHrMax]; guarded by [hrMaxRequests]. */
        private var hrMaxWritten = 0L

        fun from(context: Context): ProfileStore =
            ProfileStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}
