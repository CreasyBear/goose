package com.noop.core

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Request-scoped read outcome at the `:app` JNI adapter boundary (`DC-DUR-806`).
 *
 * `Loading` is modeled exclusively in host/screen state (`LoadState.Loading` / `RecoveryRead.Loading`),
 * never in transport replies. Every JNI reply is decoded at most once into [Ready], [Missing], or [Failed],
 * with [CancellationException] rethrown and causes carried through `:core-bridge`'s [CoreStoreError] and [Result].
 */
sealed interface ReadResult<out T> {
    data class Ready<out T>(val value: T) : ReadResult<T>
    data object Missing : ReadResult<Nothing>
    data class Failed(
        val error: CoreStoreError,
        val op: String = "",
        val wireCode: String? = null,
        val cause: String? = null,
    ) : ReadResult<Nothing>

    fun valueOrNull(): T? = when (this) {
        is Ready -> value
        Missing, is Failed -> null
    }

    fun toBridgeResult(): Result<T?, CoreStoreError> = when (this) {
        is Ready -> Result.Ok(value)
        Missing -> Result.Ok(null)
        is Failed -> Result.Err(error)
    }
}

/**
 * Per-thread scoped failure capture for remaining untouched package-internal synchronous `asked(op)` callers
 * (such as `SleepHistoryRead`, `WorkoutDetailLoad`, and `SessionsScreen`) until their waves migrate them to
 * `*Result` methods. Holds zero process-wide state so parallel reads across threads never see each other's failures.
 */
@PublishedApi
internal object CoreRequestScope {
    class Token @PublishedApi internal constructor(
        val expectedOp: String,
        val previous: Token?,
    ) {
        var matchedFailure: ReadResult.Failed? = null
    }

    private val active = ThreadLocal<Token?>()

    fun begin(op: String): Token {
        val next = Token(expectedOp = op, previous = active.get())
        active.set(next)
        return next
    }

    fun record(failure: ReadResult.Failed) {
        var cursor = active.get()
        while (cursor != null) {
            if (cursor.expectedOp == failure.op && cursor.matchedFailure == null) {
                cursor.matchedFailure = failure
            }
            cursor = cursor.previous
        }
    }

    fun end(token: Token): ReadResult.Failed? {
        active.set(token.previous)
        return token.matchedFailure
    }
}

/**
 * Internal non-UI JNI reply decoder and per-call diagnostic mapper (`DC-DUR-806`, `DC-DUR-807`).
 * Replaces the former process-wide fault watermark so concurrent requests never share mutable fault state.
 */
internal object CoreJniReply {
    sealed interface DecodedJson {
        data class Obj(val value: JSONObject) : DecodedJson
        data class Arr(val value: JSONArray) : DecodedJson
    }

    fun fail(
        error: CoreStoreError,
        op: String,
        wireCode: String? = null,
        cause: String? = null,
    ): ReadResult.Failed = ReadResult.Failed(
        error = error,
        op = op,
        wireCode = wireCode,
        cause = cause,
    ).also(CoreRequestScope::record)

    fun mapWireError(code: String?): CoreStoreError = when (code?.trim()) {
        "unavailable", "noStore", "notLoaded", "protocolSchemaUnavailable", "resourceDirectoryMissing" ->
            CoreStoreError.Unavailable
        "invalid", "invalidArgument", "invalidRequest", "invalidNightRef", "unknownKind", "unknownOp" ->
            CoreStoreError.Invalid
        "refused", "busy" ->
            CoreStoreError.Refused
        "stale" ->
            CoreStoreError.Stale
        "decode", "corrupt", "malformedJson", "malformedReply", "unexpectedToken", "decodeFailed" ->
            CoreStoreError.Decode
        "storage", "io", "insufficientSpace", "snapshotFailed", "migrationFailed", "incompatible", "notSaved", "notRead" ->
            CoreStoreError.Storage
        "unknownCommit" ->
            CoreStoreError.UnknownCommit
        else ->
            CoreStoreError.fromWireCode(code)
    }

