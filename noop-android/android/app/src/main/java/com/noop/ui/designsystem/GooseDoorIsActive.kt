package com.noop.ui.designsystem

import androidx.compose.runtime.compositionLocalOf

/**
 * False from the moment another page or tab takes the place of the one around it. The twin of `gooseDoorIsActive` on iOS.
 *
 * The page's lifecycle follows one frame later, because the page that comes starts first. What the user hears or feels must not
 * wait for that frame, so it goes by this. True outside the shell's pages.
 */
internal val LocalGooseDoorIsActive = compositionLocalOf { true }
