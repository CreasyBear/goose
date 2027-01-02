package com.noop.ui.recovery

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreRestMode
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.GooseSessionClocks
import com.noop.domain.ReadContext
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.StateSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import org.json.JSONObject

internal data class RestWindow(val activatedAtEpochMs: Long, val expiresAtEpochMs: Long? = null) {
    fun active(now: Long) = now >= activatedAtEpochMs && (expiresAtEpochMs == null || now < expiresAtEpochMs)
}

internal class GooseRestMode(
    private val prefs: SharedPreferences,
    private val available: () -> Boolean = { TrendsAndPhysiologyStore.isCoreAvailable },
    private val call: (String, JSONObject) -> String? = CoreRestMode::dispatch,
) {
    companion object { const val KEY = "noop.restMode.window.v1" }

    private fun token(owner: String) = MessageDigest.getInstance("SHA-256").digest(owner.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private data class Record(val json: JSONObject, val window: RestWindow)

    private fun record(raw: String?, ownerToken: String): Record? {
        val obj = raw?.let(com.noop.core.StrictJsonObject::parse) ?: return null
        if (obj.opt("version") != 1L || (obj.has("deviceToken") && obj.opt("deviceToken") != ownerToken)) return null
        val start = (obj.opt("activatedAtEpochMs") as? Long)?.takeIf { it in 1..253402300799999L } ?: return null
        val end = if (obj.has("expiresAtEpochMs"))
            (obj.opt("expiresAtEpochMs") as? Long)?.takeIf { it > start && it <= 253402300799999L } ?: return null else null
        return Record(obj, RestWindow(start, end))
    }

    private fun local(ownerToken: String) = record(prefs.all[KEY] as? String, ownerToken)

    fun read(): RestWindow? = local(token(TrendsAndPhysiologyStore.activeDeviceId()))?.window

    // Called on IO. The native window and its civil dates are authoritative after migration.
    fun sync(
        window: RestWindow?,
        adoptLegacy: Boolean = false,
        expectedOwner: String? = null,
        reading: ReadContext = GooseSessionClocks.current().capture(),
    ): Boolean = TrendsAndPhysiologyStore.withReaderScope { snapshot ->
        val owner = snapshot.scope.activeDeviceId
        if (owner.isBlank() || (expectedOwner != null && expectedOwner != owner) || !available()) return@withReaderScope false
        val ownerToken = token(owner)
        val local = local(ownerToken)
        val zone = reading.zone
        fun civil(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
        fun latest(): JSONObject? {
            val raw = call("restMode.latest", JSONObject().put("deviceToken", ownerToken)) ?: return null
            return com.noop.core.StrictJsonObject.parse(raw)?.takeIf { it.length() == 0 || it.opt("deviceToken") == ownerToken }
        }
        fun cache(native: JSONObject): Boolean {
            val synced = native.takeIf { it.length() > 0 }?.let { obj ->
                // Date-only native history predates the Android timestamp bridge.
                if (!obj.has("activatedAtEpochMs")) {
                    fun day(key: String) = LocalDate.parse(obj.getString(key))
                    obj.put("activatedAtEpochMs", day("startDay").atStartOfDay(zone).toInstant().toEpochMilli())
                    if (obj.has("endDay")) obj.put("expiresAtEpochMs", day("endDay").plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
                }
                record(obj.toString(), ownerToken) ?: return false
            }
            val edit = prefs.edit()
            // An ended window is kept as well: its days stay covered, and a page on one of them says so.
            if (synced != null && synced.window.activatedAtEpochMs <= reading.epochMs) edit.putString(KEY, synced.json.toString())
            else edit.remove(KEY)
            edit.apply()
            return true
        }
        val legacy = local?.takeUnless { it.json.has("deviceToken") }
        if (adoptLegacy) {
            val native = latest() ?: return@withReaderScope false
            if (native.length() > 0 || legacy == null) return@withReaderScope cache(native)
        }
        val target = if (adoptLegacy) legacy?.window else window
        val wire = if (target != null) {
            val startDay = civil(target.activatedAtEpochMs)
            JSONObject().put("version", 1).put("deviceToken", ownerToken).put("startDay", startDay)
                .put("activatedAtEpochMs", target.activatedAtEpochMs).apply {
                    target.expiresAtEpochMs?.let { put("endDay", maxOf(startDay, civil(it - 1))).put("expiresAtEpochMs", it) }
                }
        } else {
            JSONObject().put("deviceToken", ownerToken)
        }
        val response = call(if (target == null) "restMode.close" else "restMode.sync", wire) ?: return@withReaderScope false
        if (com.noop.core.StrictJsonObject.parse(response)?.opt("ok") != true) return@withReaderScope false
        TrendsAndPhysiologyStore.noteDataChanged()
        if (target != null) return@withReaderScope latest()?.let(::cache) ?: false
        // Native close observes its own commit instant, which can be later than the tap on a live clock.
        val closed = latest()?.takeIf {
            val end = record(it.toString(), ownerToken)?.window?.expiresAtEpochMs
            end != null && end <= GooseSessionClocks.current().nowMs()
        }
        cache(closed ?: JSONObject())
    }

    fun set(window: RestWindow?) {
        val edit = prefs.edit()
        if (window == null) edit.remove(KEY) else edit.putString(KEY, JSONObject().put("version", 1)
            .put("activatedAtEpochMs", window.activatedAtEpochMs).put("expiresAtEpochMs", window.expiresAtEpochMs).toString())
        edit.apply()
    }
}

/** Rest mode as the pages that show and change it hold it. */
@Stable
internal class RestModeHold(private val context: Context, private val store: GooseRestMode, private val scope: CoroutineScope) {
    var owner by mutableStateOf("")
        internal set
    var window by mutableStateOf<RestWindow?>(null)
        internal set

    /** On at this moment. */
    var isActive by mutableStateOf(false)
        internal set

    /** The core's window could not be read, and this phone has none of its own. So nobody can say "off". */
    var isUnread by mutableStateOf(false)
        internal set

    /** What is being saved, or null. */
    var saving by mutableStateOf<Boolean?>(null)
        private set

    /** What the user asked for and was not saved, or null. */
    var notSaved by mutableStateOf<Boolean?>(null)
        private set

    /** It is there, and nothing is being saved. */
    val canChange: Boolean get() = saving == null && owner.isNotBlank()

    fun turn(on: Boolean) {
        if (!canChange) return
        val of = owner
        val clock = GooseSessionClocks.current()
        val tap = clock.capture()
        saving = on
        notSaved = null
        scope.launch(GooseSessionClocks.element(clock)) {
            try {
                val saved = withContext(Dispatchers.IO) {
                    runCatchingCancellable {
                        TrendsAndPhysiologyStore.openCoreRead(context)
                        store.sync(if (on) RestWindow(tap.epochMs) else null, expectedOwner = of, reading = tap)
                    }.getOrDefault(false)
                }
                if (saved) isUnread = false else notSaved = on
                read()
            } finally {
                saving = null
            }
        }
    }

    internal fun read() {
        window = store.read()
        isActive = window?.active(GooseSessionClocks.current().nowMs()) == true
    }

    /** Brings the window of the core over once. */
    internal suspend fun load() {
        val of = owner
        val reading = GooseSessionClocks.current().capture()
        val isRead = withContext(Dispatchers.IO + reading.element()) {
            TrendsAndPhysiologyStore.openCoreRead(context)
            store.sync(null, adoptLegacy = true, expectedOwner = of)
        }
        read()
        isUnread = !isRead && window == null
    }
}

@Composable
internal fun rememberRestMode(): RestModeHold {
    val context = LocalContext.current
    val prefs = NoopPrefs.of(context)
    val scope = rememberCoroutineScope()
    val hold = remember(prefs) { RestModeHold(context.applicationContext, GooseRestMode(prefs), scope).apply { read() } }
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val owner = remember(revision) { TrendsAndPhysiologyStore.activeDeviceId() }
    LaunchedEffect(hold, owner) {
        hold.owner = owner
        hold.load()
    }
    DisposableEffect(hold, owner) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == null || key == GooseRestMode.KEY) hold.read() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        hold.read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(hold, hold.window) {
        val end = hold.window?.expiresAtEpochMs ?: return@LaunchedEffect
        if (!hold.isActive) return@LaunchedEffect
        delay((end - GooseSessionClocks.current().nowMs()).coerceAtLeast(0))
        // Elapsed time does not advance a fixed session.
        hold.read()
    }
    return hold
}

@Composable
internal fun GooseRestModeControl(toggle: Boolean) {
    val rest = rememberRestMode()
    if (toggle) {
        GooseRestModeToggleContent(
            active = rest.isActive,
            enabled = rest.canChange,
            failed = rest.notSaved != null,
            onCheckedChange = rest::turn,
        )
    } else if (rest.isActive) {
        GooseState(
            StateSpec(
                kind = StateSpec.Kind.StatusBanner,
                message = "Rest mode active · Illness reminders paused",
                status = StateSpec.Status.Warning,
            ),
        ) {}
    }
}

@Composable
internal fun GooseRestModeToggleContent(
    active: Boolean,
    enabled: Boolean,
    failed: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        GooseRow(
            model = RowSpec(
                mode = RowSpec.Mode.Standard,
                title = "Rest mode",
                subtitle = "Pauses daily strain targets while resting or recovering",
                accessory = RowSpec.Accessory.Switch(active, Action("rest_mode_toggle", "Rest mode", enabled = enabled, selected = active)),
            ),
            leading = {},
            trailing = {},
        ) {
            if (enabled) onCheckedChange(!active)
        }
        if (failed) {
            GooseState(
                StateSpec(kind = StateSpec.Kind.ErrorRetry, message = "Couldn’t update Rest mode"),
            ) {}
        }
    }
}
