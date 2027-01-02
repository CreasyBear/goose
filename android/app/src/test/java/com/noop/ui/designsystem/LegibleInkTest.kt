package com.noop.ui.designsystem

import android.app.Application
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The caption ink rule on explicit inks and grounds, so a retune of the compound palette never touches it. The two
 * vectors iOS published for its Doses card: on `#06080C` and `#2C231D`, blue `#3268E6` lifts to `#5F89EC` and rose
 * `#FA3764` to `#FA4770`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LegibleInkTest {
    private val iosGrounds = listOf(Color(0xFF06080C), Color(0xFF2C231D))

    @Test
    fun theTwoIosVectorsLiftAsTheIphoneLiftsThem() {
        assertEquals(Color(0xFF5F89EC), LegibleInk.ink(Color(0xFF3268E6), iosGrounds))
        assertEquals(Color(0xFFFA4770), LegibleInk.ink(Color(0xFFFA3764), iosGrounds))
        listOf(Color(0xFF5F89EC), Color(0xFFFA4770)).forEach { ink ->
            iosGrounds.forEach { assertTrue(LegibleInk.contrast(ink, it) >= LegibleInk.MINIMUM_CONTRAST) }
        }
    }

    @Test
    fun anInkThatAlreadyReadsIsLeftAlone() {
        assertEquals(Color(0xFFFFEC42), LegibleInk.ink(Color(0xFFFFEC42), iosGrounds))
        assertEquals(Color(0xFF3268E6), LegibleInk.ink(Color(0xFF3268E6), emptyList()))
    }

    @Test
    fun theWorstGroundDecidesAndALightGroundMixesTowardBlack() {
        // Plain instrument alone needs less lift than with a washed ground beside it.
        assertEquals(Color(0xFF4274E8), LegibleInk.ink(Color(0xFF3268E6), Color(0xFF090C11)))
        assertEquals(Color(0xFF4F7DEA), LegibleInk.ink(Color(0xFF3268E6), listOf(Color(0xFF090C11), Color(0xFF1A1716))))
        assertEquals(Color(0xFF7F7621), LegibleInk.ink(Color(0xFFFFEC42), Color.White))
    }

    @Test
    fun oneGroundIsTheListOfOne() {
        val ground = Color(0xFF090C11)
        listOf(0xFF3268E6, 0xFFFA3764, 0xFFFFEC42, 0xFF2FD69F).map { Color(it) }.forEach {
            assertEquals(LegibleInk.ink(it, listOf(ground)), LegibleInk.ink(it, ground))
        }
    }
}
