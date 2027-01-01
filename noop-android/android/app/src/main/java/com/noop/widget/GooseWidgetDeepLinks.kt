package com.noop.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.glance.action.Action
import androidx.glance.appwidget.action.actionStartActivity
import com.noop.ui.MainActivity
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.encodeRoute

/**
 * Where a widget or dose notification tap lands. The contract shared with the R5 spine is
 * `goose://open/<Uri.encode(encodeRoute(route))>`, decoded there by [com.noop.ui.decodeRoute], plus the
 * `goose://shortcut/…` strings [com.noop.ui.GooseDeepLinkBus] parses. Built from the route codec itself so a
 * renamed route cannot silently strand a widget on the root screen.
 */
internal object GooseWidgetDeepLinks {
    const val OPEN_PREFIX = "goose://open/"
    const val LOG_DOSE = "goose://shortcut/dose"
    const val TODAY = "goose://shortcut/today"
    private const val DOSE_DUE_PREFIX = "goose://shortcut/dose-due/"

    val recovery: String get() = open(GooseRoute.RecoveryDetail())
    val liveHr: String get() = open(GooseRoute.LiveHrStress)
    val stress: String get() = open(GooseRoute.Stress)
    val substances: String get() = open(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H))

    fun open(route: GooseRoute): String = openEncoded(checkNotNull(encodeRoute(route)) { "route has no codec entry: $route" })

    fun openEncoded(encodedRoute: String): String = OPEN_PREFIX + Uri.encode(encodedRoute)

    fun doseDue(compoundId: String): String = DOSE_DUE_PREFIX + Uri.encode(compoundId)

    /**
     * NEW_TASK alone can just foreground the previous tab. Deliver the tap to
     * [MainActivity.onNewIntent] when it is on top, leaving any activity above it intact.
     */
    fun intent(context: Context, uri: String, generation: Long = widgetGeneration(context)): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(uri), context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("generation", generation)
            .addCategory("com.noop.widget.source.$generation")
            // PendingIntent identity ignores activity flags. A refresh must replace the old
            // NEW_TASK-only launch even when its destination and generation are unchanged.
            .addCategory("com.noop.widget.delivery.singleTop")

    fun action(context: Context, uri: String, generation: Long): Action = actionStartActivity(intent(context, uri, generation))
}
