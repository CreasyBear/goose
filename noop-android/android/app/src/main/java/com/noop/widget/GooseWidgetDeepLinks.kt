package com.noop.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.glance.action.Action
import androidx.glance.appwidget.action.actionStartActivity
import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseRoute
import com.noop.ui.MainActivity
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.encodeRoute

/**
 * Where a widget or dose notification tap lands. The contract shared with the R5 spine is
 * `goose://open/<Uri.encode(encodeRoute(route))>`, decoded there by [com.noop.ui.decodeRoute], plus the
 * `goose://shortcut/…` strings [com.noop.ui.GooseDeepLinkBus] parses. Built from the route codec itself so a
 * renamed route cannot silently strand a widget on the root screen.
 */
internal object GooseWidgetDeepLinks {
    const val OPEN_PREFIX = "goose://open/"
    const val TODAY = "goose://shortcut/today"
    private const val DOSE_DUE_PREFIX = "goose://shortcut/dose-due/"

    val recovery: String get() = open(GooseRoute.Drilldown(GooseDrilldownRoute.RecoveryDetail()))
    val liveHr: String get() = open(GooseRoute.LiveHrStress)
    val stress: String get() = open(GooseRoute.Stress)
    val coach: String get() = open(GooseRoute.Coach)
    val goals: String get() = open(GooseRoute.Goals)
    val substances: String get() = open(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H))

    fun open(route: GooseRoute): String = openEncoded(checkNotNull(encodeRoute(route)) { "route has no codec entry: $route" })

    fun openEncoded(encodedRoute: String): String = OPEN_PREFIX + Uri.encode(encodedRoute)

    fun doseDue(compoundId: String): String = DOSE_DUE_PREFIX + Uri.encode(compoundId)

    /** Explicit, so it reaches [MainActivity] without a manifest intent-filter, as the launcher shortcuts do. */
    fun intent(context: Context, uri: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(uri), context, MainActivity::class.java)

    fun action(context: Context, uri: String): Action = actionStartActivity(intent(context, uri))
}
