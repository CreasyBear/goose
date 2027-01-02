package com.noop.ui.goose


import com.noop.ui.GooseShortcut
import com.noop.ui.parseGooseShortcut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GooseShortcutRoutingTest {
    @Test
    fun parsesTheFourLauncherShortcutUris() {
        assertEquals(GooseShortcut.Food, parseGooseShortcut("goose://shortcut/food"))
        assertEquals(GooseShortcut.Dose, parseGooseShortcut("goose://shortcut/dose"))
        assertEquals(GooseShortcut.Ecg, parseGooseShortcut("goose://shortcut/ecg"))
        assertEquals(GooseShortcut.Today, parseGooseShortcut("goose://shortcut/today"))
    }

    @Test
    fun ignoresUrisOutsideTheLauncherContract() {
        assertNull(parseGooseShortcut(null))
        assertNull(parseGooseShortcut("https://shortcut/food"))
        assertNull(parseGooseShortcut("goose://other/food"))
        assertNull(parseGooseShortcut("goose://shortcut/strap"))
        assertNull(parseGooseShortcut("goose://shortcut/dose?autoCommit=true"))
    }
}
