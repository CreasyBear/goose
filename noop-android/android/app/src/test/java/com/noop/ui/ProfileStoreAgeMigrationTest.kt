package com.noop.ui

import android.content.SharedPreferences
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.noop.biohack.format.GooseAge
import com.noop.biohack.format.GooseBodyEntry
import com.noop.biohack.format.GooseBodyNumber
import com.noop.biohack.format.GooseBodyUnits
import com.noop.prefs.ProfileStore

/**
 * #146: age is derived from a stored date of birth so it advances on its own, instead of the old
 * manually-entered number that silently went stale. A profile with only a legacy age can still
 * display it without writes. Explicit age edits and backup restores anchor a DOB. It is kept as a day,
 * so it stays the same day in every time zone.
 *
 * The critical anti-regression is [dobIsAuthoritative_notRefrozenByStaleAgeMirror]: an earlier
 * attempt derived DOB back from the mirrored age whenever they disagreed, which re-froze age every
 * birthday (the very staleness this fixes). DOB must always win.
 *
 * No Robolectric (junit only) — the real [ProfileStore] runs over an in-memory [FakeSharedPreferences]
 * that reproduces the SharedPreferences read/write contract.
 */
class ProfileStoreAgeMigrationTest {

    @Test
    fun freshInstall_hasNoBody_andWritesNone() {
        val prefs = FakeSharedPreferences()
        assertEquals(com.noop.core.WearerBody(), ProfileStore(prefs).entered())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun pre146Install_readsStoredAgeUntilAnExplicitAgeEdit() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putInt("age", 40).apply()   // a pre-#146 install: only the legacy Int age exists
        val profile = ProfileStore(prefs)
        assertEquals(40, profile.age)
        assertEquals(mapOf("age" to 40), prefs.all)
        profile.setAge(41)
        assertEquals(41, GooseAge.years(LocalDate.parse(prefs.getString("birth_date", null)), LocalDate.now()))
        assertEquals(41, prefs.getInt("age", -1))
    }

    @Test
    fun dobIsAuthoritative_notRefrozenByStaleAgeMirror() {
        // A DOB for age 36 with a STALE mirrored age of 35 (as if a birthday passed since it was
        // written). Age MUST read 36 from the DOB — never re-derive DOB from the stale 35, which would
        // freeze age forever. This is the #167 bug this reimplementation exists to avoid.
        val prefs = FakeSharedPreferences()
        prefs.edit()
            .putString("birth_date", ProfileStore.dayForAge(36).toString())
            .putInt("age", 35)
            .apply()
        val profile = ProfileStore(prefs)
        assertEquals(36, profile.age)
    }

    @Test
    fun setAge_roundTripsAndMirrorsLegacyKey() {
        val prefs = FakeSharedPreferences()
        val profile = ProfileStore(prefs)
        profile.setAge(50)
        assertEquals(50, profile.age)
        assertEquals("legacy age key stays mirrored for the backup whitelist", 50, prefs.getInt("age", -1))
    }

    @Test
    fun setAge_clampsToRange() {
        val prefs = FakeSharedPreferences()
        val profile = ProfileStore(prefs)
        profile.setAge(5);   assertEquals(13, profile.age)
        profile.setAge(200); assertEquals(100, profile.age)
    }

    @Test
    fun aRestoredAgeNeverTakesThePlaceOfABirthDateTheUserGave() {
        val profile = ProfileStore(FakeSharedPreferences())
        val given = ProfileStore.dayForAge(36).minusDays(40)
        profile.dateOfBirth = given
        for (age in listOf(36, 45)) {
            profile.applyBackup(mapOf("profile.age" to age))
            assertEquals(given, profile.dateOfBirth)
            assertFalse(profile.birthDateIsWorkedOut)
        }
    }

    @Test
    fun aRestoredAgeGivesTheYearWhereNobodyGaveADate() {
        val profile = ProfileStore(FakeSharedPreferences())
        for (age in listOf(45, 46)) {   // on an empty profile, and over a day that was itself worked out
            profile.applyBackup(mapOf("profile.age" to age))
            assertEquals(age, profile.age)
            assertTrue(profile.birthDateIsWorkedOut)
        }
    }

