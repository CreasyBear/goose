package com.noop.ui.device

import com.noop.biohack.JournalStart
import com.noop.ui.LocalDataPresence
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Where the app opens when the core's store could not be opened ([gooseArrival]'s `storeUnavailable`: every open failed
 * for 10 s, `CoreStoreAvailability`). Plain JVM, the real rule.
 */
class GooseArrivalStoreTest {

    private val presences = listOf(
        LocalDataPresence.Loading,
        LocalDataPresence.Unavailable("locked"),
        LocalDataPresence.VerifiedEmpty,
        LocalDataPresence.HasData(hasDailyHistory = true),
    )

    @Test
    fun anOnboardedPersonWhoseStoreCannotOpenSeesTheUnavailableStateNotAnEmptyShell() {
        // Before the change the rule sent them to the shell, whatever the store did.
        assertEquals(
            GooseArrival.Unavailable,
            gooseArrival(true, true, LocalDataPresence.Loading, sampleActive = false, storeUnavailable = true),
        )
        assertEquals(
            "unchanged while the store opens or is open",
            GooseArrival.Live,
            gooseArrival(true, true, LocalDataPresence.Loading, sampleActive = false, storeUnavailable = false),
        )
    }

    @Test
    fun theSampleSandboxNeverShowsItBecauseOfTheLiveStore() {
        for (consent in listOf(false, true)) for (onboarded in listOf(false, true)) for (presence in presences) {
            assertEquals(
                "consent=$consent onboarded=$onboarded $presence",
                GooseArrival.Live,
                gooseArrival(consent, onboarded, presence, sampleActive = true, storeUnavailable = true),
            )
        }
    }

    @Test
    fun anUnavailableStoreWinsOverEveryOtherAnswerOutsideTheSandbox() {
        for (consent in listOf(false, true)) for (onboarded in listOf(false, true)) for (presence in presences) {
            val where = "consent=$consent onboarded=$onboarded $presence"
            assertEquals(where, GooseArrival.Unavailable, gooseArrival(consent, onboarded, presence, false, storeUnavailable = true))
        }
    }

    @Test
    fun nobodyGoesInBeforeTheStartKnowsWhetherTheDoseJournalOpens() {
        for (consent in listOf(false, true)) for (onboarded in listOf(false, true)) for (presence in presences) {
            val where = "consent=$consent onboarded=$onboarded $presence"
            assertEquals(where, GooseArrival.Hold, gooseArrival(consent, onboarded, presence, false, journalStart = JournalStart.Asking))
            // A restore that failed leaves both stores closed until the next start: waiting on would never end.
            assertEquals(
                where, GooseArrival.Unavailable, gooseArrival(consent, onboarded, presence, false, journalStart = JournalStart.NoAnswer),
            )
        }
    }

    @Test
    fun withTheStoreOpeningOrOpenTheRuleIsTheOldTableRowForRow() {
        val loading = LocalDataPresence.Loading
        val unavailable = LocalDataPresence.Unavailable("locked")
        val empty = LocalDataPresence.VerifiedEmpty
        val data = LocalDataPresence.HasData(hasDailyHistory = true)
        // `GooseAndroidArrivalTest.arrivalFollowsOneRuleForEveryCombination`'s rows, written out: a change to the rule for
        // a store that is not unavailable fails here.
        val table = listOf(
            Triple(false, false, loading) to GooseArrival.Hold,
            Triple(false, false, unavailable) to GooseArrival.Unavailable,
            Triple(false, false, empty) to GooseArrival.Setup,
            Triple(false, false, data) to GooseArrival.Setup,
            Triple(false, true, loading) to GooseArrival.Hold,
            Triple(false, true, unavailable) to GooseArrival.Unavailable,
            Triple(false, true, empty) to GooseArrival.Setup,
            Triple(false, true, data) to GooseArrival.Setup,
            Triple(true, false, loading) to GooseArrival.Hold,
            Triple(true, false, unavailable) to GooseArrival.Unavailable,
            Triple(true, false, empty) to GooseArrival.Setup,
            Triple(true, false, data) to GooseArrival.Live,
            Triple(true, true, loading) to GooseArrival.Live,
            Triple(true, true, unavailable) to GooseArrival.Live,
            Triple(true, true, empty) to GooseArrival.Live,
            Triple(true, true, data) to GooseArrival.Live,
        )
        assertEquals("every combination is listed once", 16, table.map { it.first }.toSet().size)
        for ((given, expected) in table) {
            val (consent, onboarded, presence) = given
            assertEquals(
                "consent=$consent onboarded=$onboarded $presence",
                expected,
                gooseArrival(consent, onboarded, presence, sampleActive = false, storeUnavailable = false),
            )
        }
    }
}
