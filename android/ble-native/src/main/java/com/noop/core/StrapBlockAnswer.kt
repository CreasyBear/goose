package com.noop.core

import org.json.JSONObject

/** What a history frame turned out to be. The numbers are those of Swift `ShadowSession.FrameKind`. */
@Deprecated("Legacy frame fixture surface")
enum class StrapFrameKind(val wire: Int) {
    /** Not taken, and the sync is over with it: a block with a hole in it must not be told. */
    REFUSED(0),
    RECORD(1),
    /** It failed its check. It is taken all the same, and archived with its block. */
    BROKEN(2),
    START(3),
    /** It closes a block. [StrapNativeSession.syncAnswer] has what became of it. */
    END(4),
    COMPLETE(5);

    companion object {
        fun of(wire: Int): StrapFrameKind = entries.firstOrNull { it.wire == wire } ?: REFUSED
    }
}

/**
 * Redacted boolean diagnostics comparing an END against the prior accepted END in the same attempt
 * and/or evaluating covered-candidate clearance eligibility on a fresh sync.
 * Carries booleans only — zero PII, zero wall clocks, zero raw bytes.
 */
data class AdjacentEndDiagnostics(
    val fullTokenEqual: Boolean = false,
    val secondsEqual: Boolean = false,
    val subsecondEqual: Boolean = false,
    val declarationEqual: Boolean = false,
    val startSinceAccepted: Boolean = false,
    val bodySinceAccepted: Boolean = false,
    val lossSinceAccepted: Boolean = false,
    val receiptMatched: Boolean = false,
    val hostSubmitted: Boolean = false,
    val rangeEligible: Boolean = false,
) {
    val redactedLogLine: String
        get() = "Frames: adjacentEnd fullTokenEq=$fullTokenEqual secEq=$secondsEqual subsecEq=$subsecondEqual " +
            "declEq=$declarationEqual startSince=$startSinceAccepted bodySince=$bodySinceAccepted " +
            "lossSince=$lossSinceAccepted receiptMatch=$receiptMatched hostSubmitted=$hostSubmitted " +
            "rangeEligible=$rangeEligible"

    companion object {
        internal fun parse(json: JSONObject?): AdjacentEndDiagnostics? {
            if (json == null) return null
            return AdjacentEndDiagnostics(
                fullTokenEqual = json.optBoolean("fullTokenEqual", false),
                secondsEqual = json.optBoolean("secondsEqual", false),
                subsecondEqual = json.optBoolean("subsecondEqual", false),
                declarationEqual = json.optBoolean("declarationEqual", false),
                startSinceAccepted = json.optBoolean("startSinceAccepted", false),
                bodySinceAccepted = json.optBoolean("bodySinceAccepted", false),
                lossSinceAccepted = json.optBoolean("lossSinceAccepted", false),
                receiptMatched = json.optBoolean("receiptMatched", false),
                hostSubmitted = json.optBoolean("hostSubmitted", false),
                rangeEligible = json.optBoolean("rangeEligible", false),
            )
        }
    }
}

