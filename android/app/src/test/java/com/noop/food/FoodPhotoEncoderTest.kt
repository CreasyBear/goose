package com.noop.food

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.max

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class FoodPhotoEncoderTest {

    @Test
    fun encodesLargeBitmapUriToBoundedBase64Jpeg() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.cacheDir, "test_meal_large.png")
        try {
            val source = Bitmap.createBitmap(2_600, 1_300, Bitmap.Config.ARGB_8888)
            try {
                file.outputStream().use { out ->
                    assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, out))
                }
            } finally {
                source.recycle()
            }

            val encoded = FoodPhotoEncoder.encodeJpegBase64(context, Uri.fromFile(file), maxSidePx = 1_280, quality = 70)
            assertNotNull("Expected non-null base64 JPEG from valid image URI", encoded)
            val bytes = Base64.decode(encoded!!, Base64.NO_WRAP)
            assertTrue("Expected non-empty JPEG payload", bytes.isNotEmpty())
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertNotNull("Expected decodable JPEG bytes", decoded)
            try {
                assertTrue(
                    "Expected longest side <= 1280, got ${decoded!!.width}x${decoded.height}",
                    max(decoded.width, decoded.height) <= 1_280,
                )
                assertEquals(1_280, decoded.width)
                assertEquals(640, decoded.height)
            } finally {
                decoded?.recycle()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun returnsNullForMissingFileUri() {
        val context = RuntimeEnvironment.getApplication()
        val missing = File(context.cacheDir, "does_not_exist_meal.jpg")
        missing.delete()
        assertNull(FoodPhotoEncoder.encodeJpegBase64(context, Uri.fromFile(missing)))
    }
}
