package com.noop.core

import com.noop.data.SleepSession
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import org.json.JSONObject

internal class SleepActions(
    val readerIntegrated: Boolean = true,
    private val call: (String, String) -> String? = { op, args -> if (CoreRuntime.available) CoreRuntime.call(op, args) else null },
    private val refresh: (LocalDate) -> Unit = {
        if (!CoreAnalysis.rescoreAfterEdit(it.toString())) {
            com.noop.NoopApplication.instanceOrNull()?.oweScoring("sleep_edit")
            CoreRuntime.noteDataChanged()
        }
    },
) {
    companion object { val shared = SleepActions() }
    private val lock = Mutex()

    data class Scope(val owner: String, val date: LocalDate)
    data class Block(val scope: Scope, val detectedStart: Long, val start: Long, val end: Long) {
        val id get() = "${scope.owner}:$detectedStart"

        companion object {
            fun from(row: SleepSession, zone: ZoneId) = Block(
                Scope(row.deviceId, Instant.ofEpochSecond(row.endTs).atZone(zone).toLocalDate()),
                row.startTs, row.startTsAdjusted ?: row.startTs, row.endTs)
        }
    }
    enum class Error(val wire: String, val message: String) {
        InvalidArguments("invalidArguments", "Check the selected sleep blocks"),
        SessionChanged("sessionChanged", "Sleep times have changed"),
        UnknownSession("unknownSession", "Sleep block unavailable"),
        InvalidEnvelope("invalidEnvelope", "These blocks cannot be merged"),
        StoreFailed("storeFailed", "Sleep update unavailable"),
        NoStore("noStore", "Sleep data unavailable")
    }
    data class WakeConfirmation(val sessionId: String, val confirmedEndEpochMs: Long) {
        fun active(block: Block) = block.id == sessionId && block.end <= (confirmedEndEpochMs + 300_000L) / 1000
    }

    sealed interface Result {
        data object Saved : Result
        data class Overrides(val wake: WakeConfirmation?, val split: Boolean) : Result
        data class Failure(val reason: Error) : Result
    }

    suspend fun confirm(block: Block): Result {
        if (block.end !in 1..253402300799L) return Result.Failure(Error.InvalidArguments)
        return request("confirmWake", block.scope, ""","sessionId":${asciiString(block.id)},"endEpochMs":${block.end * 1000L}""")
    }

    suspend fun merge(scope: Scope, blocks: List<Block>): Result {
        if (blocks.size !in 2..64 || blocks.any { it.scope != scope } || blocks.distinctBy { it.id }.size < 2)
            return Result.Failure(Error.InvalidArguments)
        val ids = blocks.joinToString(",") { asciiString(it.id) }
        return request("mergeSplit", scope, ""","sessionIds":[$ids]""")
    }

    suspend fun clear(scope: Scope) = request("clearWakeConfirm", scope)
    suspend fun unmerge(scope: Scope) = request("unmergeSplit", scope)
    suspend fun list(scope: Scope) = request("listOverrides", scope)

    private suspend fun request(op: String, scope: Scope, fields: String = ""): Result =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val owner = scope.owner
                if (scope.date.year !in 1..9999 || owner.isBlank() || !Charsets.UTF_8.newEncoder().canEncode(owner) ||
                    owner.toByteArray().size > 256 || owner.any(Char::isISOControl))
                    return@withLock Result.Failure(Error.InvalidArguments)
                val args = """{"deviceId":${asciiString(owner)},"nightDate":"${scope.date}"$fields}"""
                val raw = call("sleep.$op", args) ?: return@withLock Result.Failure(Error.NoStore)
                val obj = StrictJsonObject.parse(raw) ?: return@withLock Result.Failure(Error.StoreFailed)
                if (obj.has("error")) return@withLock Result.Failure(Error.entries.find { it.wire == obj.optString("error") } ?: Error.StoreFailed)
                if (op == "listOverrides") {
                    return@withLock overrides(scope, obj) ?: Result.Failure(Error.StoreFailed)
                }
                if (obj.opt("ok") != true) return@withLock Result.Failure(Error.StoreFailed)
                refresh(scope.date)
                Result.Saved
            }
        }

    private fun overrides(scope: Scope, obj: JSONObject): Result.Overrides? {
        fun matchesScope(record: JSONObject) = record.opt("version") == 1L &&
            record.opt("deviceId") == scope.owner && record.opt("nightDate") == scope.date.toString()
        fun validMillis(value: Any?) = value is Long && value in 1..253402300799999L
        fun validId(id: Any?): Boolean {
            if (id !is String) return false
            val start = id.substringAfterLast(':').toLongOrNull() ?: return false
            return start >= 0 && id == "${scope.owner}:$start"
        }
        if (!obj.has("wakeConfirm") || !obj.has("splitMerge")) return null
        val wake = if (obj.isNull("wakeConfirm")) null else {
            val record = obj.optJSONObject("wakeConfirm") ?: return null
            val end = record.opt("confirmedEndEpochMs") as? Long ?: return null
            val id = record.opt("sessionId") as? String ?: return null
            if (!matchesScope(record) || !validId(id) || end !in 1..253402300799999L ||
                !validMillis(record.opt("confirmedAtEpochMs"))) return null
            WakeConfirmation(id, end)
        }
        if (!obj.isNull("splitMerge")) {
            val record = obj.optJSONObject("splitMerge") ?: return null
            val ids = record.optJSONArray("sessionIds") ?: return null
            if (!matchesScope(record) || !validMillis(record.opt("createdAtEpochMs")) || ids.length() !in 2..64) return null
            val members = (0 until ids.length()).map { ids.opt(it) }
            if (!members.all(::validId) || members.distinct().size != members.size) return null
        }
        return Result.Overrides(wake, !obj.isNull("splitMerge"))
    }

    private fun asciiString(value: String) = buildString {
        append('"')
        for (ch in value) {
            if (ch in ' '..'~' && ch != '"' && ch != '\\') append(ch)
            else append(String.format(Locale.ROOT, "\\u%04X", ch.code))
        }
        append('"')
    }
}

