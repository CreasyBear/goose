package com.noop.ble

import android.content.Context
import android.util.Log
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class WhoopStrapLogState(private val a: WhoopClientAssembly) {
    /**
     * Mirror the strap log to logcat (`Log.d`). Default OFF — a normal user has no reason to write the
     * connection log to the system log, and shouldn't have to. The in-app ring buffer below always
     * records regardless, so the "Share strap log" export still works for everyone (issues #17/#18);
     * this gate only controls the adb-visible `Log.d`, which is the tool developers use to watch a
     * connection live (`adb logcat -s WhoopBleClient`). Driven by Settings → Strap → "Debug logging"
     * (persisted as [com.noop.prefs.NoopPrefs.KEY_DEBUG_LOGGING]); the value is pushed down from the
     * composition root so this low-level client never depends on the UI/prefs layer. @Volatile because
     * [log] runs on both the GATT binder thread and the main looper.
     */
    @Volatile
    var debugLogcat: Boolean = false

    /** PR #577: invoked (live only) when the strap reports it fired its firmware smart alarm
     *  (STRAP_DRIVEN_ALARM_EXECUTED, event 57). The firmware alarm is a single absolute instant with NO
     *  recurrence, so on receipt the ViewModel re-arms the next day's instant — belt-and-suspenders to
     *  the bond-edge / daily re-arm. Twin of macOS `LiveState.onSmartAlarmFired`. Wired by AppViewModel.
     *  Fired from the NON-gesture EVENT branch: event 57 is NOT a gesture, so routing it through the
     *  gesture path (freshness-gated, gesture `when`) would swallow it entirely. */
    var onSmartAlarmFired: (() -> Unit)? = null

    /** In-memory ring buffer of the strap log so it can be exported from the UI for bug reports.
     *  `log()` always writes here (under [logBuffer]'s monitor); logcat mirroring is opt-in via
     *  [debugLogcat]. Android's `Log.d` isn't reachable by a normal user, which is why the in-app
     *  buffer + "Share strap log" exist (issues #17/#18). */
    internal val logBuffer = ArrayDeque<String>()

    internal val logTimeFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    // ── The strap log on disk ──────────────────────────────────────────────────────────────────────────
    // The in-memory [logBuffer] dies with the process and keeps 5,000 lines. Every line also goes to disk
    // ([com.noop.ble.StrapLogArchive], twin of iOS's), batched off `goose-ble-gatt` on a dedicated IO
    // executor and synchronously flushed on crash/disconnect/shutdown/export (T2-1), so an export carries
    // the runs before a restart and all of this one without stalling BLE GATT callbacks.
    internal val strapLogArchiveLazy: Lazy<com.noop.ble.StrapLogArchive> = lazy {
        val archive = com.noop.ble.StrapLogArchive(
            directory = java.io.File(a.context.filesDir, "strap-log"),
            asyncFlush = true,
        )
        runCatching {
            val prefs = NoopPrefs.of(a.context)
            val tail = prefs.getString(LEGACY_STRAP_LOG_TAIL_KEY, null).orEmpty()
                .let { if (it.isEmpty()) emptyList() else it.split('\n') }
            val runs = prefs.getString(LEGACY_STRAP_LOG_GENERATIONS_KEY, null)?.let { json ->
                runCatching {
                    val arr = org.json.JSONArray(json)
                    (0 until arr.length()).map { i -> arr.getString(i).let { if (it.isEmpty()) emptyList() else it.split('\n') } }
                }.getOrNull()
            }.orEmpty()
            archive.importLegacy(com.noop.ble.StrapLogArchive.legacyRingLines(runs, tail, System.currentTimeMillis()))
            prefs.edit().remove(LEGACY_STRAP_LOG_TAIL_KEY).remove(LEGACY_STRAP_LOG_GENERATIONS_KEY).apply()
        }
        archive
    }
    internal val strapLogArchive: com.noop.ble.StrapLogArchive get() = strapLogArchiveLazy.value

    /** T2-1: throttle `_logRevision` updates to max 4 Hz and skip entirely when zero collectors exist. */
    internal val lastLogRevisionBumpAtMs = AtomicLong(0L)
    internal val logRevisionBumpPending = AtomicBoolean(false)
    internal val logRevisionBumpRunnable = Runnable { a.flushPendingLogRevisionBump() }

    // ── #1121 Detailed capture: adb-like rolling strap-log file ────────────────────────────────────
    // Opt-in mirror of every log() line into a rolling on-device file (filesDir/[CAPTURE_LOG_FILE], capped
    // at [CAPTURE_LOG_MAX_BYTES] with one previous generation kept as ".1"), so a long-running diagnostic —
    // battery, an overnight offload — survives well past the ~50 min the in-memory ring holds AND survives
    // the process being killed (AppViewModel re-arms it from the persisted pref on launch). Lines are
    // ALREADY PII-scrubbed by log() before they reach here (they are the same `safe` text the ring stores),
    // so nothing extra is redacted on the way out. All file IO is under [captureLogLock]; a failure disables
    // capture for the process rather than ever propagating to the connection path.
    @Volatile internal var captureLogWriter: java.io.BufferedWriter? = null

    @Volatile internal var captureLogDisabled = false

    internal var captureLogBytes = 0L
}

