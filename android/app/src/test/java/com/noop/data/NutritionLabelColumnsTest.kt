package com.noop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** FOOD-011: on a label that prints per serve first, only the per 100 g numbers reach the core's reader. */
class NutritionLabelColumnsTest {
    @Test fun anAustralianLabelKeepsItsPer100gColumn() {
        val label = listOf(
            "NUTRITION INFORMATION", "Servings per package: 8", "Serving size: 25 g",
            "Avg. quantity per serving   % DI   Avg. quantity per 100 g",
            "Energy 435 kJ 5% 1740 kJ", "Protein 2.1 g 4% 8.4 g", "Fat, total 5,6 g 8% 22,4 g", "- saturated LESS THAN 1 g 1.1 g", "Sodium 90 mg 360 mg",
        )
        val kept = labelPer100Column(label)
        assertEquals(label.take(4), kept.take(4))
        assertEquals(
            listOf("Energy 1740 kJ", "Protein 8.4 g", "Fat, total 22,4 g", "- saturated LESS THAN 1.1 g", "Sodium 360 mg"),
            kept.drop(4).map { it.trim() },
        )
    }

    @Test fun energyInBothUnitsKeepsBothPer100gNumbers() {
        assertEquals("Energy 1740 kJ (416 Cal)", labelPer100Column(listOf("Per serve", "Per 100g", "Energy 435 kJ (104 Cal) 1740 kJ (416 Cal)")).last())
    }

    /** One number cannot say which column it is from. The row is left blank to type in, not guessed. */
    @Test fun aRowWithOneNumberIsLeftBlank() {
        assertEquals("Protein ", labelPer100Column(listOf("Per serve", "Per 100 g", "Protein 2.1 g")).last())
        val split = labelPer100Column(listOf("Per serve", "Per 100 g", "Energy", "Protein", "435 kJ 1740 kJ", "2.1 g"))
        assertEquals("a gap would pair every later number with the wrong name", listOf("", ""), split.takeLast(2))
    }

    @Test fun everyOtherLabelIsPassedOnUntouched() {
        for (label in listOf(
            listOf("Per 100 g", "Per serving", "Energy 1740 kJ 435 kJ"),
            listOf("Nährwerte pro 100 g", "Brennwert 1740 kJ / 416 kcal", "Fett 22,4 g"),
            listOf("Energy 1740 kJ"),
        )) assertSame(label, labelPer100Column(label))
    }
}
