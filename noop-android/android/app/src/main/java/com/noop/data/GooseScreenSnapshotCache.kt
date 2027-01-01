package com.noop.data

import com.noop.core.CoreRead.TIME_SENSITIVE_DAY_TTL_MS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal class GooseScreenSnapshotCache(
    private val maxEntries: Int = 24,
    private val maxApproxBytes: Long = 6L shl 20,
    private val maxEntryBytes: Long = 1L shl 20,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    data class Key(
        val route: String,
        val args: String,
        val epochDay: Long,
        val isToday: Boolean,
        val zoneId: String,
        val readerScope: String,
        val coreRevision: Long,
        val biohackGeneration: Long,
        val foodRevision: Long,
        val localEpoch: Long,
        val variant: String,
    ) {
        fun sameScreen(other: Key): Boolean =
            route == other.route && args == other.args && epochDay == other.epochDay &&
                zoneId == other.zoneId && readerScope == other.readerScope && variant == other.variant
    }

    class Hit<T : Any>(val value: T, val fresh: Boolean)

    private data class Entry(
        val value: Any,
        val bytes: Long,
        val savedAt: Long,
        val inputs: GooseSnapshotIdentity,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var bytes = 0L
    private val mutationEpoch = MutableStateFlow(0L)
    val localEpochChanges = mutationEpoch.asStateFlow()
    val localEpoch: Long get() = mutationEpoch.value
    fun noteLocalMutation(): Long = mutationEpoch.updateAndGet { it + 1 }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> peek(key: Key, identityInputs: List<Any?> = emptyList()): Hit<T>? = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized null
        if (entry.inputs != GooseSnapshotIdentity(identityInputs)) return@synchronized null
        val age = clockMs() - entry.savedAt
        Hit(entry.value as T, !key.isToday || age in 0 until TIME_SENSITIVE_DAY_TTL_MS)
    }

    fun put(key: Key, value: Any, approxBytes: Long, identityInputs: List<Any?> = emptyList()) {
        require(approxBytes >= 0)
        synchronized(lock) {
            if (entries.keys.any { previous ->
                key.sameScreen(previous) && (previous.coreRevision > key.coreRevision ||
                    previous.biohackGeneration > key.biohackGeneration || previous.foodRevision > key.foodRevision ||
                    previous.localEpoch > key.localEpoch)
            }) return
            val iterator = entries.iterator()
            while (iterator.hasNext()) {
                val (previous, entry) = iterator.next()
                if (key.sameScreen(previous)) {
                    bytes -= entry.bytes
                    iterator.remove()
                }
            }
            if (approxBytes > maxEntryBytes || approxBytes > maxApproxBytes) return
            entries[key] = Entry(value, approxBytes, clockMs(), GooseSnapshotIdentity(identityInputs.toList()))
            bytes += approxBytes
            val eldest = entries.iterator()
            while (entries.size > maxEntries || bytes > maxApproxBytes) {
                bytes -= eldest.next().value.bytes
                eldest.remove()
            }
        }
    }

    // Strain's dismissal set is a repository input. Recover the hash from a committed
    // entry for the current scope/revision so Frame 0 does not need a repository read.
    fun resolveStrainKey(key: Key, identity: GooseSnapshotIdentity): Key = synchronized(lock) {
        entries.entries.lastOrNull { (stored, value) ->
            stored.copy(variant = key.variant) == key && value.inputs == identity
        }?.key ?: key
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        bytes = 0
    }
}

internal class GooseSnapshotIdentity(val inputs: List<Any?>) {
    override fun equals(other: Any?): Boolean =
        other is GooseSnapshotIdentity && inputs.size == other.inputs.size &&
            inputs.indices.all { inputs[it] === other.inputs[it] }

    override fun hashCode(): Int = inputs.fold(0) { hash, input -> 31 * hash + System.identityHashCode(input) }
}

internal data class GooseSnapshotKeyInputs(
    val zoneId: String,
    val readerScope: String,
    val coreRevision: Long,
    val biohackGeneration: Long,
    val foodRevision: Long,
    val localEpoch: Long,
    /** F3: [coreRevision] without dose-journal writes ([com.noop.core.CoreReaderState.storeRevision]). */
    val storeRevision: Long = coreRevision,
    val sampleSessionToken: String = "live",
    val sampleMutationRevision: Long = 0L,
)