    /** A day that Goose worked out is never taken for one the user gave, and the user's own day takes its place for good. */
    @Test
    fun aDayWorkedOutFromAnAgeSaysSoUntilTheUserGivesOne() {
        val prefs = FakeSharedPreferences()
        val profile = ProfileStore(prefs)
        assertFalse(profile.birthDateIsWorkedOut)
        prefs.edit().putInt("age", 40).apply()   // typed before the page asked for a date
        assertTrue(profile.birthDateIsWorkedOut)
        profile.applyBackup(mapOf("profile.age" to 45))
        assertTrue(profile.birthDateIsWorkedOut)
        profile.dateOfBirth = ProfileStore.dayForAge(45)
        assertFalse(profile.birthDateIsWorkedOut)
    }

    @Test
    fun backupSnapshot_exportsDerivedAgeUnderLegacyKey() {
        val prefs = FakeSharedPreferences()
        val profile = ProfileStore(prefs)
        profile.setAge(45)
        assertEquals(45, (profile.backupSnapshot()["profile.age"] as? Int))
    }

    @Test
    fun backupSnapshot_omitsAgeForAnUntouchedProfile() {
        // Neither DOB nor legacy age set → age stays OUT of the snapshot so a restore doesn't stamp a
        // default 30 over the target's real value.
        val prefs = FakeSharedPreferences()
        assertNull(ProfileStore(prefs).backupSnapshot()["profile.age"])
    }

    @Test
    fun aBirthDateIsTheSameDayInEveryZone() {
        val prefs = FakeSharedPreferences()
        inZone("Australia/Perth") { ProfileStore(prefs).dateOfBirth = LocalDate.of(1996, 5, 14) }
        for (zone in listOf("Europe/London", "Pacific/Honolulu", "Pacific/Auckland")) {
            inZone(zone) { assertEquals(LocalDate.of(1996, 5, 14), ProfileStore(prefs).dateOfBirth) }
        }
    }

    @Test
    fun aMomentFromAnOlderBuildIsReadOnceAndGoes() {
        val prefs = FakeSharedPreferences()
        val perth = ZoneId.of("Australia/Perth")
        prefs.edit().putLong("date_of_birth", LocalDate.of(1996, 5, 14).atStartOfDay(perth).toInstant().toEpochMilli()).apply()
        inZone("Australia/Perth") {
            val profile = ProfileStore(prefs)
            assertEquals(LocalDate.of(1996, 5, 14), profile.dateOfBirth)
            assertFalse(profile.birthDateIsWorkedOut)
        }
        assertFalse(prefs.contains("date_of_birth"))
        inZone("Europe/London") { assertEquals(LocalDate.of(1996, 5, 14), ProfileStore(prefs).dateOfBirth) }
    }

    /** The moment is midnight where the date was saved, so it is that day wherever the phone is at the update. */
    @Test
    fun aMomentFromAnOlderBuildIsTheDayWhereItWasSaved() {
        val day = LocalDate.of(1996, 5, 14)
        for (saved in listOf("Australia/Perth", "Europe/London", "America/New_York", "Asia/Kolkata")) {
            val moment = day.atStartOfDay(ZoneId.of(saved)).toInstant().toEpochMilli()
            for (now in listOf("Europe/London", "Pacific/Kiritimati", "Pacific/Pago_Pago", saved)) {
                assertEquals("saved in $saved, read in $now", day, ProfileStore.dayOfOldMoment(moment, ZoneId.of(now)))
            }
        }
    }

    /** From 10:00 to 12:00 UTC two places fit. The phone's own is taken, and else the one nearer to where the phone is now. */
    @Test
    fun aMomentThatFitsTwoPlacesIsReadInThePhonesOwn() {
        val day = LocalDate.of(1996, 5, 14)
        for (saved in listOf("Pacific/Kiritimati", "Pacific/Auckland", "Pacific/Pago_Pago", "Pacific/Honolulu")) {
            val moment = day.atStartOfDay(ZoneId.of(saved)).toInstant().toEpochMilli()
            assertEquals(saved, day, ProfileStore.dayOfOldMoment(moment, ZoneId.of(saved)))
        }
        val auckland = day.atStartOfDay(ZoneId.of("Pacific/Auckland")).toInstant().toEpochMilli()
        val perth = ProfileStore.dayOfOldMoment(auckland, ZoneId.of("Australia/Perth"))
        assertEquals("Perth is nearer to Auckland than to a place 12 hours west", day, perth)

        // London has summer time in May and none in December. What counts is how far it is from there at the update.
        val pagoPago = day.atStartOfDay(ZoneId.of("Pacific/Pago_Pago")).toInstant().toEpochMilli()
        assertEquals(day, ProfileStore.dayOfOldMoment(pagoPago, ZoneId.of("Europe/London"), now = Instant.parse("2026-12-24T09:00:00Z")))
        // A place whose clock has changed since: Apia was 11 hours behind when the day began there, and is 13 ahead now.
        val apia = ZoneId.of("Pacific/Apia")
        assertEquals(day, ProfileStore.dayOfOldMoment(day.atStartOfDay(apia).toInstant().toEpochMilli(), apia))
    }

