package com.noop.ble

import android.content.Context
import android.content.SharedPreferences
import com.noop.ble.ledger.LinkDeviceKey
import org.json.JSONObject
import java.security.MessageDigest
import java.util.TreeMap

/**
 * Durable, atomic, per-device pre-write configuration snapshot store and exact-restore verifier
 * (`MG-F05`, `MG-F06`).
 *
 * Records read-only baseline values read via opcodes `115/116/117/118/121/128` together with a
 * deterministic SHA-256 digest and capture timestamp BEFORE any persistent config mutation (`119`,
 * `120`, `77`, `140`) is permitted.
 *
 * Safety invariants:
 * - [canMutatePersistentKey] returns `false` unless an immutable, integrity-verified baseline
 *   snapshot exists for `(deviceId, key)`.
 * - Existing pre-write baseline entries for `(deviceId, key)` are immutable: a subsequent call to
 *   [recordBaseline] preserves the original pre-write baseline rather than silently overwriting it
 *   with a mutated value.
 * - [verifyRestored] returns `true` ONLY when every baseline key is present in the read-back map
 *   and matches the exact pre-write snapshot value (never trusting a blind `SET_CONFIG` ACK).
 * - All persistent strap writes (`77`, `119`, `120`, `140`) remain default-OFF.
 */