/**
 * #1303: let the identity owner write one line into the SAME strap log the connection uses, so an
 * adoption is visible in the capture beside the DIS line that triggered it. Deliberately narrow —
 * the general [log] stays private. Callers must pass a serial PREFIX, never a full serial.
 */
internal fun WhoopClientAssembly.logIdentity(line: String) = log(line)

internal fun WhoopClientAssembly.log(s: String, domain: com.noop.testcentre.TestDomain? = null) {
    // A diagnostic log line must NEVER be able to crash the app. log() runs on the GATT binder
    // thread and from the background reconnect service, so an uncaught throw here takes the WHOLE
    // process down — which is exactly what happened in #453: a redaction-regex bug crashed the
    // app on every Bluetooth-on reconnect, even when it was closed. Belt-and-suspenders: nothing
    // in here may propagate. (The regex bug itself is also fixed; this guarantees the class can't
    // recur.)
    try {
        // Scrub personal identifiers FIRST so a user can safely share the strap log (#445), THEN
        // apply the optional Test Centre domain tag in front of the already-safe line.
        val safe = taggedStrapLogLine(redactPii(s), domain)
        // logcat is opt-in (Settings → Strap → "Debug logging"); default OFF so normal users don't
        // emit the strap log to the system log. The in-app ring buffer below always records.
        if (strapLog.debugLogcat) Log.d(TAG, safe)
        // Mirror into the in-app ring buffer (format under the lock — SimpleDateFormat isn't
        // thread-safe and log() is called from both the GATT binder thread and the main looper), and onto
        // disk under the same lock, so the file keeps the buffer's order. One ~100-byte write per line.
        val stamped = synchronized(strapLog.logBuffer) {
            val line = "${strapLog.logTimeFmt.format(System.currentTimeMillis())}  $safe"
            strapLog.logBuffer.addLast(line)
            while (strapLog.logBuffer.size > LOG_BUFFER_MAX) strapLog.logBuffer.removeFirst()
            strapLog.strapLogArchive.append(line)
            line
        }
        notifyLogRevision()
        // #1121: when detailed capture is on, ALSO append the (already PII-scrubbed) line to the
        // rolling on-device file, so a long-running issue is captured for hours rather than only the
        // ~5000-line (~50 min) in-memory ring. No-op + near-zero cost when capture is off, and inside
        // this same no-throw guard so a file error can never reach the connection path.
        appendCaptureLog(stamped)
    } catch (t: Throwable) {
        // Last resort: note that a log line failed, without risking another throw. Never rethrow.
        runCatching {
            synchronized(strapLog.logBuffer) {
                strapLog.logBuffer.addLast("[log error: ${t.javaClass.simpleName}]")
                while (strapLog.logBuffer.size > LOG_BUFFER_MAX) strapLog.logBuffer.removeFirst()
            }
            notifyLogRevision()
        }
    }
}

internal const val LOG_REVISION_MIN_INTERVAL_MS = 250L

