package com.noop.widget

import android.content.Context
import com.noop.LiveAccess
import com.noop.ProcessWriterAdmission
import com.noop.biohack.JournalStart
import com.noop.core.CoreStoreAvailability
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Plain Robolectric applications have no startup host. Supply synthetic inputs to the real launch decision. */
@Implements(className = "com.noop.LiveAccessKt", isInAndroidSdk = false)
class WidgetLaunchShadow {
    companion object {
        private val writer = ProcessWriterAdmission()
        internal val ready = LiveAccess(
            consent = true, safeMode = false, startupReady = true, adoptionReady = true,
            store = CoreStoreAvailability.State.Open, journal = JournalStart.Known, held = false,
        )
        @Volatile internal var snapshot = ready

        @JvmStatic @Implementation
        fun allowsExternalLiveAccess(context: Context): Boolean = snapshot.allows(writer)
    }
}
