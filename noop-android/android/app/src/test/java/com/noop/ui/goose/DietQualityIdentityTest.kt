package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import com.noop.ProcessWriterAdmission
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.presentDietQuality
import com.noop.readmodel.DietQualityRequest
import com.noop.ui.DietQualityPage
import com.noop.ui.designsystem.GooseTheme
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h732dp-mdpi")
class DietQualityIdentityTest {
    @get:Rule val ui = createComposeRule()
    private val day = "2026-12-22"
    private val now = Instant.parse("2026-12-22T13:00:00Z").epochSecond
    private val ids = listOf("vegetables", "fruit", "wholeGrains", "sugaryDrinks", "nutsLegumes",
        "redMeat", "fishOmega3", "polyFats", "sodium", "alcohol")
    private val amounts = listOf(0.5, 0.8, 22.5, 0.6, 0.5, 0.6, 175.0, 8.4, 1750.0, 0.0)
    private var order = ids
    private var logged = 6
    private var partialSodium = false
    private var defaultProfile = false
    private lateinit var args: JSONObject

    @Before fun setUp() {
        FoodAdapter.resetForTest()
        FoodAdapter.hostGenerationProvider = ProcessWriterAdmission(initialGeneration = 1L)::currentGeneration
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, raw ->
            when (op) {
                "read.body" -> if (defaultProfile) "{}" else """{"weightKg":60,"heightCm":175,"ageYears":30,"sex":"female"}"""
                "food.week" -> {
                    args = JSONObject(raw)
                    val single = args.getString("qualitySpan") == "day"
                    val parts = JSONArray()
                    for (id in order) {
                        val index = ids.indexOf(id)
                        val part = JSONObject().put("component", id)
                            .put("evidence", if (partialSodium && id == "sodium") "partial" else "complete")
                        if (logged >= 5) part.put("amountPerDay", amounts[index]).put("points", index + 1)
                        parts.put(part)
                    }
                    val quality = JSONObject().put("loggedDays", logged).put("parts", parts).put("usesDefaults", partialSodium)
                    if (defaultProfile) quality.put("usesDefaults", true).put("missingReasons", JSONArray().put("sex_unspecified"))
                    if (logged < 5) quality.put("missingReasons", JSONArray().put("too_few_days:$logged:5"))
                    else quality.put("figure", 55)
                    """{"loggedDays":$logged,"quality":$quality,"weekNeeded":4,"nutrients":{"to":"$day","loggedDays":${if (single) 1 else logged},
                        "rows":[{"nutrient":"protein_g","today":80,"average":60,"coverage":1,"known":true,"partial":false,
                            "reference":{"amount":49.8,"source":"EFSA 0.83 g/kg","kind":"atLeast"}},
                        {"nutrient":"fiber_g","today":12,"average":10,"coverage":0.5,"known":true,"partial":true},
                        {"nutrient":"sodium_mg","today":0,"average":0,"coverage":0,"known":false,"partial":false},
                        {"nutrient":"sugar_g","today":0,"average":0,"coverage":1,"known":true,"partial":false}]}}"""
                }
                else -> null
            }
        }
    }

    @After fun clear() = FoodAdapter.resetForTest()

    private fun show(span: Int = 7, scale: Float = 1f) {
        val request = DietQualityRequest(1, "sample", 1, now, day, "Australia/Perth", null, "ahei2010", span)
        val state = runBlocking { presentDietQuality((FoodAdapter.dietQuality(request) as Result.Ok).value) }
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                GooseTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        DietQualityPage(state, span) { error("Unexpected action") }
                    }
                }
            }
        }
    }

    @Test fun fourthScoreBelongsToSugaryDrinksAndEveryMeterKeepsItsIdentity() {
        show()
        ui.onNodeWithContentDescription("Sugary drinks (limit) 4.0 of 10 points").assertExists()
        val titles = listOf("Vegetables", "Whole fruit", "Whole grains", "Sugary drinks (limit)",
            "Nuts and legumes", "Red and processed meat (limit)", "Omega-3 fats", "Polyunsaturated fats",
            "Sodium (limit)", "Alcohol (limit)")
        titles.forEachIndexed { i, title ->
            ui.onNodeWithContentDescription("$title ${i + 1}.0 of 10 points").assertExists()
        }
        ui.onNodeWithContentDescription("55 of 100 AHEI score").assertExists()
        ui.onNodeWithText("Harvard AHEI-2010", substring = true).assertExists()
    }

    @Test fun shuffledPartsAtDoubleTextKeepCoreOrderAndAnExplicitGap() {
        order = ids.reversed() - "nutsLegumes"
        show(scale = 2f)
        ui.onNodeWithText("Sugary drinks (limit)").performScrollTo().assertIsDisplayed()
        fun top(text: String) = ui.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y
        assertTrue(top("Sugary drinks (limit)") < top("Nuts and legumes"))
        assertTrue(top("Nuts and legumes") < top("Red and processed meat (limit)"))
        ui.onNodeWithText("Component unavailable").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("5.0 / 10").assertDoesNotExist()
        ui.onNodeWithText("6.0 / 10").performScrollTo().assertIsDisplayed()
    }

    @Test fun dayKeepsWeeklyScoreAndSeparatesPartialMissingAndMeasuredZero() {
        show(span = 1)
        ui.onNodeWithContentDescription("55 of 100 AHEI score").assertExists()
        ui.onNodeWithText("80.0 g").assertExists()
        ui.onNodeWithText("0.0 g").assertExists()
        ui.onNodeWithText("0.0 mg").assertDoesNotExist()
        ui.onNodeWithText("At least 12.0 g").assertExists()
        ui.onNodeWithText("50% of logged energy", substring = true).assertExists()
        ui.onNodeWithText("Not known").assertExists()
        ui.onNodeWithText("Today is still in progress.", substring = true).assertExists()
        assertEquals(60.0, args.getDouble("weightKg"), 0.0)
        assertEquals(175.0, args.getDouble("heightCm"), 0.0)
        assertEquals("female", args.getString("sex"))
    }

    @Test fun fourLoggedDaysShowCoveredAveragesButStillWithholdTheScore() {
        logged = 4
        show()
        ui.onNodeWithText("60.0 g").assertExists()
        ui.onNodeWithText("At least 10.0 g").assertExists()
        ui.onNodeWithText("50% of logged energy", substring = true).assertExists()
        ui.onNodeWithText("Not known").assertExists()
        ui.onNodeWithText("0.0 mg").assertDoesNotExist()
        ui.onNodeWithText("0.0 g").assertExists()
        ui.onNodeWithText("4 of 7 days logged", substring = true).assertExists()
        ui.onNodeWithText("5 logged days needed for a score.", substring = true).assertExists()
        ui.onNodeWithText("/ 100").assertDoesNotExist()
    }

    @Test fun sparseWeekExplainsMissingContributorsAndWithholdsAverages() {
        logged = 1
        show()
        ui.onNodeWithText("1 of 7 days logged", substring = true).assertExists()
        ui.onNodeWithText("60.0 g").assertDoesNotExist()
        ui.onNodeWithText("Sugary drinks (limit)").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Alcohol (limit)").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Trans fat", substring = true).assertExists()
    }

    @Test fun fiveCaloriesOnlyDaysCannotAwardFortyPoints() {
        val parts = JSONArray()
        ids.forEach { id -> parts.put(JSONObject().put("component", id).put("evidence", "missing")) }
        FoodAdapter.runtimeCall = { op, _ ->
            if (op != "food.week") null else
                """{"loggedDays":5,"score":{"score":40},"quality":{"loggedDays":5,"parts":$parts,"usesDefaults":false},
                    "weekNeeded":4,"nutrients":{"loggedDays":5,"rows":[
                    {"nutrient":"sodium_mg","coverage":0,"average":0},{"nutrient":"fiber_g","coverage":0,"average":0}]}}"""
        }
        show()
        ui.onNodeWithText("/ 100").assertDoesNotExist()
        ui.onNodeWithText("10.0 / 10").assertDoesNotExist()
        ui.onAllNodesWithText("Food groups or portions unknown").assertCountEquals(4)
        ui.onNodeWithText("Sodium and salt unknown").assertExists()
        ui.onNodeWithText("EPA and DHA unknown").assertExists()
        ui.onAllNodesWithText("Not known").assertCountEquals(2)
    }

    @Test fun incompleteSodiumLeavesOtherNamedComponentsAndProfileReferenceIntact() {
        partialSodium = true
        show(scale = 2f)
        ui.onNodeWithContentDescription("55 of 100 AHEI score").assertExists()
        ui.onNodeWithText("The score uses zero for missing amounts.", substring = true).assertExists()
        ui.onNodeWithText("Some entries lack data", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("9.0 / 10").assertExists()
        ui.onAllNodesWithText("0.6 portions/day · Less scores higher").assertCountEquals(2)
        ui.onNodeWithText("175.0 mg/day · More scores higher").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Daily reference at least 49.8 g · EFSA 0.83 g/kg").performScrollTo().assertIsDisplayed()
    }

    @Test fun profileDefaultsAloneDoNotSuggestMissingFoodAmounts() {
        defaultProfile = true
        show()
        ui.onNodeWithText("profile sex is unknown", substring = true).assertExists()
        ui.onNodeWithText("zero for missing amounts", substring = true).assertDoesNotExist()
        assertTrue(!args.has("weightKg"))
        assertEquals("", args.getString("sex"))
    }

    @Test fun fiveDayEvidenceRetainsEpaOnlyAndAZeroWithNoEnergy() {
        FoodAdapter.runtimeCall = { op, raw ->
            if (op != "food.week") null else {
                val single = JSONObject(raw).getString("qualitySpan") == "day"
                val entries = if (single) 1 else 5
                """{"loggedDays":5,"weekNeeded":4,
                   "quality":{"loggedDays":5,"figure":40,"usesDefaults":true,"parts":[
                     {"component":"sodium","points":5,"amountPerDay":2750,"evidence":"complete"},
                     {"component":"alcohol","points":10,"amountPerDay":0,"evidence":"complete"},
                     {"component":"fishOmega3","points":5,"amountPerDay":125,"evidence":"partial"},
                     {"component":"redMeat","evidence":"missing"}]},
                   "nutrients":{"loggedDays":$entries,"rows":[
                     {"nutrient":"sugar_g","known":true,"partial":false,"coverage":1,"today":0,"average":0},
                     {"nutrient":"fiber_g","known":true,"partial":${!single},"coverage":${if (single) 1 else 0.2},"today":10,"average":2},
                     {"nutrient":"salt_g","known":true,"partial":false,"coverage":0,"today":0,"average":0},
                     {"nutrient":"protein_g","known":false,"partial":false,"coverage":0,"today":0,"average":0}]}}"""
            }
        }
        fun read(span: Int) = runBlocking {
            val request = DietQualityRequest(1, "sample", 1, now, day, "Australia/Perth", null, "ahei2010", span)
            presentDietQuality((FoodAdapter.dietQuality(request) as Result.Ok).value)
        }
        val week = read(7)
        val today = read(1)
        assertEquals(week.parts, today.parts)
        assertEquals(ids, week.parts.map { it.component.name })
        assertEquals(week.ahei, today.ahei)
        val byId = week.parts.associateBy { it.component.name }
        assertTrue(byId.getValue("fishOmega3").partial)
        assertEquals(125.0, byId.getValue("fishOmega3").amountPerDay)
        assertEquals(5.0, byId.getValue("fishOmega3").points)
        assertEquals(2750.0, byId.getValue("sodium").amountPerDay)
        assertEquals(5.0, byId.getValue("sodium").points)
        assertEquals(10.0, byId.getValue("alcohol").points)
        assertEquals(null, byId.getValue("redMeat").points)
        assertEquals(listOf(0.0, 2.0, 0.0, null), week.nutrients.map { it.value })
        assertEquals(listOf(0.0, 10.0, 0.0, null), today.nutrients.map { it.value })
        assertTrue(week.nutrients.single { it.id == "fiber_g" }.partial)
        assertTrue(!today.nutrients.single { it.id == "fiber_g" }.partial)
        assertEquals(null, week.nutrients.single { it.id == "protein_g" }.reference)
    }
}