/** T2-1: coalesce `_logRevision` emissions to max 4 Hz and emit zero updates when no collector is subscribed. */
internal fun WhoopClientAssembly.notifyLogRevision() {
    if (projection._logRevision.subscriptionCount.value <= 0) return
    val now = diagnostics.diagnosticElapsedClock()
    val last = strapLog.lastLogRevisionBumpAtMs.get()
    val elapsed = now - last
    if (last == 0L || elapsed >= LOG_REVISION_MIN_INTERVAL_MS) {
        if (strapLog.lastLogRevisionBumpAtMs.compareAndSet(last, now)) {
            strapLog.logRevisionBumpPending.set(false)
            projection._logRevision.update { it + 1 }
        }
    } else if (strapLog.logRevisionBumpPending.compareAndSet(false, true)) {
        val delay = (LOG_REVISION_MIN_INTERVAL_MS - elapsed).coerceAtLeast(1L)
        if (!handler.postDelayed(strapLog.logRevisionBumpRunnable, delay)) {
            strapLog.logRevisionBumpPending.set(false)
        }
    }
}

internal fun WhoopClientAssembly.flushPendingLogRevisionBump() {
    strapLog.logRevisionBumpPending.set(false)
    if (projection._logRevision.subscriptionCount.value <= 0) return
    strapLog.lastLogRevisionBumpAtMs.set(diagnostics.diagnosticElapsedClock())
    projection._logRevision.update { it + 1 }
}

/** T2-1: synchronously flush queued strap-log lines to disk if the archive was initialized. */
internal fun WhoopClientAssembly.flushStrapLogArchiveNow() {
    if (!strapLog.strapLogArchiveLazy.isInitialized()) return
    runCatching { strapLog.strapLogArchiveLazy.value.flushNow() }
}

/** Append one already-scrubbed line to the rolling file, rotating at the cap. No-op when capture is
 *  off. Called ONLY from [log], inside its no-throw guard. Does NOT flush per line — that would be a
 *  syscall per line on the GATT binder thread during an offload burst; the BufferedWriter coalesces
 *  writes (and auto-flushes when its buffer fills), and [flushCaptureLog] on the ~30s keep-alive tick
 *  bounds how much of a sparse idle tail an abrupt kill could lose. Mirrors the 5/MG capture, which
 *  likewise flushes on a cadence rather than per line. */
internal fun WhoopClientAssembly.appendCaptureLog(line: String) {
    if (strapLog.captureLogWriter == null) return
    synchronized(captureArchive.captureLogLock) {
        val w = strapLog.captureLogWriter ?: return
        runCatching {
            w.write(line); w.write("\n")
            strapLog.captureLogBytes += line.length + 1
            if (strapLog.captureLogBytes > CAPTURE_LOG_MAX_BYTES) {
                w.flush(); w.close()
                val f = java.io.File(context.filesDir, CAPTURE_LOG_FILE)
                rollCaptureFile(f)
                strapLog.captureLogWriter = java.io.BufferedWriter(java.io.FileWriter(f, true))
                strapLog.captureLogBytes = 0L
            }
        }.onFailure {
            // A write/rotate failure (disk full, revoked FD) disables capture for the process rather
            // than failing every subsequent line — same self-quiescing contract as the 5/MG capture.
            strapLog.captureLogDisabled = true
            runCatching { strapLog.captureLogWriter?.close() }
            strapLog.captureLogWriter = null
        }
    }
}

/** Push the buffered capture writer to the OS. Called on the ~30s keep-alive tick so a sparse idle tail
 *  (e.g. the 60s phone/strap battery lines) is durable within one tick of an abrupt kill, without
 *  paying a per-line flush during bursts. No-op + one volatile read when capture is off. */
internal fun WhoopClientAssembly.flushCaptureLog() {
    if (strapLog.captureLogWriter == null) return
    synchronized(captureArchive.captureLogLock) {
        runCatching { strapLog.captureLogWriter?.flush() }.onFailure {
            strapLog.captureLogDisabled = true
            runCatching { strapLog.captureLogWriter?.close() }
            strapLog.captureLogWriter = null
        }
    }
}

/** Rotate [f] → "f.1", dropping any prior generation. Caller holds [captureLogLock] and has already
 *  closed the writer (if any). */
internal fun WhoopClientAssembly.rollCaptureFile(f: java.io.File) {
    val old = java.io.File(context.filesDir, "$CAPTURE_LOG_FILE.1")
    old.delete()
    f.renameTo(old)
}

/** #1121: a PHONE-battery snapshot line (`[phonebattery] level=NN% charging=y/n temp=..C t=..s`) for the
 *  strap log — the `[battery]` line is the STRAP's SoC; this is the phone's, so a capture can show the
 *  phone drain against the offload/connection activity on one timeline. One-shot read of the sticky
 *  ACTION_BATTERY_CHANGED intent (no receiver lifecycle). Null when unreadable. PII-free. */
