package com.noop.biohack

import android.content.Context
import com.noop.biohack.pk.DoseWikiCatalogParser
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lazy, thread-safe offline catalog registry merging Goose's 20 Tier 1 curated clinical
 * compounds ([PkCompoundCatalog.ALL]) with the bundled `dose.wiki` CC0 1.0 duration phase-envelope
 * asset (`assets/pk-dosewiki-cc0.tsv`).
 *
 * Guarantees:
 * - Zero runtime network calls (reads strictly from local APK assets).
 * - Zero `com.noop.ui.*` imports.
 * - Tier 1 clinical profiles ALWAYS take precedence over `dose.wiki` records on any ID or alias collision.
 * - Graceful fallback to [PkCompoundCatalog.ALL] in unit tests without Android assets.
 */
object PkCatalogRegistry {

    const val DOSEWIKI_ASSET_PATH: String = "pk-dosewiki-cc0.tsv"

    private val lock = Any()

    @Volatile
    private var cachedMerged: List<PkCompoundSpec>? = null

    @Volatile
    private var cachedByKey: Map<String, PkCompoundSpec>? = null

    @Volatile
    private var assetParseAttempted: Boolean = false

    @Volatile
    internal var assetParseCountForTesting: Int = 0

    /**
     * Loads and caches the merged Tier 1 + offline `dose.wiki` CC0 1.0 catalog from local APK assets
     * strictly once in memory (zero repeated TSV parsing across `load24hSnapshot` calls).
     * Callers MUST invoke this off the main thread (e.g., via [loadAllOffMain] or inside `Dispatchers.IO`).
     * Falls back cleanly to [PkCompoundCatalog.ALL] when [context] is null or assets are unavailable.
     */
    fun loadAll(context: Context? = null): List<PkCompoundSpec> {
        cachedMerged?.let { return it }
        if (context == null || assetParseAttempted) return PkCompoundCatalog.ALL

        return synchronized(lock) {
            cachedMerged?.let { return it }
            if (assetParseAttempted) return PkCompoundCatalog.ALL
            assetParseAttempted = true
            assetParseCountForTesting++
            val loaded = loadFromAssetsOrNull(context)
            val merged = if (loaded != null) {
                DoseWikiCatalogParser.mergeWithClinicalCatalog(
                    clinical = PkCompoundCatalog.ALL,
                    doseWiki = loaded,
                )
            } else {
                PkCompoundCatalog.ALL
            }
            cachedMerged = merged
            cachedByKey = buildLookupIndex(merged)
            merged
        }
    }

    /**
     * Suspends onto [ioDispatcher] to load the merged catalog strictly off the main thread.
     */
    suspend fun loadAllOffMain(
        context: Context? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): List<PkCompoundSpec> = withContext(ioDispatcher) {
        loadAll(context)
    }

    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    private fun normalizeLookupKey(raw: String): String =
        raw.trim().lowercase(java.util.Locale.US).replace(NON_ALNUM_REGEX, "")

    /**
     * Resolves a compound ID or alias against the merged catalog in `O(1)` time after initial load
     * (Tier 1 clinical first, then CC0 reference).
     */
    fun findByIdOrAlias(context: Context? = null, idOrAlias: String): PkCompoundSpec? {
        val catalog = loadAll(context)
        val index = cachedByKey
        if (index != null) {
            val raw = idOrAlias.trim().lowercase(java.util.Locale.US)
            index[raw]?.let { return it }
            val norm = normalizeLookupKey(raw)
            if (norm.isNotEmpty()) index[norm]?.let { return it }
        }
        return DoseWikiCatalogParser.findByIdOrAlias(catalog, idOrAlias)
    }

    private fun buildLookupIndex(specs: List<PkCompoundSpec>): Map<String, PkCompoundSpec> {
        val map = LinkedHashMap<String, PkCompoundSpec>(specs.size * 3)
        for (spec in specs) {
            map.putIfAbsent(spec.id.lowercase(java.util.Locale.US), spec)
            val normId = normalizeLookupKey(spec.id)
            if (normId.isNotEmpty()) map.putIfAbsent(normId, spec)
            val normName = normalizeLookupKey(spec.name)
            if (normName.isNotEmpty()) map.putIfAbsent(normName, spec)
            for (alias in spec.aliases) {
                map.putIfAbsent(alias.trim().lowercase(java.util.Locale.US), spec)
                val normAlias = normalizeLookupKey(alias)
                if (normAlias.isNotEmpty()) map.putIfAbsent(normAlias, spec)
            }
        }
        return map
    }

    private fun loadFromAssetsOrNull(context: Context): List<PkCompoundSpec>? {
        val assetManager = context.applicationContext?.assets ?: context.assets ?: return null
        return try {
            assetManager.open(DOSEWIKI_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { reader ->
                DoseWikiCatalogParser.parseTsv(reader.lineSequence())
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun resetForTesting() {
        synchronized(lock) {
            cachedMerged = null
            cachedByKey = null
            assetParseAttempted = false
            assetParseCountForTesting = 0
        }
    }
}
