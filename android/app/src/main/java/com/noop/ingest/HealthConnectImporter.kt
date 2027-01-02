package com.noop.ingest

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.response.ChangesResponse
import androidx.health.connect.client.time.TimeRangeFilter
import com.noop.analytics.FitnessAgeEngine
import com.noop.analytics.HydrationStore
import com.noop.analytics.RouteMath
import com.noop.core.runCatchingCancellable
import com.noop.data.AppleDaily
import com.noop.data.DailyMetric
import com.noop.data.ImportSummary
import com.noop.data.MetricSeriesRow
import com.noop.data.SleepSession
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.prefs.NoopPrefs
import com.noop.sample.inSample
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.round
import kotlin.reflect.KClass

/**
 * Native Android Health Connect importer.
 *
 * Reads a user-selected subset of supported record types out of the on-device Health Connect store via
 * `androidx.health.connect:connect-client`, aggregates them **per LOCAL calendar day**
 * (the device's default zone), and upserts them into the same Room store the WHOOP/Apple
 * importers write to (see [WhoopRepository]). All timestamps written are wall-clock UNIX
 * **seconds** (Long), matching the rest of the data layer.
 *
 * Device-id mapping (so this co-exists with real WHOOP + Apple Health data):
 *   - Daily "Apple-style" aggregates (steps / calories / VO2max / weight / avg-HR)
 *     -> [AppleDaily] under deviceId "apple-health".
 *   - WHOOP-style autonomic markers (resting-HR / HRV / sleep-minutes / SpO2 / respiration)
 *     -> [DailyMetric] under deviceId "my-whoop", BUT only for days the strap does NOT already
 *     cover — where "cover" means either a raw "my-whoop" daily row OR a computed "my-whoop-noop"
 *     row (the derived recovery/strain/sleep source). Strap data is richer (recovery/strain/
 *     stages), so we never clobber it — we only backfill days the strap left empty. A strap-only
 *     user has NO raw "my-whoop" rows, so the computed source is what marks their days as owned.
 *   - Exercise sessions -> [WorkoutRow] with source "health-connect".
 *
 * The UI requests only the selected types before [import] is called. Partial grants are valid:
 * the importer reads the granted ones among them and skips everything else. If Health
 * Connect is unavailable or none of the selected permissions is granted, it returns
 * [ImportSummary.failure].
 */
object HealthConnectImporter {

    const val SOURCE = "Health Connect"

    private const val WHOOP = "my-whoop"
    // Health Connect data is stored under its OWN source ("health-connect"), NOT the shared
    // "apple-health" bucket — otherwise it's mis-attributed to Apple Health in the UI (issue #34).
    // (The recovery/sleep backfill still lands under "my-whoop"; only the external-health aggregates
    // + workouts carry this source.) Internal so the profile weight sync reads the same bucket.
    internal const val HC_DEVICE = "health-connect"
    private const val HC_WORKOUT_SOURCE = "health-connect"

    /** Read window: a wide ~10-year span ending now. Health Connect itself caps retention. */
    private const val WINDOW_YEARS = 10L

    /** Explicit bounded Day-0 sync window: 30 local dates including today (`[startOfDay - 29d, now]`). */
    internal const val DAY0_WINDOW_DAYS = 30L

    /** Explicit non-throwing outcome status so callers NEVER mistake a failure for a successful empty sync. */
    enum class SyncStatus {
        COMPLETE,
        PARTIAL,
        EMPTY,
        FAILED,
    }

    /** Audit record of every Health Connect query issued during a bounded Day-0 sync. */
    data class QueryLogEntry(
        val recordType: String,
        val start: Instant,
        val end: Instant,
        val pageToken: String?,
    )

    /** Typed outcome of a Health Connect sync separating failures from empty/partial/complete runs. */
    data class SyncOutcome(
        val status: SyncStatus,
        val summary: ImportSummary,
        val queryLog: List<QueryLogEntry> = emptyList(),
        val failureReason: String? = null,
        val failedTypes: Set<String> = emptySet(),
    ) {
        val succeeded: Boolean get() = status == SyncStatus.COMPLETE || status == SyncStatus.EMPTY
    }

    /** Rolling overlap (days) for incremental fallback `[hcLastSync - 2d, now]` on missing/expired Changes token. */
    internal const val INCREMENTAL_FALLBACK_OVERLAP_DAYS = 2L

    /** Fallback lookback (days) if an incremental sync has no `hcLastSync` timestamp yet. */
    internal const val INCREMENTAL_FALLBACK_DEFAULT_DAYS = 30L

    /** Merge gap (days) when coalescing Changes API touched days into contiguous read windows. */
    private const val MAX_CHANGES_MERGE_GAP_DAYS = 3L

    /** Cooldown (ms) for Today-screen live step top-up so Flow emissions don't hammer Health Connect IPC. */
    internal const val TODAY_STEPS_REFRESH_COOLDOWN_MS = 5L * 60_000L

    /** Page size for paginated readRecords() calls. */
    private const val PAGE_SIZE = 5000

    /** Slack (seconds) when matching a DistanceRecord to a workout session — a relay app can write the
     *  distance record offset by up to a few minutes from the session it belongs to (#215). Overlap
     *  clipping keeps a neighbouring activity inside this window from over-counting. */
    private const val DISTANCE_MATCH_BUFFER_S = 300L

    /**
     * One readable Health Connect record type, the unit the wearer selects. Each maps to exactly one read
     * permission, so the selection says precisely what NOOP asks Health Connect for and what it reads. A
     * granted permission whose type is not selected is never read (#645).
     */
    enum class ImportType(
        val storageKey: String,
        internal val recordType: KClass<out Record>,
    ) {
        HEART_RATE("heart-rate", HeartRateRecord::class),
        RESTING_HEART_RATE("resting-heart-rate", RestingHeartRateRecord::class),
        HRV("hrv", HeartRateVariabilityRmssdRecord::class),
        SLEEP("sleep", SleepSessionRecord::class),
        OXYGEN_SATURATION("oxygen-saturation", OxygenSaturationRecord::class),
        RESPIRATORY_RATE("respiratory-rate", RespiratoryRateRecord::class),
        HYDRATION("hydration", HydrationRecord::class),
        STEPS("steps", StepsRecord::class),
        WORKOUTS("workouts", ExerciseSessionRecord::class),
        DISTANCE("distance", DistanceRecord::class),
        VO2_MAX("vo2-max", Vo2MaxRecord::class),
        TOTAL_CALORIES("total-calories", TotalCaloriesBurnedRecord::class),
        ACTIVE_CALORIES("active-calories", ActiveCaloriesBurnedRecord::class),
        WEIGHT("weight", WeightRecord::class),
        BODY_FAT("body-fat", BodyFatRecord::class),
        LEAN_BODY_MASS("lean-body-mass", LeanBodyMassRecord::class),
        ;

        val permission: String get() = HealthPermission.getReadPermission(recordType)
    }

    /**
     * The groups the selector shows. A group is only a way to switch several [ImportType]s at once; the
     * selection itself is per type. Every type sits in exactly one group. The storage keys name the group
     * in log lines and are never stored as a selection.
     */
    enum class ImportCategory(
        val storageKey: String,
        val types: List<ImportType>,
    ) {
        RECOVERY(
            "recovery",
            listOf(
                ImportType.HEART_RATE,
                ImportType.RESTING_HEART_RATE,
                ImportType.HRV,
                ImportType.SLEEP,
                ImportType.OXYGEN_SATURATION,
                ImportType.RESPIRATORY_RATE,
                ImportType.HYDRATION,
            ),
        ),
        STEPS("steps", listOf(ImportType.STEPS)),
        TRAINING("training", listOf(ImportType.WORKOUTS, ImportType.DISTANCE, ImportType.VO2_MAX)),
        CALORIES("calories", listOf(ImportType.TOTAL_CALORIES, ImportType.ACTIVE_CALORIES)),
        BODY_COMPOSITION(
            "body-composition",
            listOf(ImportType.WEIGHT, ImportType.BODY_FAT, ImportType.LEAN_BODY_MASS),
        ),
    }

    internal val ALL_TYPES: Set<ImportType> = ImportType.entries.toSet()
    internal val DEFAULT_TYPES: Set<ImportType> = ImportCategory.RECOVERY.types.toSet()

    /** Every supported read permission. Kept as the compatibility/all-capabilities view. */
    val PERMISSIONS: Set<String> = permissionsFor(ALL_TYPES)

    /** The permissions represented by exactly [types], with no implicit broadening. */
    fun permissionsFor(types: Set<ImportType>): Set<String> = types.mapTo(linkedSetOf()) { it.permission }

    /**
     * The groups with something selected that Health Connect grants NOTHING selected in, by their storage keys.
     *
     * A count of granted permissions cannot say WHICH data stays missing, and that is the question a
     * wearer asks: an install that was granted recovery data years ago and later learned to read workouts
     * imports everything except workouts, and "3 of 7 granted" names neither the gap nor the fix. Group
     * keys only, never the permission strings.
     */
    fun categoriesWithoutGrant(types: Set<ImportType>, granted: Set<String>): List<String> =
        ImportCategory.entries.filter { category ->
            val chosen = category.types.filter { it in types }
            chosen.isNotEmpty() && chosen.none { it.permission in granted }
        }.map { it.storageKey }

    /**
     * Read access to records older than 30 days. Without it Health Connect serves an app only the last 30 days, so the
     * "bring your history" import (a [WINDOW_YEARS] window) quietly stopped at a month (2026-11-11). Asked together with
     * the data types; a Health Connect that does not know it simply leaves it out of the grant.
     */
    const val HISTORY_PERMISSION = "android.permission.health.READ_HEALTH_DATA_HISTORY"

    /** What the import asks Health Connect for: the selected types' read access plus [HISTORY_PERMISSION]. */
    fun requestFor(types: Set<ImportType>): Set<String> =
        if (types.isEmpty()) emptySet() else permissionsFor(types) + HISTORY_PERMISSION

    /**
     * Bounded Day-0 permission request: strictly `selected ∩ declared`, NEVER requesting
     * [HISTORY_PERMISSION] and NEVER mutating full-history bookkeeping.
     */
    fun day0RequestPermissions(
        context: Context,
        types: Set<ImportType>,
        declaredProvider: (Context, Set<String>) -> Set<String> = ::declaredPermissions,
    ): Set<String> =
        if (types.isEmpty()) emptySet() else declaredProvider(context, permissionsFor(types))

    /** Single pinned Day-0 read window `[startOfDay - 29d, now]` (30 local calendar days including today). */
    fun day0WindowBounds(now: Instant, zone: ZoneId): Pair<Instant, Instant> {
        val start = now.atZone(zone).toLocalDate()
            .minusDays(DAY0_WINDOW_DAYS - 1L)
            .atStartOfDay(zone)
            .toInstant()
        return start to now
    }

    internal fun recordTypesFor(types: Set<ImportType>): Set<KClass<out Record>> =
        types.mapTo(linkedSetOf()) { it.recordType }

    internal fun readableRecordTypes(
        types: Set<ImportType>,
        grantedPermissions: Set<String>,
    ): Set<KClass<out Record>> = types.filter { it.permission in grantedPermissions }
        .mapTo(linkedSetOf()) { it.recordType }

    /** Whether anything selected is readable now. The one test for "can an import run", for every caller. */
    fun anySelectedGranted(types: Set<ImportType>, granted: Set<String>): Boolean =
        types.any { it.permission in granted }

    /**
     * Hydration import window, in days (#949) — deliberately much shorter than [WINDOW_YEARS].
     *
     * Imported water is stored as one REPLACED row per day, and every day in the window is written
     * (0.0 included) so a drink deleted in the source app disappears here too. Over the 10-year window
     * that zero-fill would be ~3,650 rows on every import to back a screen that shows today plus a
     * 7-day bar chart. 30 days covers it, and matches the iOS sync window exactly so the two platforms
     * import the same span.
     */
    private const val HYDRATION_WINDOW_DAYS = 30L

    /**
     * The selected types. A selection stored per type wins, even an empty one (the wearer switched
     * everything off; the import button says so). An install that only has the older per-group selection
     * keeps exactly what it chose, converted to types. With neither, a new install starts with the narrow
     * recovery group and an install prompted under the old all-at-once flow keeps everything, so an update
     * never silently stops importing data it imported before (#645).
     */
    fun selectedTypes(context: Context): Set<ImportType> {
        val preferences = prefs(context)
        preferences.getStringSet(TYPE_SELECTION_KEY, null)?.let { return typesFromStoredKeys(it) }
        return typesFromLegacyCategoryKeys(
            preferences.getStringSet(CATEGORY_SELECTION_KEY, null)?.toSet(),
            preferences.contains(PERMISSION_SIGNATURE_KEY),
        )
    }

    /** Store the selection. Empty is allowed and means "import nothing". */
    fun setSelectedTypes(context: Context, types: Set<ImportType>) {
        prefs(context).edit()
            .putStringSet(TYPE_SELECTION_KEY, types.mapTo(linkedSetOf()) { it.storageKey })
            .apply()
        NoopPrefs.clearHcChangesToken(context)
    }

    internal fun typesFromStoredKeys(storedKeys: Set<String>): Set<ImportType> =
        ImportType.entries.filterTo(linkedSetOf()) { it.storageKey in storedKeys }

    /**
     * The older selection was per group, with "activity" covering what is now steps, training and
     * calories. Converted without narrowing: whatever a group used to read, its types stay selected.
     */
    internal fun typesFromLegacyCategoryKeys(
        storedKeys: Set<String>?,
        hadLegacyPermissionSignature: Boolean,
    ): Set<ImportType> {
        if (storedKeys != null) {
            val restored = linkedSetOf<ImportType>()
            if ("recovery" in storedKeys) restored += ImportCategory.RECOVERY.types
            if ("activity" in storedKeys) {
                restored += ImportCategory.STEPS.types
                restored += ImportCategory.TRAINING.types
                restored += ImportCategory.CALORIES.types
            }
            if ("body-composition" in storedKeys) restored += ImportCategory.BODY_COMPOSITION.types
            if (restored.isNotEmpty()) return restored
        }
        return if (hadLegacyPermissionSignature) ALL_TYPES else DEFAULT_TYPES
    }

    /**
     * The types implied by grants Android already holds: every group with one granted type, whole.
     *
     * A user who granted Health Connect before #645 existed has no stored selection, and — if they
     * onboarded before #949 added it — no permission signature either. The importer has shipped since
     * 2026-06-07 and that key only since 2026-07-30, so there is a real cohort with neither. Falling back
     * to [DEFAULT_TYPES] for them would silently stop importing steps, workouts and weight while Android
     * still shows those permissions as granted: nothing on screen would say why steps stopped.
     *
     * Their grants are the honest record of what they agreed to, so read the scope back off those.
     */
    internal fun typesFromGrantedPermissions(granted: Set<String>): Set<ImportType> =
        ImportCategory.entries
            .filter { category -> category.types.any { it.permission in granted } }
            .flatMapTo(linkedSetOf()) { it.types }

    /**
     * One-time backfill of the selection for a user who predates it, from what Android has granted.
     *
     * Only ever writes when NOTHING is stored, neither per type nor per group, so a user who deliberately
     * narrowed is never re-broadened, and it is safe to call from every entry point that can be the first
     * one reached.
     */
    fun migrateSelectionFromGrants(context: Context, granted: Set<String>) {
        val preferences = prefs(context)
        if (preferences.contains(TYPE_SELECTION_KEY) || preferences.contains(CATEGORY_SELECTION_KEY)) return
        val inferred = typesFromGrantedPermissions(granted)
        if (inferred.isNotEmpty()) {
            // Backfill legacy selection without wiping an existing Changes token before a sync succeeds.
            preferences.edit()
                .putStringSet(TYPE_SELECTION_KEY, inferred.mapTo(linkedSetOf()) { it.storageKey })
                .apply()
        }
    }

    /**
     * Whether the user has been asked about every permission of the selected types (#949/#645).
     *
     * The stored value is the union of permissions previously presented, not just the last selected
     * set. Narrowing a selection therefore never causes another prompt; selecting a new type prompts
     * once. Declining is remembered: a type the wearer turned down in Health Connect's own screen is not
     * asked for again on the next tap (owner decision 2026-11-14); they can still allow it there.
     *
     * The old implementation stored all permissions as the same comma-separated signature. Parsing
     * it as an asked set makes this migration backward-compatible without a preference rewrite.
     */
    fun hasUnaskedPermissions(
        context: Context,
        types: Set<ImportType> = selectedTypes(context),
    ): Boolean = unaskedPermissions(askedPermissions(context), types).isNotEmpty()

    /** Record that the user has now been asked about the selected types' permissions. */
    fun markPermissionsAsked(
        context: Context,
        types: Set<ImportType> = selectedTypes(context),
    ) {
        val asked = askedPermissions(context) + requestFor(types)
        prefs(context).edit().putString(PERMISSION_SIGNATURE_KEY, asked.sorted().joinToString(",")).apply()
        NoopPrefs.clearHcChangesToken(context)
    }

    internal fun unaskedPermissions(
        asked: Set<String>,
        types: Set<ImportType>,
    // With the history permission, so a wearer who granted before it was asked for is asked once more.
    ): Set<String> = requestFor(types) - asked

    /**
     * What one tap on Import asks Health Connect for: the selected permissions never asked before that
     * Android does not already grant. Empty means "import with what is granted now", without a dialog.
     */
    internal fun permissionsToRequest(
        asked: Set<String>,
        types: Set<ImportType>,
        granted: Set<String>,
    ): Set<String> = unaskedPermissions(asked, types) - granted

    /** [permissionsToRequest] for this install's stored asked set. */
    fun permissionsToRequest(context: Context, types: Set<ImportType>, granted: Set<String>): Set<String> =
        permissionsToRequest(askedPermissions(context), types, granted)

    /**
     * What Android grants NOOP right now, or empty when Health Connect cannot say.
     *
     * Read again after the permission dialog closes rather than trusting the dialog's answer: that answer
     * covers only the permissions the dialog asked about, so a wearer who declined the new ones while steps
     * and workouts were long granted counted as "nothing granted" and got no import at all (2026-11-14).
     */
    suspend fun grantedPermissions(context: Context): Set<String> =
        runCatchingCancellable { client(context).permissionController.getGrantedPermissions() }.getOrDefault(emptySet())

    /**
     * How many workouts in the last import carried a route Health Connect would not hand over. Routes need
     * their own permission that the normal dialog cannot ask for, so this is the only sign the wearer has
     * to allow them in Health Connect itself. Written once per import, read by the selector.
     */
    fun routesAwaitingConsent(context: Context): Int = prefs(context).getInt(ROUTES_CONSENT_KEY, 0)

