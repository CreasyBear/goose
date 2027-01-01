package com.noop.ui.goose

import android.app.Application
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.noop.R
import com.noop.ui.SetupRead
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GOOSE_HEADER_TITLE_TAG
import com.noop.ui.device.GooseSetupCopy
import com.noop.ui.device.SetupContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Verifies the packaged Goose brand vectors, cold-launch splash resources, retirement of legacy
 * raster launcher blobs, and the Welcome screen's rendered hero emblem through platform resource
 * lookup and rasterized output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseBrandAssetsContractTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private fun rasterizeDrawable(resId: Int, widthPx: Int, heightPx: Int): Bitmap {
        val ctx = RuntimeEnvironment.getApplication()
        val drawable = requireNotNull(ctx.getDrawable(resId)) { "Expected drawable resource $resId" }.mutate()
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, widthPx, heightPx)
        drawable.draw(canvas)
        return bitmap
    }

    private fun colorClose(pixel: Int, targetRgb: Int, tolerance: Int = 18): Boolean {
        if (Color.alpha(pixel) < 200) return false
        return abs(Color.red(pixel) - Color.red(targetRgb)) <= tolerance &&
            abs(Color.green(pixel) - Color.green(targetRgb)) <= tolerance &&
            abs(Color.blue(pixel) - Color.blue(targetRgb)) <= tolerance
    }

    private fun Bitmap.anyPixelMatching(targetRgb: Int, tolerance: Int = 18): Boolean {
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (colorClose(getPixel(x, y), targetRgb, tolerance)) return true
            }
        }
        return false
    }

    @Test
    fun malformedMipmapBlobsAndDeadRasterLauncherPngsAreRemoved() {
        val ctx = RuntimeEnvironment.getApplication()
        val res = ctx.resources
        val pkg = ctx.packageName
        assertEquals(0, res.getIdentifier("ic_launcher_metal", "drawable", pkg))
        assertEquals(0, res.getIdentifier("ic_launcher_metal_navy", "drawable", pkg))
        assertTrue(res.getIdentifier("ic_launcher_foreground", "drawable", pkg) != 0)
        assertTrue(res.getIdentifier("ic_launcher_navy", "mipmap", pkg) != 0)
    }

    @Test
    fun gooseLogoLauncherSplashAndNotificationVectorsAreValidAndFreeOfNoopNeon() {
        val ctx = RuntimeEnvironment.getApplication()
        val res = ctx.resources

        // Negative control 1: absent resource lookup fails with Resources.NotFoundException.
        assertThrows(Resources.NotFoundException::class.java) {
            res.getDrawable(0x7f0f_7fff, ctx.theme)
        }

        // Installed colors & adaptive launcher / splash drawables resolve cleanly.
        assertEquals(0xFF131820.toInt(), ctx.getColor(R.color.surface_base))
        assertEquals(0xFF48C78E.toInt(), ctx.getColor(R.color.notif_accent))
        assertNotNull(ctx.getDrawable(R.mipmap.ic_launcher))
        assertNotNull(ctx.getDrawable(R.mipmap.ic_launcher_navy))

        val fgBitmap = rasterizeDrawable(R.drawable.ic_launcher_foreground, 108, 108)
        val bgBitmap = rasterizeDrawable(R.drawable.ic_launcher_background, 108, 108)
        val bgSlateBitmap = rasterizeDrawable(R.drawable.ic_launcher_background_slate, 108, 108)
        val markBitmap = rasterizeDrawable(R.drawable.goose_logo_mark, 96, 96)
        val monoBitmap = rasterizeDrawable(R.drawable.ic_launcher_monochrome, 108, 108)
        val notifBitmap = rasterizeDrawable(R.drawable.ic_stat_goose, 48, 48)

        val boneDisc = 0xFFE7ECF2.toInt()
        val nordicSlate = 0xFF131820.toInt()
        val sageCheek = 0xFF48C78E.toInt()
        val retiredNoopNeon = 0xFF03E095.toInt()
        val pureWhite = 0xFFFFFFFF.toInt()

        assertTrue("Launcher background must render Nordic Slate #131820", bgBitmap.anyPixelMatching(nordicSlate, tolerance = 8))
        assertTrue("Slate launcher background must render Nordic Slate #131820", bgSlateBitmap.anyPixelMatching(nordicSlate, tolerance = 8))

        for ((name, bmp) in listOf("ic_launcher_foreground" to fgBitmap, "goose_logo_mark" to markBitmap)) {
            assertTrue("$name must render bone disc #E7ECF2", bmp.anyPixelMatching(boneDisc))
            assertTrue("$name must render slate goose silhouette #131820", bmp.anyPixelMatching(nordicSlate))
            assertTrue("$name must render sage cheek #48C78E", bmp.anyPixelMatching(sageCheek))
            assertFalse("$name must contain zero legacy NOOP #03E095 neon", bmp.anyPixelMatching(retiredNoopNeon, tolerance = 10))
            assertFalse("$name must contain zero searing #FFFFFF white", bmp.anyPixelMatching(pureWhite, tolerance = 4))
        }

        // Monochrome and notification vectors must have both opaque disc pixels and transparent silhouette cutout pixels.
        for ((name, bmp) in listOf("ic_launcher_monochrome" to monoBitmap, "ic_stat_goose" to notifBitmap)) {
            var opaqueDiscPixels = 0
            var interiorCutoutPixels = 0
            val xMin = bmp.width / 4
            val xMax = (bmp.width * 3) / 4
            val yMin = bmp.height / 4
            val yMax = (bmp.height * 3) / 4
            for (y in yMin until yMax) {
                for (x in xMin until xMax) {
                    val alpha = Color.alpha(bmp.getPixel(x, y))
                    if (alpha > 200) opaqueDiscPixels++
                    if (alpha == 0) interiorCutoutPixels++
                }
            }
            assertTrue("$name must paint opaque disc pixels", opaqueDiscPixels > 20)
            assertTrue("$name must cut transparent goose silhouette inside disc", interiorCutoutPixels > 10)
        }

        // Negative control 2: notification icon must be single-ink monochrome, never a reuse of the multi-hue full-colour launcher mark.
        assertFalse("Notification raster must not carry full-colour sage cheek ink", notifBitmap.anyPixelMatching(sageCheek))
        assertTrue("Full-colour mark carries sage cheek ink that notification raster omits", markBitmap.anyPixelMatching(sageCheek))

        // Measure the emblem that Welcome itself draws.
        var hostView: View? = null
        compose.setContent {
            hostView = LocalView.current
            GooseTheme {
                ColumnHeroHarness()
            }
        }
        compose.waitForIdle()
        // The header measures multiple title sizes and places just one.
        val placed = SemanticsMatcher("placed title") { it.layoutInfo.isPlaced }
        compose.onNode(hasTestTag(GOOSE_HEADER_TITLE_TAG) and hasText(GooseSetupCopy.WORDMARK) and placed)
            .assertIsDisplayed()
        compose.onNodeWithText(GooseSetupCopy.HEADLINE).assertIsDisplayed()
        val bounds = compose.onNodeWithContentDescription("Goose").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        val rendered = compose.runOnIdle {
            val view = requireNotNull(hostView)
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        val emblem = Bitmap.createBitmap(rendered, bounds.left.toInt(), bounds.top.toInt(), bounds.width.toInt(), bounds.height.toInt())
        assertTrue("Welcome screen hero must render Goose bone emblem pixels", emblem.anyPixelMatching(boneDisc, tolerance = 24))
        assertTrue("Welcome screen hero must render the sage cheek", emblem.anyPixelMatching(sageCheek))
        assertFalse("Welcome screen must render zero legacy NOOP neon pixels", rendered.anyPixelMatching(retiredNoopNeon, tolerance = 10))
    }

    @androidx.compose.runtime.Composable
    private fun ColumnHeroHarness() {
        Box(Modifier.size(360.dp, 640.dp)) {
            SetupContent(
                read = SetupRead(
                    title = GooseSetupCopy.HEADLINE,
                    subtitle = GooseSetupCopy.SUBTITLE,
                    sources = emptyList(),
                    version = GooseSetupCopy.version("1.0"),
                    checked = false,
                    consent = GooseSetupCopy.CONSENT,
                    skip = GooseSetupCopy.SKIP,
                    terms = GooseSetupCopy.TERMS_LINK,
                    disclaimer = GooseSetupCopy.DISCLAIMER,
                    notice = null,
                    points = emptyList(),
                    attest = "",
                    statements = emptyList(),
                    footer = "",
                ),
                send = {},
            )
        }
    }
}
