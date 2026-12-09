package com.noop.ui.recovery

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import java.time.LocalDate
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.designsystem.*

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreRestMode
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

internal data class RestWindow(val activatedAtEpochMs: Long, val expiresAtEpochMs: Long? = null) {
    fun active(now: Long) = now >= activatedAtEpochMs && (expiresAtEpochMs == null || now < expiresAtEpochMs)
}

internal class GooseRestMode(
    private val prefs: SharedPreferences,
    private val available: () -> Boolean = { CoreReaderState.coreAvailable },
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

    fun read(): RestWindow? = local(token(CoreReaderState.readerScope.activeDeviceId))?.window

    // Called on IO. The native window and its civil dates are authoritative after migration.
    fun sync(window: RestWindow?, adoptLegacy: Boolean = false, expectedOwner: String? = null): Boolean = CoreReaderState.withReaderScope { snapshot ->
        val owner = snapshot.scope.activeDeviceId
        if (owner.isBlank() || (expectedOwner != null && expectedOwner != owner) || !available()) return@withReaderScope false
        val ownerToken = token(owner)
        val local = local(ownerToken)
        val zone = ZoneId.systemDefault()
        fun civil(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
        fun latest(): JSONObject? {
            val raw = call("restMode.latest", JSONObject().put("deviceToken", ownerToken)) ?: return null
            return com.noop.core.StrictJsonObject.parse(raw)?.takeIf { it.length() == 0 || it.opt("deviceToken") == ownerToken }
        }
        fun cache(native: JSONObject): Boolean {
            val synced = native.takeIf { it.length() > 0 }?.let { obj ->
                // Date-only native history predates the Android timestamp bridge.
                if (!obj.has("activatedAtEpochMs")) {
                    fun midnight(key: String) = java.time.LocalDate.parse(obj.getString(key)).atStartOfDay(zone)
                    obj.put("activatedAtEpochMs", midnight("startDay").toInstant().toEpochMilli())
                    if (obj.has("endDay")) obj.put("expiresAtEpochMs", midnight("endDay").plusDays(1).toInstant().toEpochMilli())
                }
                record(obj.toString(), ownerToken) ?: return false
            }
            val edit = prefs.edit()
            if (synced != null && synced.window.active(System.currentTimeMillis())) edit.putString(KEY, synced.json.toString())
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
        CoreReaderState.noteDataChanged()
        if (target == null) cache(JSONObject()) else latest()?.let(::cache) ?: false
    }

    fun set(window: RestWindow?) {
        val edit = prefs.edit()
        if (window == null) edit.remove(KEY) else edit.putString(KEY, JSONObject().put("version", 1)
            .put("activatedAtEpochMs", window.activatedAtEpochMs).put("expiresAtEpochMs", window.expiresAtEpochMs).toString())
        edit.apply()
    }
}

@Composable
internal fun GooseRestModeControl(toggle: Boolean) {
    val context = LocalContext.current
    val prefs = NoopPrefs.of(context)
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val store = remember(prefs) { GooseRestMode(prefs) }
    val revision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val owner = remember(revision) { CoreReaderState.readerScope.activeDeviceId }
    var window by remember(store, owner) { mutableStateOf(store.read()) }
    LaunchedEffect(store, owner) {
        withContext(Dispatchers.IO) {
            CoreRead.open(context)
            store.sync(null, adoptLegacy = true, expectedOwner = owner)
        }
        window = store.read()
    }
    DisposableEffect(store, owner) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == GooseRestMode.KEY) window = store.read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        window = store.read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val active by produceState(window?.active(System.currentTimeMillis()) == true, window) {
        val w = window
        value = w?.active(System.currentTimeMillis()) == true
        if (value && w?.expiresAtEpochMs != null) {
            delay((w.expiresAtEpochMs - System.currentTimeMillis()).coerceAtLeast(0))
            value = false
        }
    }
    if (toggle) {
        GooseRestModeToggleContent(
            active = active,
            enabled = !saving && owner.isNotBlank(),
            failed = failed,
            onCheckedChange = { enabled ->
                saving = true
                scope.launch {
                    try {
                        failed = !withContext(Dispatchers.IO) {
                            CoreRead.open(context)
                            store.sync(if (enabled) RestWindow(System.currentTimeMillis()) else null, expectedOwner = owner)
                        }
                    } finally { saving = false }
                }
            },
        )
    } else if (active) GooseStatusStrip(title = "Rest mode active", detail = "Illness reminders paused", dotColor = GooseTheme.tokens.signalRecoveryLow)
}

@Composable
internal fun GooseRestModeToggleContent(
    active: Boolean,
    enabled: Boolean,
    failed: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    GooseSwitchRow(
        title = "Rest mode",
        subtitle = "Pauses daily strain targets while resting or recovering",
        checked = active,
        enabled = enabled,
        onCheckedChange = onCheckedChange,
    )
    if (failed) GooseStatusStrip("Couldn’t update Rest mode")
}
