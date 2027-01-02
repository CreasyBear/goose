package com.noop

import android.app.Application
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A file that Goose shares can be opened by the app the user picks, and the share sheet can show what it is. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SharePreviewTest {

    @Test
    fun sharePreviewPropagatesClipDataExtraTitleAndReadGrantToChooser() {
        val app = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://io.github.creasybear.goose.fileprovider/logs/goose-strap.txt")
        val chooser = SharePreview.buildChooserIntent(
            context = app,
            uri = uri,
            mimeType = "text/plain",
            title = "Goose strap log",
            subject = "Goose strap log",
            chooserTitle = "Share strap log",
        )

        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertNotNull("Chooser must carry ClipData for Android 10-15 Sharesheet preview", chooser.clipData)
        assertEquals(uri, chooser.clipData!!.getItemAt(0).uri)
        assertTrue(
            "Chooser must carry FLAG_GRANT_READ_URI_PERMISSION",
            (chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0,
        )
        assertTrue(
            "Non-Activity context must add FLAG_ACTIVITY_NEW_TASK",
            (chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
        )

        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(send)
        assertEquals(Intent.ACTION_SEND, send!!.action)
        assertEquals("text/plain", send.type)
        assertEquals("Goose strap log", send.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("Goose strap log", send.getStringExtra(Intent.EXTRA_SUBJECT))
        assertNotNull(send.clipData)
        assertEquals(uri, send.clipData!!.getItemAt(0).uri)
        assertTrue((send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
    }
}