internal object GooseSnapshotKeys {
    private fun GooseSnapshotKeyInputs.key(
        route: String,
        day: Long,
        today: Long,
        args: String = "",
        variant: String = "",
        biohack: Boolean = false,
        food: Boolean = false,
        doseBlind: Boolean = false,
    ): GooseScreenSnapshotCache.Key {
        val scopedReader = "$readerScope|$sampleSessionToken"
        val scopedVariant = if (sampleSessionToken == "live") variant else "$variant|sm:$sampleMutationRevision"
        return GooseScreenSnapshotCache.Key(
            route, args, day, day == today, zoneId, scopedReader, if (doseBlind) storeRevision else coreRevision,
            if (biohack) biohackGeneration else 0L,
            if (food) foodRevision else 0L,
            localEpoch, scopedVariant,
        )
    }

    fun today(inputs: GooseSnapshotKeyInputs, day: Long, today: Long, variant: String) =
        inputs.key("today", day, today, variant = variant, biohack = true, food = true)

    fun sleep(inputs: GooseSnapshotKeyInputs, day: Long, today: Long, napDetectionOn: Boolean) =
        inputs.key("sleep", day, today, variant = napDetectionOn.toString())

    // F3: Trends and Health show no dose, so a dose log keeps them warm. Sleep keys on every write: its night page
    // carries the pre-sleep dose context.
    fun trends(inputs: GooseSnapshotKeyInputs, day: Long, today: Long, metric: String, range: String, personalStressBaseline: Boolean) =
        inputs.key("trends.explorer", day, today, "$metric|$range", personalStressBaseline.toString(), doseBlind = true)

    fun health(inputs: GooseSnapshotKeyInputs, day: Long, today: Long, healthConnectSource: String) =
        inputs.key("health", day, today, variant = healthConnectSource, doseBlind = true)

    fun strainHorizon(inputs: GooseSnapshotKeyInputs, day: Long, today: Long, dismissedSetHash: Int?) =
        inputs.key("strain.horizon", day, today, variant = dismissedSetHash?.toString().orEmpty())

    fun strainDay(inputs: GooseSnapshotKeyInputs, day: Long, today: Long, dismissedSetHash: Int?, profile: String = "") =
        inputs.key("strain.day", day, today, args = profile, variant = dismissedSetHash?.toString().orEmpty())

    fun workout(
        inputs: GooseSnapshotKeyInputs, day: Long, today: Long, device: String, source: String,
        sport: String, start: Long, end: Long, variant: String,
    ) = inputs.key("workout", day, today, listOf(device, source, sport, start.toString(), end.toString())
        .joinToString("") { "${it.length}:$it" }, variant, biohack = true, food = true)

    fun food(inputs: GooseSnapshotKeyInputs, day: Long, today: Long, segment: String, needsUnifiedProfile: Boolean, goals: String) =
        inputs.key("food", day, today, variant = "$segment|$needsUnifiedProfile|$goals", biohack = true, food = true)
}

internal const val GOOSE_PREWARM_SETTLE_MS = 700L
internal fun buildGoosePrewarmSteps(sleep: GoosePrewarmStep?, trends: GoosePrewarmStep, trendsRows: GoosePrewarmStep? = null): List<GoosePrewarmStep> =
    listOfNotNull(sleep, trends, trendsRows)

internal class GoosePrewarmStep(
    val key: GooseScreenSnapshotCache.Key,
    val load: suspend () -> GoosePrewarmValue?,
)

internal data class GoosePrewarmValue(val value: Any, val approxBytes: Long)

internal suspend fun runGoosePrewarm(
    steps: List<GoosePrewarmStep>,
    cache: GooseScreenSnapshotCache,
) {
    for (step in steps) {
        currentCoroutineContext().ensureActive()
        if (cache.peek<Any>(step.key)?.fresh == true) continue
        val loaded = withContext(Dispatchers.IO) { step.load() }
        currentCoroutineContext().ensureActive()
        if (loaded != null) cache.put(step.key, loaded.value, loaded.approxBytes)
        yield()
    }
}