internal fun WhoopClientAssembly.phoneBatteryLine(): String? = runCatching {
    val i = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        ?: return null
    val level = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
    val scale = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
    val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
    val status = i.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
    val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
        status == android.os.BatteryManager.BATTERY_STATUS_FULL
    val tenths = i.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
    val tempStr = if (tenths != Int.MIN_VALUE) " temp=${tenths / 10.0}C" else ""
    "[phonebattery] level=$pct% charging=${if (charging) "yes" else "no"}$tempStr " +
        "t=${System.currentTimeMillis() / 1000L}s"
}.getOrNull()

/** Scrub personal identifiers from a strap-log line so it's safe to share publicly (#445, @maddognik):
 *  BLE MAC addresses are masked to their first + last byte, and the WHOOP's SERIAL — carried in its
 *  device name ("WHOOP 4C1594026") and tied to the owner's account — is removed. Applied at the single
 *  log sink so EVERY line is covered, including the generic-HR diagnostics. MACs require colons, so hex
 *  command payloads (no colons) are untouched; the model names "WHOOP 4.0"/"5.0" (dotted, short) don't
 *  match the serial pattern. */
internal fun WhoopClientAssembly.redactPii(s: String): String = redactStrapLogPii(s)

/**
 * Write a line into the SAME in-app strap-log ring buffer the user exports via [exportLogText],
 * from an ISOLATED BLE source (e.g. [StandardHrSource]) that must never import or share state with
 * this client. The coordinator injects this as a closure so generic-HR lifecycle lines land in the
 * one log the user copies for a bug report. (Issue #421 — the generic-HR path used to be invisible.)
 */
internal fun WhoopClientAssembly.externalLog(s: String, domain: com.noop.testcentre.TestDomain? = null) { log(s, domain) }

/** Emit one Connection & Sync test-mode bond-state line, gated zero-cost behind testCentre.active(CONNECTION).
 *  The gate (one SharedPreferences bool) is read BEFORE the tagged string is built, so this is a no-op when
 *  the mode is off. Diagnostic only - it never changes the bond path. Twin of macOS emitConnectionBondState. */
internal fun WhoopClientAssembly.emitConnectionBondState(detail: String) {
    if (!decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) return
    log("bondState $detail", com.noop.testcentre.TestDomain.CONNECTION)
}

/** #1468 follow-up: the export as LINES, without ever building the joined string.
 *
 *  Every in-app consumer of the log immediately splits it again — `TestCentreLiveReadouts.rows` filters
 *  to a single domain tag, `CaptureAccumulator.capturedDayKeys` does `split("\n")` — so joining 5,000
 *  buffered lines plus every past session into one string, only for the caller to tear it back apart, is
 *  pure overhead. It became a per-tick cost with the live readouts (#1468), which refresh every 250 ms
 *  while a panel is open.
 *
 *  Same lines, same order as [exportLogText] splits into. The one difference is a trailing empty
 *  segment: with an empty in-memory buffer, `exportLogText` ends in the newline after the session marker
 *  and splitting it yields a final `""`, which this omits. No consumer can see that — an empty line
 *  matches no domain tag and no day marker — but it is stated rather than glossed, because "identical"
 *  would be a stronger claim than the code makes.
 *
 *  Only the share/export paths, which genuinely need one string, pay for the join. */
internal fun WhoopClientAssembly.exportLogLines(): List<String> = strapLog.strapLogArchive.exportLines()

/**
 * The strap log for the "Share strap log" diagnostics export: the earlier runs oldest-first, each under its
 * own header, then a "===== current app session =====" marker and the whole of this run — from disk
 * ([com.noop.ble.StrapLogArchive]), so the runs before a restart are kept, and this run is not cut to the
 * 5,000 lines [logBuffer] holds. `report.txt` stays chronological and the log-parsing tools read it
 * unchanged. An export taken before this process logs its first line still carries the run before it.
 */
internal fun WhoopClientAssembly.exportLogText(): String {
    flushStrapLogArchiveNow()
    return strapLog.strapLogArchive.exportText()
}

