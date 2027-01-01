package com.noop.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.noop.NoopApplication
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.data.GoldenFixtureBoot
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable

/**
 * The place of each compound, from 0, which decides its colour and its mark on every page. The core gives a compound with a
 * curve the lowest free place when it is first logged and keeps it for good (Swift `GooseCompoundPlaces`). This holds the
 * core's answer for `GooseCompoundColors`, as Compose state, so what is drawn follows it.
 */
object CoreCompoundPlaces {
    const val OP = "biohack.compoundPlaces"

    @Serializable
    private data class Response(val places: Map<String, Int>)

    private var stored: Map<String, Int>? by mutableStateOf(null)

    /** The store's generation and the journal's revision [stored] was read at. A restored store can repeat a revision. */
    @Volatile
    private var loadedAt: Pair<Long, Long>? = null
    private val requests = AtomicLong()
    private var answered = 0L

    /** Compound id to place. A compound that is not here has no curve, or was never logged: it has no colour yet. */
    val current: Map<String, Int>
        get() = if (readsLiveStore()) stored.orEmpty() else withoutStore

    /**
     * Reads the places again when the store is another one, or its journal has moved on, since they were read. [call] sends
     * one op to the core and returns its answer. A read that fails keeps the places there are, and the next one tries again.
     */
    fun load(generation: Long, revision: Long, call: (op: String) -> String) {
        val at = generation to revision
        if (loadedAt == at) return
        val request = requests.incrementAndGet()
        val places = runCatching { CoreBiohack.decodeStrict(call(OP), Response.serializer()).places }.getOrNull() ?: return
        synchronized(requests) {
            // Two reads can overlap. The later one saw the newer journal.
            if (request < answered) return
            answered = request
            stored = places
            loadedAt = at
        }
    }

    /** The journal's file was replaced: its places are read again even where generation and revision are the same. */
    fun forget() {
        loadedAt = null
    }

    /** False in a test, a preview, a golden fixture and the sample, none of which has a store of the core's to ask. */
    private fun readsLiveStore(): Boolean {
        val app = NoopApplication.instanceOrNull() ?: return false
        return !isFixtureProcess && !app.writerAdmission.isSampleMode
    }

    /** Fixed for the life of the process, and asked for on every colour. */
    private val isFixtureProcess: Boolean by lazy { GoldenFixtureBoot.isFixtureProcess() }

    /** The same rule with no first doses to go by: every compound of the catalogue that has a curve, by id. */
    private val withoutStore: Map<String, Int> by lazy {
        ClinicalCatalog.ALL.filter { hasCurve(it.model) }.map { it.id }.sorted().withIndex().associate { (place, id) -> id to place }
    }

    private fun hasCurve(model: KineticModel): Boolean = when (model) {
        is KineticModel.Bateman1Comp, is KineticModel.BimodalRelease, is KineticModel.SaturableEthanol, is KineticModel.PhaseEnvelope -> true
        is KineticModel.TissueSaturation, is KineticModel.HomeostaticIntake, is KineticModel.TissueStore -> false
    }
}
