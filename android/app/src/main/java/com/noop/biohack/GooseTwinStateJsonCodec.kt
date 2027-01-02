package com.noop.biohack

import com.noop.biohack.twin.CritterSpeciesId
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.SocketSlot
import com.noop.biohack.twin.SpeciationLineage
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinVoiceRegister
import org.json.JSONObject
import java.util.Locale

/**
 * Compact, fail-closed JSON codec for `goose_twin_state` (`~320-600 B` UTF-8, zero PII).
 * Corrupted or unknown payloads fail closed to `null` (or default state) without throwing.
 */
object GooseTwinStateJsonCodec {

    fun encode(state: GooseTwinPersistedState): String {
        val obj = JSONObject().apply {
            put("v", state.schemaVersion)
            put("seedHex", state.vaultSeedHex)
            put("genesisSec", state.genesisReplayedAtEpochSec)
            state.lastEvaluatedDayIso?.let { put("lastEvalDay", it) }
            put("xp", state.lifetimeXp)
            put("lv", state.level)
            put("lin", state.activeLineage.name)
            put("stg", state.activeStage)
            state.chimeraSecondary?.let { put("chim", it.name) }
            put("gearMaskHex", String.format(Locale.US, "%016x", state.unlockedGearMask))
            put("specMask", state.unlockedSpecimensMask)
            put("species", state.species.name)
            state.pinnedHeadOverride?.let { put("headPin", it.name) }
            state.pinnedMountOverride?.let { put("mountPin", it.name) }
            put("voice", state.voiceRegister.name)
            put("updatedSec", state.updatedEpochSec)
        }
        return obj.toString()
    }

    fun decodeOrNull(rawJson: String): GooseTwinPersistedState? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val version = obj.optInt("v", GooseTwinPersistedState.CURRENT_SCHEMA_VERSION)
            if (version < 1) return null
            val seedHex = obj.optString("seedHex", GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
                .ifBlank { GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX }
            val genesisSec = obj.optLong("genesisSec", 0L).coerceAtLeast(0L)
            val lastEvalDay = if (obj.has("lastEvalDay") && !obj.isNull("lastEvalDay")) {
                obj.optString("lastEvalDay").takeIf { it.isNotBlank() }
            } else {
                null
            }
            val xp = obj.optLong("xp", 0L).coerceAtLeast(0L)
            val level = obj.optInt("lv", 1).coerceIn(1, 200)
            val lineage = parseEnumOrDefault(obj.optString("lin", ""), SpeciationLineage.ZEN_LOTUS)
            val stage = obj.optInt("stg", 1).coerceIn(1, 4)
            val chimera = if (obj.has("chim") && !obj.isNull("chim")) {
                parseEnumOrNull<SpeciationLineage>(obj.optString("chim", ""))
            } else {
                null
            }
            val maskHex = obj.optString("gearMaskHex", "")
            val gearMask = if (maskHex.isNotBlank()) {
                java.lang.Long.parseUnsignedLong(maskHex, 16)
            } else {
                TwinPropId.COACH_PEEK_BUBBLE.bitMask
            }
            val specMask = obj.optInt("specMask", 0)
            val species = parseEnumOrDefault(obj.optString("species", ""), CritterSpeciesId.STARTER_GOOSE)
            val headPin = if (obj.has("headPin") && !obj.isNull("headPin")) {
                parseEnumOrNull<TwinPropId>(obj.optString("headPin", ""))
                    ?.takeIf { it.primarySocket == SocketSlot.HEAD && !it.isEyeBridgeOverlay }
            } else {
                null
            }
            val mountPin = if (obj.has("mountPin") && !obj.isNull("mountPin")) {
                parseEnumOrNull<TwinPropId>(obj.optString("mountPin", ""))
                    ?.takeIf { it.primarySocket == SocketSlot.MOUNT }
            } else {
                null
            }
            val voice = parseEnumOrDefault(obj.optString("voice", ""), TwinVoiceRegister.TARS_70_DEFAULT)
            val updatedSec = obj.optLong("updatedSec", 0L).coerceAtLeast(0L)

            GooseTwinPersistedState(
                schemaVersion = version,
                vaultSeedHex = seedHex,
                genesisReplayedAtEpochSec = genesisSec,
                lastEvaluatedDayIso = lastEvalDay,
                lifetimeXp = xp,
                level = level,
                activeLineage = lineage,
                activeStage = stage,
                chimeraSecondary = chimera,
                unlockedGearMask = gearMask,
                unlockedSpecimensMask = specMask,
                species = species,
                pinnedHeadOverride = headPin,
                pinnedMountOverride = mountPin,
                voiceRegister = voice,
                updatedEpochSec = updatedSec,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun decodeOrDefault(rawJson: String?): GooseTwinPersistedState =
        rawJson?.let(::decodeOrNull) ?: GooseTwinPersistedState()

    private inline fun <reified T : Enum<T>> parseEnumOrNull(name: String): T? =
        enumValues<T>().firstOrNull { it.name == name }

    private inline fun <reified T : Enum<T>> parseEnumOrDefault(name: String, fallback: T): T =
        parseEnumOrNull<T>(name) ?: fallback
}