// PII scrubbers for the shareable strap log (#445). Kept at FILE scope (not inside WhoopBleClient) so
// they're unit-testable without constructing the Android-only BLE client.
//
//   • MAC: keep the first + LAST octet, mask the four unique middle octets. The regex captures exactly
//     TWO groups — group 1 (first octet) and group 2 (last octet) — so the replacement must reference
//     $1 and $2. (#421: this previously referenced `$3`, which doesn't exist, so the moment any RAW MAC
//     was logged — e.g. a generic-HR strap's `device.address` in StandardHrSource.connectToDevice — the
//     replace() threw IndexOutOfBoundsException("No group 3"), and the thrown exception aborted that
//     strap's activation. The WHOOP path never hit it because it only ever logs "WHOOP <serial>", never
//     a raw MAC, so the bug was invisible until a Polar H10 / other 0x180D strap was used.)
//   • WHOOP serial: the device name carries it ("WHOOP 4C1594026"). This used to require a DIGIT straight
//     after "WHOOP ", but real serials start with letters as often as digits - a field log had
//     "WHOOP MGB0779473" sitting unredacted next to a masked "WHOOP 4C1594026". Any alnum run of 6+ that
//     CONTAINS a digit now matches.
//
//     The digit requirement is what keeps this from eating words: "WHOOP PUFFIN service 1150" is a real
//     diagnostic line and PUFFIN is six alnum characters. A serial always carries a digit; a word does
//     not. The dotted model names ("WHOOP 4.0") stay untouched for a different reason - the dot ends the
//     run at one character, short of the six the lookahead demands.
private val PII_MAC_RE = Regex("([0-9A-Fa-f]{2}):[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:([0-9A-Fa-f]{2})")
private val PII_WHOOP_SERIAL_RE =
    Regex("WHOOP (?=[0-9A-Za-z]{6,})[0-9A-Za-z]*[0-9][0-9A-Za-z]*")

/**
 * The account holder's NAME, as WHOOP writes it into the advertised local name.
 *
 * WHOOP names a strap "<FirstName>'s Whoop" by default, and the scan path logs that name on every
 * discovery, so the shareable strap log (#445) — the file we ask people to attach to public issues —
 * carried a real person's name on both platforms. No other rule here could see it: they all key on
 * MAC shape, a "WHOOP " + digit serial, or a "whoop-" id.
 *
 * Keeps the possessive and whatever follows it, so "Ryan's WHOOP 4.0" becomes "<name>'s WHOOP 4.0" and
 * the MODEL survives — that part is diagnostic and identifies nobody. Matches a curly apostrophe too:
 * Apple platforms write U+2019 into default device names, so a straight-quote-only rule would miss the
 * iOS half of the logs entirely.
 *
 * LIMITATION, deliberate: exactly ONE token before the possessive. "Ryan B's Whoop" keeps "Ryan". A
 * multi-token rule cannot tell a name apart from the surrounding log text and would eat "Discovered"
 * along with it, mangling the line. This covers WHOOP's default naming, which is what the logs contain;
 * a fully custom name with no possessive is not detectable here and stays a known gap.
 */
private val PII_DEVICE_NAME_RE = Regex("[\\p{L}\\p{N}_.\\-]+(['\u2019]s\\s+(?i:whoop))")

/**
 * #1303: a device id that has ADOPTED its strap serial (`whoop-<SERIAL>`) is a device identifier in every
 * line that prints an id — the Devices list, each `dayOwner`, the per-source counts. Neither existing rule
 * catches it: [PII_MAC_RE] wants MAC shape, and [PII_WHOOP_SERIAL_RE] wants the literal word "WHOOP "
 * followed by a DIGIT, while an adopted id is `whoop-` + a serial that commonly starts with a letter.
 * Before adoption existed no device id could contain a serial, so this was not a gap; it is one now.
 *
 * Keeps the leading three characters, the same rule `WhoopSerialIdentity.logSafe` already applies to the
 * adoption line, so two straps stay distinguishable in a log. The `-noop` computed-sibling suffix is
 * PRESERVED: it is not identifying, and it is what lets a reader tell derived rows from measured ones —
 * the distinction the "Days:"/"Stored:" lines are read for.
 *
 * The six-character minimum is not arbitrary: it matches `WhoopSerialIdentity.minSerialLength`, so
 * anything short enough to be refused as a serial is also too short to be mistaken for one here. That
 * also leaves `my-whoop`, `my-whoop-noop` and the MAC form (already masked to `whoop-FD:••…`) untouched.
 */
