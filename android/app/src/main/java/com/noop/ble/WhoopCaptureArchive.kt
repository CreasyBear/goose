package com.noop.ble

import com.noop.protocol.Whoop5RawImu
import com.noop.protocol.BackfillCaptureJsonl
import com.noop.protocol.BackfillCaptureRecord
import com.noop.protocol.BackfillCaptureSummary
import com.noop.protocol.toHexLower
import java.io.File

internal class WhoopCaptureArchiveState(private val a: WhoopClientAssembly) {
    /** #1635: unanswered hellos the override CAUSED this process. Bounds the experiment on its own,
     *  because the shared give-up cannot — see HELLO_OVERRIDE_MAX_ATTEMPTS. Reset on a genuine bond. */
    @Volatile internal var helloOverrideAttempts = 0

    /** Last opt-in state the connect path saw, so an off->on flip can re-arm a spent budget (#1635). */
    @Volatile internal var helloOverrideOptInSeen = false

    /** One-shot guard for the give-up line. Separate from the counter because `++` on a @Volatile Int is
     *  not atomic: two overlapping connects could step past the cap together, and an `== cap` test would
     *  then never fire, leaving the override inert with nothing in the log to say why. */
    @Volatile internal var helloOverrideExhaustedLogged = false

    @Volatile internal var captureWriter: java.io.BufferedWriter? = null

    @Volatile internal var captureDisabled = false

    @Volatile internal var captureLines = 0

    internal var captureSessionId = ""

    internal val captureSummary = BackfillCaptureSummary()

    @Volatile internal var eventLogDisabled = false

    @Volatile internal var deepBufferDisabled = false

    /** #423 debug: raw-IMU buffers decoded this connection (drives the throttled strap-log heartbeat). */
    internal var rawImuDecodedCount = 0

    internal val captureLogLock = Any()
}

// Delegates to the shared fast encoder: this runs once per captured frame for a whole offload, and
// the per-byte String.format it used to do allocated a Formatter for every byte of a 2140-B frame.
internal fun ByteArray.toHex(): String = toHexLower()

internal fun WhoopClientAssembly.startWhoop5BackfillCapture() {
    if (captureArchive.captureWriter != null || captureArchive.captureDisabled) return
    runCatching {
        val f = java.io.File(context.filesDir, WHOOP5_CAPTURE_FILE)
        // Rotate at the cap: keep one previous generation, then start fresh.
        if (f.exists() && f.length() > WHOOP5_CAPTURE_MAX_BYTES) {
            val old = java.io.File(context.filesDir, "$WHOOP5_CAPTURE_FILE.1")
            old.delete()
            f.renameTo(old)
        }
        captureArchive.captureWriter = java.io.BufferedWriter(java.io.FileWriter(f, true))
        captureArchive.captureLines = 0
        captureArchive.captureSessionId = "whoop5-${System.currentTimeMillis()}"
        captureArchive.captureSummary.reset()
        log("Capture: 5/MG backfill capture started (${captureArchive.captureSessionId})")
    }.onFailure {
        captureArchive.captureDisabled = true
        log("Capture: could not open capture file (${it.message}) — capture disabled")
    }
}

internal fun WhoopClientAssembly.writeWhoop5BackfillCapture(characteristic: String, frame: ByteArray, parsed: com.noop.protocol.ParsedFrame) {
    val w = captureArchive.captureWriter ?: return
    runCatching {
        // A GET_HELLO(145) reply is the one frame a capture never keeps whole: past its first 14 body
        // bytes it is identity blocks and a session token, and capture files are exported verbatim.
        val hex = com.noop.protocol.HelloDecoder.captureHex(frame)
        // PARSEABILITY, not integrity: the type the decoder read is kept whatever the verdict was,
        // because a capture exists to map frames nothing else can read. The verdict travels beside
        // it as the reject reason.
        captureArchive.captureSummary.record(
            parsed.typeName, parsed.crcOk, frame.size, characteristic, hex,
            parsed.rejectReason,
        )
        val line = BackfillCaptureJsonl.encode(
            BackfillCaptureRecord(
                capturedAtMs = System.currentTimeMillis(),
                sessionId = captureArchive.captureSessionId,
                characteristic = characteristic,
                typeName = parsed.typeName,
                crcOk = parsed.crcOk,
                offload = isOffloadFrame(frame, link.connectedFamily),
                size = frame.size,
                parsed = parsed.parsed,
                hex = hex,
                rejectReason = parsed.rejectReason,
            ),
        )
        var checkBytes = false
        synchronized(w) {
            w.write(line)
            w.newLine()
            if (++captureArchive.captureLines % 100 == 0) { w.flush(); checkBytes = true }
        }
        if (captureArchive.captureLines >= WHOOP5_CAPTURE_MAX_LINES) {
            log("Capture: line cap reached — capture paused until next session")
            closeWhoop5BackfillCapture(flushSummary = false)
            return@runCatching
        }
        // The byte cap used to be enforced only when the file was OPENED, which was sufficient while
        // the line cap was a hard per-session bound. It no longer is: entering backfill hands the line
        // budget back (so the live flood cannot starve the offload), and a session that auto-continues
        // several offloads resets it several times. Without a check here the file could grow well past
        // the cap inside one long-lived connection and never rotate. Only on the flush boundary, so
        // this is one stat per 100 frames, not per frame.
        if (checkBytes &&
            java.io.File(context.filesDir, WHOOP5_CAPTURE_FILE).length() > WHOOP5_CAPTURE_MAX_BYTES
        ) {
            log("Capture: byte cap reached — capture paused until next session (it rotates on reopen)")
            closeWhoop5BackfillCapture(flushSummary = false)
        }
    }.onFailure {
        captureArchive.captureDisabled = true
        closeWhoop5BackfillCapture(flushSummary = false)
        log("Capture: write failed (${it.message}) — capture disabled")
    }
}