    /** A second store came to the old value after the first had moved it, and after the user had put it right. */
    @Test
    fun anOldMomentNeverTakesThePlaceOfADateThatIsThereAlready() {
        val prefs = FakeSharedPreferences()
        ProfileStore(prefs).dateOfBirth = LocalDate.of(1996, 5, 15)
        prefs.edit().putLong("date_of_birth", 0L).putInt("age", 35).apply()
        assertEquals(LocalDate.of(1996, 5, 15), ProfileStore(prefs).dateOfBirth)
        assertFalse(prefs.contains("date_of_birth"))
    }

    /** The moment decides, and never the age that an older build kept beside it. */
    @Test
    fun anOldMomentWinsOverAnOldAge() {
        val prefs = FakeSharedPreferences()
        val moment = ProfileStore.dayForAge(36).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        prefs.edit().putLong("date_of_birth", moment).putInt("age", 35).apply()
        assertEquals(36, ProfileStore(prefs).age)
        assertEquals(ProfileStore.dayForAge(36), ProfileStore(prefs).dateOfBirth)
    }

    @Test
    fun aWeightAndAHeightFromAnOlderBuildAreMovedOnceWithNothingTyped() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putFloat("weight_kg", 58.01f).putFloat("height_cm", 175.5f).apply()
        val profile = ProfileStore(prefs)
        assertEquals(58.01f.toDouble(), profile.weightKg!!, 0.0)
        assertEquals(175.5, profile.heightCm!!, 0.0)
        assertNull(profile.weight?.typedText)
        assertFalse(prefs.contains("weight_kg") || prefs.contains("height_cm"))
    }

    /** 127.89 lb and 58.01 kg were one number. What was typed stands beside it, until something writes another number. */
    @Test
    fun aWeightIsKeptAsItWasTyped() {
        val profile = ProfileStore(FakeSharedPreferences())
        val typed = (GooseBodyNumber.Weight.read(listOf("127.89"), GooseBodyUnits.Imperial) as GooseBodyEntry.Typed).body
        profile.weight = typed
        assertEquals("127.89 lb", profile.weight?.typedText)
        assertEquals(typed.value, profile.weightKg!!, 0.0)
        profile.weightKg = 60.0
        assertNull(profile.weight?.typedText)
        assertEquals(60.0, profile.weight!!.value, 0.0)
    }

    @Test
    fun aWorkedOutMomentFromAnOlderBuildKeepsItsMark() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putLong("date_of_birth", 0L).putBoolean("date_of_birth_worked_out", true).apply()
        assertTrue(ProfileStore(prefs).birthDateIsWorkedOut)
    }

    @Test
    fun dateHelpers_roundTrip() {
        for (age in intArrayOf(13, 25, 40, 67, 100)) {
            assertEquals(age, GooseAge.years(ProfileStore.dayForAge(age), LocalDate.now()))
        }
    }

    private fun inZone(id: String, act: () -> Unit) {
        val before = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(id))
        try {
            act()
        } finally {
            TimeZone.setDefault(before)
        }
    }

    // In-memory SharedPreferences reproducing the read/write contract ProfileStore relies on.
    private class FakeSharedPreferences : SharedPreferences {
        private val map = HashMap<String, Any?>()
        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = FakeEditor()

        private inner class FakeEditor : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removed = HashSet<String>()
            override fun putString(key: String, value: String?): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { pending[key] = values; return this }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor { pending[key] = value; return this }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { pending[key] = value; return this }
            override fun remove(key: String): SharedPreferences.Editor { removed.add(key); return this }
            override fun clear(): SharedPreferences.Editor { map.clear(); return this }
            override fun commit(): Boolean { flush(); return true }
            override fun apply() { flush() }
            private fun flush() {
                for (k in removed) map.remove(k)
                map.putAll(pending)
                pending.clear(); removed.clear()
            }
        }
    }
}