private val PII_ADOPTED_ID_NOOP_RE = Regex("whoop-([A-Za-z0-9]{3})[A-Za-z0-9-]{3,}(-noop)")
private val PII_ADOPTED_ID_RE = Regex("whoop-([A-Za-z0-9]{3})[A-Za-z0-9-]{3,}")

/**
 * #2092: an Oura device id (`oura-<serial>`) is the same #1303 gap as [PII_ADOPTED_ID_RE], for the OTHER
 * brand. Neither WHOOP rule above matches it, since the prefix isn't "whoop-". Exact same shape (3-char
 * prefix + "…", matching [com.noop.data.OuraSerialIdentity.logSafe]) and the same `-noop`-suffix
 * pair, since the computed-sibling suffix is brand-agnostic — an Oura device gets a `oura-<serial>-noop`
 * sibling the same way a WHOOP strap does.
 */
private val PII_OURA_ADOPTED_ID_NOOP_RE = Regex("oura-([A-Za-z0-9]{3})[A-Za-z0-9-]{3,}(-noop)")
private val PII_OURA_ADOPTED_ID_RE = Regex("oura-([A-Za-z0-9]{3})[A-Za-z0-9-]{3,}")

/**
 * #1833: a serial hidden inside a HEX payload. The text rules below scrub a serial that is written as
 * text; they cannot see one that arrives as `payload=…5742423541503035…`, because the redactor is
 * looking at hex digits, not at the ASCII those bytes decode to. Event 109 on a 5/MG carries the strap
 * serial in plain ASCII inside its payload, so a hex dump of it walks straight past every rule here —
 * into the log a reporter pastes into a public issue.
 *
 * Decode ANY long hex run, find printable ASCII stretches inside it, and if one looks like a WHOOP
 * serial, mask THOSE BYTES back in the hex. Everything else survives untouched, which is the point: the
 * payload is exactly where an undocumented field would be found, so blanket-truncating it would remove
 * the reason the dump exists.
 *
 * Deliberately NOT keyed on `payload=` / `frame=`. Both platforms label hex differently and
 * inconsistently — `payload=`, `frame=`, `[raw …]`, `(raw …)`, the #900 whole-frame dump — and a rule
 * that enumerates today's labels is a rule the next diagnostic slips past. Matching the hex itself
 * needs no maintenance. The false-positive cost is negligible: masking requires nine consecutive
 * alphanumeric ASCII bytes, which random binary produces about once in a million runs.
 */
private val PII_HEX_DUMP_RE = Regex("[0-9a-fA-F]{16,}")
/** A WHOOP serial as it appears in a payload: a leading letter then 8+ alphanumerics (e.g. WBB5AP0539852). */
private val PII_SERIAL_IN_ASCII_RE = Regex("[A-Za-z][0-9A-Za-z]{8,}")

internal fun redactHexDumpPii(hex: String): String {
    val bytes = ArrayList<Int>(hex.length / 2)
    var i = 0
    while (i + 1 < hex.length) {
        bytes.add(hex.substring(i, i + 2).toIntOrNull(16) ?: return hex)
        i += 2
    }
    val ascii = StringBuilder(bytes.size)
    for (b in bytes) ascii.append(if (b in 32..126) b.toChar() else '.')
    var out = hex
    for (m in PII_SERIAL_IN_ASCII_RE.findAll(ascii.toString())) {
        // Two hex chars per byte: mask exactly the run's bytes, leaving the rest of the dump intact.
        val start = m.range.first * 2
        val end = (m.range.last + 1) * 2
        out = out.substring(0, start) + "••".repeat(m.value.length) + out.substring(end)
    }
    return out
}

/**
 * Tokens that identify a MODEL rather than a person, for [logSafeDeviceName].
 *
 * Two shapes only, both EXACT: a known vendor, product or model word, and a version number ("4.0").
 *
 * There is deliberately no letters-plus-digits pattern for model codes. One was tried and it defeated
 * the whole design: "[a-z]{1,4}\\d{1,3}" matches "Ryan1" and "Sam99" as readily as "H10", so a first
 * name with a digit passed through untouched. A pattern cannot be an allowlist - the moment a rule
 * describes a SHAPE rather than a known value, it admits everything else of that shape. Model codes are
 * therefore listed one by one.
 *
 * The cost is that an unlisted device logs as "<name>" until its code is added here, which is the right
 * direction to fail: a missing model is an inconvenience, a leaked name is not.
 *
 * Anything not on this list is DROPPED, which is the point: a naming shape nobody anticipated loses by
 * default. Extend it when a device logs as "<name>" and its model is worth having. Swift twin:
 * `LiveState.safeDeviceNameToken`.
 */