/**
 * Durable append-only log of WHOOP 5.0/MG EVENT (type 48 / 0x30) frames, for deep-data protocol
 * research (#103). EVENT frames are the strap's rare, still mostly uncatalogued records — e.g.
 * the bi-hourly 56-byte record that tracks the nightly sleep-SpO2 measurement cycle. Decoding
 * them needs (raw bytes, ground-truth value) pairs collected across weeks, which the
 * session-scoped backfill capture cannot provide (its file churns under its own cap). This log
 * keeps ONLY the ~150 tiny EVENT frames a day in its own file so they survive long enough to
 * correlate. Gated on the same capture pref as the backfill capture; one JSONL line per frame
 * (`{"ts_ms":…,"char":…,"hex":"…"}`, same keys as the Swift twin `PuffinEventLog`); rotates at
 * the cap keeping one previous generation, the backfill capture's idiom.
 */
internal fun WhoopClientAssembly.writeWhoop5EventLogIfEvent(characteristic: String, frame: ByteArray) {
    if (captureArchive.eventLogDisabled || !isWhoop5EventFrame(frame)) return
    if (!PuffinExperiment.from(context).isCaptureEnabled) return
    runCatching {
        val f = java.io.File(context.filesDir, WHOOP5_EVENT_LOG_FILE)
        if (f.exists() && f.length() > WHOOP5_EVENT_LOG_MAX_BYTES) {
            val old = java.io.File(context.filesDir, "$WHOOP5_EVENT_LOG_FILE.1")
            old.delete()
            f.renameTo(old)
        }
        val hex = frame.toHex()
        f.appendText("{\"ts_ms\":${System.currentTimeMillis()},\"char\":\"$characteristic\",\"hex\":\"$hex\"}\n")
    }.onFailure {
        // A diagnostics log must never affect the connection path: disable for this process.
        captureArchive.eventLogDisabled = true
        log("Capture: event log write failed (${it.message}) — event log disabled")
    }
}

/**
 * Durable append-only log of WHOOP 5.0/MG **high-rate R22 deep buffers** (#423) — the big type-0x2F
 * buffers (>= 1 KB: the 1244-B 6-axis IMU and 2140-B optical) that carry tens-of-Hz sensor data,
 * kept RAW in their own file so a byte-perfect decoder can be reversed offline from many
 * (raw buffer, wall-clock) pairs. NOOP's historical decoder pulls only the 1 Hz gravity vector out
 * of these and discards the high-rate remainder. Gated on the same capture pref as the backfill
 * capture; one JSONL line per buffer (`{"ts_ms":…,"strap_ts":…,"size":…,"offload":…,"char":…,
 * "hex":"…"[,"imu":{…}]}`, same keys as the Swift twin `PuffinDeepBufferLog`). `strap_ts` is the unix
 * second the strap stamped at frame offset 15 — the load-bearing key for aligning a buffer with what
 * the wearer was doing. The optional `imu` object is the decoded activity summary present only on the
 * 1244-B 6-axis buffer ([PuffinDeepBufferLog.decodedImuField], #455). Rotates at a soft cap keeping
 * one previous generation. Cheap for every other frame: a length + single-byte compare BEFORE the
 * pref read; no-op unless the capture toggle is on.
 */
