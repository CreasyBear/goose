package com.noop.widget

import androidx.glance.ExperimentalGlanceApi
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import com.noop.stability.WorkManagerAccess
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers

/**
 * Every home-screen widget of the app comes in here. A widget that cannot be drawn keeps what it shows, and never ends the app.
 *
 * Glance draws a widget in a WorkManager job and waits until that job is in WorkManager's database
 * (`SessionManagerImpl.startSession`). With nothing free on the phone the database refuses it, and the error comes out here.
 * Glance 1.1.1 has a `catch` around the update, and it does not hold: `onUpdate` starts one `async` per widget in the receiver's own
 * root coroutine, and an `async` that fails also fails the coroutine it is in. The error then goes to the thread and ends the
 * process, before any page is drawn. The one thing that can take it is a handler in the context that Glance starts that coroutine with.
 */
@OptIn(ExperimentalGlanceApi::class)
abstract class GooseWidgetReceiver : GlanceAppWidgetReceiver() {
    final override val coroutineContext: CoroutineContext =
        Dispatchers.Default + CoroutineExceptionHandler { _, error -> WorkManagerAccess.widgetNotDrawn(error) }
}