    inline fun <T> decode(
        op: String,
        call: () -> String?,
        parse: (DecodedJson) -> ReadResult<T>,
    ): ReadResult<T> {
        if (!CoreRuntime.available) {
            return fail(
                error = CoreStoreError.Unavailable,
                op = op,
                wireCode = "unavailable",
                cause = "CoreRuntime unavailable",
            )
        }
        val raw = try {
            call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            return fail(
                error = CoreStoreError.Unavailable,
                op = op,
                wireCode = "transportFailure",
                cause = t.message ?: t::class.java.simpleName,
            )
        }
        if (raw == null) {
            return fail(
                error = CoreStoreError.Unavailable,
                op = op,
                wireCode = "nullReply",
                cause = "Core returned null response for $op",
            )
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return fail(
                error = CoreStoreError.Decode,
                op = op,
                wireCode = "emptyReply",
                cause = "Core returned empty response for $op",
            )
        }
        if (trimmed == "null") {
            return ReadResult.Missing
        }
        val decoded: DecodedJson = when {
            trimmed.startsWith("{") -> {
                val obj = try {
                    JSONObject(trimmed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    return fail(
                        error = CoreStoreError.Decode,
                        op = op,
                        wireCode = "malformedJson",
                        cause = e.message,
                    )
                }
                if (obj.has("error") && !obj.isNull("error")) {
                    val code = obj.optString("error")
                    if (code == "cancelled") {
                        throw CancellationException("Core operation $op cancelled")
                    }
                    val cause = obj.optString("cause").ifEmpty {
                        obj.optString("detail").ifEmpty { null }
                    }
                    return fail(
                        error = mapWireError(code),
                        op = op,
                        wireCode = code,
                        cause = cause,
                    )
                }
                DecodedJson.Obj(obj)
            }
            trimmed.startsWith("[") -> {
                val arr = try {
                    JSONArray(trimmed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    return fail(
                        error = CoreStoreError.Decode,
                        op = op,
                        wireCode = "malformedJson",
                        cause = e.message,
                    )
                }
                DecodedJson.Arr(arr)
            }
            else -> {
                return fail(
                    error = CoreStoreError.Decode,
                    op = op,
                    wireCode = "unexpectedToken",
                    cause = "Unexpected non-JSON reply for $op",
                )
            }
        }
        return try {
            parse(decoded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            fail(
                error = CoreStoreError.Decode,
                op = op,
                wireCode = "decodeFailed",
                cause = e.message,
            )
        }
    }

    inline fun <T> decodeObject(
        op: String,
        call: () -> String?,
        parseObject: (JSONObject) -> ReadResult<T>,
    ): ReadResult<T> = decode(op, call) { decoded ->
        when (decoded) {
            is DecodedJson.Obj -> parseObject(decoded.value)
            is DecodedJson.Arr -> fail(
                error = CoreStoreError.Decode,
                op = op,
                wireCode = "unexpectedArray",
                cause = "Expected JSON object for $op",
            )
        }
    }

    inline fun <T> decodeArray(
        op: String,
        call: () -> String?,
        parseArray: (JSONArray) -> ReadResult<T>,
    ): ReadResult<T> = decode(op, call) { decoded ->
        when (decoded) {
            is DecodedJson.Arr -> parseArray(decoded.value)
            is DecodedJson.Obj -> fail(
                error = CoreStoreError.Decode,
                op = op,
                wireCode = "unexpectedObject",
                cause = "Expected JSON array for $op",
            )
        }
    }

    /**
     * Caches only [ReadResult.Ready] values in [cache] (`DC-DUR-841..853`).
     * [ReadResult.Missing] and [ReadResult.Failed] are never stored in [cache], and a follower that
     * coalesced behind an uncached flight evaluates its own uncached read instead of misclassifying
     * a leader's failure as missing.
     */
    fun <T : Any> cachedRead(
        key: CoreReadCache.Key,
        cache: CoreReadCache = CoreReadCache.shared,
        estimateBytes: (T) -> Long = { 512L },
        ttlMs: (T) -> Long? = { null },
        loader: () -> ReadResult<T>,
    ): ReadResult<T> {
        var leaderRan = false
        var leaderOutcome: ReadResult<T>? = null
        val cached = cache.getOrCompute(
            key = key,
            estimateBytes = estimateBytes,
            ttlMs = ttlMs,
        ) {
            leaderRan = true
            val outcome = loader()
            leaderOutcome = outcome
            when (outcome) {
                is ReadResult.Ready -> outcome.value
                ReadResult.Missing, is ReadResult.Failed -> null
            }
        }
        if (cached != null) {
            return ReadResult.Ready(cached)
        }
        if (leaderRan) {
            return leaderOutcome ?: ReadResult.Missing
        }
        return loader()
    }
}
