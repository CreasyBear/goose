package com.noop.ui

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.noop.ui.biohack.GoosePkTab

internal enum class GooseShortcut { Food, Dose, Ecg, Today }

internal fun parseGooseShortcut(uri: String?): GooseShortcut? = when (uri) {
    "goose://shortcut/food" -> GooseShortcut.Food
    "goose://shortcut/dose" -> GooseShortcut.Dose
    "goose://shortcut/ecg" -> GooseShortcut.Ecg
    "goose://shortcut/today" -> GooseShortcut.Today
    else -> null
}

private const val OPEN_PREFIX = "goose://open/"
private val DOSE_DUE_PREFIXES = listOf("goose://shortcut/dose-due/", "goose://open/dose-due/")

/** `goose://open/doses` and `goose://open/food`: the docked root tabs' default pages (see [dockedTab]). */
private val DOCKED_TAB_LINKS = mapOf("doses" to GooseRoute.BodyLoadPk(), "food" to GooseRoute.FoodEnergy())

/**
 * A widget or notification link as the encoded route the nav stack decodes with [decodeRoute], or null when it is not
 * one: `goose://open/<Uri.encode(route)>`, and the doses widget's `goose://shortcut/dose-due/<Uri.encode(compoundId)>`
 * (also accepted as `goose://open/dose-due/…`), which opens Substances on that compound, and the
 * `goose://open/doses` / `goose://open/food` aliases. Whether the route exists is [decodeRoute]'s call on the nav
 * side, so a forged or unknown route is dropped there.
 */
internal fun parseGooseRouteLink(uri: String?): String? {
    if (uri == null) return null
    DOSE_DUE_PREFIXES.firstOrNull { uri.startsWith(it) }?.let { prefix ->
        val compoundId = Uri.decode(uri.removePrefix(prefix)).takeIf { it.isNotBlank() } ?: return null
        return encodeRoute(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, initialCompoundId = compoundId))
    }
    if (!uri.startsWith(OPEN_PREFIX)) return null
    val raw = Uri.decode(uri.removePrefix(OPEN_PREFIX)).takeIf { it.isNotBlank() } ?: return null
    return DOCKED_TAB_LINKS[raw]?.let(::encodeRoute) ?: raw
}

/**
 * The dock tab a link opens instead of pushing a page (`B-01`): the default Doses (24 h, no day, no compound) and
 * Food (Log) pages are root tabs now. A dated or compound link still pushes its page over Today.
 */
internal fun GooseRoute.dockedTab(): GooseTab? = when (this) {
    GooseRoute.BodyLoadPk() -> GooseTab.Doses
    GooseRoute.FoodEnergy() -> GooseTab.Food
    else -> null
}

/**
 * The routes an outside link may open: the ones widgets, notifications and the spec emit. Anything else (an editor,
 * Diagnostics, a dated page whose day a forged link could put out of range) is refused, so the link opens Today only.
 */
internal fun GooseRoute.isLinkable(): Boolean = when (this) {
    GooseRoute.Goals, GooseRoute.SleepPlanner, GooseRoute.BiohackLab, GooseRoute.WristAlerts, GooseRoute.Stress,
    GooseRoute.LiveHrStress, GooseRoute.Coach, GooseRoute.Healthspan, is GooseRoute.FoodEnergy -> true
    // No link the app emits carries a day; a forged one could put it out of range.
    is GooseRoute.BodyLoadPk -> initialEpochDay == null
    is GooseRoute.Drilldown -> (target as? GooseDrilldownRoute.RecoveryDetail)?.let { it.anchorEpochDay == null } == true
    else -> false
}

internal class GooseDeepLinkBus(private val savedState: SavedStateHandle) : ViewModel() {
    private companion object {
        const val PENDING = "pendingGooseShortcut"
        const val PENDING_ROUTE = "pendingGooseRoute"
    }

    val pending = savedState.getStateFlow<GooseShortcut?>(PENDING, null)

    /** An encoded route from a `goose://open/…` link, waiting for the nav stack (see [parseGooseRouteLink]). */
    val pendingRoute = savedState.getStateFlow<String?>(PENDING_ROUTE, null)

    fun accept(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val data = intent.dataString
        parseGooseRouteLink(data)?.let { savedState[PENDING_ROUTE] = it; return }
        val shortcut = parseGooseShortcut(data) ?: return
        savedState[PENDING] = shortcut
    }

    fun consume(shortcut: GooseShortcut): Boolean {
        if (pending.value != shortcut) return false
        savedState[PENDING] = null
        return true
    }

    fun consumeRoute(raw: String): Boolean {
        if (pendingRoute.value != raw) return false
        savedState[PENDING_ROUTE] = null
        return true
    }
}