class MgConfigSnapshotStore(
    private val backing: Backing,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    interface Backing {
        fun readJson(deviceKey: String): String?
        fun writeJsonAtomic(deviceKey: String, json: String): Boolean
        fun remove(deviceKey: String): Boolean
    }

    /** Pure in-memory backing for offline unit tests. */
    class InMemoryBacking : Backing {
        private val lock = Any()
        private val map = LinkedHashMap<String, String>()

        override fun readJson(deviceKey: String): String? = synchronized(lock) { map[deviceKey] }

        override fun writeJsonAtomic(deviceKey: String, json: String): Boolean = synchronized(lock) {
            map[deviceKey] = json
            true
        }

        override fun remove(deviceKey: String): Boolean = synchronized(lock) {
            map.remove(deviceKey) != null
        }
    }

    /** SharedPreferences-backed atomic persistence using synchronous `commit()`. */
    class SharedPrefsBacking(private val prefs: SharedPreferences) : Backing {
        constructor(context: Context) : this(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        )

        override fun readJson(deviceKey: String): String? = prefs.getString(prefKey(deviceKey), null)

        override fun writeJsonAtomic(deviceKey: String, json: String): Boolean =
            prefs.edit().putString(prefKey(deviceKey), json).commit()

        override fun remove(deviceKey: String): Boolean =
            prefs.edit().remove(prefKey(deviceKey)).commit()

        companion object {
            const val PREFS_NAME = "noop_mg_config_snapshots"
            private fun prefKey(deviceKey: String) = "snapshot.$deviceKey"
        }
    }

    data class Entry(
        val key: String,
        val sourceOpcode: Int,
        val valueHex: String,
    )

    data class Snapshot(
        val deviceKey: String,
        val capturedAtMs: Long,
        val entries: Map<String, Entry>,
        val sha256Hex: String,
    ) {
        fun verifyIntegrity(): Boolean = computeDigest(entries) == sha256Hex
    }

    data class RestoreVerification(
        val restored: Boolean,
        val missingKeys: List<String>,
        val mismatchedKeys: List<String>,
        val reason: String?,
    )

    private val lock = Any()

    /**
     * Record read-only baseline entries (from opcodes `115/116/117/118/121/128`) for [deviceId].
     *
     * Preserves any already-recorded baseline entry for a key so a mutated post-write reading can
     * never clobber the original pre-write baseline.
     */
    fun recordBaseline(deviceId: String, entries: List<Entry>): Snapshot {
        require(deviceId.isNotBlank()) { "deviceId must not be blank" }
        require(entries.isNotEmpty()) { "entries must not be empty" }
        for (e in entries) {
            require(e.key.isNotBlank()) { "config key must not be blank" }
            require(e.sourceOpcode in READ_ONLY_BASELINE_OPCODES) {
                "baseline entry opcode ${e.sourceOpcode} is not a read-only config/FF opcode (allowed: $READ_ONLY_BASELINE_OPCODES)"
            }
        }
        val devKey = LinkDeviceKey.of(deviceId)
        synchronized(lock) {
            val existing = loadValidLocked(devKey)
            val merged = TreeMap<String, Entry>()
            if (existing != null) {
                merged.putAll(existing.entries)
            }
            for (e in entries) {
                // Immutable first pre-write baseline: never overwrite an existing key's baseline.
                if (!merged.containsKey(e.key)) {
                    merged[e.key] = e.copy(valueHex = e.valueHex.lowercase())
                }
            }
            val capturedAt = existing?.capturedAtMs ?: clockMs()
            val digest = computeDigest(merged)
            val snapshot = Snapshot(
                deviceKey = devKey,
                capturedAtMs = capturedAt,
                entries = merged.toMap(),
                sha256Hex = digest,
            )
            check(backing.writeJsonAtomic(devKey, encodeSnapshot(snapshot))) {
                "Failed to persist MG config baseline snapshot atomically"
            }
            return snapshot
        }
    }

    // This marker outlives the BLE link and process. An OFF observed after the first
    // unbaselined mutation cannot reconstruct the value before that mutation.
    private fun missingBaselineMarker(deviceId: String, key: String) =
        "${LinkDeviceKey.of(deviceId)}.mutated-without-baseline.$key"

    fun preservePreWriteBaseline(deviceId: String, key: String): Boolean = synchronized(lock) {
        val marker = missingBaselineMarker(deviceId, key)
        canMutatePersistentKey(deviceId, key) || backing.readJson(marker) != null ||
            backing.writeJsonAtomic(marker, "true")
    }

    fun recordReadBaselineIfAbsent(deviceId: String, entry: Entry): Unit = synchronized(lock) {
        if (!canMutatePersistentKey(deviceId, entry.key) && backing.readJson(missingBaselineMarker(deviceId, entry.key)) == null) {
            recordBaseline(deviceId, listOf(entry))
        }
    }

    /** Return the integrity-verified baseline snapshot for [deviceId], or `null` if absent or tampered. */
    fun loadBaseline(deviceId: String): Snapshot? {
        if (deviceId.isBlank()) return null
        val devKey = LinkDeviceKey.of(deviceId)
        synchronized(lock) {
            return loadValidLocked(devKey)
        }
    }

    /**
     * Fail-closed mutation guard: returns `true` ONLY when an immutable, SHA-256-verified baseline
     * snapshot exists for `(deviceId, key)`.
     */
    fun canMutatePersistentKey(deviceId: String, key: String): Boolean {
        if (deviceId.isBlank() || key.isBlank()) return false
        val snapshot = loadBaseline(deviceId) ?: return false
        return snapshot.verifyIntegrity() && snapshot.entries.containsKey(key)
    }

    /**
     * Exact baseline-value match predicate for safe snapshot restoration: returns `true` ONLY when
     * an integrity-verified baseline snapshot exists for `(deviceId, key)` and its stored value hex
     * matches [valueHex] byte-for-byte.
     */
    fun matchesBaselineValue(deviceId: String, key: String, valueHex: String): Boolean {
        if (deviceId.isBlank() || key.isBlank() || valueHex.isBlank()) return false
        val snapshot = loadBaseline(deviceId) ?: return false
        if (!snapshot.verifyIntegrity()) return false
        val expected = snapshot.entries[key] ?: return false
        return expected.valueHex.equals(valueHex.lowercase())
    }

    /**
     * Exact-restore predicate: returns `true` ONLY when an integrity-verified baseline snapshot
     * exists for [deviceId] and EVERY baseline key is present in [readBackValues] with an exact
     * byte-for-byte hex match. Never trusts a blind write ACK.
     */
    fun verifyRestored(deviceId: String, readBackValues: Map<String, String>): Boolean =
        verifyRestoredDetailed(deviceId, readBackValues).restored

    fun verifyRestoredDetailed(
        deviceId: String,
        readBackValues: Map<String, String>,
    ): RestoreVerification {
        if (deviceId.isBlank()) {
            return RestoreVerification(false, emptyList(), emptyList(), "missing-device-id")
        }
        val snapshot = loadBaseline(deviceId)
            ?: return RestoreVerification(false, emptyList(), emptyList(), "baseline-snapshot-missing-or-corrupt")
        if (snapshot.entries.isEmpty()) {
            return RestoreVerification(false, emptyList(), emptyList(), "baseline-snapshot-empty")
        }
        val missing = ArrayList<String>()
        val mismatched = ArrayList<String>()
        for ((k, expected) in snapshot.entries) {
            val actual = readBackValues[k]
            if (actual == null) {
                missing.add(k)
            } else if (!actual.lowercase().equals(expected.valueHex.lowercase())) {
                mismatched.add(k)
            }
        }
        return if (missing.isEmpty() && mismatched.isEmpty()) {
            RestoreVerification(true, emptyList(), emptyList(), null)
        } else {
            val reason = buildString {
                if (missing.isNotEmpty()) append("missing=${missing.joinToString(",")}")
                if (mismatched.isNotEmpty()) {
                    if (isNotEmpty()) append(";")
                    append("mismatched=${mismatched.joinToString(",")}")
                }
            }
            RestoreVerification(false, missing, mismatched, reason)
        }
    }

    /**
     * Clear the baseline snapshot for [deviceId] ONLY after [verifyRestored] passes on [readBackValues].
     * Returns `true` if verified and cleared, `false` otherwise (preserving the baseline on mismatch).
     */
    fun clearBaselineAfterVerifiedRestore(
        deviceId: String,
        readBackValues: Map<String, String>,
    ): Boolean {
        val devKey = LinkDeviceKey.of(deviceId)
        synchronized(lock) {
            if (!verifyRestored(deviceId, readBackValues)) return false
            return backing.remove(devKey)
        }
    }

    /**
     * Per-key verified restore clearing (`N1`): removes ONLY those keys present in [readBackValues]
     * whose fresh value matches the stored pre-write baseline byte-for-byte, atomically retaining all
     * remaining unverified or mismatched keys with a recomputed SHA-256 digest. Removes the entire
     * device snapshot ONLY once zero unverified keys remain.
     *
     * Returns the [RestoreVerification] describing whether the entire device snapshot is now cleared.
     */
    fun clearVerifiedKeysAndVerify(
        deviceId: String,
        readBackValues: Map<String, String>,
        requiredBaselineKeys: Set<String> = emptySet(),
    ): RestoreVerification {
        if (deviceId.isBlank()) {
            return RestoreVerification(false, emptyList(), emptyList(), "missing-device-id")
        }
        val devKey = LinkDeviceKey.of(deviceId)
        synchronized(lock) {
            val existing = loadValidLocked(devKey)
                ?: return RestoreVerification(false, emptyList(), emptyList(), "baseline-snapshot-missing-or-corrupt")
            if (existing.entries.isEmpty()) {
                return RestoreVerification(false, emptyList(), emptyList(), "baseline-snapshot-empty")
            }
            val missing = requiredBaselineKeys.filterNotTo(ArrayList()) { it in existing.entries }
            val mismatched = ArrayList<String>()
            val remaining = TreeMap<String, Entry>()
            for ((k, expected) in existing.entries) {
                val actual = readBackValues[k]
                if (actual == null) {
                    missing.add(k)
                    remaining[k] = expected
                } else if (!actual.lowercase().equals(expected.valueHex.lowercase())) {
                    mismatched.add(k)
                    remaining[k] = expected
                }
            }
            if (remaining.isEmpty()) {
                if (!backing.remove(devKey)) {
                    return RestoreVerification(false, missing, mismatched, "snapshot-remove-failed")
                }
                if (missing.isEmpty()) return RestoreVerification(true, emptyList(), emptyList(), null)
            } else if (remaining.size < existing.entries.size) {
                val updated = Snapshot(
                    deviceKey = devKey,
                    capturedAtMs = existing.capturedAtMs,
                    entries = remaining.toMap(),
                    sha256Hex = computeDigest(remaining),
                )
                if (!backing.writeJsonAtomic(devKey, encodeSnapshot(updated))) {
                    return RestoreVerification(false, missing, mismatched, "snapshot-write-failed")
                }
            }
            val reason = buildString {
                if (missing.isNotEmpty()) append("missing=${missing.joinToString(",")}")
                if (mismatched.isNotEmpty()) {
                    if (isNotEmpty()) append(";")
                    append("mismatched=${mismatched.joinToString(",")}")
                }
            }
            return RestoreVerification(false, missing, mismatched, reason)
        }
    }

    private fun loadValidLocked(deviceKey: String): Snapshot? {
        val raw = backing.readJson(deviceKey) ?: return null
        val decoded = decodeSnapshot(raw) ?: return null
        if (decoded.deviceKey != deviceKey) return null
        if (!decoded.verifyIntegrity()) return null
        return decoded
    }

    companion object {
        /** Read-only baseline enumeration / value-read opcodes permitted to populate snapshots. */
        val READ_ONLY_BASELINE_OPCODES: Set<Int> = setOf(115, 116, 117, 118, 121, 128, 141)

        internal fun computeDigest(entries: Map<String, Entry>): String {
            val md = MessageDigest.getInstance("SHA-256")
            val sorted = TreeMap(entries)
            for ((k, e) in sorted) {
                val line = "$k|${e.sourceOpcode}|${e.valueHex.lowercase()}\n"
                md.update(line.toByteArray(Charsets.UTF_8))
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        private fun encodeSnapshot(s: Snapshot): String {
            val entriesObj = JSONObject()
            for ((k, e) in TreeMap(s.entries)) {
                val item = JSONObject()
                item.put("sourceOpcode", e.sourceOpcode)
                item.put("valueHex", e.valueHex.lowercase())
                entriesObj.put(k, item)
            }
            val root = JSONObject()
            root.put("schemaVersion", 1)
            root.put("deviceKey", s.deviceKey)
            root.put("capturedAtMs", s.capturedAtMs)
            root.put("sha256Hex", s.sha256Hex)
            root.put("entries", entriesObj)
            return root.toString()
        }

        private fun decodeSnapshot(json: String): Snapshot? = runCatching {
            val root = JSONObject(json)
            val deviceKey = root.getString("deviceKey")
            val capturedAtMs = root.getLong("capturedAtMs")
            val sha256Hex = root.getString("sha256Hex")
            val entriesObj = root.getJSONObject("entries")
            val entries = TreeMap<String, Entry>()
            val keys = entriesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val item = entriesObj.getJSONObject(k)
                entries[k] = Entry(
                    key = k,
                    sourceOpcode = item.getInt("sourceOpcode"),
                    valueHex = item.getString("valueHex").lowercase(),
                )
            }
            Snapshot(
                deviceKey = deviceKey,
                capturedAtMs = capturedAtMs,
                entries = entries.toMap(),
                sha256Hex = sha256Hex,
            )
        }.getOrNull()
    }
}
