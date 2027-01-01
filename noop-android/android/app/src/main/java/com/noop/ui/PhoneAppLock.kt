package com.noop.ui

import android.app.Activity
import android.app.KeyguardManager
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseTheme

/**
 * App lock: Goose opens with the phone's own screen lock. A cancelled prompt leaves the cover, with "Unlock" to ask again.
 *
 * Only the system's prompt lets a stopped or new activity in, and that is never restored from a Bundle. Two cases need no prompt. The
 * activity that Android makes again in place of one that was open, for a dark theme or another text size, is the same visit. And a phone
 * with no screen lock has nothing to ask for: whoever took that lock away had to know it, and to shut Goose then would only keep the
 * user from their own data. The setting stays on, and asks again when the phone has a lock.
 */
internal class PhoneAppLock(
    private val host: ComponentActivity,
    private val admitted: () -> Unit,
) {
    private val keyguard get() = host.getSystemService(KeyguardManager::class.java)
    val available get() = keyguard?.isDeviceSecure == true
    var locked = true
        private set
    private var cover: ComponentDialog? = null
    private val confirm = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (locked && result.resultCode == Activity.RESULT_OK) admit()
    }

    private fun admit() {
        locked = false
        destroy()
        host.findViewById<View>(android.R.id.content)?.visibility = View.VISIBLE
        admitted()
    }

    fun create() {
        val isSameVisit = opensAgain
        opensAgain = false
        val isOn = NoopPrefs.appLock(host)
        if (isOn) host.window.addFlags(FLAG_SECURE)
        locked = isOn && available && !isSameVisit
    }

    fun setEnabled(enable: Boolean): Boolean {
        if (locked || (enable && !available)) return NoopPrefs.appLock(host)
        if (enable) host.window.addFlags(FLAG_SECURE) else host.window.clearFlags(FLAG_SECURE)
        NoopPrefs.setAppLock(host, enable)
        return enable
    }

    fun stop() {
        if (!NoopPrefs.appLock(host) || !available) return
        if (host.isChangingConfigurations) {
            opensAgain = !locked
            return
        }
        locked = true
        host.findViewById<View>(android.R.id.content)?.visibility = View.INVISIBLE
    }

    fun start() {
        if (!locked || cover != null || host.isFinishing) return
        // Keep drafts mounted behind an opaque, focus-taking window, including an open sheet or dialog.
        val dialog = ComponentDialog(host, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        cover = dialog
        dialog.window?.addFlags(FLAG_SECURE)
        dialog.setCancelable(false)
        dialog.setContentView(ComposeView(dialog.context).apply {
            setContent {
                GooseTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        GooseCoreActionPill("Unlock", solid = true, onClick = { unlock() })
                    }
                }
            }
        })
        dialog.show()
        unlock()
    }

    @Suppress("DEPRECATION") // System PIN, pattern or password, including Android 8 and 9.
    private fun unlock() {
        // Null when the phone's lock was taken away since the cover went up.
        val prompt = keyguard?.createConfirmDeviceCredentialIntent("App lock", null) ?: return admit()
        confirm.launch(prompt)
    }

    fun destroy() {
        cover?.dismiss()
        cover = null
    }

    private companion object {
        /** Set by an open activity that Android is about to make again, and taken by the one that comes in its place. */
        var opensAgain = false
    }
}