private val SAFE_DEVICE_NAME_TOKEN_RE =
    Regex("(?i)(whoop|mg|polar|verity|sense|wahoo|tickr|garmin|hrm|forerunner|fenix|vantage|ignite|amazfit|huami|zepp|xiaomi|mi|band|coospo|magene|suunto|scosche|rhythm|kickr|tacx|elite|cateye|decathlon|kalenji|geonaute|h6|h7|h9|h10|h64|h808s|oh1|dual|\\d+(\\.\\d+)?)")

/**
 * A device name reduced to what is safe to put in a shared log: the MODEL, never the person.
 *
 * WHOOP seeds a strap's name from the account holder ("<FirstName>'s Whoop") and people rename straps
 * to anything at all. [redactStrapLogPii] can only GUESS which words in a line are a name; here the
 * whole string IS the advertised name, so the safe move is an ALLOWLIST - keep the tokens known to name
 * a model and drop everything else. A naming shape nobody anticipated is then dropped by default rather
 * than needing a rule to catch it: "Ryan B's WHOOP 4.0" keeps only "WHOOP 4.0", and "Dad's spare" keeps
 * nothing.
 *
 * The "no name advertised" sentinel survives, because "we saw no name" and "we removed a name" are
 * different facts to whoever reads the log. Swift twin: `LiveState.logSafeDeviceName`.
 */
internal fun logSafeDeviceName(name: String?): String {
    val n = name?.trim().orEmpty()
    if (n.isEmpty() || n == "unknown") return "unknown"
    val tokens = n.split(Regex("\\s+"))
    val safe = tokens.filter { SAFE_DEVICE_NAME_TOKEN_RE.matches(it) }
    // Say "<name>" only when something was actually removed. An unrenamed "WHOOP 4.0" or "Polar H10"
    // carries nothing personal, and prefixing it would claim a redaction that never happened.
    return when {
        safe.size == tokens.size -> n
        safe.isEmpty() -> "<name>"
        else -> "<name> " + safe.joinToString(" ")
    }
}

/** Mask MAC addresses and WHOOP serials in a strap-log line before it's shown/exported.
 *  TOTAL — never throws: a redaction failure returns a safe placeholder rather than leaking the raw
 *  line or crashing the caller (#453). The MAC regex captures exactly two groups (first + last octet),
 *  so the replacement references $1/$2 only. */
internal fun redactStrapLogPii(s: String): String = try {
    s.replace(PII_HEX_DUMP_RE) { m -> redactHexDumpPii(m.value) }
        .replace(PII_MAC_RE, "$1:••:••:••:••:$2")
        .replace(PII_WHOOP_SERIAL_RE, "WHOOP <serial>")
        // MAC first, deliberately: `whoop-<MAC>` is already `whoop-FD:••…` by now and cannot be mistaken
        // for an adopted id. The -noop form runs before the general one so the sibling suffix survives.
        .replace(PII_ADOPTED_ID_NOOP_RE, "whoop-$1…$2")
        .replace(PII_ADOPTED_ID_RE, "whoop-$1…")
        // #2092: the Oura twin of the two rules above. Order vs. the WHOOP pair is not load-bearing - the
        // two prefixes never overlap.
        .replace(PII_OURA_ADOPTED_ID_NOOP_RE, "oura-$1…$2")
        .replace(PII_OURA_ADOPTED_ID_RE, "oura-$1…")
        // Last: the name rule keys on literal text no earlier rule produces or consumes, so it neither
        // masks a substitution marker nor depends on one.
        .replace(PII_DEVICE_NAME_RE, "<name>$1")
} catch (t: Throwable) {
    "[redaction error - line withheld]"
}

/** Prefix a compact, parseable domain marker onto an already-redacted strap-log line, or return it
 *  unchanged when no domain is given (today's behaviour, byte-identical). The export filters on this
 *  "[<id>] " marker. Pure and file-scope so it unit-tests without constructing the BLE client. */
internal fun taggedStrapLogLine(redacted: String, domain: com.noop.testcentre.TestDomain?): String =
    if (domain == null) redacted else "[${domain.id}] $redacted"
