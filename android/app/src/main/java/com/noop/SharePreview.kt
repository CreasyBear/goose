package com.noop

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Builds Android 10–15 `ACTION_SEND` chooser intents with `ClipData` and `Intent.EXTRA_TITLE`
 * attached to both the payload intent and the chooser intent so system `ChooserActivity` renders
 * file/PDF/archive preview headers cleanly via `FileProvider` read-grant propagation.
 */
object SharePreview {
    fun buildChooserIntent(
        context: Context,
        uri: Uri,
        mimeType: String,
        title: String,
        subject: String = title,
        chooserTitle: String,
    ): Intent {
        val clip = ClipData.newRawUri(title, uri)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, title)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, chooserTitle).apply {
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
