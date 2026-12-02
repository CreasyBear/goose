package com.noop.ble

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLooper
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Deterministic PAUSED-looper test harness for BLE actor execution.
 *
 * Holds the injected [looper] (either [Looper.getMainLooper] or a distinct [HandlerThread] looper),
 * its [handler], Robolectric's [shadow], and a monotonic clock backed by [SystemClock.elapsedRealtime].
 * Call [close] (or use [use]) to cleanly stop any owned background [HandlerThread]; borrowed loopers
 * such as Android Main are never quit.
 */
internal class BleTestLoop private constructor(
    val looper: Looper,
    private val ownedThread: HandlerThread?,
) : AutoCloseable {
    val handler: Handler = Handler(looper)
    val shadow: ShadowLooper = Shadows.shadowOf(looper)
    val clock: () -> Long = SystemClock::elapsedRealtime

    fun elapsedMillis(): Long = clock()

    fun idle() {
        shadow.idle()
    }

    fun idleFor(duration: Duration) {
        shadow.idleFor(duration)
    }

    fun idleFor(value: Long, unit: TimeUnit) {
        shadow.idleFor(value, unit)
    }

    fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    fun idleMainFor(duration: Duration) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(duration)
    }

    fun drainActorThenMain() {
        idle()
        if (looper !== Looper.getMainLooper()) {
            idleMain()
        }
    }

    override fun close() {
        val thread = ownedThread ?: return
        thread.quitSafely()
        thread.join(2_000L)
    }

    companion object {
        fun main(): BleTestLoop = BleTestLoop(Looper.getMainLooper(), ownedThread = null)

        fun distinct(name: String = "test-ble-actor"): BleTestLoop {
            val thread = HandlerThread(name).apply { start() }
            val looper = thread.looper
            Shadows.shadowOf(looper).pause()
            return BleTestLoop(looper, ownedThread = thread)
        }
    }
}

/**
 * Reflection helper for legacy `:app` tests that inspect or drive internal fields/helpers
 * previously declared on [WhoopBleClient] and now owned by [WhoopClientAssembly] and its
 * 16 app-owned domain state holders (`RC-H4 Wave 2`).
 */
internal object BleTestAccess {
    private val domainProps = listOf(
        "strapLog", "projection", "target", "diagnostics", "probes", "sharing",
        "capture", "deviceCommands", "commands", "historyAck", "livePersistence",
        "liveEffects", "history", "captureArchive", "link", "decoder",
    )

    private val extClassNames = listOf(
        "com.noop.ble.WhoopTargetSelectionKt",
        "com.noop.ble.WhoopLiveProjectionKt",
        "com.noop.ble.WhoopLinkDiagnosticsKt",
        "com.noop.ble.WhoopCommandSenderKt",
        "com.noop.ble.WhoopHistoryAckSenderKt",
        "com.noop.ble.WhoopConfigProbesKt",
        "com.noop.ble.WhoopSharingControllerKt",
        "com.noop.ble.WhoopCaptureCoordinatorKt",
        "com.noop.ble.WhoopDeviceCommandsKt",
        "com.noop.ble.WhoopFrameDecoderKt",
        "com.noop.ble.WhoopLivePersistenceKt",
        "com.noop.ble.WhoopLiveEffectsKt",
        "com.noop.ble.WhoopHistoryStoreKt",
        "com.noop.ble.WhoopCaptureArchiveKt",
        "com.noop.ble.WhoopStrapLogKt",
        "com.noop.ble.WhoopLinkConnectionKt",
    )

    private fun ownersOf(client: WhoopBleClient): List<Any> {
        val asm = client.assembly
        val out = ArrayList<Any>(2 + domainProps.size)
        out.add(client)
        out.add(asm)
        for (prop in domainProps) {
            val f = asm.javaClass.getDeclaredField(prop).apply { isAccessible = true }
            f.get(asm)?.let { out.add(it) }
        }
        return out
    }

