package com.noop.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #386: the aggressive-OEM vendor classifier that gates the Settings "Keep NOOP alive overnight" row
 * and (via delegation) the Test Centre `oemKillHeuristic`. Pure + Context-free — the ONE canonical set,
 * so a phone that actually kills background apps is offered the whitelist. Case-insensitive, substring
 * match (real `Build.MANUFACTURER` values vary in casing and extra words).
 */
class BackgroundHealthTest {

    @Test
    fun `known aggressive vendors match, case-insensitively`() {
        // Real Build.MANUFACTURER values (a Redmi/Poco device reports "Xiaomi", not "Redmi").
        listOf(
            "Xiaomi", "xiaomi",
            "OPPO", "oppo", "realme", "Realme",
            "vivo", "Vivo",
            "HUAWEI", "Huawei",
            "OnePlus", "oneplus",
            "Meizu",
            "samsung", "Samsung",
        ).forEach { assertTrue("$it should be aggressive", BackgroundHealth.isAggressiveVendor(it)) }
    }

    @Test
    fun `standard vendors do not match`() {
        listOf("Google", "motorola", "Nothing", "Sony", "Fairphone", "")
            .forEach { assertFalse("$it should NOT be aggressive", BackgroundHealth.isAggressiveVendor(it)) }
    }

    @Test
    fun `the canonical set is exactly the dontkillmyapp vendors`() {
        // Pin the list so a future edit is a deliberate, reviewed change (it drives who gets prompted).
        assertEquals(
            listOf("xiaomi", "oppo", "vivo", "huawei", "oneplus", "realme", "meizu", "samsung"),
            BackgroundHealth.AGGRESSIVE_VENDORS,
        )
    }

    @Test
    fun `restrictions need attention when any lever rations goose`() {
        val clear = BackgroundHealth.Restrictions(batteryExempt = true, backgroundRestricted = false, standbyBucket = 10, autoTimeOn = true)
        assertFalse(clear.needsAttention)
        assertFalse(clear.copy(standbyBucket = null).needsAttention)
        assertFalse("manual time is reported, not a background limit", clear.copy(autoTimeOn = false).needsAttention)
        assertTrue(clear.copy(batteryExempt = false).needsAttention)
        assertTrue(clear.copy(backgroundRestricted = true).needsAttention)
        assertTrue(clear.copy(standbyBucket = 45).needsAttention)
        assertEquals("exempt=true restricted=false bucket=n/a autoTime=false", clear.copy(standbyBucket = null, autoTimeOn = false).line)
    }

    @Test
    fun `rare and restricted standby buckets are rationed`() {
        assertFalse(BackgroundHealth.isStandbyRationed(null))
        listOf(10, 20, 30).forEach { assertFalse(BackgroundHealth.isStandbyRationed(it)) }
        listOf(40, 45).forEach { assertTrue(BackgroundHealth.isStandbyRationed(it)) }
    }
}
