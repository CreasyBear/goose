package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.lastUsed
import com.noop.biohack.format.siteSuggested
import com.noop.biohack.format.siteUsed
import com.noop.domain.GooseSessionClocks
import com.noop.biohack.pk.Route
import com.noop.data.InjectionSiteCode
import com.noop.data.SiteRotationStatusDto
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.presenter.DoseSites
import java.time.LocalDate

/** A site rests this long. */
internal const val SITE_REST_DAYS = 7

/** Further back than this nobody asks. */
internal const val SITE_RECENT_DAYS = 90
internal const val SITE_NOT_USED = "Not used in 90 days"

/** The sites that are usual for an injection under the skin. One of them is suggested. */
internal val SIX_ZONE_ROTATION_SITES: List<InjectionSiteCode> = listOf(
    InjectionSiteCode.ABDOMEN_UR,
    InjectionSiteCode.ABDOMEN_UL,
    InjectionSiteCode.ABDOMEN_LR,
    InjectionSiteCode.ABDOMEN_LL,
    InjectionSiteCode.RIGHT_QUAD,
    InjectionSiteCode.LEFT_QUAD,
)

private val MUSCLE_SITES: List<InjectionSiteCode> = listOf(
    InjectionSiteCode.LEFT_DELT, InjectionSiteCode.RIGHT_DELT, InjectionSiteCode.LEFT_QUAD, InjectionSiteCode.RIGHT_QUAD,
    InjectionSiteCode.VENTROGLUTE_L, InjectionSiteCode.VENTROGLUTE_R, InjectionSiteCode.LEFT_GLUTE, InjectionSiteCode.RIGHT_GLUTE,
)

/**
 * All twelve sites, for every compound and every injected route: one that is left out cannot be recorded, and the next
 * suggestion would then be wrong. In the order in which sites of equal rest stand.
 */
internal val ALL_SITES: List<InjectionSiteCode> = listOf(
    InjectionSiteCode.RIGHT_QUAD, InjectionSiteCode.LEFT_QUAD, InjectionSiteCode.LEFT_DELT, InjectionSiteCode.RIGHT_DELT,
    InjectionSiteCode.LEFT_GLUTE, InjectionSiteCode.RIGHT_GLUTE, InjectionSiteCode.VENTROGLUTE_R, InjectionSiteCode.VENTROGLUTE_L,
    InjectionSiteCode.ABDOMEN_UL, InjectionSiteCode.ABDOMEN_UR, InjectionSiteCode.ABDOMEN_LR, InjectionSiteCode.ABDOMEN_LL,
)

internal fun usualSites(route: Route): List<InjectionSiteCode> = if (route == Route.INTRAMUSCULAR) MUSCLE_SITES else SIX_ZONE_ROTATION_SITES

/** A row of the Site pane. [isResting]: used in the last 7 days. */
internal data class SiteRow(val code: String, val detail: String, val isResting: Boolean = false)

/** The suggested site on top, then the one that rested longest first. Without an answer of the core every site is listed, and none is suggested. */
internal fun siteRows(sites: DoseSites?, today: LocalDate): List<SiteRow> {
    if (sites == null) return ALL_SITES.map { SiteRow(it.name, "") }
    return sites.order.map { site ->
        val last = sites.lastUsed[site.name]
        val isResting = last != null && today.toEpochDay() - last.toEpochDay() < SITE_REST_DAYS
        SiteRow(
            site.name,
            when {
                site.name == sites.suggested -> GooseFormatter.siteSuggested(last, today)
                last == null -> SITE_NOT_USED
                isResting -> GooseFormatter.siteUsed(last, today)
                else -> GooseFormatter.lastUsed(last, today)
            },
            isResting,
        )
    }
}

/** The sites of a compound on a sheet of its own, from its page and from the page of its vials. With [onSelectSite] a tap picks one. */
@Composable
internal fun SiteRotationOverlay(
    status: SiteRotationStatusDto?,
    initialSelectedSite: InjectionSiteCode? = null,
    allowedSites: List<InjectionSiteCode> = SIX_ZONE_ROTATION_SITES,
    onSelectSite: ((InjectionSiteCode) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    GooseSheet(title = "Sites", dismiss = onDismiss, footer = {}) {
        if (status == null || status.daysSinceBySite.values.all { it == null }) {
            GooseEmptyState("No sites yet", "A site is listed here once an injection is logged with one.")
        }
        if (status != null || onSelectSite != null) {
            SiteRotationSheetContent(
                status = status, selectedSite = initialSelectedSite.takeIf { onSelectSite != null }, allowedSites = allowedSites,
                onPickSite = onSelectSite?.let { select ->
                    { site ->
                        select(site)
                        onDismiss()
                    }
                },
            )
        }
    }
}

/** One row for each site, with when it was used last. */
@Composable
internal fun SiteRotationSheetContent(
    status: SiteRotationStatusDto?,
    selectedSite: InjectionSiteCode?,
    modifier: Modifier = Modifier,
    allowedSites: List<InjectionSiteCode> = SIX_ZONE_ROTATION_SITES,
    onPickSite: ((InjectionSiteCode) -> Unit)? = null,
) {
    val today = GooseSessionClocks.current().capture().logicalDay
    GooseRows(modifier, inSheet = true) {
        for (site in allowedSites) {
            val days = status?.daysSinceBySite?.get(site.name)?.takeIf { it in 0..SITE_RECENT_DAYS }
            GooseListRow(
                title = GooseFormatter.site(site.name) ?: site.name,
                detail = days?.let { GooseFormatter.lastUsed(today.minusDays(it.toLong()), today) } ?: SITE_NOT_USED,
                kind = if (onPickSite == null) GooseRowKind.Fact() else GooseRowKind.Pick(site == selectedSite),
                inSheet = true,
                open = onPickSite?.let { pick -> { pick(site) } },
            )
        }
    }
}