/** What became of one block of history in the core. Twin of Swift `HistoryBlockAnswer`. */
@Deprecated("Raw fixture only. Native history grants require a scoped core answer.")
data class StrapBlockAnswer(
    /** The eight bytes that tell the strap, in hex. Null when it must not be told, and [heldBecause] says why. */
    val endData: String?,
    val heldBecause: String?,
    val frames: Int = 0,
    /** Records that were read: intact, of a layout this version reads, and with a time that can be right. */
    val records: Int = 0,
    /** The intact records by layout, such as `v18`, and the layout of the first. */
    val layouts: Map<String, Int> = emptyMap(),
    val firstLayout: Int? = null,
    /** Rows by kind that the block holds, whether they were new in the store or not. */
    val readRows: Map<String, Int> = emptyMap(),
    /** Frames that became no row, by reason. */
    val leftOut: Map<String, Int> = emptyMap(),
    /** The first and the last second with a heart rate, a beat or a movement. */
    val oldestSec: Long? = null,
    val newestSec: Long? = null,
    /** Rows by kind that the store did not have. */
    val newRows: Map<String, Int> = emptyMap(),
    /** High-rate records of the block. The core keeps them apart. */
    val highRate: Int = 0,
    /** Something of this sync could not be written, this block or one before it. */
    val isStalled: Boolean = false,
    /** What the core wrote for the strap log since the answer before this one. */
    val log: List<String> = emptyList(),
    /** Declared frames that did not arrive intact. Non-zero must always hold ACK. */
    val neverCame: Int = 0,
    /** Core requested stopping further retries for this held attempt (e.g. repeated identical damage). */
    val stopSync: Boolean = false,
    /** True when a covered-candidate clearance is provisionally verified and awaits host raw durability confirmation. */
    val pendingHostRawConfirm: Boolean = false,
    /** Informational 16-char lowercase hex END token bound to a pending two-phase candidate confirmation. */
    val pendingEndData: String? = null,
    /** Expected block digest bound to a pending two-phase candidate confirmation. */
    val pendingReceiptDigest: String? = null,
    /** Redacted adjacent-END / candidate-recovery boolean diagnostics, if emitted by the core. */
    val adjacentEndDiag: AdjacentEndDiagnostics? = null,
) {
    /** False when the block was held before the core had read it. The counts then say nothing. */
    val wasRead: Boolean get() = heldBecause !in HELD_UNREAD

    /**
     * Whether the core has stored the rows of the block. It has for most blocks that it holds too: those are held for what
     * comes after the rows. False when nobody can say, and then the strap sends the block again.
     */
    val rowsAreStored: Boolean get() = wasRead && heldBecause != ROWS_NOT_STORED

    companion object {
        // Reasons on this side of the core. The others are those of Swift `HistoryHeldReason`.
        /** A frame of the block, or its END, was not taken. */
        const val FRAME_REFUSED = "frameRefused"
        /** The core gave no answer, or none that can be read. */
        const val NO_ANSWER = "noAnswer"
        /** After a restore nothing may write to the core's store any more. */
        const val STORE_LATCHED = "storeLatched"
        const val SYNC_OVER = "syncOver"
        private const val ROWS_NOT_STORED = "rowsNotStored"

        private val HELD_UNREAD = setOf(
            FRAME_REFUSED, NO_ANSWER, STORE_LATCHED, SYNC_OVER, "blockClosed", "storeReplaced", "tooLate", "unknownBlock",
        )

        /** A block about which nothing may be told. */
        fun held(because: String) = StrapBlockAnswer(endData = null, heldBecause = because)

        private fun optionalString(json: JSONObject, key: String): String? =
            if (json.isNull(key)) null else json.optString(key).takeIf { it.isNotEmpty() }

        internal fun parse(json: String?): StrapBlockAnswer = runCatching {
            val answer = JSONObject(checkNotNull(json))
            val verdict = answer.getJSONObject("verdict")
            val told = verdict.optJSONObject("tell")?.getString("endData")
            val held = verdict.optJSONObject("held")?.getString("because")
            check((told == null) != (held == null))
            val pendingHostRawConfirm = answer.optBoolean("pendingHostRawConfirm", false)
            check(!pendingHostRawConfirm || told == null)
            val found = answer.getJSONObject("found")
            StrapBlockAnswer(
                endData = told,
                heldBecause = held,
                frames = found.getInt("frames"),
                records = found.optInt("records"),
                layouts = found.optJSONObject("layouts")?.let { counts(it) }.orEmpty(),
                firstLayout = found.optInt("firstLayout").takeIf { found.has("firstLayout") },
                readRows = counts(found.getJSONObject("readRows")),
                leftOut = counts(found.getJSONObject("leftOut").getJSONObject("counts")),
                oldestSec = found.optLong("oldestSec").takeIf { found.has("oldestSec") },
                newestSec = found.optLong("newestSec").takeIf { found.has("newestSec") },
                newRows = counts(found.getJSONObject("newRows")),
                highRate = found.optInt("highRate"),
                isStalled = answer.optBoolean("stalled"),
                log = lines(answer),
                neverCame = found.optInt("neverCame"),
                stopSync = answer.optBoolean("stopSync", false),
                pendingHostRawConfirm = pendingHostRawConfirm,
                pendingEndData = optionalString(answer, "pendingEndData"),
                pendingReceiptDigest = optionalString(answer, "pendingReceiptDigest"),
                adjacentEndDiag = AdjacentEndDiagnostics.parse(answer.optJSONObject("adjacentEndDiag")),
            )
        }.getOrElse { held(NO_ANSWER) }

        internal fun lines(answer: JSONObject): List<String> =
            answer.optJSONArray("log")?.let { lines -> List(lines.length(), lines::getString) }.orEmpty()

        internal fun counts(json: JSONObject): Map<String, Int> = json.keys().asSequence().associateWith(json::getInt)
    }
}

/**
 * What became of a whole sync in the core. Twin of Swift `HistorySyncAnswer`. [holdsBack]: something of it is still to come from the strap,
 * also when the strap says that it is done.
 */
@Deprecated("Legacy attempt fixture surface")
data class StrapSyncAnswer(
    val holdsBack: Boolean,
    /** What was new in the store, by kind, and the days it belongs to. */
    val newRows: Map<String, Int> = emptyMap(),
    val nights: Int = 0,
    /** The strap said that it has no place in its memory to go on from. */
    val noFlashCursor: Boolean = false,
    /** What the strap page says about this sync beside the rest, such as that old high-rate records gave way for newer ones. */
    val note: String? = null,
    val isStalled: Boolean = false,
    val log: List<String> = emptyList(),
) {
    companion object {
        /** Without an answer nobody can say that the sync brought everything. */
        internal fun parse(json: String?): StrapSyncAnswer = runCatching {
            val answer = JSONObject(checkNotNull(json))
            StrapSyncAnswer(
                holdsBack = answer.optBoolean("holdsBack"),
                newRows = answer.optJSONObject("newRows")?.let { StrapBlockAnswer.counts(it) }.orEmpty(),
                nights = answer.optInt("nights"),
                noFlashCursor = answer.optBoolean("noFlashCursor"),
                note = answer.optString("note").takeIf { it.isNotEmpty() },
                isStalled = answer.optBoolean("stalled"),
                log = StrapBlockAnswer.lines(answer),
            )
        }.getOrElse { StrapSyncAnswer(holdsBack = true) }
    }
}

/** Only the native reader can attach a grant. The host checks it against the live attempt at use. */
class HistoryGrant internal constructor(
    val handle: Long, val sequence: Long, val source: String, val generation: Int,
    val digest: String, private val token: String,
) {
    fun matches(expected: String) = token == expected
}

class HistoryOutcome internal constructor(val findings: StrapBlockAnswer, val grant: HistoryGrant?)