    class FieldHandle(private val target: Any, private val field: java.lang.reflect.Field) {
        fun get(@Suppress("UNUSED_PARAMETER") ignored: Any? = null): Any? {
            val raw = field.get(target)
            return if (field.name.endsWith("\$delegate") && raw is Lazy<*>) raw.value else raw
        }
        fun set(@Suppress("UNUSED_PARAMETER") ignored: Any?, value: Any?) = field.set(target, value)
        fun getBoolean(@Suppress("UNUSED_PARAMETER") ignored: Any? = null): Boolean = field.getBoolean(target)
        fun setBoolean(@Suppress("UNUSED_PARAMETER") ignored: Any?, value: Boolean) = field.setBoolean(target, value)
        fun getInt(@Suppress("UNUSED_PARAMETER") ignored: Any? = null): Int = field.getInt(target)
        fun setInt(@Suppress("UNUSED_PARAMETER") ignored: Any?, value: Int) = field.setInt(target, value)
        fun getLong(@Suppress("UNUSED_PARAMETER") ignored: Any? = null): Long = field.getLong(target)
        fun setLong(@Suppress("UNUSED_PARAMETER") ignored: Any?, value: Long) = field.setLong(target, value)
    }

    fun ownerAndField(target: Any, name: String): Pair<Any, java.lang.reflect.Field> {
        if (target !is WhoopBleClient) {
            var c: Class<*>? = target.javaClass
            while (c != null) {
                val f = c.declaredFields.firstOrNull { it.name == name || it.name == "$name\$delegate" }
                if (f != null) {
                    f.isAccessible = true
                    return target to f
                }
                c = c.superclass
            }
            throw NoSuchFieldException("No field '$name' on ${target.javaClass.name}")
        }
        for (owner in ownersOf(target)) {
            val f = owner.javaClass.declaredFields.firstOrNull {
                it.name == name || it.name == "$name\$delegate"
            }
            if (f != null) {
                f.isAccessible = true
                return owner to f
            }
        }
        throw NoSuchFieldException("No field '$name' on WhoopBleClient / WhoopClientAssembly / 16 domain states")
    }

    fun fieldHandle(target: Any, name: String): FieldHandle {
        val (owner, f) = ownerAndField(target, name)
        return FieldHandle(owner, f)
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> getField(target: Any, name: String): T {
        val (owner, f) = ownerAndField(target, name)
        val raw = f.get(owner)
        if (f.name.endsWith("\$delegate") && raw is Lazy<*>) {
            return raw.value as T
        }
        return raw as T
    }

    fun setField(target: Any, name: String, value: Any?) {
        val (owner, f) = ownerAndField(target, name)
        f.set(owner, value)
    }

    fun invokeMethod(
        client: WhoopBleClient,
        name: String,
        paramTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? {
        fun match(m: java.lang.reflect.Method, expected: Array<Class<*>>): Boolean {
            if (m.name != name && !m.name.startsWith("$name\$")) return false
            return m.parameterTypes.contentEquals(expected)
        }
        // 1. Direct method on WhoopBleClient
        client.javaClass.declaredMethods.firstOrNull { match(it, paramTypes) }?.let { m ->
            m.isAccessible = true
            return m.invoke(client, *args)
        }
        // 2. Direct method on WhoopClientAssembly
        val asm = client.assembly
        asm.javaClass.declaredMethods.firstOrNull { match(it, paramTypes) }?.let { m ->
            m.isAccessible = true
            return m.invoke(asm, *args)
        }
        // 3. Static extension function WhoopClientAssembly.<name>(...) across the 16 Whoop*Kt files
        val extParamTypes = Array<Class<*>>(paramTypes.size + 1) { idx ->
            if (idx == 0) WhoopClientAssembly::class.java else paramTypes[idx - 1]
        }
        for (clsName in extClassNames) {
            val cls = runCatching { Class.forName(clsName) }.getOrNull() ?: continue
            val m = cls.declaredMethods.firstOrNull { match(it, extParamTypes) } ?: continue
            m.isAccessible = true
            val extArgs = Array<Any?>(args.size + 1) { idx ->
                if (idx == 0) asm else args[idx - 1]
            }
            return m.invoke(null, *extArgs)
        }
        throw NoSuchMethodException(
            "No method '$name(${paramTypes.joinToString { it.simpleName }})' on WhoopBleClient or WhoopClientAssembly extensions",
        )
    }
}