internal fun String.asciiJsonForJni(): String = buildString(length) {
    for (c in this@asciiJsonForJni) {
        if (c.code > 127) append(String.format(Locale.ROOT, "\\u%04X", c.code)) else append(c)
    }
}

// Android's JSONObject(String) accepts object prefixes, unquoted names and duplicate keys.
internal class StrictJsonObject private constructor(private val text: String) {
    private var i = 0

    companion object {
        private val number = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

        fun finiteDouble(value: Any): Double? = when (value) {
            is Long -> value.toDouble()
            is DecimalToken -> value.spelling.toDoubleOrNull()?.takeIf { it.isFinite() }
            else -> null
        }

        fun parse(text: String): JSONObject? = parseValue(text) as? JSONObject

        fun parseValue(text: String): Any? = try {
            StrictJsonObject(text).run {
                val root = value(0)
                space()
                root.takeIf { i == text.length }
            }
        } catch (_: IllegalArgumentException) { null }
    }

    private fun space() {
        while (i < text.length && text[i] in " \r\n\t") i++
    }

    private fun take(c: Char): Boolean {
        space()
        if (text.getOrNull(i) != c) return false
        i++
        return true
    }

    private fun value(depth: Int): Any {
        require(depth <= 128)
        space()
        return when {
            take('{') -> JSONObject().apply {
                if (!take('}')) {
                    do {
                        val key = string()
                        require(!has(key) && take(':'))
                        put(key, value(depth + 1))
                    } while (take(','))
                    require(take('}'))
                }
            }
            take('[') -> org.json.JSONArray().apply {
                if (!take(']')) {
                    do { put(value(depth + 1)) } while (take(','))
                    require(take(']'))
                }
            }
            text.getOrNull(i) == '"' -> string()
            text.startsWith("null", i) -> JSONObject.NULL.also { i += 4 }
            text.startsWith("true", i) -> true.also { i += 4 }
            text.startsWith("false", i) -> false.also { i += 5 }
            else -> {
                val token = requireNotNull(number.matchAt(text, i)).value
                i += token.length
                // Preserve the distinction between integer tokens and other JSON numbers.
                token.toLongOrNull() ?: DecimalToken(token)
            }
        }
    }

    private data class DecimalToken(val spelling: String)

    private fun string(): String = buildString {
        require(take('"'))
        while (i < text.length) {
            val c = text[i++]
            if (c == '"') {
                require(Charsets.UTF_8.newEncoder().canEncode(this))
                return@buildString
            }
            require(c >= ' ')
            if (c != '\\') append(c) else {
                require(i < text.length)
                append(when (val escape = text[i++]) {
                    '"', '/', '\\' -> escape
                    'b' -> '\b'
                    'f' -> '\u000C'
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'u' -> {
                        require(i + 4 <= text.length)
                        val digits = text.substring(i, i + 4)
                        require(digits.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' })
                        i += 4
                        digits.toInt(16).toChar()
                    }
                    else -> throw IllegalArgumentException()
                })
            }
        }
        throw IllegalArgumentException()
    }
}