    private fun askedPermissions(context: Context): Set<String> =
        prefs(context).getString(PERMISSION_SIGNATURE_KEY, null)
            ?.split(',')
            ?.filterTo(linkedSetOf()) { it.isNotBlank() }
            .orEmpty()

    private const val PERMISSION_SIGNATURE_KEY = "noop.hc.permissionSignature"
    private const val HEIGHT_APPLIED_KEY = "noop.hc.heightAppliedCm"
    private const val HEIGHT_ASKED_KEY = "noop.hc.heightAsked"
    private const val TYPE_SELECTION_KEY = "noop.hc.importTypes"
    private const val ROUTES_CONSENT_KEY = "noop.hc.routesAwaitingConsent"
    // The older per-group selection (#645), read once to carry a choice over; never written any more.
    private const val CATEGORY_SELECTION_KEY = "noop.hc.importCategories"

    private fun prefs(context: Context) =
        context.getSharedPreferences(NoopPrefs.NAME, Context.MODE_PRIVATE)

    // --- Height (R5-05) ---

    val HEIGHT_PERMISSION: String = HealthPermission.getReadPermission(HeightRecord::class)

    /** Plausible adult height bounds, the profile's own: a reading outside them is skipped, never clamped into range. */
    internal const val HEIGHT_MIN_CM = 120.0
    internal const val HEIGHT_MAX_CM = 230.0

    /**
     * Which of [permissions] this build's manifest declares. A Health Connect permission the manifest leaves out
     * can never be granted, so asking for it is pointless; this keeps a newer write or read type dormant until its
     * `<uses-permission>` line ships.
     */
    fun declaredPermissions(context: Context, permissions: Set<String>): Set<String> {
        val requested = runCatching {
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.toSet()
        }.getOrNull().orEmpty()
        return permissions.filterTo(linkedSetOf()) { it in requested }
    }

    /** The height read grant to add to an import's dialog: once, with body data selected, when declared and not held. */
    fun heightPermissionToRequest(context: Context, types: Set<ImportType>, granted: Set<String>): Set<String> =
        if (ImportType.WEIGHT !in types || HEIGHT_PERMISSION in granted || prefs(context).getBoolean(HEIGHT_ASKED_KEY, false)) emptySet()
        else declaredPermissions(context, setOf(HEIGHT_PERMISSION))

    fun markHeightAsked(context: Context) {
        prefs(context).edit().putBoolean(HEIGHT_ASKED_KEY, true).apply()
    }

    /**
     * The profile height (cm) to store for a Health Connect reading of [meters], or null to leave the profile alone:
     * an implausible reading, or a profile height the wearer set themselves. A height this sync wrote earlier
     * ([lastAppliedCm], still equal to the profile's) may be refreshed; a typed one never is.
     */
    internal fun heightToApply(meters: Double, profileCm: Double?, lastAppliedCm: Double?): Double? {
        if (!meters.isFinite()) return null
        val cm = Math.round(meters * 1000.0) / 10.0
        if (cm !in HEIGHT_MIN_CM..HEIGHT_MAX_CM) return null
        val ownedByUs = profileCm == null || (lastAppliedCm != null && kotlin.math.abs(profileCm - lastAppliedCm) < 0.05)
        return if (ownedByUs && (profileCm == null || kotlin.math.abs(cm - profileCm) >= 0.05)) cm else null
    }

    /** Read the newest height and apply it per [heightToApply]. Returns the stored cm, or null when nothing changed. */
    internal suspend fun syncHeight(context: Context): Double? {
        if (HEIGHT_PERMISSION !in grantedPermissions(context)) return null
        val newest = client(context).readRecords(
            ReadRecordsRequest(
                HeightRecord::class,
                TimeRangeFilter.after(Instant.now().minus(java.time.Duration.ofDays(WINDOW_YEARS * 366))),
                ascendingOrder = false,
                pageSize = 1,
            ),
        ).records.firstOrNull() ?: return null
        return applyHeight(context, newest.height.inMeters)
    }

    /** The profile write behind [syncHeight], separated so it runs without a Health Connect client. */
    internal fun applyHeight(context: Context, meters: Double): Double? {
        val profile = com.noop.prefs.ProfileStore.from(context)
        // Set by the wearer or an earlier sync; null when neither did.
        val profileCm = profile.heightCm
        val last = prefs(context).getFloat(HEIGHT_APPLIED_KEY, -1f).takeIf { it > 0f }?.toDouble()
        val cm = heightToApply(meters, profileCm, last) ?: return null
        profile.heightCm = cm
        prefs(context).edit().putFloat(HEIGHT_APPLIED_KEY, (profile.heightCm ?: cm).toFloat()).apply()
        return cm
    }

    /** #1735: stamp a COMPLETED import run so the diagnostics header can say when data last moved, not
     *  merely how many rows exist. Raw keys written inline, read back by AndroidDiagnostics - the same
     *  shape `sync.lastWriteOkAt` uses. Guarded: a stamp is never worth failing an import over. */
    private fun recordImportRun(context: Context, rows: Int, throughDay: String?) {
        runCatching {
            prefs(context).edit()
                .putLong("hc.lastImportOkAt", System.currentTimeMillis() / 1000)
                .putInt("hc.lastImportRows", rows)
                .apply {
                    if (throughDay != null) putString("hc.lastImportThroughDay", throughDay)
                }
                .apply()
        }
    }

    /**
     * Whether Health Connect is installed/available on this device.
     * One of [HealthConnectClient.SDK_AVAILABLE],
     * [HealthConnectClient.SDK_UNAVAILABLE],
     * [HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED].
     *
     * The sample has none: the health store holds the user's own records, and it neither reads nor writes them. This and
     * [client] are the one door to it, for this file, [HealthConnectWriter] and [FoodHealthConnect].
     */
    fun sdkStatus(context: Context): Int =
        if (inSample()) HealthConnectClient.SDK_UNAVAILABLE else HealthConnectClient.getSdkStatus(context)

    /** The Health Connect client. Caller should gate on [sdkStatus] == SDK_AVAILABLE first. */
    fun client(context: Context): HealthConnectClient {
        check(!inSample()) { "The sample has no health store." }
        return HealthConnectClient.getOrCreate(context)
    }

    /**
     * Read all configured record types, aggregate per local day, and upsert into [repo].
     * Assumes [PERMISSIONS] have already been granted. Returns [ImportSummary.failure] when
     * Health Connect is unavailable or the permissions are not actually granted.
     *
     * [heightCm] is the user's profile height, used ONLY to derive BMI on days that carry a weight
     * (Health Connect has no BMI record, unlike Apple Health). Pass 0.0 to skip BMI derivation.
     */
    suspend fun import(
        context: Context,
        repo: WhoopRepository,
        heightCm: Double = 0.0,
        // Null means "whatever the user has selected", resolved AFTER the grant-based migration below. A
        // non-lazy default is evaluated at CALL time, before the migration could widen it.
        types: Set<ImportType>? = null,
        // True for periodic auto-sync: uses Health Connect Changes API (with narrow rolling-window fallback
        // on expired/missing token) instead of re-scanning WINDOW_YEARS = 10 years on every catch-up pass.
        incremental: Boolean = false,
    ): ImportSummary = importWithOutcome(
        context = context,
        repo = repo,
        heightCm = heightCm,
        types = types,
        incremental = incremental,
    ).summary

