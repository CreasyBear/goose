package com.noop.ui.biohack

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noop.domain.GooseSessionClocks
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.twin.millisUntilNextMinute
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * The instrument clock the substances model text is written in. Every Doses and Dose Detail screen binds the
 * 24-hour `HH:mm` instrument formatter with [BindModelClock] so model-built lines ("Overdue 08:00") match Today and
 * the chart callouts. With no screen bound (a pure JVM caller) the text also defaults to 24-hour `HH:mm` (Locale.US).
 */
object ModelClock {
    @Volatile
    var formats: GooseDateFormats = GooseDateFormats(locale = Locale.US)
        internal set
}

/** Binds the 24-hour instrument date and time formatter for model-built text; returns it for the screen's own use. */
@Composable
fun BindModelClock(): GooseDateFormats = rememberGooseDateFormats().also { ModelClock.formats = it }

/**
 * The phone's time zone, kept current while the caller is on screen. Reading it once and keeping it would file and
 * print doses in the zone the phone has left.
 */
@Composable
internal fun rememberDeviceZone(): ZoneId {
    val context = LocalContext.current.applicationContext
    var zone by remember { mutableStateOf(GooseSessionClocks.current().zone) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(received: Context?, intent: Intent?) {
                zone = GooseSessionClocks.current().zone
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        zone = GooseSessionClocks.current().zone
        onDispose { context.unregisterReceiver(receiver) }
    }
    return zone
}

/**
 * The 04:00 day it is now, as an epoch day, kept current while the caller is on screen: read again each minute, on
 * resume, and when the phone changes zone. [onRead] gets the day held and the day read, before the new one is returned.
 */
@Composable
internal fun rememberLogicalToday(onRead: (held: Long, now: Long) -> Unit): Long {
    val zone = rememberDeviceZone()
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnRead by rememberUpdatedState(onRead)
    var today by remember { mutableLongStateOf(GooseSessionClocks.current().capture(zone).logicalDay.toEpochDay()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val now = GooseSessionClocks.current().capture(zone).logicalDay.toEpochDay()
        latestOnRead(today, now)
        today = now
    }
    LaunchedEffect(zone, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val reading = GooseSessionClocks.current().capture(zone)
                val now = reading.logicalDay.toEpochDay()
                if (now != today) {
                    latestOnRead(today, now)
                    today = now
                }
                delay(millisUntilNextMinute(reading.epochMs))
            }
        }
    }
    return today
}
