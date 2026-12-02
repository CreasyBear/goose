package com.noop.notif

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Resources
import android.media.AudioAttributes
import com.noop.R
import com.noop.alarm.SmartAlarmReceiver
import com.noop.alarm.SmartAlarmScheduler
import com.noop.prefs.NoopPrefs
import com.noop.ui.CoachBriefScheduler
import com.noop.ui.CoachReminders
import com.noop.ui.NotifPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * System-edge notification regression suite (`RC-H14` Phase A):
 * 1. `N-1`: Strap-buzz mirror (`SmartAlarmNotifier`) firing first never locks the phone wake alarm
 *    (`SmartAlarmReceiver`) out of `USAGE_ALARM`, and wake alarm includes a
 *    working `"Dismiss"` broadcast action.
 * 2. `N-2a`: `BatteryAlertNotifier` stale alert and `CoachBriefScheduler` brief do not share a
 *    tagless notification ID (`4213` vs `4216`).
 * 3. `N-2b`: `CoachReminders.post(...)` keeps a static OS channel name instead of overwriting it
 *    with dynamic reminder titles.
 * 4. `N-3`: 100%-charged battery status posts on a quiet `IMPORTANCE_LOW` channel (`noop_battery_status`),
 *    while low/critical battery alerts keep `IMPORTANCE_HIGH` (`noop_battery_alert`).
 * 5. `N-4`: All 24 notification builder call sites across 18 files use `R.drawable.ic_stat_goose`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseNotificationHygieneTest {

    private lateinit var app: Application
    private lateinit var ctx: Context
    private lateinit var nm: NotificationManager

    companion object {
        private val stringTableById: Map<Int, String> by lazy {
            val xmlFile = listOf(
                File("src/main/res/values/strings.xml"),
                File("app/src/main/res/values/strings.xml"),
                File("android/app/src/main/res/values/strings.xml"),
                File("noop-android/android/app/src/main/res/values/strings.xml"),
            ).first { it.isFile }

            val byName = HashMap<String, String>()
            val parser = Class.forName("org.kxml2.io.KXmlParser")
                .getDeclaredConstructor().newInstance() as XmlPullParser
            xmlFile.inputStream().use { input ->
                parser.setInput(input, "UTF-8")
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG && parser.name == "string") {
                        val name = parser.getAttributeValue(null, "name")
                        val text = parser.nextText()
                        if (name != null) byName[name] = text
                    }
                    ev = parser.next()
                }
            }
            val map = HashMap<Int, String>()
            for (field in R.string::class.java.fields) {
                val value = byName[field.name] ?: continue
                map[field.getInt(null)] = value
            }
            map
        }
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(true)
        NoopPrefs.of(app).edit().clear().commit()
        app.getSharedPreferences("noop_notif_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        @Suppress("DEPRECATION")
        val realXmlResources = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getString(id: Int): String = stringTableById[id] ?: super.getString(id)
            override fun getString(id: Int, vararg formatArgs: Any?): String =
                stringTableById[id]?.let { String.format(it, *formatArgs) } ?: super.getString(id, *formatArgs)
        }
        ctx = object : ContextWrapper(app) {
            override fun getResources(): Resources = realXmlResources
            override fun getApplicationContext(): Context = this
        }
    }

    @Test
    fun smartAlarmWristMirrorDoesNotMutePhoneWakeAlarmDndChannelAndDismissCancels() {
        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, true)

        val legacy = NotificationChannel("noop_smart_alarm", "Legacy alarm", NotificationManager.IMPORTANCE_HIGH)
        legacy.setSound(android.provider.Settings.System.DEFAULT_ALARM_ALERT_URI,
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        nm.createNotificationChannel(legacy)
        shadowOf(nm).setNotificationPolicyAccessGranted(false)
        SmartAlarmNotifier.onFired(ctx)
        assertEquals("goose_wrist_alarm_mirror", shadowOf(nm).getNotification(4204).channelId)
        val mirrorChannel = nm.getNotificationChannel("goose_wrist_alarm_mirror")
        assertNotNull(mirrorChannel)
        assertEquals(null, mirrorChannel.sound)
        assertFalse("Passive wrist-buzz mirror must not bypass DND", mirrorChannel!!.canBypassDnd())

        SmartAlarmReceiver().onReceive(
            ctx,
            Intent(ctx, SmartAlarmReceiver::class.java).setAction(SmartAlarmScheduler.ACTION_FIRE),
        )
        val wakeChannel = nm.getNotificationChannel("noop_smart_alarm_wake")
        assertNotNull("Wake alarm must use isolated noop_smart_alarm_wake channel", wakeChannel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, wakeChannel!!.importance)
        assertFalse(wakeChannel.canBypassDnd())
        assertEquals("Alarm sound follows your Do Not Disturb settings for alarms.", SmartAlarmReceiver.soundStatus(ctx))
        assertEquals(AudioAttributes.USAGE_ALARM, wakeChannel.audioAttributes?.usage)

        val wakeNotif = shadowOf(nm).getNotification(4307)
        assertNotNull("Expected ongoing wake alarm notification 4307", wakeNotif)
        val actionTitles = wakeNotif.actions?.map { it.title?.toString() }.orEmpty()
        assertTrue("Wake alarm must include Dismiss action, got: $actionTitles", actionTitles.contains("Dismiss"))

        SmartAlarmReceiver().onReceive(
            ctx,
            Intent(ctx, SmartAlarmReceiver::class.java).setAction(SmartAlarmReceiver.ACTION_DISMISS),
        )
        assertEquals(null, shadowOf(nm).getNotification(4307))
    }

    @Test
    fun wakeRequestsBypassWithPolicyAccess() {
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        SmartAlarmReceiver().onReceive(ctx, Intent(SmartAlarmScheduler.ACTION_FIRE))
        assertTrue(nm.getNotificationChannel(SmartAlarmReceiver.CHANNEL_ID).canBypassDnd())
        assertEquals("The phone alarm channel allows Do Not Disturb bypass.", SmartAlarmReceiver.soundStatus(ctx))

        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        assertEquals("Do Not Disturb is set to total silence.", SmartAlarmReceiver.soundStatus(ctx))
    }

    @Test
    fun existingWakeChannelKeepsUserSettingsEvenWithPolicyAccess() {
        nm.createNotificationChannel(NotificationChannel(
            SmartAlarmReceiver.CHANNEL_ID, "Wake", NotificationManager.IMPORTANCE_LOW,
        ))
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        SmartAlarmReceiver().onReceive(ctx, Intent(SmartAlarmScheduler.ACTION_FIRE))
        assertFalse(nm.getNotificationChannel(SmartAlarmReceiver.CHANNEL_ID).canBypassDnd())
        assertEquals("The phone alarm channel is silent.", SmartAlarmReceiver.soundStatus(ctx))
    }

    @Test
    fun mutedLegacyChannelStaysMutedAfterMirrorUpgrade() {
        nm.createNotificationChannel(NotificationChannel(
            "noop_smart_alarm", "Legacy alarm", NotificationManager.IMPORTANCE_NONE,
        ))
        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, true)
        SmartAlarmNotifier.onFired(ctx)
        assertEquals(NotificationManager.IMPORTANCE_NONE,
            nm.getNotificationChannel("goose_wrist_alarm_mirror").importance)
    }

    @Test
    fun batteryFullUsesQuietStatusChannelWhileLowRemainsHighImportance() {
        NoopPrefs.setBatteryAlerts(ctx, true)

        BatteryAlertNotifier.onBatteryUpdate(ctx, currPct = 100, charging = true)
        val fullNotif = shadowOf(nm).getNotification(4207)
        assertNotNull("Expected 100%-charged notification 4207", fullNotif)
        assertEquals("noop_battery_status", fullNotif.channelId)
        val statusChannel = nm.getNotificationChannel("noop_battery_status")
        assertNotNull(statusChannel)
        assertEquals(
            "100%-charged status must post on IMPORTANCE_LOW to prevent heads-up spam",
            NotificationManager.IMPORTANCE_LOW,
            statusChannel!!.importance,
        )

        BatteryAlertNotifier.onBatteryUpdate(ctx, currPct = 12, charging = false)
        val lowNotif = shadowOf(nm).getNotification(4206)
        assertNotNull("Expected low-battery notification 4206", lowNotif)
        assertEquals("noop_battery_alert", lowNotif.channelId)
        val urgentChannel = nm.getNotificationChannel("noop_battery_alert")
        assertNotNull(urgentChannel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, urgentChannel!!.importance)
    }

    @Test
    fun coachBriefDoesNotClobberBatteryStaleNotificationId() {
        val batteryField = BatteryAlertNotifier::class.java.getDeclaredField("NOTIF_ID_STALE").apply { isAccessible = true }
        val briefField = CoachBriefScheduler::class.java.getDeclaredField("NOTIF_ID").apply { isAccessible = true }
        val staleId = batteryField.getInt(BatteryAlertNotifier)
        val briefId = briefField.getInt(CoachBriefScheduler)
        assertNotEquals("CoachBriefScheduler.NOTIF_ID must not collide with BatteryAlertNotifier.NOTIF_ID_STALE", staleId, briefId)
    }

    @Test
    fun coachRemindersPreservesStaticChannelNameAcrossDynamicPosts() {
        CoachReminders.post(ctx, 7101, "Evening check-in", "How did your legs feel?")
        CoachReminders.post(ctx, 7205, "Zone 2 Aerobic Run", "45 minutes steady")

        val channel = nm.getNotificationChannel("noop_coach_reminders")
        assertNotNull(channel)
        assertNotEquals(
            "Channel name in OS Settings must not be overwritten with individual reminder titles",
            "Zone 2 Aerobic Run",
            channel!!.name.toString(),
        )
        assertEquals("Coach reminders", channel.name.toString())
    }

    @Test
    fun allTwentyFourNotificationBuildersUseMonochromeGooseIcon() {
        val javaDir = listOf(
            File("src/main/java"),
            File("app/src/main/java"),
            File("android/app/src/main/java"),
            File("noop-android/android/app/src/main/java"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Unable to locate app/src/main/java", javaDir)

        val legacyHeartBuilders = mutableListOf<String>()
        var gooseBuilderCount = 0
        javaDir!!.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val text = file.readText(Charsets.UTF_8)
                text.lines().forEachIndexed { idx, line ->
                    if (line.contains("setSmallIcon(R.drawable.ic_stat_heart)")) {
                        legacyHeartBuilders += "${file.name}:${idx + 1}"
                    }
                    if (line.contains("setSmallIcon(R.drawable.ic_stat_goose)")) {
                        gooseBuilderCount++
                    }
                }
            }

        assertTrue(
            "All notification builders must migrate off ic_stat_heart, remaining: $legacyHeartBuilders",
            legacyHeartBuilders.isEmpty(),
        )
        assertEquals("Expected all 24 notification builder call sites across 18 files to use ic_stat_goose", 24, gooseBuilderCount)
    }
}
