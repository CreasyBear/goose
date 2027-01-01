package com.noop.ui

import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseDockDestination
import com.noop.ui.presenter.JournalSegment

import android.content.Intent
import com.noop.readmodel.WidgetLink
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute

internal enum class GooseShortcut { Food, Dose, Ecg, Today }

internal fun parseGooseShortcut(uri: String?): GooseShortcut? = when (uri) {
    "goose://shortcut/food" -> GooseShortcut.Food
    "goose://shortcut/dose" -> GooseShortcut.Dose
    "goose://shortcut/ecg" -> GooseShortcut.Ecg
    "goose://today", "goose://shortcut/today" -> GooseShortcut.Today
    else -> null
}

private const val OPEN_PREFIX = "goose://open/"
private val DOSE_DUE_PREFIXES = listOf("goose://shortcut/dose-due/", "goose://open/dose-due/")

/** `goose://open/doses` and `goose://open/food`: the Journal tab's two default pages (see [dockDestination]). */
private val DOCKED_TAB_LINKS = mapOf("doses" to GooseRoute.BodyLoadPk(), "food" to GooseRoute.FoodEnergy())

/**
 * A widget or notification link as the encoded route the nav stack decodes with [decodeRoute], or null when it is not
 * one: `goose://open/<Uri.encode(route)>`, and the doses widget's `goose://shortcut/dose-due/<Uri.encode(compoundId)>`
 * (also accepted as `goose://open/dose-due/…`), which opens Substances on that compound, and the
 * `goose://open/doses` / `goose://open/food` aliases. Whether the route exists and may be opened from outside is
 * [resolveGooseLink]'s call.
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
 * The docked page a route is, instead of a page to push (`B-01`, `KS-04`): the default Doses (24 h, no day, no
 * compound) and Food (Log) pages are the Journal tab's two segments. The tab and the segment come back as one value.
 * A dated or compound link still pushes its page over Today.
 */
internal fun GooseRoute.dockDestination(): GooseDockDestination? = when (this) {
    GooseRoute.BodyLoadPk() -> GooseDockDestination.journal(JournalSegment.Doses)
    is GooseRoute.FoodEnergy -> if (day.iso.isEmpty() && child == FoodChild.LOG) {
        GooseDockDestination.journal(JournalSegment.Food)
    } else {
        null
    }
    else -> null
}

/**
 * The routes an outside link may open: the ones widgets, notifications and the spec emit. Anything else (an editor,
 * Diagnostics, a dated page whose day a forged link could put out of range) is refused, so the link opens Today only.
 */
internal fun GooseRoute.isLinkable(): Boolean = when (this) {
    GooseRoute.SleepPlanner, GooseRoute.BiohackLab, GooseRoute.WristAlerts, GooseRoute.Stress,
    GooseRoute.LiveHrStress, GooseRoute.Healthspan -> true
    is GooseRoute.FoodEnergy -> when (child) {
        FoodChild.LOG, FoodChild.ENERGY, FoodChild.PLAN ->
            day.iso.isEmpty() || runCatching { java.time.LocalDate.parse(day.iso) }.isSuccess
        FoodChild.WEEK, FoodChild.QUALITY -> false
    }
    // No link the app emits carries a day; a forged one could put it out of range.
    is GooseRoute.BodyLoadPk -> initialEpochDay == null && initialCompoundId?.let { id ->
        id.isNotBlank() && id.length <= 256 && id.none { it.isISOControl() || it == '\uFFFD' }
    } != false
    is GooseRoute.RecoveryDetail -> anchorEpochDay == null
    else -> false
}

/** What one accepted link does once the shell is free to take it. Every action first returns the app to Today's day. */
internal sealed interface GooseLinkAction {
    /** A capture shortcut, or the bare Today shortcut. */
    data class Shortcut(val shortcut: GooseShortcut) : GooseLinkAction

    /** A docked root page: the tab and its Journal segment, never one without the other. */
    data class DockTarget(val destination: GooseDockDestination) : GooseLinkAction

    /** An allowlisted page pushed over Today, as its encoded route. */
    data class Page(val encodedRoute: String) : GooseLinkAction

    /** The form held in saved state, so a pending action survives rotation and process recreation whole. */
    fun encode(): String = when (this) {
        is Shortcut -> "$SHORTCUT_TAG${shortcut.name}"
        is DockTarget -> "$DOCK_TAG${destination.encode()}"
        is Page -> "$PAGE_TAG$encodedRoute"
    }

    companion object {
        private const val SHORTCUT_TAG = "shortcut:"
        private const val DOCK_TAG = "dock:"
        private const val PAGE_TAG = "page:"

        fun decode(raw: String): GooseLinkAction? = when {
            raw.startsWith(SHORTCUT_TAG) ->
                GooseShortcut.entries.firstOrNull { it.name == raw.removePrefix(SHORTCUT_TAG) }?.let(::Shortcut)
            raw.startsWith(DOCK_TAG) -> GooseDockDestination.decode(raw.removePrefix(DOCK_TAG))?.let(::DockTarget)
            raw.startsWith(PAGE_TAG) -> raw.removePrefix(PAGE_TAG).takeIf { it.isNotBlank() }?.let(::Page)
            else -> null
        }
    }
}