    /**
     * Serialized normal/full Health Connect import returning a typed [SyncOutcome] so callers
     * distinguish non-throwing [SyncStatus.FAILED] results from [SyncStatus.EMPTY]/[SyncStatus.COMPLETE]
     * and never advance `hcLastSync` on failure.
     */
    suspend fun importWithOutcome(
        context: Context,
        repo: WhoopRepository,
        heightCm: Double = 0.0,
        types: Set<ImportType>? = null,
        incremental: Boolean = false,
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        expectedGeneration: Long? = null,
        lease: com.noop.ProcessWriterAdmission.Lease? = null,
        sdkStatusProvider: (Context) -> Int = ::sdkStatus,
        clientProvider: (Context) -> HealthConnectClient = ::client,
        persistHydration: suspend (WhoopRepository, Map<String, Double>) -> Unit = { r, m ->
            HydrationStore.setImported(r, m)
        },
        hydrationEnabledProvider: (Context) -> Boolean = NoopPrefs::hydrationTracking,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): SyncOutcome {
        suspend fun runImport(): SyncOutcome {
            if (sdkStatusProvider(context) != HealthConnectClient.SDK_AVAILABLE) {
                val reason = "Health Connect is not available on this device."
                return SyncOutcome(
                    status = SyncStatus.FAILED,
                    summary = ImportSummary.failure(SOURCE, reason),
                    failureReason = reason,
                )
            }
            ImportProgress.begin(context, SOURCE)
            return try {
                importBodyWithOutcome(
                    context = context,
                    repo = repo,
                    heightCm = heightCm,
                    types = types,
                    incremental = incremental,
                    clientProvider = clientProvider,
                    persistHydration = persistHydration,
                    hydrationEnabledProvider = hydrationEnabledProvider,
                    now = now,
                    zone = zone,
                )
            } finally {
                ImportProgress.end(context)
            }
        }

        if (writerAdmission == null) return runImport()
        return when (val admitted = writerAdmission.admit(
            kind = com.noop.ProcessWriterAdmission.Kind.NORMAL_IMPORT,
            expectedGeneration = expectedGeneration,
            lease = lease,
            block = { runImport() },
        )) {
            is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedSampleMode -> {
                val reason = "Health Connect import suppressed in Sample mode."
                SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), failureReason = reason)
            }
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration -> {
                val reason = "Health Connect import cancelled by a newer session or restore."
                SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), failureReason = reason)
            }
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry -> {
                val reason = "Health Connect import rejected due to nested writer re-entry."
                SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), failureReason = reason)
            }
        }
    }

    /**
     * Explicit bounded 30-day Day-0 Health Connect hydration (`[startOfDay - 29d, now]`).
     *
     * Strictly separated from full-history [import]:
     * - Serializes through [com.noop.ProcessWriterAdmission.Kind.DAY0_HC_IMPORT].
     * - Intersects `selected ∩ granted ∩ declared` types and pins ONE [now] clock and [zone].
     * - Clamps workouts (including HR & distance buffers), hydration, optional nutrition
     *   ([FoodHealthConnect.importDaysBounded]), and optional height strictly to `[windowStart, windowEnd]`.
     * - NEVER calls 10-year [syncHeight], NEVER requests or marks [HISTORY_PERMISSION], NEVER calls
     *   `getChanges` / `getChangesToken`, and leaves `hcLastSync`, Changes tokens, scopes, and
     *   full-history bookkeeping byte-identical.
     * - Records EVERY issued query (including page 2+) in [SyncOutcome.queryLog] and [onQueryLog].
     */
    suspend fun importBoundedDay0(
        context: Context,
        repo: WhoopRepository,
        heightCm: Double = 0.0,
        selectedTypes: Set<ImportType>? = null,
        includeNutrition: Boolean = false,
        includeHeight: Boolean = false,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
        writerAdmission: com.noop.ProcessWriterAdmission? = com.noop.NoopApplication.writerAdmissionOrNull(context),
        expectedGeneration: Long? = null,
        lease: com.noop.ProcessWriterAdmission.Lease? = null,
        sdkStatusProvider: (Context) -> Int = ::sdkStatus,
        clientProvider: (Context) -> HealthConnectClient = ::client,
        declaredPermissionsProvider: (Context, Set<String>) -> Set<String> = ::declaredPermissions,
        onQueryLog: (QueryLogEntry) -> Unit = {},
        persistHydration: suspend (WhoopRepository, Map<String, Double>) -> Unit = { r, m ->
            HydrationStore.setImported(r, m)
        },
        hydrationEnabledProvider: (Context) -> Boolean = NoopPrefs::hydrationTracking,
    ): SyncOutcome {
        val queryLog = ArrayList<QueryLogEntry>()
        fun logQuery(typeName: String, lo: Instant, hi: Instant, token: String?) {
            val entry = QueryLogEntry(typeName, lo, hi, token)
            queryLog += entry
            onQueryLog(entry)
        }

        suspend fun runDay0(): SyncOutcome {
            if (sdkStatusProvider(context) != HealthConnectClient.SDK_AVAILABLE) {
                val reason = "Health Connect is not available on this device."
                return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason)
            }
            val client = clientProvider(context)
            val granted = try {
                client.permissionController.getGrantedPermissions()
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                val reason = "Could not read Health Connect permissions: ${e.message}"
                return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason)
            }
            val effectiveSelected = selectedTypes ?: selectedTypes(context)
            val candidatePermissions = linkedSetOf<String>().apply {
                addAll(permissionsFor(effectiveSelected))
                if (includeNutrition) addAll(FoodHealthConnect.READ)
                if (includeHeight) add(HEIGHT_PERMISSION)
            }
            val declared = declaredPermissionsProvider(context, candidatePermissions)
            val allowedPermissions = granted intersect declared
            val allowedTypes = effectiveSelected.filterTo(linkedSetOf()) { it.permission in allowedPermissions }
            val selectedRecordTypes = allowedTypes.mapTo(linkedSetOf()) { it.recordType }
            val allowNutrition = includeNutrition && FoodHealthConnect.READ.all { it in allowedPermissions }
            val allowHeight = includeHeight && HEIGHT_PERMISSION in allowedPermissions

            if (selectedRecordTypes.isEmpty() && !allowNutrition && !allowHeight) {
                val reason = "No selected Health Connect data types are granted. Allow at least one selected type, then import."
                return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason)
            }

            val (windowStart, windowEnd) = day0WindowBounds(now, zone)
            invalidWindow(windowStart, windowEnd)?.let { invalid ->
                return SyncOutcome(SyncStatus.FAILED, invalid, queryLog, invalid.message)
            }

            val fromDate = windowStart.atZone(zone).toLocalDate()
            val toDate = windowEnd.atZone(zone).toLocalDate()
            val selfPackage = context.packageName
            val failedTypes = linkedSetOf<String>()
            var attemptedReads = 0
            var succeededReads = 0

            fun instantInWindow(t: Instant): Boolean = !t.isBefore(windowStart) && !t.isAfter(windowEnd)
            fun dayInWindow(day: String): Boolean {
                val parsed = runCatchingCancellable { LocalDate.parse(day) }.getOrNull() ?: return false
                return !parsed.isBefore(fromDate) && !parsed.isAfter(toDate)
            }
            fun dayOf(instant: Instant, offset: ZoneOffset?): String = localDayKey(instant, offset, zone)

            if (allowNutrition) {
                attemptedReads++
                val nutritionOk = FoodHealthConnect.importDaysBounded(
                    context = context,
                    windowStart = windowStart,
                    windowEnd = windowEnd,
                    zone = zone,
                    grantedPermissions = allowedPermissions,
                    clientProvider = { client },
                    onQuery = { lo, hi, token -> logQuery("NutritionRecord", lo, hi, token) },
                )
                if (nutritionOk) succeededReads++ else failedTypes += "nutrition"
            }

            val acc = HashMap<String, DayAcc>()
            fun bucket(day: String): DayAcc = acc.getOrPut(day) { DayAcc() }
            val hydrationMl = HashMap<String, Double>()
            var hydrationReadOk = false
            val workouts = ArrayList<WorkoutRow>()
            val seenWorkouts = HashSet<Triple<Long, Long, String>>()
            val workoutSamples = HashMap<Int, List<Pair<Long, Long>>>()
            val workoutDays = ArrayList<String>()
            val activeKcalRecords = ArrayList<KcalRecord>()
            val totalKcalRecords = ArrayList<KcalRecord>()
            val hcSleepSessions = HashMap<String, MutableList<SleepSession>>()
            val seenSleepSessions = HashSet<Pair<Long, Long>>()

            suspend fun <T : Record> readBounded(
                type: KClass<T>,
                lo: Instant,
                hi: Instant,
                trackAttempt: Boolean = true,
                onRecord: (T) -> Unit,
            ): Boolean {
                if (type !in selectedRecordTypes) return false
                val clampedLo = maxOf(lo, windowStart)
                val clampedHi = minOf(hi, windowEnd)
                if (!clampedLo.isBefore(clampedHi)) return true
                if (trackAttempt) attemptedReads++
                val filter = TimeRangeFilter.between(clampedLo, clampedHi)
                val typeName = type.simpleName ?: type.toString()
                val ok = readPages(
                    type = type,
                    selfPackage = selfPackage,
                    onFailure = { failedTypes += (ImportType.entries.firstOrNull { t -> t.recordType == type }?.storageKey ?: typeName) },
                    onRecord = onRecord,
                ) { token ->
                    logQuery(typeName, clampedLo, clampedHi, token)
                    val page = client.readRecords(ReadRecordsRequest(type, filter, pageSize = PAGE_SIZE, pageToken = token))
                    page.records to page.pageToken
                }
                if (trackAttempt && ok) succeededReads++
                return ok
            }

            try {
                if (StepsRecord::class in selectedRecordTypes) {
                    attemptedReads++
                    val res = readRangeResilient(
                        type = StepsRecord::class,
                        start = windowStart,
                        end = windowEnd,
                        selfPackage = selfPackage,
                        recordKey = ::stepsRecordKey,
                        onRecord = { r ->
                            if (!r.startTime.isBefore(r.endTime)) return@readRangeResilient
                            val clampedStart = maxOf(r.startTime, windowStart)
                            val clampedEnd = minOf(r.endTime, windowEnd)
                            if (!clampedStart.isBefore(clampedEnd)) return@readRangeResilient
                            val day = dayOf(clampedStart, r.startZoneOffset)
                            if (!dayInWindow(day)) return@readRangeResilient
                            val fullSec = (r.endTime.epochSecond - r.startTime.epochSecond).coerceAtLeast(1L)
                            val clampedSec = clampedEnd.epochSecond - clampedStart.epochSecond
                            val count = if (clampedSec >= fullSec) r.count
                            else round(r.count.toDouble() * clampedSec.toDouble() / fullSec.toDouble()).toLong()
                            if (count <= 0L) return@readRangeResilient
                            val b = bucket(day)
                            val src = r.metadata.dataOrigin.packageName
                            b.stepsBySource[src] = (b.stepsBySource[src] ?: 0L) + count
                        },
                    ) { lo, hi, token ->
                        val cLo = maxOf(lo, windowStart)
                        val cHi = minOf(hi, windowEnd)
                        logQuery("StepsRecord", cLo, cHi, token)
                        val page = client.readRecords(
                            ReadRecordsRequest(
                                StepsRecord::class,
                                TimeRangeFilter.between(cLo, cHi),
                                pageSize = PAGE_SIZE,
                                pageToken = token,
                            ),
                        )
                        page.records to page.pageToken
                    }
                    if (res.complete) succeededReads++ else failedTypes += ImportType.STEPS.storageKey
                }

                readBounded(TotalCaloriesBurnedRecord::class, windowStart, windowEnd) { r ->
                    if (!r.startTime.isBefore(r.endTime)) return@readBounded
                    val cLo = maxOf(r.startTime, windowStart)
                    val cHi = minOf(r.endTime, windowEnd)
                    if (!cLo.isBefore(cHi)) return@readBounded
                    val day = dayOf(cLo, r.startZoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val fullSec = (r.endTime.epochSecond - r.startTime.epochSecond).coerceAtLeast(1L)
                    val frac = ((cHi.epochSecond - cLo.epochSecond).toDouble() / fullSec.toDouble()).coerceIn(0.0, 1.0)
                    val kcal = r.energy.inKilocalories * frac
                    val src = r.metadata.dataOrigin.packageName
                    totalKcalRecords.add(KcalRecord(cLo.epochSecond, cHi.epochSecond, kcal, src))
                    val b = bucket(day)
                    b.totalKcalBySource[src] = (b.totalKcalBySource[src] ?: 0.0) + kcal
                }

                readBounded(ActiveCaloriesBurnedRecord::class, windowStart, windowEnd) { r ->
                    if (!r.startTime.isBefore(r.endTime)) return@readBounded
                    val cLo = maxOf(r.startTime, windowStart)
                    val cHi = minOf(r.endTime, windowEnd)
                    if (!cLo.isBefore(cHi)) return@readBounded
                    val day = dayOf(cLo, r.startZoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val fullSec = (r.endTime.epochSecond - r.startTime.epochSecond).coerceAtLeast(1L)
                    val frac = ((cHi.epochSecond - cLo.epochSecond).toDouble() / fullSec.toDouble()).coerceIn(0.0, 1.0)
                    val kcal = r.energy.inKilocalories * frac
                    val src = r.metadata.dataOrigin.packageName
                    activeKcalRecords.add(KcalRecord(cLo.epochSecond, cHi.epochSecond, kcal, src))
                    val b = bucket(day)
                    b.activeKcalBySource[src] = (b.activeKcalBySource[src] ?: 0.0) + kcal
                }

                readBounded(HeartRateRecord::class, windowStart, windowEnd) { r ->
                    for (s in r.samples) {
                        if (!instantInWindow(s.time)) continue
                        val day = dayOf(s.time, r.startZoneOffset)
                        if (!dayInWindow(day)) continue
                        val b = bucket(day)
                        b.hrSum += s.beatsPerMinute
                        b.hrCount += 1
                    }
                }

                readBounded(RestingHeartRateRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    b.rhrSum += r.beatsPerMinute
                    b.rhrCount += 1
                }

                readBounded(HeartRateVariabilityRmssdRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    b.hrvSum += r.heartRateVariabilityMillis
                    b.hrvCount += 1
                }

                readBounded(SleepSessionRecord::class, windowStart, windowEnd) { r ->
                    if (!r.startTime.isBefore(r.endTime)) return@readBounded
                    val clampedStart = maxOf(r.startTime, windowStart)
                    val clampedEnd = minOf(r.endTime, windowEnd)
                    if (!clampedStart.isBefore(clampedEnd)) return@readBounded
                    val day = dayOf(clampedEnd, r.endZoneOffset ?: r.startZoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    if (!seenSleepSessions.add(clampedStart.epochSecond to clampedEnd.epochSecond)) return@readBounded
                    val b = bucket(day)
                    val hasOverlappingStages = r.stages.any { stage ->
                        maxOf(stage.startTime, clampedStart).isBefore(minOf(stage.endTime, clampedEnd))
                    }
                    val asleepMin = asleepMinutesClamped(r, clampedStart, clampedEnd)
                    val totalMin = when {
                        hasOverlappingStages -> asleepMin
                        r.stages.isEmpty() -> (clampedEnd.epochSecond - clampedStart.epochSecond) / 60.0
                        else -> 0.0
                    }
                    b.sleepMin += totalMin
                    b.hasSleep = true
                    hcSleepSessions.getOrPut(day) { mutableListOf() }.add(
                        SleepSession(
                            deviceId = HC_DEVICE,
                            startTs = clampedStart.epochSecond,
                            endTs = clampedEnd.epochSecond,
                            stagesJSON = hcStagesJsonClamped(r, clampedStart, clampedEnd),
                        ),
                    )
                }

                readBounded(OxygenSaturationRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    b.spo2Sum += r.percentage.value
                    b.spo2Count += 1
                }

                readBounded(RespiratoryRateRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    b.respSum += r.rate
                    b.respCount += 1
                }

                readBounded(Vo2MaxRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.vo2maxTs) {
                        b.vo2max = r.vo2MillilitersPerMinuteKilogram
                        b.vo2maxTs = r.time.epochSecond
                    }
                }

                readBounded(WeightRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.weightTs) {
                        b.weightKg = r.weight.inKilograms
                        b.weightTs = r.time.epochSecond
                    }
                }

                readBounded(BodyFatRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.bodyFatTs) {
                        b.bodyFatPct = r.percentage.value
                        b.bodyFatTs = r.time.epochSecond
                    }
                }

                readBounded(LeanBodyMassRecord::class, windowStart, windowEnd) { r ->
                    if (!instantInWindow(r.time)) return@readBounded
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayInWindow(day)) return@readBounded
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.leanMassTs) {
                        b.leanMassKg = r.mass.inKilograms
                        b.leanMassTs = r.time.epochSecond
                    }
                }

                readBounded(ExerciseSessionRecord::class, windowStart, windowEnd) { r ->
                    if (!r.startTime.isBefore(r.endTime)) return@readBounded
                    val clampedStart = maxOf(r.startTime, windowStart)
                    val clampedEnd = minOf(r.endTime, windowEnd)
                    if (!clampedStart.isBefore(clampedEnd)) return@readBounded
                    val startDay = dayOf(clampedStart, r.startZoneOffset ?: r.endZoneOffset)
                    if (!dayInWindow(startDay)) return@readBounded
                    val startS = clampedStart.epochSecond
                    val endS = clampedEnd.epochSecond
                    val sportName = exerciseName(r.exerciseType, r.title)
                    if (!seenWorkouts.add(Triple(startS, endS, sportName))) return@readBounded
                    val routePolyline: String? = when (val result = r.exerciseRouteResult) {
                        is ExerciseRouteResult.Data -> {
                            val pts = result.exerciseRoute.route
                                .filter { loc -> !loc.time.isBefore(clampedStart) && !loc.time.isAfter(clampedEnd) }
                                .map { loc -> RouteMath.LatLng(loc.latitude, loc.longitude) }
                            if (pts.size >= 2) RouteMath.encode(pts) else null
                        }
                        else -> null
                    }
                    workouts.add(
                        WorkoutRow(
                            deviceId = HC_DEVICE,
                            startTs = startS,
                            endTs = endS,
                            sport = sportName,
                            source = HC_WORKOUT_SOURCE,
                            durationS = (endS - startS).toDouble().coerceAtLeast(0.0),
                            energyKcal = null,
                            avgHr = null,
                            maxHr = null,
                            strain = null,
                            distanceM = null,
                            zonesJSON = null,
                            notes = r.title,
                            routePolyline = routePolyline,
                        ),
                    )
                    workoutDays.add(startDay)
                    bucket(startDay).exerciseCount += 1
                }

                val activeIndex by lazy(LazyThreadSafetyMode.NONE) { KcalIndex(activeKcalRecords) }
                val totalIndex by lazy(LazyThreadSafetyMode.NONE) { KcalIndex(totalKcalRecords) }
                for (i in workouts.indices) {
                    val w = workouts[i]
                    if (w.endTs <= w.startTs) continue
                    val day = acc[workoutDays[i]]
                    val dayBasal = day?.let {
                        basalKcal(maxSourceDouble(it.totalKcalBySource), maxSourceDouble(it.activeKcalBySource))
                    }
                    val better = workoutKcal(activeIndex, totalIndex, dayBasal, w.startTs, w.endTs)
                    if (better != null) workouts[i] = w.copy(energyKcal = round1(better))
                }

                // Workout HR enrichment strictly clamped inside [windowStart, windowEnd].
                for (i in workouts.indices) {
                    val w = workouts[i]
                    if (w.endTs <= w.startTs) continue
                    val samples = mutableListOf<Pair<Long, Long>>()
                    workoutSamples[i] = samples
                    readBounded(
                        HeartRateRecord::class,
                        Instant.ofEpochSecond(w.startTs),
                        Instant.ofEpochSecond(w.endTs),
                        trackAttempt = false,
                    ) { hr ->
                        for (s in hr.samples) {
                            if (instantInWindow(s.time)) samples += s.time.epochSecond to s.beatsPerMinute
                        }
                    }
                    workoutHeartRate(samples, w.startTs, w.endTs)?.let { (avg, max) ->
                        workouts[i] = w.copy(avgHr = avg, maxHr = max)
                    }
                }

                // Workout distance enrichment strictly clamped inside [windowStart, windowEnd] (even with buffer!).
                for (i in workouts.indices) {
                    val w = workouts[i]
                    if (w.endTs <= w.startTs) continue
                    var meters = 0.0
                    val ws = w.startTs
                    val we = w.endTs
                    readBounded(
                        DistanceRecord::class,
                        Instant.ofEpochSecond(ws - DISTANCE_MATCH_BUFFER_S),
                        Instant.ofEpochSecond(we + DISTANCE_MATCH_BUFFER_S),
                        trackAttempt = false,
                    ) { d ->
                        val rs = d.startTime.epochSecond
                        val re = d.endTime.epochSecond
                        val overlap = (minOf(re, we) - maxOf(rs, ws)).coerceAtLeast(0)
                        meters += when {
                            re > rs && overlap > 0 -> d.distance.inMeters * (overlap.toDouble() / (re - rs))
                            re <= rs && rs in (ws - DISTANCE_MATCH_BUFFER_S)..(we + DISTANCE_MATCH_BUFFER_S) -> d.distance.inMeters
                            else -> 0.0
                        }
                    }
                    if (meters > 0.0) workouts[i] = w.copy(distanceM = round1(meters))
                }

                if (HydrationRecord::class in selectedRecordTypes) {
                    hydrationReadOk = readBounded(HydrationRecord::class, windowStart, windowEnd) { r ->
                        if (!instantInWindow(r.startTime)) return@readBounded
                        val day = dayOf(r.startTime, null)
                        if (!dayInWindow(day)) return@readBounded
                        hydrationMl[day] = (hydrationMl[day] ?: 0.0) + r.volume.inMilliliters
                    }
                }

                // Optional Day-0 height read: strictly clamped to [windowStart, windowEnd] (NEVER 10-year syncHeight!).
                if (allowHeight) {
                    attemptedReads++
                    val heightOk = runCatchingCancellable {
                        logQuery("HeightRecord", windowStart, windowEnd, null)
                        val newest = client.readRecords(
                            ReadRecordsRequest(
                                HeightRecord::class,
                                TimeRangeFilter.between(windowStart, windowEnd),
                                ascendingOrder = false,
                                pageSize = 1,
                            ),
                        ).records.firstOrNull()
                        if (newest != null && instantInWindow(newest.time)) {
                            applyHeight(context, newest.height.inMeters)
                        }
                    }.isSuccess
                    if (heightOk) succeededReads++ else failedTypes += "height"
                }
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                val reason = "Health Connect Day-0 read failed: ${e.message}"
                return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason, failedTypes)
            }

            if (attemptedReads > 0 && succeededReads == 0) {
                val reason = "All selected Health Connect reads failed (${failedTypes.joinToString(", ")})."
                return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason, failedTypes)
            }

            if (hydrationReadOk &&
                HealthPermission.getReadPermission(HydrationRecord::class) in allowedPermissions &&
                hydrationEnabledProvider(context)
            ) {
                val windowDays = (0 until DAY0_WINDOW_DAYS.toInt()).map { toDate.minusDays(it.toLong()).toString() }
                val hydrationResult = runCatchingCancellable {
                    persistHydration(repo, HydrationStore.importWindow(windowDays, hydrationMl))
                }
                if (hydrationResult.isFailure) {
                    val err = hydrationResult.exceptionOrNull()
                    failedTypes += ImportType.HYDRATION.storageKey
                    val reason = "Health Connect Day-0 hydration persistence failed: ${err?.message ?: err?.javaClass?.simpleName}"
                    return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason, failedTypes)
                }
            }

            if (failedTypes.isNotEmpty()) {
                val reason = "Health Connect Day-0 sync incomplete (${failedTypes.joinToString(", ")} failed)."
                return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason, failedTypes)
            }

            if (acc.isEmpty() && workouts.isEmpty()) {
                val summary = ImportSummary(
                    source = SOURCE,
                    counts = emptyMap(),
                    message = "No Health Connect data found in the last 30 days.",
                )
                return SyncOutcome(SyncStatus.EMPTY, summary, queryLog, failedTypes = failedTypes)
            }

            val appleRows = ArrayList<AppleDaily>(acc.size)
            val dailyRows = ArrayList<DailyMetric>(acc.size)
            val metricSeriesRows = ArrayList<MetricSeriesRow>(acc.size)
            for ((day, a) in acc) {
                val daySteps = maxSourceLong(a.stepsBySource)
                val dayTotalKcal = maxSourceDouble(a.totalKcalBySource)
                val dayActiveKcal = maxSourceDouble(a.activeKcalBySource)
                val hasApple = daySteps > 0L || dayTotalKcal > 0.0 || dayActiveKcal > 0.0 ||
                    a.vo2max != null || a.weightKg != null || a.hrCount > 0
                if (hasApple) {
                    appleRows.add(
                        AppleDaily(
                            deviceId = HC_DEVICE,
                            day = day,
                            steps = if (daySteps > 0L) daySteps.toInt() else null,
                            activeKcal = if (dayActiveKcal > 0.0) round1(dayActiveKcal) else null,
                            basalKcal = basalKcal(dayTotalKcal, dayActiveKcal),
                            vo2max = a.vo2max?.let { round1(it) },
                            avgHr = if (a.hrCount > 0) round(a.hrSum.toDouble() / a.hrCount).toInt() else null,
                            maxHr = null,
                            walkingHr = null,
                            weightKg = a.weightKg?.let { round2(it) },
                        ),
                    )
                    a.weightKg?.let { metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "weight", round2(it)) }
                    derivedBmi(a.weightKg, heightCm)?.let { metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "bmi", it) }
                }
                a.bodyFatPct?.let { metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "body_fat", round2(it)) }
                a.leanMassKg?.let { metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "lean_mass", round2(it)) }
                if (a.spo2Count > 0) metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "spo2", round1(a.spo2Sum / a.spo2Count))

                val rhr = if (a.rhrCount > 0) round(a.rhrSum.toDouble() / a.rhrCount).toInt() else null
                val hrv = if (a.hrvCount > 0) round1(a.hrvSum / a.hrvCount) else null
                val sleep = if (a.hasSleep) round1(a.sleepMin) else null
                val spo2 = if (a.spo2Count > 0) round1(a.spo2Sum / a.spo2Count) else null
                val resp = if (a.respCount > 0) round1(a.respSum / a.respCount) else null
                val exCount = if (a.exerciseCount > 0) a.exerciseCount else null
                if (hrv != null) metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "hrv_rmssd", hrv)
                if (rhr != null || hrv != null || sleep != null || spo2 != null || resp != null || exCount != null) {
                    dailyRows.add(
                        DailyMetric(
                            deviceId = HC_DEVICE,
                            day = day,
                            totalSleepMin = sleep,
                            restingHr = rhr,
                            avgHrv = hrv,
                            avgSdnn = null,
                            spo2Pct = spo2,
                            respRateBpm = resp,
                            exerciseCount = exCount,
                        ),
                    )
                }
            }

            val committedDays = ArrayList<String>()
            try {
                saveWakeDays(repo, dailyRows, hcSleepSessions, committedDays)
                if (appleRows.isNotEmpty()) {
                    repo.upsertDevice(HC_DEVICE, name = SOURCE)
                    repo.upsertAppleDaily(appleRows)
                }
                if (metricSeriesRows.isNotEmpty()) repo.upsertMetricSeries(metricSeriesRows)
                if (workouts.isNotEmpty()) {
                    repo.upsertWorkouts(workouts)
                    fileWorkoutHeartRate(context, workouts, workoutSamples)
                }
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                val reason = "Saving Health Connect Day-0 data failed: ${e.message}"
                return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason, failedTypes)
            }

            val counts = buildMap {
                if (appleRows.isNotEmpty()) put("appleDaily", appleRows.size)
                if (committedDays.isNotEmpty()) put("dailyMetric", committedDays.size)
                if (workouts.isNotEmpty()) put("workout", workouts.size)
            }
            val touchedDays = sortedSetOf<String>().apply {
                addAll(appleRows.map { it.day })
                addAll(committedDays)
                addAll(workoutDays)
            }
            val total = counts.values.sum()
            val status = when {
                failedTypes.isNotEmpty() -> SyncStatus.PARTIAL
                total == 0 -> SyncStatus.EMPTY
                else -> SyncStatus.COMPLETE
            }
            val summary = ImportSummary(
                source = SOURCE,
                counts = counts,
                firstDay = touchedDays.firstOrNull(),
                lastDay = touchedDays.lastOrNull(),
                message = if (total == 0) "No Health Connect data found in the last 30 days."
                else "Imported $total rows from Health Connect (30d).",
            )
            return SyncOutcome(status, summary, queryLog, failedTypes = failedTypes)
        }

        if (writerAdmission == null) return runDay0()
        return when (val admitted = writerAdmission.admit(
            kind = com.noop.ProcessWriterAdmission.Kind.DAY0_HC_IMPORT,
            expectedGeneration = expectedGeneration,
            lease = lease,
            block = { runDay0() },
        )) {
            is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedSampleMode -> {
                val reason = "Health Connect Day-0 import suppressed in Sample mode."
                SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason)
            }
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration -> {
                val reason = "Health Connect Day-0 import cancelled by a newer session or restore."
                SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason)
            }
            is com.noop.ProcessWriterAdmission.AdmissionResult.RejectedNestedReentry -> {
                val reason = "Health Connect Day-0 import rejected due to nested writer re-entry."
                SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), queryLog, reason)
            }
        }
    }

    private suspend fun importBodyWithOutcome(
        context: Context,
        repo: WhoopRepository,
        heightCm: Double,
        types: Set<ImportType>?,
        incremental: Boolean,
        clientProvider: (Context) -> HealthConnectClient = ::client,
        persistHydration: suspend (WhoopRepository, Map<String, Double>) -> Unit = { r, m ->
            HydrationStore.setImported(r, m)
        },
        hydrationEnabledProvider: (Context) -> Boolean = NoopPrefs::hydrationTracking,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): SyncOutcome {
        // Other apps' meals for the energy plan, with every import, not only when the Food page opens.
        try { FoodHealthConnect.importDays(context) } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            ImportProgress.quietFailure(context, "reading meals", e.message ?: e::class.java.simpleName)
        }

        val client = clientProvider(context)

        // Verify the permissions really are granted (the UI may have been dismissed).
        val granted = try {
            client.permissionController.getGrantedPermissions()
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            val reason = "Could not read Health Connect permissions: ${e.message}"
            return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), failureReason = reason)
        }
        // #645 follow-up: a user who predates the category selector has nothing stored — recover their
        // real scope from the grants before deciding what to read, or the first import after the update
        // would quietly narrow them to Recovery.
        migrateSelectionFromGrants(context, granted)
        val effectiveTypes = types ?: selectedTypes(context)

        // Partial permissions are fine (#150): import the record types the user DID grant and skip the
        // rest, instead of refusing the whole import when any single type is missing. Each per-type read
        // below is already independently fault-tolerant — a type whose read permission was revoked throws
        // and is caught/skipped in [readAll] (same path as #34) — so we only need to bail when NOTHING is
        // granted. The user choosing exactly what NOOP can see is the intended behaviour.
        if (!anySelectedGranted(effectiveTypes, granted)) {
            val reason = "No selected Health Connect data types are granted. Allow at least one selected type, then import."
            return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), failureReason = reason)
        }

        val end = now
        // #528: skip our own writes on import (see readAll / isSelfWritten).
        val selfPackage = context.packageName
        val selectedRecordTypes = readableRecordTypes(effectiveTypes, granted)
        val currentScope = changesScopeKey(selectedRecordTypes)
        val storedScope = NoopPrefs.hcChangesTokenScope(context)

        val syncPlan = resolveSyncPlan(
            incremental = incremental,
            storedToken = NoopPrefs.hcChangesToken(context),
            storedScope = storedScope,
            currentScope = currentScope,
            lastSyncMs = NoopPrefs.hcLastSync(context),
            now = end,
            nowProvider = { maxOf(end, Instant.now()) },
            zone = zone,
            selfPackage = selfPackage,
            fetchChanges = { token -> ChangesPage.from(client.getChanges(token)) },
            requestFreshToken = {
                runCatchingCancellable {
                    client.getChangesToken(ChangesTokenRequest(recordTypes = selectedRecordTypes))
                }.getOrNull()
            },
        )

        if (syncPlan is SyncWindowDecision.NoChanges) {
            NoopPrefs.setHcChangesToken(context, syncPlan.nextToken)
            NoopPrefs.setHcChangesTokenScope(context, currentScope)
            recordImportRun(context, rows = 0, throughDay = null)
            return SyncOutcome(
                status = SyncStatus.EMPTY,
                summary = ImportSummary(
                    source = SOURCE,
                    counts = emptyMap(),
                    message = "Nothing new to import from Health Connect.",
                ),
            )
        }
        val readPlan = syncPlan as SyncWindowDecision.ReadWindows
        for ((wStart, wEnd) in readPlan.windows) {
            invalidWindow(wStart, wEnd)?.let { invalid ->
                return SyncOutcome(SyncStatus.FAILED, invalid, failureReason = invalid.message)
            }
        }

        if (readPlan.fullScan) {
            // Refile any legacy Health Connect data that landed in the shared "apple-health" bucket before
            // #34 BEFORE importing, so a re-import refiles cleanly instead of duplicating across both sources.
            try { repo.refileLegacyHealthConnect() } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                ImportProgress.quietFailure(context, "refiling legacy rows", e.message ?: e::class.java.simpleName)
            }
        }

        val failedTypes = linkedSetOf<String>()

        // A granted permission can outlive the type selection that originally requested it. Gate
        // on BOTH here so switching a type off stops its reads immediately without requiring the
        // user to visit Android's Health Connect settings and revoke the old grant manually (#645).
        suspend fun <T : Record> readSelected(
            type: KClass<T>,
            range: TimeRangeFilter,
            onRecord: (T) -> Unit,
        ): Boolean {
            if (type !in selectedRecordTypes) return false
            // Every read goes through here, so this is the one place that can name what the import is on
            // without a reporting call beside each of the eighteen call sites below — where the next one
            // added would be the one that forgets.
            ImportProgress.step(context, ImportProgress.Step.READING, type.simpleName)
            val kindKey = ImportType.entries.firstOrNull { it.recordType == type }?.storageKey
            val ok = readAll(client, type, range, selfPackage,
                             onFailure = { ImportProgress.problem(context, kindKey, it) }, onRecord = onRecord)
            if (!ok) {
                failedTypes += (kindKey ?: type.simpleName ?: "unknown")
            }
            return ok
        }

        // Per-day accumulators. Keyed by "YYYY-MM-DD" (local).
        val acc = HashMap<String, DayAcc>()
        val filterDays = readPlan.filterToDays
        fun dayAccepted(day: String): Boolean = filterDays == null || day in filterDays
        // #1002: key each record by the offset it was RECORDED in. See [localDayKey] for why the
        // phone's zone is still the right fallback, and for what this does and does not fix.
        fun dayOf(instant: Instant, offset: ZoneOffset?): String = localDayKey(instant, offset, zone)
        fun bucket(day: String): DayAcc = acc.getOrPut(day) { DayAcc() }

        // #949: imported water, ml per local day. Separate from `acc` because it is written to the
        // hydration source (HydrationStore), not the health-connect aggregates.
        val hydrationMl = HashMap<String, Double>()
        // Whether the water read actually COMPLETED. Distinct from "found nothing": the write below
        // replaces the stored figure, so a swallowed read error must not be mistaken for an authoritative
        // zero and wipe 30 days of imported water.
        var hydrationReadOk = false

        val workouts = ArrayList<WorkoutRow>()
        val seenWorkouts = HashSet<Triple<Long, Long, String>>()
        // Each session's heart-rate samples, by index into [workouts], for its Effort in the core (`fileWorkoutHeartRate`).
        val workoutSamples = HashMap<Int, List<Pair<Long, Long>>>()
        // #1002: each workout's day key, computed at READ time while the record's own zone offset is
        // still in hand. WorkoutRow carries only epoch seconds, so re-deriving the key later would
        // silently fall back to the phone's zone and undo the fix for exactly the travelled sessions
        // it exists for. Index-parallel to [workouts] — append to both together.
        val workoutDays = ArrayList<String>()
        // (startEpochS, endEpochS, kcal) of every active-calorie record, so an imported exercise
        // session can be credited with the calories burned inside its window (#117). Garmin/Fit write
        // ActiveCaloriesBurned as interval records; ExerciseSessionRecord itself carries no energy.
        val activeKcalRecords = ArrayList<KcalRecord>()
        // #835: the same per-record windows for TotalCaloriesBurned. A session whose source writes only
        // Total (common) was previously credited with unrelated background Active alone.
        val totalKcalRecords = ArrayList<KcalRecord>()
        // #983: HC-only users (no strap) had NO sleep at all — the importer collapsed each
        // SleepSessionRecord to a per-day minute total and never wrote a SleepSession row, so the Sleep
        // screen (which reads repo.sleepSessions) fell to its empty state. Keep each night's bounds +
        // per-stage minutes here, paired with its wake day for the coveredDays gate at write-out.
        val hcSleepSessions = HashMap<String, MutableList<SleepSession>>()
        val seenSleepSessions = HashSet<Pair<Long, Long>>()
        // Sessions whose route Health Connect holds back until the wearer allows routes there ([routesAwaitingConsent]).
        var routesHeldBack = 0
        var storedWorkouts: List<WorkoutRow> = emptyList()

        try {
            for ((winStart, winEnd) in readPlan.windows) {
                val filter = TimeRangeFilter.between(winStart, winEnd)
                // --- Steps ---
                // #589: per-SOURCE sums. A phone AND a watch both writing Health Connect steps count the same
                // walk, so summing across sources double-counts (~2x). Sum WITHIN a source (keyed by the record's
                // dataOrigin package), then take the MAX source per day at write-out, mirroring the de-overlap
                // already shipped on iOS/macOS and the Android XML importer.
                // Resilient binary-split on IllegalArgumentException: a single malformed historical StepsRecord
                // (e.g. zero-duration endTime <= startTime throwing in StepsRecord.<init>:46) is isolated down to
                // a 1-hour bucket and skipped instead of aborting the entire 10-year steps import.
                if (StepsRecord::class in selectedRecordTypes) {
                    ImportProgress.step(context, ImportProgress.Step.READING, StepsRecord::class.simpleName)
                    val res = readRangeResilient(
                        type = StepsRecord::class,
                        start = winStart,
                        end = winEnd,
                        selfPackage = selfPackage,
                        recordKey = ::stepsRecordKey,
                        onRecord = { r ->
                            val day = dayOf(r.startTime, r.startZoneOffset)
                            if (!dayAccepted(day)) return@readRangeResilient
                            val b = bucket(day)
                            val src = r.metadata.dataOrigin.packageName
                            b.stepsBySource[src] = (b.stepsBySource[src] ?: 0L) + r.count
                        },
                    ) { lo, hi, token ->
                        val page = client.readRecords(
                            ReadRecordsRequest(
                                StepsRecord::class,
                                TimeRangeFilter.between(lo, hi),
                                pageSize = PAGE_SIZE,
                                pageToken = token,
                            ),
                        )
                        page.records to page.pageToken
                    }
                    if (!res.complete) {
                        val detail = res.lastFailureDetail ?: "read failed"
                        if (res.skippedBuckets > 0 && !res.aborted) {
                            ImportProgress.quietFailure(
                                context,
                                "reading steps (${res.skippedBuckets} malformed bucket(s) skipped)",
                                detail,
                            )
                        } else {
                            ImportProgress.problem(context, ImportType.STEPS.storageKey, detail)
                        }
                        failedTypes += ImportType.STEPS.storageKey
                    }
                }
                // --- Total calories burned (basal + active) ---
                // #589: per-SOURCE sums, max-across-sources at write-out (same overlap reasoning as steps).
                readSelected(TotalCaloriesBurnedRecord::class, filter) { r ->
                    val src = r.metadata.dataOrigin.packageName
                    totalKcalRecords.add(
                        KcalRecord(r.startTime.epochSecond, r.endTime.epochSecond, r.energy.inKilocalories, src))
                    val day = dayOf(r.startTime, r.startZoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    b.totalKcalBySource[src] = (b.totalKcalBySource[src] ?: 0.0) + r.energy.inKilocalories
                }
                // --- Active calories burned ---
                // #589: per-SOURCE sums, max-across-sources at write-out (same overlap reasoning as steps). The
                // per-record window list below gets EVERY record, tagged with its source: the per-workout credit
                // de-overlaps by source ITSELF (#835 — it used to cross-source SUM, roughly doubling a ride that
                // two apps both logged), so the per-source map here only governs the day total.
                readSelected(ActiveCaloriesBurnedRecord::class, filter) { r ->
                    val src = r.metadata.dataOrigin.packageName
                    activeKcalRecords.add(
                        KcalRecord(r.startTime.epochSecond, r.endTime.epochSecond, r.energy.inKilocalories, src))
                    val day = dayOf(r.startTime, r.startZoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    b.activeKcalBySource[src] = (b.activeKcalBySource[src] ?: 0.0) + r.energy.inKilocalories
                }
                // --- Heart rate (instantaneous samples) -> per-day average ---
                readSelected(HeartRateRecord::class, filter) { r ->
                    for (s in r.samples) {
                        val day = dayOf(s.time, r.startZoneOffset)
                        if (!dayAccepted(day)) continue
                        val b = bucket(day)
                        b.hrSum += s.beatsPerMinute
                        b.hrCount += 1
                    }
                }
                // --- Resting heart rate -> per-day average (rounded to Int) ---
                readSelected(RestingHeartRateRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    b.rhrSum += r.beatsPerMinute
                    b.rhrCount += 1
                }
                // --- HRV (RMSSD, ms) -> per-day average ---
                readSelected(HeartRateVariabilityRmssdRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    b.hrvSum += r.heartRateVariabilityMillis
                    b.hrvCount += 1
                }
                // --- Sleep sessions -> per-day total sleep minutes, assigned to the WAKE day ---
                readSelected(SleepSessionRecord::class, filter) { r ->
                    if (!r.startTime.isBefore(r.endTime)) return@readSelected
                    // Wake-day keyed, so the END offset is the right one — but a writer that sets only the
                    // start offset is common, and the start is far better evidence of the sleeper's zone than
                    // the phone's zone at import time. Fall through start before giving up.
                    val day = dayOf(r.endTime, r.endZoneOffset ?: r.startZoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    if (!seenSleepSessions.add(r.startTime.epochSecond to r.endTime.epochSecond)) return@readSelected
                    val b = bucket(day)
                    // Prefer summed asleep-stage minutes; fall back to session span when no stages.
                    val asleepMin = asleepMinutesClamped(r, r.startTime, r.endTime)
                    val totalMin = if (asleepMin > 0.0) asleepMin
                    else (r.endTime.epochSecond - r.startTime.epochSecond) / 60.0
                    b.sleepMin += totalMin
                    b.hasSleep = true
                    // #983: also keep the session itself so the Sleep screen has a night to show. startTs/endTs
                    // are epoch SECONDS (what repo.sleepSessions queries). Per-stage minutes -> stagesJSON in the
                    // same shape the WHOOP CSV / Xiaomi importers use; a generic-SLEEPING-only night has no
                    // sub-stage breakdown so stagesJSON is null and the row rides on totalSleepMin.
                    hcSleepSessions.getOrPut(day) { mutableListOf() }.add(SleepSession(
                        deviceId = HC_DEVICE,
                        startTs = r.startTime.epochSecond,
                        endTs = r.endTime.epochSecond,
                        stagesJSON = hcStagesJsonClamped(r, r.startTime, r.endTime),
                    ))
                }
                // --- SpO2 (%) -> per-day average ---
                readSelected(OxygenSaturationRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    b.spo2Sum += r.percentage.value
                    b.spo2Count += 1
                }
                // --- Respiratory rate (breaths/min) -> per-day average ---
                readSelected(RespiratoryRateRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    b.respSum += r.rate
                    b.respCount += 1
                }
                // --- VO2 max (ml/kg/min) -> latest value of the day wins ---
                readSelected(Vo2MaxRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.vo2maxTs) {
                        b.vo2max = r.vo2MillilitersPerMinuteKilogram
                        b.vo2maxTs = r.time.epochSecond
                    }
                }
                // --- Weight (kg) -> latest value of the day wins ---
                readSelected(WeightRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.weightTs) {
                        b.weightKg = r.weight.inKilograms
                        b.weightTs = r.time.epochSecond
                    }
                }
                // --- Body fat (%) -> latest value of the day wins. Health Connect's Percentage.value is
                // already 0-100 (unlike Apple's 0..1 fraction), so it stores as-is and matches the iOS
                // "body_fat" key. ---
                readSelected(BodyFatRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.bodyFatTs) {
                        b.bodyFatPct = r.percentage.value
                        b.bodyFatTs = r.time.epochSecond
                    }
                }
                // --- Lean body mass (kg) -> latest value of the day wins (iOS "lean_mass" twin). ---
                readSelected(LeanBodyMassRecord::class, filter) { r ->
                    val day = dayOf(r.time, r.zoneOffset)
                    if (!dayAccepted(day)) return@readSelected
                    val b = bucket(day)
                    if (r.time.epochSecond >= b.leanMassTs) {
                        b.leanMassKg = r.mass.inKilograms
                        b.leanMassTs = r.time.epochSecond
                    }
                }
                // --- Exercise sessions -> WorkoutRow(source="health-connect") ---
                readSelected(ExerciseSessionRecord::class, filter) { r ->
                    if (!r.startTime.isBefore(r.endTime)) return@readSelected
                    val startDay = dayOf(r.startTime, r.startZoneOffset)
                    if (!dayAccepted(startDay)) return@readSelected
                    val startS = r.startTime.epochSecond
                    val endS = r.endTime.epochSecond
                    val sportName = exerciseName(r.exerciseType, r.title)
                    if (!seenWorkouts.add(Triple(startS, endS, sportName))) return@readSelected
                    // #1205: read the GPS route when the provider attached one. Health Connect gates
                    // route data behind a SEPARATE permission (READ_EXERCISE_ROUTES) that cannot be
                    // requested via the standard dialog — it is granted in Settings or via
                    // ExerciseRouteRequestContract. exerciseRouteResult reports which state this session
                    // is in: Data (we have it), ConsentRequired (the user has not granted), or NoData.
                    // A graceful skip on the latter two keeps the import working without the route, so
                    // the workout still lands with its distance/HR — just no map, same as today.
                    val routePolyline: String? = when (val result = r.exerciseRouteResult) {
                        is ExerciseRouteResult.Data -> {
                            val pts = result.exerciseRoute.route
                                .filter { loc -> !loc.time.isBefore(r.startTime) && !loc.time.isAfter(r.endTime) }
                                .map { loc -> RouteMath.LatLng(loc.latitude, loc.longitude) }
                            if (pts.size >= 2) RouteMath.encode(pts) else null
                        }
                        is ExerciseRouteResult.ConsentRequired -> {
                            routesHeldBack++
                            null
                        }
                        else -> null
                    }
                    workouts.add(
                        WorkoutRow(
                            deviceId = HC_DEVICE,
                            startTs = startS,
                            endTs = endS,
                            sport = sportName,
                            source = HC_WORKOUT_SOURCE,
                            durationS = (endS - startS).toDouble().coerceAtLeast(0.0),
                            // Filled by the #835 post-pass below, which needs the day aggregate (basal = total −
                            // active) and so cannot run until every record has been read. Computing an Active-only
                            // value here too would just be a third full scan of the record lists per workout,
                            // thrown away — the post-pass result always supersedes it.
                            energyKcal = null,
                            avgHr = null,
                            maxHr = null,
                            strain = null,
                            distanceM = null,
                            zonesJSON = null,
                            notes = r.title,
                            routePolyline = routePolyline,
                        )
                    )
                    // Count exercises per local day on the start day for the WHOOP daily backfill.
                    workoutDays.add(startDay)   // #1002: index-parallel to the add() just above
                    bucket(startDay).exerciseCount += 1
                }
            }

            // --- #835: upgrade each workout's calories now the day aggregate exists ---
            // Runs here, not at construction, because the Total-derived estimate needs the day's BASAL
            // burn (total − active), which is only known once every record has been read. Purely a
            // read-side improvement of an imported value: nothing else about the row changes, and a
            // session that already had a good Active credit keeps it (the estimate is a max, not a
            // replacement).
            //
            // Cost: was two FULL record-list scans per workout, O(workouts × kcal records). At
            // WINDOW_YEARS = 10 and ~15-minute provider buckets each list runs to hundreds of thousands
            // of rows, so a first import paid that per workout. Now sorted once into a KcalIndex and
            // range-scanned per window — the fix the previous version of this comment nominated.
            // Sorted ONCE for the whole pass, not per workout: two O(n log n) sorts replace the
            // O(workouts x records) walk the comment above describes. LAZY because an import with no
            // exercise sessions must not pay for two sorts of a ten-year record list to answer nothing.
            val activeIndex by lazy(LazyThreadSafetyMode.NONE) { KcalIndex(activeKcalRecords) }
            val totalIndex by lazy(LazyThreadSafetyMode.NONE) { KcalIndex(totalKcalRecords) }
            for (i in workouts.indices) {
                val w = workouts[i]
                if (w.endTs <= w.startTs) continue
                val day = acc[workoutDays[i]]   // #1002: the key from the record's own offset
                val dayBasal = day?.let {
                    basalKcal(maxSourceDouble(it.totalKcalBySource), maxSourceDouble(it.activeKcalBySource))
                }
                val better = workoutKcal(activeIndex, totalIndex, dayBasal, w.startTs, w.endTs)
                if (better != null) workouts[i] = w.copy(energyKcal = round1(better))
            }

            // T2.3: Read already-persisted Health Connect workouts ONCE so sessions that already carry
            // HR (avgHr + maxHr) and/or distance (distanceM) skip the 2N per-workout Health Connect IPC reads.
            storedWorkouts = if (workouts.isNotEmpty()) {
                runCatchingCancellable {
                    repo.workouts(HC_DEVICE, workouts.minOf { it.startTs }, workouts.maxOf { it.startTs }, limit = 100_000)
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            // Let the provider supply fresh measurements for a renamed session. Only the
            // atomic title correction can verify the old snapshot and fill remaining gaps.
            val existingWorkoutsByKey = storedWorkouts.associateBy { Triple(it.startTs, it.endTs, it.sport) }
            val enrichmentPlans = Array(workouts.size) { i ->
                val w = workouts[i]
                planWorkoutEnrichment(w, existingWorkoutsByKey[Triple(w.startTs, w.endTs, w.sport)])
            }
            for (i in workouts.indices) {
                workouts[i] = enrichmentPlans[i].row
            }

            // Fill per-workout HR (#77): an ExerciseSessionRecord carries no summary HR, so avg/max
            // were stored null and every imported workout showed "–". Intersect each session's window
            // with its HeartRateRecord samples — skipped when the stored workout already carries HR.
            for (i in workouts.indices) {
                if (!enrichmentPlans[i].fetchHr) continue
                val w = workouts[i]
                if (w.endTs <= w.startTs) continue
                val samples = mutableListOf<Pair<Long, Long>>()
                workoutSamples[i] = samples
                readSelected(
                    HeartRateRecord::class,
                    TimeRangeFilter.between(
                        Instant.ofEpochSecond(w.startTs), Instant.ofEpochSecond(w.endTs)
                    ),
                ) { hr ->
                    for (s in hr.samples) samples += s.time.epochSecond to s.beatsPerMinute
                }
                workoutHeartRate(samples, w.startTs, w.endTs)?.let { (avg, max) ->
                    workouts[i] = w.copy(avgHr = avg, maxHr = max)
                }
            }

            // Fill per-workout distance (#215): sum DistanceRecord metres inside each session window —
            // skipped when the stored workout already carries distanceM.
            for (i in workouts.indices) {
                if (!enrichmentPlans[i].fetchDistance) continue
                val w = workouts[i]
                if (w.endTs <= w.startTs) continue
                var meters = 0.0
                val ws = w.startTs
                val we = w.endTs
                readSelected(
                    DistanceRecord::class,
                    TimeRangeFilter.between(
                        Instant.ofEpochSecond(ws - DISTANCE_MATCH_BUFFER_S),
                        Instant.ofEpochSecond(we + DISTANCE_MATCH_BUFFER_S),
                    ),
                ) { d ->
                    val rs = d.startTime.epochSecond
                    val re = d.endTime.epochSecond
                    val overlap = (minOf(re, we) - maxOf(rs, ws)).coerceAtLeast(0)
                    meters += when {
                        re > rs && overlap > 0 -> d.distance.inMeters * (overlap.toDouble() / (re - rs))
                        re <= rs && rs in (ws - DISTANCE_MATCH_BUFFER_S)..(we + DISTANCE_MATCH_BUFFER_S) ->
                            d.distance.inMeters // degenerate zero-length record near the session
                        else -> 0.0
                    }
                }
                if (meters > 0.0) {
                    workouts[i] = w.copy(distanceM = round1(meters))
                }
            }
            // --- Water (#949) ---
            if (readPlan.readHydration) {
                val hydrationStart = end.atZone(zone).toLocalDate().minusDays(HYDRATION_WINDOW_DAYS - 1)
                    .atStartOfDay(zone).toInstant()
                val hydrationEnd = maxOf(end, readPlan.windows.maxOf { it.second })
                hydrationReadOk = readSelected(
                    HydrationRecord::class, TimeRangeFilter.between(hydrationStart, hydrationEnd),
                ) { r ->
                    val day = dayOf(r.startTime, null)
                    hydrationMl[day] = (hydrationMl[day] ?: 0.0) + r.volume.inMilliliters
                }
            }
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            val reason = "Health Connect read failed: ${e.message}"
            return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), failureReason = reason)
        }

        // Zero-fill the whole hydration window and write it, BEFORE the "nothing found" bail below:
        // `acc` holds only the aggregate types, so a user whose Health Connect has water and nothing
        // else would otherwise return early and never see a drop of it. Writing the zeros is what makes
        // a deletion in the source app propagate (see HydrationStore.KEY_IMPORTED).
        // Only when water is actually granted (#150 partial permissions). Without this check a user who
        // declined the water scope would get the whole window written as zeros on every import — thirty
        // pointless rows, and worse, it would erase legitimately imported water the moment the scope was
        // revoked rather than simply leaving it be.
        // Hydration tracking is opt-in and default OFF, so an import must not quietly populate a feature
        // the user has turned off — and skipping it saves writing a window of rows nothing will read.
        if (hydrationReadOk &&
            HealthPermission.getReadPermission(HydrationRecord::class) in granted &&
            hydrationEnabledProvider(context)
        ) {
            val today = end.atZone(zone).toLocalDate()
            val windowDays = (0 until HYDRATION_WINDOW_DAYS.toInt())
                .map { today.minusDays(it.toLong()).toString() }
            try {
                persistHydration(repo, HydrationStore.importWindow(windowDays, hydrationMl))
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                ImportProgress.problem(context, ImportType.HYDRATION.storageKey,
                                       e.message ?: e::class.java.simpleName)
                failedTypes += ImportType.HYDRATION.storageKey
            }
        }

        // Only when workouts were actually read: a skipped read says nothing about routes.
        if (ExerciseSessionRecord::class in selectedRecordTypes && ImportType.WORKOUTS.storageKey !in failedTypes) {
            runCatchingCancellable { prefs(context).edit().putInt(ROUTES_CONSENT_KEY, routesHeldBack).apply() }
        }

        if (acc.isEmpty() && workouts.isEmpty()) {
            if (failedTypes.isNotEmpty()) {
                val reason = "Health Connect sync incomplete (${failedTypes.joinToString(", ")} failed)."
                return SyncOutcome(
                    status = SyncStatus.FAILED,
                    summary = ImportSummary.failure(SOURCE, reason),
                    failureReason = reason,
                    failedTypes = failedTypes,
                )
            }
            readPlan.nextTokenToSave?.let { token ->
                NoopPrefs.setHcChangesToken(context, token)
                NoopPrefs.setHcChangesTokenScope(context, currentScope)
            }
            recordImportRun(context, rows = 0, throughDay = null)
            return SyncOutcome(
                status = SyncStatus.EMPTY,
                summary = ImportSummary(
                    source = SOURCE,
                    counts = emptyMap(),
                    message = "No Health Connect data found to import.",
                ),
            )
        }

        ImportProgress.step(context, ImportProgress.Step.SORTING)

        val appleRows = ArrayList<AppleDaily>(acc.size)
        val dailyRows = ArrayList<DailyMetric>(acc.size)
        // Flattened (day, "weight", kg) points so the cross-source resolver Compare reads can SEE a
        // Health-Connect-only weight history — previously only the Apple-Health *file* importer emitted
        // these, so HC weight showed on Today but was invisible in Compare (#443). Mirrors
        // AppleHealthImporter's metricSeries emission; HC_DEVICE source is treated as apple-equivalent
        // in WhoopRepository.sourceCandidates.
        val metricSeriesRows = ArrayList<MetricSeriesRow>(acc.size)

        for ((day, a) in acc) {
            // #589: de-overlap the per-source maps by MAX (sum within a source, max across sources) so a
            // phone+watch pair doesn't double-count the day's steps / calories. Mirrors the iOS/macOS and
            // Android-XML de-overlap (stepsBySource.values.max()).
            val daySteps = maxSourceLong(a.stepsBySource)
            val dayTotalKcal = maxSourceDouble(a.totalKcalBySource)
            val dayActiveKcal = maxSourceDouble(a.activeKcalBySource)

            // AppleDaily: steps / calories / vo2max / weight / avg-HR.
            val hasApple = daySteps > 0L || dayTotalKcal > 0.0 || dayActiveKcal > 0.0 ||
                a.vo2max != null || a.weightKg != null || a.hrCount > 0
            if (hasApple) {
                appleRows.add(
                    AppleDaily(
                        deviceId = HC_DEVICE,
                        day = day,
                        steps = if (daySteps > 0L) daySteps.toInt() else null,
                        activeKcal = if (dayActiveKcal > 0.0) round1(dayActiveKcal) else null,
                        basalKcal = basalKcal(dayTotalKcal, dayActiveKcal),
                        vo2max = a.vo2max?.let { round1(it) },
                        avgHr = if (a.hrCount > 0) round(a.hrSum.toDouble() / a.hrCount).toInt() else null,
                        maxHr = null,
                        walkingHr = null,
                        weightKg = a.weightKg?.let { round2(it) },
                    )
                )
                a.weightKg?.let { metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "weight", round2(it)) }
                // Health Connect has NO BMI record (Apple Health carries one, which iOS imports directly),
                // so DERIVE it from the day's weight + the user's PROFILE height — the same height NOOP
                // already uses for its calorie / fitness-age estimates (it defaults to 178 cm until the user
                // sets theirs, so this reflects the profile, not a measured BMI). It sits inside the weight
                // gate because BMI needs a weight; the heightCm > 0 guard skips it when a caller passes none.
                // Compare labels this as profile-derived so it isn't mistaken for a measured reading.
                derivedBmi(a.weightKg, heightCm)?.let {
                    metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "bmi", it)
                }
            }

            // Body composition from a smart scale (e.g. a Garmin Index synced via Garmin Connect) is
            // metricSeries-only (no AppleDaily column), so emit it OUTSIDE the hasApple gate — a scale-only
            // day with no steps/HR still records its readings. Same keys + units as the iOS Apple Health
            // import: body_fat as a 0-100 percent, lean_mass in kg.
            a.bodyFatPct?.let { metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "body_fat", round2(it)) }
            a.leanMassKg?.let { metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "lean_mass", round2(it)) }

            // SpO2 as its own Health Connect series on EVERY day, like the iPhone's Apple Health SpO2: a WHOOP 4.0
            // measures none, so a covered day would otherwise never show the phone's reading. The shared core's
            // day read takes it only where the strap's row has no SpO2.
            if (a.spo2Count > 0) metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "spo2", round1(a.spo2Sum / a.spo2Count))

            // DailyMetric (health-connect): preserve explicit Health Connect identity & RMSSD method
            // instead of forging strap rows under "my-whoop"; GooseSourceMerge resolves per-metric precedence.
            val rhr = if (a.rhrCount > 0) round(a.rhrSum.toDouble() / a.rhrCount).toInt() else null
            val hrv = if (a.hrvCount > 0) round1(a.hrvSum / a.hrvCount) else null
            val sleep = if (a.hasSleep) round1(a.sleepMin) else null
            val spo2 = if (a.spo2Count > 0) round1(a.spo2Sum / a.spo2Count) else null
            val resp = if (a.respCount > 0) round1(a.respSum / a.respCount) else null
            val exCount = if (a.exerciseCount > 0) a.exerciseCount else null
            if (hrv != null) metricSeriesRows += MetricSeriesRow(HC_DEVICE, day, "hrv_rmssd", hrv)
            if (rhr != null || hrv != null || sleep != null || spo2 != null || resp != null || exCount != null) {
                dailyRows.add(
                    DailyMetric(
                        deviceId = HC_DEVICE,
                        day = day,
                        totalSleepMin = sleep,
                        restingHr = rhr,
                        // Health Connect exposes RMSSD, not SDNN.
                        avgHrv = hrv,
                        avgSdnn = null,
                        spo2Pct = spo2,
                        respRateBpm = resp,
                        exerciseCount = exCount,
                    )
                )
            }
        }

        // Persist. Register the devices we write under so name() lookups resolve.
        ImportProgress.step(context, ImportProgress.Step.SAVING)
        val committedDays = ArrayList<String>()
        val tokenToCommit = if (failedTypes.isEmpty()) readPlan.nextTokenToSave else null
        try {
            withCommittedChangesToken(tokenToCommit, advance = { token ->
                NoopPrefs.setHcChangesToken(context, token)
                NoopPrefs.setHcChangesTokenScope(context, currentScope)
            }) {
                saveWakeDays(repo, dailyRows, hcSleepSessions, committedDays)
                if (appleRows.isNotEmpty()) {
                    repo.upsertDevice(HC_DEVICE, name = "Health Connect")
                    repo.upsertAppleDaily(appleRows)
                }
                if (metricSeriesRows.isNotEmpty()) repo.upsertMetricSeries(metricSeriesRows)
                if (workouts.isNotEmpty()) {
                    // Correct stale keys where earlier imports used the provider's title as the sport.
                    repo.upsertHealthConnectWorkouts(workouts, legacyTitleRows(storedWorkouts, workouts))
                    fileWorkoutHeartRate(context, workouts, workoutSamples)
                }
            }
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            ImportProgress.problem(context, kindKey = null, reason = e.message ?: e::class.java.simpleName)
            val reason = "Saving Health Connect data failed: ${e.message}"
            return SyncOutcome(SyncStatus.FAILED, ImportSummary.failure(SOURCE, reason), failureReason = reason, failedTypes = failedTypes)
        }

        if (failedTypes.isNotEmpty()) {
            val reason = "Health Connect sync incomplete (${failedTypes.joinToString(", ")} failed)."
            return SyncOutcome(
                status = SyncStatus.FAILED,
                summary = ImportSummary.failure(SOURCE, reason),
                failureReason = reason,
                failedTypes = failedTypes,
            )
        }

        // R5-05: the newest Health Connect height fills the profile (BMI, BMR) when the wearer has not typed one.
        // Its own grant, asked only when the manifest declares it; best-effort like the weight sync below.
        try {
            syncHeight(context)
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
        }

        // Opt-in profile weight sync. Hooked here rather than at the callers so every entry point
        // (periodic auto-sync, Data Sources, onboarding) keeps the profile current. Best-effort like the
        // import stamp below: a profile write must not sink an otherwise good import.
        try {
            HealthConnectWeightSync.syncFromRepository(context, repo)
        } catch (e: Exception) {
            // Best-effort, but a cancelled import must still stop here rather than carry on.
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
        }

        val counts = buildMap {
            if (appleRows.isNotEmpty()) put("appleDaily", appleRows.size)
            if (committedDays.isNotEmpty()) put("dailyMetric", committedDays.size)
            if (workouts.isNotEmpty()) put("workout", workouts.size)
        }

        // Day range across everything we touched (aggregates + workout start days).
        val touchedDays = sortedSetOf<String>().apply {
            addAll(appleRows.map { it.day })
            addAll(committedDays)
            addAll(workoutDays)   // #1002: same keys the workouts were bucketed under
        }
        val firstDay = touchedDays.firstOrNull()
        val lastDay = touchedDays.lastOrNull()

        val total = counts.values.sum()
        // #1735: record that an import RAN and what it brought.
        recordImportRun(context, rows = total, throughDay = lastDay)
        val summary = ImportSummary(
            source = SOURCE,
            counts = counts,
            firstDay = firstDay,
            lastDay = lastDay,
            message = if (total == 0) "Nothing new to import from Health Connect."
            else "Imported $total rows from Health Connect.",
        )
        return SyncOutcome(
            status = if (total == 0) SyncStatus.EMPTY else SyncStatus.COMPLETE,
            summary = summary,
        )
    }

    /**
     * Live top-up of TODAY's Health Connect step total (#150 follow-up). [import] is a manual
     * one-shot, so today's stored steps freeze at import time while the real count keeps climbing —
     * past days were fine, today wasn't. This does ONE StepsRecord read over [startOfDay, now],
     * bucketed by record START day exactly like [import], and rewrites only today's "health-connect"
     * [AppleDaily] row. The existing row is read first and updated via `copy(steps = …)` because
     * [WhoopRepository.upsertAppleDaily] is a Room `@Upsert` — on a (deviceId, day) conflict it
     * REPLACES the whole row, so a fresh steps-only row would null every other column.
     *
     * Returns the live sum, or the stored count when today read zero, or null when Health Connect
     * is unavailable / steps aren't granted / there's nothing at all. Never throws.
     */
    suspend fun refreshTodaySteps(context: Context, repo: WhoopRepository): Int? {
        if (sdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) return null
        if (ImportType.STEPS !in selectedTypes(context)) return null
        val client = client(context)
        val granted = try {
            client.permissionController.getGrantedPermissions()
        } catch (e: Exception) {
            return null
        }
        if (HealthPermission.getReadPermission(StepsRecord::class) !in granted) return null

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val dayKey = today.toString()
        // #589: per-SOURCE sums so the live top-up de-overlaps a phone+watch pair exactly like [import]
        // (sum within a source, MAX across sources), instead of summing them into a ~2x inflated count.
        val stepsBySource = HashMap<String, Long>()
        val selfPackage = context.packageName // #528: skip our own writes (see readAll / isSelfWritten)
        val refreshStart = today.minusDays(1).atStartOfDay(zone).toInstant()
        val refreshEnd = Instant.now()
        // Resilient binary-split on IllegalArgumentException so one zero-duration StepsRecord never blanks out
        // today's live step total.
        if (refreshStart.isBefore(refreshEnd)) {
            readRangeResilient(
                type = StepsRecord::class,
                // #1002: reach back an extra day. The FILTER is in the phone's zone but the day key below is
                // now the record's own, and a record whose offset sits EAST of the phone's zone can belong to
                // today while having started before the phone's midnight — fetching only from midnight would
                // miss it, and the write below replaces a stored count with any non-zero sum, so a miss would
                // overwrite a good figure with a low one. A day of slack covers every real offset (-12..+14).
                // The `== dayKey` test still decides membership, so the extra records are read and discarded;
                // step records are coarse interval rows, a handful per day, so this is cheap on a screen refresh.
                start = refreshStart,
                end = refreshEnd,
                selfPackage = selfPackage,
                minBucketSeconds = 300L,
                recordKey = ::stepsRecordKey,
                onRecord = { r ->
                    // The filter matches by overlap — drop records that STARTED yesterday so the bucketing
                    // agrees with [import]'s dayOf(r.startTime, r.startZoneOffset). #1002: keyed by the
                    // record's own offset for that agreement; `today` stays the phone's zone, which is what
                    // "today" means for a live top-up of the screen you are looking at.
                    if (localDayKey(r.startTime, r.startZoneOffset, zone) == dayKey) {
                        val src = r.metadata.dataOrigin.packageName
                        stepsBySource[src] = (stepsBySource[src] ?: 0L) + r.count
                    }
                },
            ) { lo, hi, token ->
                val page = client.readRecords(
                    ReadRecordsRequest(
                        StepsRecord::class,
                        TimeRangeFilter.between(lo, hi),
                        pageSize = PAGE_SIZE,
                        pageToken = token,
                    ),
                )
                page.records to page.pageToken
            }
        }
        val sum = maxSourceLong(stepsBySource) // #589 de-overlap: max source, not cross-source sum

        val existing = try {
            repo.appleDaily(HC_DEVICE, dayKey, dayKey).firstOrNull()
        } catch (e: Exception) {
            null
        }
        // Zero is indistinguishable from "no data yet today" — never overwrite a stored count with it.
        if (sum <= 0L) return existing?.steps
        val liveSteps = sum.toInt()
        if (existing?.steps == liveSteps) return liveSteps

        val updated = existing?.copy(steps = liveSteps)
            ?: AppleDaily(deviceId = HC_DEVICE, day = dayKey, steps = liveSteps)
        try {
            if (existing == null) repo.upsertDevice(HC_DEVICE, name = "Health Connect")
            repo.upsertAppleDaily(listOf(updated))
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            return existing?.steps
        }
        return liveSteps
    }

    // MARK: - incremental sync, workout enrichment skip, and Today steps cooldown helpers

    internal class TodayStepsCooldown(
        private val cooldownMs: Long = TODAY_STEPS_REFRESH_COOLDOWN_MS,
    ) {
        private val lock = Any()
        private var lastDayKey: String? = null
        private var lastAttemptMs: Long = 0L

        internal data class Token(
            val prevDayKey: String?,
            val prevAttemptMs: Long,
            val stampedDayKey: String,
            val stampedAttemptMs: Long,
        )

        fun shouldRefresh(dayKey: String, nowMs: Long): Boolean = tryAcquire(dayKey, nowMs) != null

        fun tryAcquire(dayKey: String, nowMs: Long): Token? = synchronized(lock) {
            if (lastDayKey == dayKey && lastAttemptMs > 0L && (nowMs - lastAttemptMs) in 0L until cooldownMs) {
                return null
            }
            val token = Token(
                prevDayKey = lastDayKey,
                prevAttemptMs = lastAttemptMs,
                stampedDayKey = dayKey,
                stampedAttemptMs = nowMs,
            )
            lastDayKey = dayKey
            lastAttemptMs = nowMs
            token
        }

        fun rollback(token: Token) = synchronized(lock) {
            if (lastDayKey == token.stampedDayKey && lastAttemptMs == token.stampedAttemptMs) {
                lastDayKey = token.prevDayKey
                lastAttemptMs = token.prevAttemptMs
            }
        }

        fun reset() = synchronized(lock) {
            lastDayKey = null
            lastAttemptMs = 0L
        }
    }

    internal val todayStepsCooldown = TodayStepsCooldown()

    /**
     * Runs [block] behind [cooldown], rolling back the cooldown stamp if the coroutine is cancelled
     * (e.g., when Compose restarts `LaunchedEffect(days, selectedDayKey)` during startup) so an
     * interrupted IPC read never suppresses retries for 5 minutes.
     */
    internal suspend fun <T> runWithTodayStepsCooldown(
        cooldown: TodayStepsCooldown,
        dayKey: String,
        nowMs: Long,
        block: suspend () -> T,
    ): T? {
        val token = cooldown.tryAcquire(dayKey, nowMs) ?: return null
        return try {
            block()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            cooldown.rollback(token)
            throw e
        }
    }

    /** Cooldown-debounced Today steps live top-up used by `ClassicTodayScreen`. */
    suspend fun refreshTodayStepsDebounced(
        context: Context,
        repo: WhoopRepository,
        dayKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Int? = runWithTodayStepsCooldown(todayStepsCooldown, dayKey, nowMs) {
        refreshTodaySteps(context, repo)
    }

    internal data class WorkoutEnrichmentPlan(
        val row: WorkoutRow,
        val fetchHr: Boolean,
        val fetchDistance: Boolean,
    )

    /**
     * Reuses persisted HR (`avgHr` + `maxHr`) and distance (`distanceM`) from a matching stored workout so
     * re-imports skip the `2N` per-workout Health Connect `HeartRateRecord` / `DistanceRecord` IPC reads.
     */
    internal fun planWorkoutEnrichment(
        fresh: WorkoutRow,
        existing: WorkoutRow?,
    ): WorkoutEnrichmentPlan {
        val matched = existing != null &&
            existing.deviceId == fresh.deviceId &&
            existing.source == fresh.source &&
            existing.startTs == fresh.startTs &&
            existing.endTs == fresh.endTs &&
            existing.sport == fresh.sport
        if (!matched) {
            return WorkoutEnrichmentPlan(row = fresh, fetchHr = true, fetchDistance = true)
        }
        val hasHr = existing!!.avgHr != null && existing.maxHr != null
        val hasDistance = existing.distanceM != null
        val merged = fresh.copy(
            energyKcal = fresh.energyKcal ?: existing.energyKcal,
            avgHr = if (hasHr) existing.avgHr else fresh.avgHr,
            maxHr = if (hasHr) existing.maxHr else fresh.maxHr,
            strain = fresh.strain ?: existing.strain,
            distanceM = if (hasDistance) existing.distanceM else fresh.distanceM,
            zonesJSON = fresh.zonesJSON ?: existing.zonesJSON,
            routePolyline = fresh.routePolyline ?: existing.routePolyline,
        )
        return WorkoutEnrichmentPlan(
            row = merged,
            fetchHr = !hasHr,
            fetchDistance = !hasDistance,
        )
    }

    internal fun changesScopeKey(recordTypes: Set<KClass<out Record>>): String =
        recordTypes.map { it.qualifiedName ?: it.simpleName ?: "" }.sorted().joinToString(",")

    internal fun narrowFallbackStart(lastSyncMs: Long, now: Instant, zone: ZoneId): Instant {
        val oldestAllowed = now.atZone(zone).toLocalDate().minusYears(WINDOW_YEARS).atStartOfDay(zone).toInstant()
        if (lastSyncMs > 0L) {
            val candidate = Instant.ofEpochMilli(lastSyncMs).minusSeconds(INCREMENTAL_FALLBACK_OVERLAP_DAYS * 86_400L)
            return when {
                candidate.isBefore(oldestAllowed) -> oldestAllowed
                !candidate.isBefore(now) -> now.minusSeconds(INCREMENTAL_FALLBACK_OVERLAP_DAYS * 86_400L)
                else -> candidate
            }
        }
        return now.atZone(zone).toLocalDate().minusDays(INCREMENTAL_FALLBACK_DEFAULT_DAYS).atStartOfDay(zone).toInstant()
    }

    internal data class ChangesPage(
        val upsertedRecords: List<Record>,
        val deletionCount: Int,
        val nextChangesToken: String,
        val hasMore: Boolean,
        val changesTokenExpired: Boolean,
    ) {
        companion object {
            fun from(response: ChangesResponse): ChangesPage {
                val upserts = ArrayList<Record>()
                var deletions = 0
                for (change in response.changes) {
                    when (change) {
                        is UpsertionChange -> upserts.add(change.record)
                        is DeletionChange -> deletions++
                    }
                }
                return ChangesPage(
                    upsertedRecords = upserts,
                    deletionCount = deletions,
                    nextChangesToken = response.nextChangesToken,
                    hasMore = response.hasMore,
                    changesTokenExpired = response.changesTokenExpired,
                )
            }
        }
    }

    internal data class ChangesPullResult(
        val expired: Boolean,
        val nextToken: String?,
        val upsertedRecords: List<Record>,
        val deletionCount: Int,
        val failed: Boolean = false,
    )

    internal suspend fun pullChangesPages(
        initialToken: String,
        selfPackage: String,
        fetchPage: suspend (String) -> ChangesPage,
    ): ChangesPullResult {
        val upserts = ArrayList<Record>()
        var deletions = 0
        var token = initialToken
        return try {
            while (true) {
                val response = fetchPage(token)
                if (response.changesTokenExpired) {
                    return ChangesPullResult(expired = true, nextToken = null, upsertedRecords = emptyList(), deletionCount = 0)
                }
                for (record in response.upsertedRecords) {
                    if (!isSelfWritten(record.metadata.dataOrigin.packageName, selfPackage)) {
                        upserts.add(record)
                    }
                }
                deletions += response.deletionCount
                val next = response.nextChangesToken
                val progressed = next.isNotBlank() && next != token
                token = if (next.isNotBlank()) next else token
                if (!response.hasMore || !progressed) break
            }
            ChangesPullResult(expired = false, nextToken = token, upsertedRecords = upserts, deletionCount = deletions)
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            ChangesPullResult(expired = false, nextToken = null, upsertedRecords = emptyList(), deletionCount = 0, failed = true)
        }
    }

    private fun inclusiveDayRange(startDay: String, endDay: String): Set<String> {
        if (startDay == endDay) return setOf(startDay)
        val lo = runCatching { LocalDate.parse(startDay) }.getOrNull() ?: return setOf(startDay, endDay)
        val hi = runCatching { LocalDate.parse(endDay) }.getOrNull() ?: return setOf(startDay, endDay)
        if (!hi.isAfter(lo)) return setOf(startDay, endDay)
        val out = LinkedHashSet<String>()
        var cursor = lo
        var count = 0
        while (!cursor.isAfter(hi) && count < 32) {
            out.add(cursor.toString())
            cursor = cursor.plusDays(1)
            count++
        }
        out.add(endDay)
        return out
    }

    private fun previousDayKey(day: String): String? =
        runCatching { LocalDate.parse(day).minusDays(1).toString() }.getOrNull()

    /**
     * All local calendar days affected by an upserted Health Connect record (M2):
     * - `HeartRateRecord` spans `startDay..endDay` plus every sample day and `startDay - 1` (so midnight-crossing
     *   HR batches never drop post-midnight samples and midnight-crossing workouts started the prior evening still enrich).
     * - `DistanceRecord` spans `startDay..endDay` plus `startDay - 1` for midnight-crossing workouts.
     * - `ExerciseSessionRecord` spans `startDay..endDay`.
     */
    internal fun touchedDaysForRecord(record: Record, zone: ZoneId): Set<String> = when (record) {
        is StepsRecord -> setOf(localDayKey(record.startTime, record.startZoneOffset, zone))
        is TotalCaloriesBurnedRecord -> setOf(localDayKey(record.startTime, record.startZoneOffset, zone))
        is ActiveCaloriesBurnedRecord -> setOf(localDayKey(record.startTime, record.startZoneOffset, zone))
        is HeartRateRecord -> buildSet {
            val startDay = localDayKey(record.startTime, record.startZoneOffset, zone)
            val endDay = localDayKey(record.endTime, record.endZoneOffset ?: record.startZoneOffset, zone)
            addAll(inclusiveDayRange(startDay, endDay))
            previousDayKey(startDay)?.let { add(it) }
            for (sample in record.samples) {
                add(localDayKey(sample.time, record.startZoneOffset, zone))
            }
        }
        is RestingHeartRateRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is HeartRateVariabilityRmssdRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is SleepSessionRecord -> setOf(localDayKey(record.endTime, record.endZoneOffset ?: record.startZoneOffset, zone))
        is OxygenSaturationRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is RespiratoryRateRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is Vo2MaxRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is WeightRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is BodyFatRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is LeanBodyMassRecord -> setOf(localDayKey(record.time, record.zoneOffset, zone))
        is ExerciseSessionRecord -> {
            val startDay = localDayKey(record.startTime, record.startZoneOffset, zone)
            val endDay = localDayKey(record.endTime, record.endZoneOffset ?: record.startZoneOffset, zone)
            inclusiveDayRange(startDay, endDay)
        }
        is DistanceRecord -> buildSet {
            val startDay = localDayKey(record.startTime, record.startZoneOffset, zone)
            val endDay = localDayKey(record.endTime, record.endZoneOffset ?: record.startZoneOffset, zone)
            addAll(inclusiveDayRange(startDay, endDay))
            previousDayKey(startDay)?.let { add(it) }
        }
        is HydrationRecord -> setOf(localDayKey(record.startTime, null, zone))
        else -> emptySet()
    }

    private fun recordEndInstant(record: Record): Instant? = when (record) {
        is StepsRecord -> record.endTime
        is TotalCaloriesBurnedRecord -> record.endTime
        is ActiveCaloriesBurnedRecord -> record.endTime
        is HeartRateRecord -> record.samples.maxOfOrNull { it.time }?.let { maxOf(it, record.endTime) } ?: record.endTime
        is RestingHeartRateRecord -> record.time
        is HeartRateVariabilityRmssdRecord -> record.time
        is SleepSessionRecord -> record.endTime
        is OxygenSaturationRecord -> record.time
        is RespiratoryRateRecord -> record.time
        is Vo2MaxRecord -> record.time
        is WeightRecord -> record.time
        is BodyFatRecord -> record.time
        is LeanBodyMassRecord -> record.time
        is ExerciseSessionRecord -> record.endTime
        is DistanceRecord -> record.endTime
        is HydrationRecord -> record.endTime
        else -> null
    }

    internal fun buildReadWindowsForChangedDays(
        days: Set<String>,
        now: Instant,
        zone: ZoneId,
    ): List<Pair<Instant, Instant>> {
        val parsed = days.mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.sorted()
        if (parsed.isEmpty()) return emptyList()
        val spans = ArrayList<Pair<LocalDate, LocalDate>>()
        var spanStart = parsed[0]
        var spanEnd = parsed[0]
        for (i in 1 until parsed.size) {
            val d = parsed[i]
            if (!d.isAfter(spanEnd.plusDays(MAX_CHANGES_MERGE_GAP_DAYS))) {
                spanEnd = d
            } else {
                spans.add(spanStart to spanEnd)
                spanStart = d
                spanEnd = d
            }
        }
        spans.add(spanStart to spanEnd)
        return spans.mapNotNull { (loDay, hiDay) ->
            // ±1 day slack matches #1002 timezone-offset safety while keeping reads tightly bounded.
            val lo = loDay.minusDays(1).atStartOfDay(zone).toInstant()
            val rawHi = hiDay.plusDays(2).atStartOfDay(zone).toInstant()
            val hi = if (rawHi.isAfter(now)) now else rawHi
            if (lo.isBefore(hi)) lo to hi else null
        }
    }

    internal sealed interface SyncWindowDecision {
        data class NoChanges(val nextToken: String) : SyncWindowDecision
        data class ReadWindows(
            val windows: List<Pair<Instant, Instant>>,
            val filterToDays: Set<String>?,
            val nextTokenToSave: String?,
            val fullScan: Boolean,
            val readHydration: Boolean,
        ) : SyncWindowDecision
    }

    internal suspend fun resolveSyncPlan(
        incremental: Boolean,
        storedToken: String?,
        storedScope: String?,
        currentScope: String,
        lastSyncMs: Long,
        now: Instant,
        zone: ZoneId,
        selfPackage: String,
        fetchChanges: suspend (String) -> ChangesPage,
        requestFreshToken: suspend () -> String?,
        nowProvider: () -> Instant = { now },
    ): SyncWindowDecision {
        if (!incremental || (lastSyncMs == 0L && storedToken == null)) {
            val fullStart = now.atZone(zone).toLocalDate().minusYears(WINDOW_YEARS).atStartOfDay(zone).toInstant()
            val freshToken = requestFreshToken()
            val readEnd = maxOf(now, nowProvider())
            return SyncWindowDecision.ReadWindows(
                windows = listOf(fullStart to readEnd),
                filterToDays = null,
                nextTokenToSave = freshToken,
                fullScan = true,
                readHydration = true,
            )
        }

        if (storedToken != null && storedScope == currentScope) {
            val pulled = pullChangesPages(storedToken, selfPackage, fetchChanges)
            if (!pulled.expired && !pulled.failed) {
                val nextToken = pulled.nextToken ?: storedToken
                if (pulled.upsertedRecords.isEmpty() && pulled.deletionCount == 0) {
                    return SyncWindowDecision.NoChanges(nextToken)
                }
                // M3: Refresh readEnd AFTER pullChangesPages completes (and cover max upserted record end)
                // so records written during multi-page getChanges pagination are never dropped when advancing nextToken.
                val afterChangesNow = maxOf(now, nowProvider())
                val maxRecordEnd = pulled.upsertedRecords.mapNotNull { recordEndInstant(it) }.maxOrNull()
                val readEnd = if (maxRecordEnd != null && !maxRecordEnd.isBefore(afterChangesNow)) {
                    maxRecordEnd.plusSeconds(1)
                } else {
                    afterChangesNow
                }
                val hasHydrationChange = pulled.upsertedRecords.any { it is HydrationRecord } || pulled.deletionCount > 0
                if (pulled.deletionCount == 0) {
                    val changedDays = pulled.upsertedRecords.flatMapTo(linkedSetOf()) { touchedDaysForRecord(it, zone) }
                    val windows = buildReadWindowsForChangedDays(changedDays, readEnd, zone)
                    if (windows.isNotEmpty()) {
                        return SyncWindowDecision.ReadWindows(
                            windows = windows,
                            filterToDays = changedDays,
                            nextTokenToSave = nextToken,
                            fullScan = false,
                            readHydration = hasHydrationChange,
                        )
                    }
                }
                // Deletions or un-keyed records fall back to narrow rolling window while advancing the valid token.
                val fallbackStart = narrowFallbackStart(lastSyncMs, readEnd, zone)
                return SyncWindowDecision.ReadWindows(
                    windows = listOf(fallbackStart to readEnd),
                    filterToDays = null,
                    nextTokenToSave = nextToken,
                    fullScan = false,
                    readHydration = true,
                )
            }
        }

        // Token missing, scope changed, expired, or getChanges failed: narrow rolling window [hcLastSync - 2d, readEnd]
        // and request a fresh Changes token for subsequent incremental runs.
        val freshToken = requestFreshToken()
        val readEnd = maxOf(now, nowProvider())
        val fallbackStart = narrowFallbackStart(lastSyncMs, readEnd, zone)
        return SyncWindowDecision.ReadWindows(
            windows = listOf(fallbackStart to readEnd),
            filterToDays = null,
            nextTokenToSave = freshToken,
            fullScan = false,
            readHydration = true,
        )
    }

    // MARK: - paginated read helper

    internal fun invalidWindow(start: Instant, end: Instant): ImportSummary? =
        if (!start.isBefore(end)) ImportSummary.failure(SOURCE, "Health Connect import window is empty.") else null

    /**
     * Read every page of [type] within [filter], invoking [onRecord] for each record.
     * Loops on the response page token so we never miss records past the first page.
     *
     * Returns TRUE when the type was read to completion, FALSE when it was skipped by the catch below.
     * Every accumulating caller ignores this: for them a failed type is simply absent, which costs that
     * type's contribution and nothing else. It matters for a caller whose write REPLACES rather than adds
     * (#949 hydration), because there "read nothing" and "there is nothing" are the same empty map — and
     * treating a swallowed error as an authoritative zero would wipe the stored figure.
     */
    private suspend fun <T : Record> readAll(
        client: HealthConnectClient,
        type: KClass<T>,
        filter: TimeRangeFilter,
        selfPackage: String = "",
        // What went wrong, for a caller that can say so. Defaulted, because the two reads outside an
        // import (the Today steps top-up) have nowhere to put it; every read INSIDE one passes it.
        onFailure: (String) -> Unit = {},
        onRecord: (T) -> Unit,
    ): Boolean = readPages(type, selfPackage, onFailure, onRecord) { token ->
        val page = client.readRecords(ReadRecordsRequest(type, filter, pageSize = PAGE_SIZE, pageToken = token))
        page.records to page.pageToken
    }

    internal suspend fun <T : Record> readPages(
        type: KClass<T>,
        selfPackage: String,
        onFailure: (String) -> Unit,
        onRecord: (T) -> Unit,
        readPage: suspend (String?) -> Pair<List<T>, String?>,
    ): Boolean {
        var pageToken: String? = null
        try {
            do {
                val (records, nextToken) = readPage(pageToken)
                ImportProgress.read(records.size)
                for (record in records) {
                    // #528: never re-ingest what NOOP itself wrote to Health Connect, or "share back"
                    // + import would double-count our own daily totals (steps / active energy / sleep).
                    if (isSelfWritten(record.metadata.dataOrigin.packageName, selfPackage)) continue
                    onRecord(record)
                }
                pageToken = nextToken
            } while (pageToken != null)
        } catch (e: Exception) {
            // One record type failing (e.g. a device/SDK validation quirk like "count must not be less
            // than 1" seen on some Health Connect builds) must NOT abort the whole import — log it and
            // keep whatever was read, so every other data type still comes in (issue #34). The reads
            // accumulate into shared buckets, so a partial type is simply absent, never corrupt.
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            val detail = formatReadFailure(e)
            android.util.Log.w("HealthConnect", "read of ${type.simpleName} failed: $detail")
            onFailure(detail)
            return false
        }
        return true
    }

    internal data class ResilientReadResult(
        val complete: Boolean,
        val skippedBuckets: Int,
        val aborted: Boolean,
        val lastFailureDetail: String?,
    )

    internal fun stepsRecordKey(r: StepsRecord): String {
        val id = r.metadata.id
        return if (id.isNotBlank()) id
        else "${r.metadata.dataOrigin.packageName}:${r.startTime.toEpochMilli()}:${r.endTime.toEpochMilli()}:${r.count}"
    }

    /**
     * Reads `[start, end)` with binary-split isolation on [IllegalArgumentException] (such as a single
     * zero-duration `StepsRecord.<init>:46` poisoning an entire 10-year `readRecords` page). Records already
     * processed on earlier pages or straddling a split midpoint are deduplicated via [recordKey].
     *
     * Non-[IllegalArgumentException] failures (e.g. revoked permission / IPC error) fail immediately
     * without splitting. If more than [maxSkippedBuckets] leaf buckets fail, splitting aborts early.
     */
    internal suspend fun <T : Record> readRangeResilient(
        type: KClass<T>,
        start: Instant,
        end: Instant,
        selfPackage: String,
        minBucketSeconds: Long = 3_600L,
        maxSkippedBuckets: Int = 32,
        recordKey: (T) -> String,
        onRecord: (T) -> Unit,
        readWindowPages: suspend (Instant, Instant, String?) -> Pair<List<T>, String?>,
    ): ResilientReadResult {
        val seen = HashSet<String>()
        var skippedBuckets = 0
        var aborted = false
        var lastFailureDetail: String? = null

        suspend fun readWindow(lo: Instant, hi: Instant): Boolean {
            if (!lo.isBefore(hi)) return true
            var pageToken: String? = null
            try {
                do {
                    val (records, nextToken) = readWindowPages(lo, hi, pageToken)
                    var newCount = 0
                    for (record in records) {
                        if (isSelfWritten(record.metadata.dataOrigin.packageName, selfPackage)) continue
                        if (seen.add(recordKey(record))) {
                            newCount++
                            onRecord(record)
                        }
                    }
                    if (newCount > 0) ImportProgress.read(newCount)
                    pageToken = nextToken
                } while (pageToken != null)
                return true
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                val detail = formatReadFailure(e)
                lastFailureDetail = detail
                if (e is IllegalArgumentException) {
                    val spanSeconds = Duration.between(lo, hi).seconds
                    if (spanSeconds > minBucketSeconds && !aborted) {
                        val mid = lo.plusSeconds(spanSeconds / 2)
                        if (lo.isBefore(mid) && mid.isBefore(hi)) {
                            val leftOk = readWindow(lo, mid)
                            val rightOk = if (!aborted) readWindow(mid, hi) else false
                            return leftOk && rightOk
                        }
                    }
                    skippedBuckets++
                    android.util.Log.w(
                        "HealthConnect",
                        "skipping malformed ${type.simpleName} bucket [$lo, $hi): $detail",
                    )
                    if (skippedBuckets >= maxSkippedBuckets) {
                        aborted = true
                    }
                    return false
                }
                android.util.Log.w("HealthConnect", "read of ${type.simpleName} failed: $detail")
                return false
            }
        }

        val complete = readWindow(start, end)
        return ResilientReadResult(
            complete = complete,
            skippedBuckets = skippedBuckets,
            aborted = aborted,
            lastFailureDetail = lastFailureDetail,
        )
    }

    private fun formatReadFailure(e: Exception): String {
        val frame = e.stackTrace.firstOrNull {
            it.className.startsWith("androidx.health.connect.") || it.className.startsWith("android.health.connect.")
        }
        val location = frame?.let { "${it.className}.${it.methodName}:${it.lineNumber}" } ?: "unavailable"
        return "${e.javaClass.name} sdkFrame=$location"
    }

    // MARK: - strap-coverage helpers

    internal suspend fun saveWakeDays(
        repo: WhoopRepository,
        dailyRows: List<DailyMetric>,
        sessionsByWakeDay: Map<String, List<SleepSession>>,
        committedDays: MutableList<String>,
    ) {
        if (dailyRows.isEmpty()) return
        val whoopRows = dailyRows.filter { it.deviceId == WHOOP }
        val nonWhoopRows = dailyRows.filter { it.deviceId != WHOOP }

        if (nonWhoopRows.isNotEmpty()) {
            val deviceIds = nonWhoopRows.map { it.deviceId }.distinct()
            for (id in deviceIds) {
                repo.upsertDevice(id, name = if (id == HC_DEVICE) SOURCE else id)
            }
            for (row in nonWhoopRows) {
                if (repo.commitHealthConnectWakeDay(row, sessionsByWakeDay[row.day].orEmpty())) {
                    committedDays.add(row.day)
                }
            }
        }

        if (whoopRows.isNotEmpty()) {
            val touched = whoopRows.map { it.day }
            val straps = repo.pairedDevices().filter(com.noop.ble.SourceIdentity::isWhoop)
            val selected = straps.firstOrNull { it.status == com.noop.data.DeviceStatus.active.name }
            val sources = WhoopRepository.rawWhoopSourceIdsFor(selected?.id ?: WHOOP, straps.map { it.id })
            val coverage = sources.flatMap { repo.importedSourceIds(it) + repo.computedSourceIds(it) }.toSet()
            val covered = buildSet {
                for (id in coverage) {
                    addAll(repo.dailyMetricDays(id, touched))
                }
            }
            if (covered.size < whoopRows.size) {
                repo.upsertDevice(WHOOP, name = "WHOOP")
                for (row in whoopRows) {
                    if (row.day !in covered && repo.commitHealthConnectWakeDay(row, sessionsByWakeDay[row.day].orEmpty())) {
                        committedDays.add(row.day)
                    }
                }
            }
        }
    }

    internal suspend fun withCommittedChangesToken(
        token: String?,
        advance: (String) -> Unit,
        persist: suspend () -> Unit,
    ) {
        persist()
        token?.let(advance)
    }

    /**
     * True when [id] is a strap-native daily-metric source: the canonical raw "my-whoop", ANY
     * on-device computed "-noop" source, or an actively paired strap's raw "whoop-<mac>" id.
     * These are the sources whose days the HC backfill must never shadow; importer-owned sources
     * ("health-connect", "apple-health", band importers) are NOT strap coverage. Internal (not
     * private) so source classification can be tested without the Android client.
     */
    @Deprecated("Use the registry and ordered source union when a store is available")
    internal fun isStrapNativeSourceId(id: String): Boolean {
        val s = id.lowercase()
        return s == WHOOP || WhoopRepository.isDetectedWorkout(s) || s.startsWith("whoop-")
    }

    // MARK: - field mapping helpers

    /** Sum of asleep-stage durations (minutes) clamped to `[clampedStart, clampedEnd]`. Excludes AWAKE / OUT_OF_BED / UNKNOWN. */
    private fun asleepMinutesClamped(
        r: SleepSessionRecord,
        clampedStart: Instant,
        clampedEnd: Instant,
    ): Double {
        if (r.stages.isEmpty()) return 0.0
        var min = 0.0
        for (stage in r.stages) {
            if (stage.stage in ASLEEP_STAGES) {
                val lo = maxOf(stage.startTime, clampedStart)
                val hi = minOf(stage.endTime, clampedEnd)
                if (lo.isBefore(hi)) {
                    min += (hi.epochSecond - lo.epochSecond) / 60.0
                }
            }
        }
        return min
    }

    /** Build the `[{stage,min},...]` stagesJSON clamped to `[clampedStart, clampedEnd]`. */
    private fun hcStagesJsonClamped(
        r: SleepSessionRecord,
        clampedStart: Instant,
        clampedEnd: Instant,
    ): String? {
        if (r.stages.isEmpty()) return null
        var light = 0.0; var deep = 0.0; var rem = 0.0; var awake = 0.0
        for (s in r.stages) {
            val lo = maxOf(s.startTime, clampedStart)
            val hi = minOf(s.endTime, clampedEnd)
            if (!lo.isBefore(hi)) continue
            val min = (hi.epochSecond - lo.epochSecond) / 60.0
            when (s.stage) {
                SleepSessionRecord.STAGE_TYPE_LIGHT -> light += min
                SleepSessionRecord.STAGE_TYPE_DEEP -> deep += min
                SleepSessionRecord.STAGE_TYPE_REM -> rem += min
                SleepSessionRecord.STAGE_TYPE_AWAKE -> awake += min
                else -> {}   // SLEEPING (generic) / UNKNOWN: counted in totalSleepMin, no sub-stage split
            }
        }
        if (light == 0.0 && deep == 0.0 && rem == 0.0 && awake == 0.0) return null
        val arr = org.json.JSONArray()
        fun seg(stage: String, min: Double) {
            if (min > 0.0) arr.put(org.json.JSONObject().put("stage", stage).put("min", min))
        }
        seg("light", light); seg("deep", deep); seg("rem", rem); seg("awake", awake)
        return if (arr.length() == 0) null else arr.toString()
    }

    /** SleepSessionRecord stage ints that count as "asleep". */
    private val ASLEEP_STAGES: Set<Int> = setOf(
        SleepSessionRecord.STAGE_TYPE_LIGHT,
        SleepSessionRecord.STAGE_TYPE_DEEP,
        SleepSessionRecord.STAGE_TYPE_REM,
        SleepSessionRecord.STAGE_TYPE_SLEEPING, // generic "asleep" with no sub-stage
    )

    /**
     * #528 — true when a record's origin is NOOP itself, so [readAll] skips it on import. Without this,
     * turning on "share back" makes a later import re-read NOOP's own daily totals and SUM them on top
     * of the original source records (cumulative steps / active energy / sleep would ~double). HC's
     * `dataOriginFilter` is include-only, so the exclusion has to be a code-level package check here.
     * Empty [selfPackage] (origin undeterminable) never skips, so we err toward keeping data.
     */
    internal fun isSelfWritten(originPackage: String, selfPackage: String): Boolean =
        selfPackage.isNotEmpty() && originPackage == selfPackage

    /**
     * #1002: which local civil day a record belongs to, keyed by the offset the record was RECORDED
     * in rather than the phone's zone at import time.
     *
     * What this does NOT fix, because it was never broken: DST. [zone] is a REGION id
     * (`ZoneId.systemDefault()` returns e.g. `Europe/London`, not a fixed `+01:00`), and
     * `LocalDate.ofInstant` applies that region's rules AT THE GIVEN INSTANT — so a January instant
     * is already keyed with the January offset even when the import runs in July. Pinning a fixed
     * current offset is what would break DST, and the importer never did that.
     *
     * What it does fix is travel and relocation: a record written at 01:30 in Tokyo is the 16th to
     * the person who made it, but a phone now set to `Europe/London` resolves the same instant to
     * the 15th. `WINDOW_YEARS` is 10, so one import keys a decade of history that way, and importing
     * again after moving re-keys the same records differently — which surfaces as a doubled day
     * beside a gap rather than as an obviously wrong timestamp.
     *
     * [offset] is nullable because Health Connect's `startZoneOffset` / `zoneOffset` are optional and
     * plenty of writers leave them null; the phone's zone stays the fallback, so behaviour is
     * unchanged for every record that carries no offset. `ZoneOffset` is a `ZoneId`, so the two cases
     * differ only in which rules resolve the instant.
     */
    internal fun localDayKey(instant: Instant, offset: ZoneOffset?, zone: ZoneId): String =
        // Not `LocalDate.ofInstant` (API 34): minSdk is 26 and desugaring is off.
        instant.atZone(offset ?: zone).toLocalDate().toString()

    /**
     * #589 de-overlap for a per-source step map: SUM is already folded WITHIN each source by the read
     * lambda, so the day total is the MAX source (a phone AND a watch both report the same walk, so the
     * cross-source SUM would ~double-count). An empty map (no sources that day) yields 0. Factored out
     * (and internal) so the de-overlap semantics can be unit-tested without a HealthConnectClient,
     * mirroring the iOS/macOS `stepsBySource.values.max()` and the Android XML importer's `maxOrNull()`.
     */
    internal fun maxSourceLong(bySource: Map<String, Long>): Long = bySource.values.maxOrNull() ?: 0L

    /** One Health Connect energy record's window + value, tagged with the writing app so the
     *  per-workout credit can de-overlap across sources the way the day totals do (#589, #835). */
    internal data class KcalRecord(
        val startS: Long,
        val endS: Long,
        val kcal: Double,
        val source: String,
    )

    /** #589 de-overlap for a per-source calorie map (Double twin of [maxSourceLong]); empty -> 0.0. */
    internal fun maxSourceDouble(bySource: Map<String, Double>): Double = bySource.values.maxOrNull() ?: 0.0

    /**
     * #951 — the BMI value the importer stores for a day, DERIVED from the day's weight + the user's
     * profile height (Health Connect has no BMI record, unlike Apple Health). Returns null — so no
     * "bmi" metricSeries point is written — when there's no weight that day or no usable profile
     * height (heightCm <= 0), so a missing height never fabricates a value. Uses the same
     * [FitnessAgeEngine.bmi] the calorie / fitness-age estimates use, rounded to two places like the
     * other body-composition series. Factored out (and internal) so the derive-or-skip contract can be
     * unit-tested without a HealthConnectClient.
     */
    internal fun derivedBmi(weightKg: Double?, heightCm: Double): Double? {
        if (heightCm <= 0.0) return null
        val w = weightKg ?: return null
        return round2(FitnessAgeEngine.bmi(w, heightCm))
    }

    /**
     * Derive basal kcal = total - active when both are present and positive; else null.
     * Takes the already de-overlapped per-day totals (#589 max-across-sources), not the raw [DayAcc],
     * so basal is computed from the same source-deduplicated totals the row writes for active.
     */
    private fun basalKcal(totalKcal: Double, activeKcal: Double): Double? {
        if (totalKcal <= 0.0) return null
        val basal = totalKcal - activeKcal
        return if (basal > 0.0) round1(basal) else null
    }

    /**
     * A start-sorted view of a kcal record list, so a per-workout window query can RANGE-scan instead of
     * walking the whole list (#835 follow-up).
     *
     * The post-pass calls [sumKcalInWindow] twice per workout, and each call scanned every record in the
     * import window. `WINDOW_YEARS` is 10 and providers write these in ~15-minute buckets, so each list
     * runs to hundreds of thousands of rows: the shape is O(workouts x records), which the original
     * comment flagged as "fine at realistic sizes; if a multi-year import ever makes it hurt, sort both
     * lists by start and range-scan". This is that.
     *
     * Correctness rests on one bound: a record overlaps `[startS, endS)` only if it STARTS before `endS`
     * and ENDS after `startS`. Sorted by start, the first is a binary search. The second needs a floor,
     * and [maxLenS] supplies it — no record can reach further back than the longest one in the list. The
     * resulting slice is therefore a SUPERSET of the overlapping records, never a subset.
     *
     * It then hands that slice to [sumKcalInWindow] unchanged, so the per-source max, the partial-overlap
     * proration and the empty/null behaviour are the same code, not a reimplementation of it. The window
     * arithmetic that decides a calorie figure is not worth duplicating for speed.
     */
    internal class KcalIndex(private val records: List<KcalRecord>) {
        // NOTE: these three properties initialise in DECLARATION order and each reads the one above —
        // maxLenS feeds usable, usable gates order. Reordering them would silently yield 0/false/empty
        // rather than a compile error.
        private val maxLenS: Long = records.maxOfOrNull { it.endS - it.startS } ?: 0L

        /**
         * Whether narrowing can narrow anything, decided ONCE here rather than per query.
         *
         * The lower bound reaches back by [maxLenS], so a single record spanning a large share of the
         * corpus — a weekly or lifetime aggregate row, which providers do write — makes every slice the
         * whole list. Sorting that per query is worse than the scan this replaces. When the longest
         * record is not comfortably shorter than the whole span, the index simply is not built and
         * every query goes straight to the original scan, so this can never cost more than it saves.
         * A per-DAY coarse record, the common case the workoutKcal note describes, passes this easily.
         */
        private val usable: Boolean = run {
            if (records.size < 2 || maxLenS <= 0L) return@run false
            val span = (records.maxOf { it.endS }) - (records.minOf { it.startS })
            span > 0L && maxLenS * 20L < span
        }

        /**
         * Record indices ordered by start time. An `IntArray` rather than a sorted list of records or of
         * `IndexedValue` wrappers: this runs on a phone mid-import over hundreds of thousands of rows,
         * and the wrapper form allocates one object per record — megabytes of garbage to answer a few
         * hundred queries. The indices double as the original ordering [sumInWindow] restores.
         *
         * Empty, and never sorted, when [usable] is false.
         */
        private val order: IntArray =
            if (usable) {
                IntArray(records.size) { it }.also { a ->
                    // This DOES box, once, to get a comparator sort: what the IntArray buys is the
                    // RETAINED footprint — the boxes and the temporary list are collectable the moment
                    // this returns, whereas a sorted List<IndexedValue> would be held for the whole
                    // import. A primitive sort-by-key would avoid the boxing too, but packing a start
                    // time and an index into one Long assumes both stay inside 32 bits, and a
                    // pre-1970 timestamp would break it silently. Not worth that for a one-off sort.
                    val sortedIdx = a.toTypedArray().sortedBy { records[it].startS }
                    for (i in sortedIdx.indices) a[i] = sortedIdx[i]
                }
            } else {
                IntArray(0)
            }

        /** First index whose `startS >= value`; `size` when none. Plain lower-bound bisection. */
        private fun lowerBound(value: Long): Int {
            var lo = 0
            var hi = order.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (records[order[mid]].startS < value) lo = mid + 1 else hi = mid
            }
            return lo
        }

        /**
         * Bit-identical to `sumKcalInWindow(allRecords, startS, endS)`, over a narrowed slice.
         *
         * The slice is restored to the ORIGINAL record order before delegating, which is not
         * fussiness: `sumKcalInWindow` accumulates each source with `+`, and floating-point addition
         * is not associative, so summing the same records start-sorted rather than as-read moves the
         * result by an ULP or two. Measured on an adversarial corpus, 104 of 595 windows differed by
         * up to 1.8e-15 before this line existed. `round1` downstream would have absorbed all of it,
         * but "same numbers as the scan" is a claim worth being literally true rather than nearly
         * true — the slice is a handful of records, so re-ordering it costs nothing next to the
         * hundreds of thousands of rows this avoids walking.
         */
        fun sumInWindow(startS: Long, endS: Long): Double? {
            if (endS <= startS) return null
            if (!usable) return sumKcalInWindow(records, startS, endS)
            val lo = lowerBound(startS - maxLenS)
            val hi = lowerBound(endS)
            if (hi <= lo) return null
            // Second guard, for a WIDE window rather than a long record: a slice that is most of the
            // list is cheaper to walk than to sort. Either branch ends in the same sumKcalInWindow over
            // the same records, so the answer is identical and only the route changes.
            if ((hi - lo) * 20 > records.size) return sumKcalInWindow(records, startS, endS)
            // Sorting the indices ascending IS restoring the original order — they are positions in
            // `records`. See the note above on why that matters for the arithmetic.
            val slice = order.copyOfRange(lo, hi).sorted().map { records[it] }
            return sumKcalInWindow(slice, startS, endS)
        }
    }

    /**
     * Active-calorie kcal attributable to an exercise session: for every active-calorie record that
     * overlaps [startS, endS], credit the kcal in proportion to the overlap fraction. Time-weighting
     * (not a flat overlap test) means a per-minute record fully inside the session counts in full,
     * while a day-spanning total record only contributes the session's slice — so neither under- nor
     * grossly over-credits. Returns null when nothing overlaps, so an energy-less session stays blank
     * rather than showing 0. (#117)
     */
    internal fun sumKcalInWindow(
        records: List<KcalRecord>,
        startS: Long,
        endS: Long,
    ): Double? {
        if (endS <= startS) return null
        // #835: sum WITHIN a source, then take the MAX source — never a cross-source sum. A phone and a
        // watch both writing ActiveCaloriesBurned over the same ride used to be ADDED together, roughly
        // doubling the session. The day totals already de-overlap this way (#589); the per-workout credit
        // did not, despite the comment at the read site claiming it did.
        val bySource = HashMap<String, Double>()
        for (r in records) {
            val overlap = minOf(endS, r.endS) - maxOf(startS, r.startS)
            if (overlap <= 0L) continue
            val recLen = (r.endS - r.startS).coerceAtLeast(1L)
            bySource[r.source] =
                (bySource[r.source] ?: 0.0) + r.kcal * (overlap.toDouble() / recLen.toDouble())
        }
        return bySource.values.maxOrNull()?.takeIf { it > 0.0 }
    }

    /**
     * Index-backed twin of [workoutKcal] for the per-workout post-pass (#835 follow-up). Same
     * arithmetic — it differs only in how the two windows are gathered. The list-taking overload below
     * stays as the reference the unit tests pin.
     */
    internal fun workoutKcal(
        activeIndex: KcalIndex,
        totalIndex: KcalIndex,
        dayBasalKcal: Double?,
        startS: Long,
        endS: Long,
    ): Double? {
        if (endS <= startS) return null
        val fromActive = activeIndex.sumInWindow(startS, endS)
        val totalInWindow = totalIndex.sumInWindow(startS, endS)
        // Health Connect supplies provider totals, not HR buckets. Use the same interval
        // coverage as the imported records for the basal component of gross energy.
        val resting = dayBasalKcal?.let { basal ->
            sumKcalInWindow(listOf(KcalRecord(startS, startS + java.time.Duration.ofDays(1).seconds,
                basal, SOURCE)), startS, endS)
        }
        val net = totalInWindow?.minus(resting ?: 0.0)
        return listOfNotNull(fromActive, net).maxOrNull()?.takeIf { it > 0.0 }
    }

    /**
     * #835 — a workout's active kcal, taking the BEST of the two energy streams Health Connect exposes
     * rather than only `ActiveCaloriesBurned`.
     *
     * Two ways the Active-only credit came out too low:
     *  - the session's source writes `TotalCaloriesBurned` and no Active at all, so the workout was
     *    credited only with whatever unrelated background Active happened to overlap it;
     *  - the only Active cover is a COARSE record (one per day is common), and prorating it by time
     *    assumes calories burn uniformly — a hard hour inside a 24 h record reads as 1/24 of the day.
     *
     * So also derive a candidate from Total: prorated Total over the window, minus the window's share of
     * the day's basal burn ([dayBasalKcal] spread evenly over 24 h — basal genuinely IS near-uniform, so
     * prorating THAT is sound in a way prorating a workout's active burn is not). Take whichever estimate
     * is larger: a stray background record is small, real session coverage is not, so the max picks the
     * stream that actually resolves this session without needing a threshold. Where both streams cover it
     * properly they agree, and the max is a no-op.
     *
     * Returns null when neither stream yields anything positive — no fabricated number.
     */
    internal fun workoutKcal(
        activeRecords: List<KcalRecord>,
        totalRecords: List<KcalRecord>,
        dayBasalKcal: Double?,
        startS: Long,
        endS: Long,
    ): Double? {
        if (endS <= startS) return null
        return workoutKcal(KcalIndex(activeRecords), KcalIndex(totalRecords), dayBasalKcal, startS, endS)
    }

    /**
     * The sport of a Health Connect exercise session: the EXERCISE_TYPE_* label first, since everything downstream
     * (the sport's symbol, cardio or strength, walk bundling, Effort) reads the sport, and a provider's free title
     * ("Morning Run", "Seed run") matched none of it. The title stays in the workout's notes; it names the sport only
     * when the type has no label of its own, else "Workout". Fork (DX23876), 2026-11-11.
     */
    internal fun exerciseName(exerciseType: Int, title: String?): String =
        EXERCISE_TYPE_NAMES[exerciseType] ?: title?.trim()?.takeIf { it.isNotEmpty() } ?: "Workout"

    /**
     * Hands each session's heart rate to the shared core, which files it by the minute and works out the session's
     * Effort from it (or from the strap's trace when the strap was worn), as iOS does for Apple Health's workouts
     * (`WorkoutHeartRateFills.fillHealthConnect`, AI-35). Best effort: a failure leaves the sessions without Effort.
     */
    private fun fileWorkoutHeartRate(context: Context, workouts: List<WorkoutRow>, samples: Map<Int, List<Pair<Long, Long>>>) {
        if (!com.noop.core.CoreRuntime.available || workouts.isEmpty() || samples.isEmpty()) return
        runCatching {
            val list = org.json.JSONArray()
            workouts.forEachIndexed { i, w ->
                val sessionSamples = samples[i] ?: return@forEachIndexed
                val pts = org.json.JSONArray()
                sessionSamples.forEach { (ts, bpm) -> pts.put(org.json.JSONArray().put(ts).put(bpm)) }
                list.put(org.json.JSONObject().put("startTs", w.startTs).put("sport", w.sport).put("samples", pts))
            }
            if (list.length() == 0) return
            val args = org.json.JSONObject().put("workouts", list)
            com.noop.prefs.ProfileStore.from(context).refreshHrMax()?.bpm?.takeIf { it > 0 }?.let { args.put("maxHR", it.toDouble()) }
            com.noop.core.CoreRuntime.call("healthConnect.workoutHeartRate", args.toString())
        }
    }

    /**
     * Only correct a unique title match for the same interval. A different session
     * can start at the same second, and its measurements and route must stay with it.
     */
    internal fun legacyTitleRows(stored: List<WorkoutRow>, fresh: List<WorkoutRow>): List<WorkoutRow> {
        val byStart = fresh.filter { it.deviceId == HC_DEVICE && it.source == HC_WORKOUT_SOURCE }.groupBy { it.startTs }
        return stored.filter { old ->
            val incoming = byStart[old.startTs] ?: return@filter false
            val replacement = incoming.singleOrNull { it.notes?.trim() == old.sport } ?: return@filter false
            old.deviceId == HC_DEVICE && old.source == HC_WORKOUT_SOURCE && old.sport.isNotBlank() &&
                (old.notes == null || old.notes.trim() == old.sport) && old.endTs == replacement.endTs &&
                incoming.none { it.sport == old.sport } && incoming.count { it.sport == replacement.sport } == 1
        }
    }

    /**
     * A session's average and highest heart rate from its (epoch second, bpm) samples, or null when they cover under 70 % of
     * its minutes. Twin of the core's rule (`MeasuredEnough.ofSession` over `WorkoutHeartRateFill.coverage`): a minute at one
     * a second is no more of a 40-minute run than one reading.
     */
    internal fun workoutHeartRate(samples: List<Pair<Long, Long>>, startTs: Long, endTs: Long): Pair<Int, Int>? {
        val valid = samples.filter { it.second in 25..250 }
        if (valid.isEmpty()) return null
        val covered = valid.filter { it.first in startTs until endTs }.map { (it.first - startTs) / 60 }.distinct().size
        val possible = maxOf(1L, (endTs - startTs + 59) / 60)
        if (covered == 0 || covered * 10 < possible * 7) return null
        return round(valid.sumOf { it.second }.toDouble() / valid.size).toInt() to valid.maxOf { it.second }.toInt()
    }

    /**
     * Map of common ExerciseSessionRecord.EXERCISE_TYPE_* constants to readable labels. We reference the
     * library constants directly rather than hardcoding ints — the old hardcoded values were WRONG (e.g.
     * 79 was mapped to "Swimming" but 79 is actually WALKING, so a walking session showed as swimming —
     * issue #53; 80 was "Swimming" but is WATER_POLO; 82 was "Walking" but is WHEELCHAIR; etc.). Using
     * the constants makes the int↔label mapping impossible to get wrong, and a renamed/removed constant
     * becomes a compile error instead of a silent mismatch. Unknown types fall back to "Workout".
     */
    private val EXERCISE_TYPE_NAMES: Map<Int, String> = mapOf(
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING to "Running",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL to "Running",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING to "Cycling",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY to "Cycling",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER to "Swimming",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL to "Swimming",
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING to "Strength",
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING to "Walking",
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING to "Hiking",
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA to "Yoga",
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING to "Rowing",
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE to "Rowing",
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING to "HIIT",
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL to "Elliptical",
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES to "Pilates",
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING to "Boxing",
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON to "Badminton",
        ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL to "Baseball",
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL to "Basketball",
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER to "Soccer",
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING to "Weightlifting",
        // Racket / team / misc sports that were missing from the map (found via a volleyball session
        // that imported as a generic "Workout"): an untitled session of any type below used to lose
        // its sport identity even though the record itself imported fine.
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL to "Volleyball",
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS to "Tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS to "Table Tennis",
        ExerciseSessionRecord.EXERCISE_TYPE_SQUASH to "Squash",
        ExerciseSessionRecord.EXERCISE_TYPE_RACQUETBALL to "Racquetball",
        ExerciseSessionRecord.EXERCISE_TYPE_HANDBALL to "Handball",
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_HOCKEY to "Ice Hockey",
        ExerciseSessionRecord.EXERCISE_TYPE_ROLLER_HOCKEY to "Roller Hockey",
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN to "Football",
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AUSTRALIAN to "Football",
        ExerciseSessionRecord.EXERCISE_TYPE_RUGBY to "Rugby",
        ExerciseSessionRecord.EXERCISE_TYPE_CRICKET to "Cricket",
        ExerciseSessionRecord.EXERCISE_TYPE_SOFTBALL to "Softball",
        ExerciseSessionRecord.EXERCISE_TYPE_WATER_POLO to "Water Polo",
        ExerciseSessionRecord.EXERCISE_TYPE_GOLF to "Golf",
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING to "Dancing",
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS to "Martial Arts",
        ExerciseSessionRecord.EXERCISE_TYPE_FENCING to "Fencing",
        ExerciseSessionRecord.EXERCISE_TYPE_GYMNASTICS to "Gymnastics",
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS to "Calisthenics",
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING to "Stretching",
        ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS to "Exercise Class",
        ExerciseSessionRecord.EXERCISE_TYPE_BOOT_CAMP to "Boot Camp",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING to "Stair Climbing",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE to "Stair Climbing",
        ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING to "Climbing",
        ExerciseSessionRecord.EXERCISE_TYPE_SKIING to "Skiing",
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING to "Snowboarding",
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWSHOEING to "Snowshoeing",
        ExerciseSessionRecord.EXERCISE_TYPE_ICE_SKATING to "Skating",
        ExerciseSessionRecord.EXERCISE_TYPE_SKATING to "Skating",
        ExerciseSessionRecord.EXERCISE_TYPE_SURFING to "Surfing",
        ExerciseSessionRecord.EXERCISE_TYPE_PADDLING to "Paddling",
        ExerciseSessionRecord.EXERCISE_TYPE_SAILING to "Sailing",
        ExerciseSessionRecord.EXERCISE_TYPE_SCUBA_DIVING to "Diving",
        ExerciseSessionRecord.EXERCISE_TYPE_FRISBEE_DISC to "Frisbee",
    )

    private fun round1(x: Double) = round(x * 10.0) / 10.0
    private fun round2(x: Double) = round(x * 100.0) / 100.0

    /** Per-local-day accumulator. */
    private class DayAcc {
        // #589: per-SOURCE sums (keyed by dataOrigin.packageName), reduced by MAX across sources at
        // write-out so a phone+watch pair that both report the same steps/calories doesn't double-count.
        // Mirrors the iOS/macOS + Android-XML de-overlap (sum within a source, max across sources).
        val stepsBySource = HashMap<String, Long>()
        val totalKcalBySource = HashMap<String, Double>()
        val activeKcalBySource = HashMap<String, Double>()

        var hrSum: Long = 0L
        var hrCount: Int = 0

        var rhrSum: Long = 0L
        var rhrCount: Int = 0

        var hrvSum: Double = 0.0
        var hrvCount: Int = 0

        var sleepMin: Double = 0.0
        var hasSleep: Boolean = false

        var spo2Sum: Double = 0.0
        var spo2Count: Int = 0

        var respSum: Double = 0.0
        var respCount: Int = 0

        var vo2max: Double? = null
        var vo2maxTs: Long = Long.MIN_VALUE

        var weightKg: Double? = null
        var weightTs: Long = Long.MIN_VALUE

        var bodyFatPct: Double? = null
        var bodyFatTs: Long = Long.MIN_VALUE
        var leanMassKg: Double? = null
        var leanMassTs: Long = Long.MIN_VALUE

        var exerciseCount: Int = 0
    }
}