/** Debug heartbeat for valid WHOOP 5/MG raw-IMU buffers. Session persistence is file-only. */
internal fun WhoopClientAssembly.storeWhoop5RawImuIfBuffer(frame: ByteArray) {
    // This compatibility cache keeps its original opt-in gate. Bounded sessions are file-backed.
    if (!PuffinExperiment.from(context).isCaptureEnabled) return
    val cols = Whoop5RawImu.rawColumns(frame) ?: return
    val baseTs = PuffinDeepBufferLog.strapTs(frame)?.toLong() ?: return
    // #423 debug heartbeat: confirm the offload IMU is arriving + decoding on-device without pulling the
    // JSONL. Throttled (first buffer, then every 500) so a large offload can't flood the strap log; the
    // count is a per-connection running total. Off unless raw capture is enabled (gated above).
    captureArchive.rawImuDecodedCount++
    if (captureArchive.rawImuDecodedCount == 1 || captureArchive.rawImuDecodedCount % 500 == 0) {
        log("RAW IMU capture: ${captureArchive.rawImuDecodedCount} buffer(s) decoded, latest ts=$baseTs " +
            "(${cols.size / 6} samples/axis) — routed to matching file sessions")
    }
}

internal fun WhoopClientAssembly.writeWhoop5DeepBufferIfBig(characteristic: String, frame: ByteArray, isOffload: Boolean) {
    if (captureArchive.deepBufferDisabled || !PuffinDeepBufferLog.isDeepBuffer(frame)) return
    if (!PuffinExperiment.from(context).isCaptureEnabled) return
    runCatching {
        val f = java.io.File(context.filesDir, WHOOP5_DEEPBUFFER_FILE)
        if (f.exists() && f.length() > WHOOP5_DEEPBUFFER_MAX_BYTES) {
            val old = java.io.File(context.filesDir, "$WHOOP5_DEEPBUFFER_FILE.1")
            old.delete()
            f.renameTo(old)
        }
        val strapTs = PuffinDeepBufferLog.strapTs(frame)?.toString() ?: "null"
        val hex = frame.toHex()
        // #423/#455: decode the 1244-B IMU buffer inline so each captured line carries its activity
        // summary (cadence/energy/jerk/gyro) beside the raw hex — self-checking (raw ↔ decode) with
        // no stored table, migration, or downstream gate. Instrumentation only; the 2140-B optical
        // buffer stays raw (its layout isn't decoded yet).
        val imu = PuffinDeepBufferLog.decodedImuField(frame)
        f.appendText(
            "{\"ts_ms\":${System.currentTimeMillis()},\"strap_ts\":$strapTs,\"size\":${frame.size}," +
                "\"offload\":$isOffload,\"char\":\"$characteristic\",\"hex\":\"$hex\"$imu}\n",
        )
    }.onFailure {
        // A diagnostics log must never affect the connection path: disable for this process.
        captureArchive.deepBufferDisabled = true
        log("Capture: deep-buffer log write failed (${it.message}) — deep-buffer log disabled")
    }
}

internal fun WhoopClientAssembly.closeWhoop5BackfillCapture(flushSummary: Boolean) {
    val w = captureArchive.captureWriter ?: return
    captureArchive.captureWriter = null
    runCatching { synchronized(w) { w.flush(); w.close() } }
    if (flushSummary) {
        log("Capture: session frame counts — ${captureArchive.captureSummary.countsText()}")
        val unknown = captureArchive.captureSummary.unknownSamplesText()
        if (unknown != "none") log("Capture: UNKNOWN type samples — $unknown")
    }
}

/** Turn the rolling capture file on or off. Idempotent and safe to call from any thread. On enable it
 *  opens (rotating first if the existing file is already at the cap); on disable it flushes + closes. */
internal fun WhoopClientAssembly.setDetailedCapture(enabled: Boolean) {
    synchronized(captureArchive.captureLogLock) {
        if (enabled) {
            if (strapLog.captureLogWriter != null || strapLog.captureLogDisabled) return
            runCatching {
                val f = java.io.File(context.filesDir, CAPTURE_LOG_FILE)
                if (f.exists() && f.length() > CAPTURE_LOG_MAX_BYTES) rollCaptureFile(f)
                strapLog.captureLogBytes = if (f.exists()) f.length() else 0L
                strapLog.captureLogWriter = java.io.BufferedWriter(java.io.FileWriter(f, true))
            }.onFailure { strapLog.captureLogDisabled = true }
        } else {
            runCatching { strapLog.captureLogWriter?.flush(); strapLog.captureLogWriter?.close() }
            strapLog.captureLogWriter = null
        }
    }
    // Emit the marker OUTSIDE the lock — log() → appendCaptureLog re-enters [captureLogLock].
    when {
        strapLog.captureLogWriter != null ->
            log("Detailed capture: rolling log ON (≤${CAPTURE_LOG_MAX_BYTES / (1024 * 1024)}MB ×2, filesDir/$CAPTURE_LOG_FILE)")
        !enabled -> log("Detailed capture: OFF")
    }
}