/**
 * The route an outside link names, or null when the link is not exactly what [encodeRoute] writes for that route.
 *
 * [decodeRoute] is lenient because it also restores saved stacks: an unknown tab or segment becomes the default one, a
 * day that is not a number is dropped, and fields past the ones it reads are ignored. A link from outside gets none of
 * that. It must carry the right number of fields, a real enum name and a real number, which is the same as saying it
 * re-encodes to itself: any field the decoder had to default, drop or ignore is missing from the re-encoded form.
 */
internal fun decodeExternalRoute(raw: String): GooseRoute? =
    runCatching { decodeRoute(raw, emptyList()) }.getOrNull()?.takeIf { encodeRoute(it) == raw }

/**
 * The one place an outside link becomes an action, or null when the URI is not a Goose link at all. A docked default
 * page resolves to its atomic tab and segment, an allowlisted page to its route, and a malformed, forged, dated,
 * diagnostic or unknown `goose://open/` route to Today alone: it is never pushed and never selects a tab.
 */
internal fun resolveGooseLink(uri: String?): GooseLinkAction? {
    val raw = parseGooseRouteLink(uri) ?: return parseGooseShortcut(uri)?.let(GooseLinkAction::Shortcut)
    val route = decodeExternalRoute(raw)?.takeIf { it.isLinkable() } ?: return GooseLinkAction.Shortcut(GooseShortcut.Today)
    return route.dockDestination()?.let(GooseLinkAction::DockTarget) ?: GooseLinkAction.Page(raw)
}

/**
 * Links waiting for the shell, oldest first. One ordered queue in saved state: a link that arrives while consent or a
 * sheet is up waits its turn, is taken exactly once, and survives rotation and process recreation with its tab and
 * segment intact.
 */
internal class GooseDeepLinkBus(private val savedState: SavedStateHandle) : ViewModel() {
    internal companion object {
        const val PENDING = "pendingGooseLinks"

        /** The newest links kept while the shell is blocked; an older one falls off the front. */
        const val MAX_PENDING = 4
    }

    /** The encoded pending actions, oldest first (see [GooseLinkAction.encode]). */
    val pending = savedState.getStateFlow<List<String>>(PENDING, arrayListOf())

    private var admission: com.noop.ProcessWriterAdmission? = null
    private var storage: android.util.AtomicFile? = null

    // A native restart clears the task. The on-disk queue wins over an older Activity snapshot,
    // including when it is empty because the destination has already been delivered.
    fun attach(directory: java.io.File, owner: com.noop.ProcessWriterAdmission) {
        if (admission === owner) return
        admission = owner
        val file = android.util.AtomicFile(java.io.File(directory, "goose.pending-links"))
        storage = file
        val restored = try {
            val entries = org.json.JSONArray(file.readFully().decodeToString())
            (maxOf(0, entries.length() - MAX_PENDING) until entries.length()).map { entries.getString(it) }
        } catch (_: java.io.FileNotFoundException) {
            pending.value.takeLast(MAX_PENDING)
        } catch (_: Exception) {
            emptyList()
        }
        savedState[PENDING] = ArrayList(restored)
    }

    private fun save(queue: List<String>): Boolean {
        storage?.let { file ->
            try {
                val stream = file.startWrite()
                try {
                    stream.write(org.json.JSONArray(queue).toString().encodeToByteArray())
                    stream.fd.sync()
                    file.finishWrite(stream)
                } catch (error: Exception) {
                    file.failWrite(stream)
                    throw error
                }
            } catch (_: Exception) { return false }
        }
        savedState[PENDING] = ArrayList(queue)
        return true
    }

    fun accept(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW || intent.selector != null) return
        val uri = intent.dataString ?: return
        if (uri.length > 2048 || '?' in uri || '#' in uri) return
        val action = resolveGooseLink(uri)?.encode() ?: return
        val categories = intent.categories.orEmpty().filter { it.startsWith("com.noop.widget.source.") }
        val token = if (intent.hasExtra("generation")) {
            val issued = intent.getLongExtra("generation", -1L)
            if (issued <= 0 || intent.component?.className != MainActivity::class.java.name ||
                categories.singleOrNull() != "com.noop.widget.source.$issued" ||
                admission?.isGenerationCurrent(issued) == false) return
            WidgetLink(issued, action).encode()
        } else {
            if (categories.isNotEmpty()) return
            action
        }
        val queued = pending.value
        if (queued.lastOrNull() != token) save((queued + token).takeLast(MAX_PENDING))
    }

    fun peek(token: String): GooseLinkAction? =
        GooseLinkAction.decode(WidgetLink.decode(token)?.action ?: token)

    /** Claims a delivery before navigation. Stale and malformed entries cannot block the next link. */
    fun consume(token: String): GooseLinkAction? {
        val queued = pending.value
        if (queued.firstOrNull() != token || !save(queued.drop(1))) return null
        if (token.startsWith("live:")) {
            val issued = WidgetLink.decode(token) ?: return null
            if (!issued.current(admission?.currentGeneration() ?: return null)) return null
        }
        return peek(token)
    }

    fun currentGeneration(): Long = admission?.currentGeneration() ?: 1L
    val unlocked = kotlinx.coroutines.flow.MutableStateFlow(true)
    fun ready(): Boolean = unlocked.value && (admission?.let {
        !it.isSampleMode && !it.isQuarantined && it.isStartupBarrierOpen &&
            com.noop.core.RestoreWayOut.hold.value == null &&
            com.noop.data.GooseStoreGateway.journalHoldFlow().value == null &&
            com.noop.data.GooseStoreGateway.journalStartFlow().value == com.noop.biohack.JournalStart.Known
    } ?: true)
}
