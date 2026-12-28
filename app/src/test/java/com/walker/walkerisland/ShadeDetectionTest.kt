package com.walker.walkerisland

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShadeDetectionTest {

    private val height = 2400
    private val shadeTitles = listOf("Notification shade", "Quick settings")
    private val lockTitles = listOf("Lock screen")

    private fun win(
        pkg: String? = ShadeDetection.SYSTEM_UI,
        title: String? = null,
        system: Boolean = true,
        active: Boolean = false,
        focused: Boolean = false,
        top: Int = 0,
        bottom: Int = height
    ) = ShadeWin(pkg, title, system, active, focused, bottom - top)

    private fun open(vararg w: ShadeWin, locked: Boolean = false) =
        ShadeDetection.isOpen(w.toList(), height, locked, shadeTitles, lockTitles)

    @Test
    fun tallShadeWindowCounts() {
        // Compose SystemUI names the window without spaces.
        assertTrue(open(win(title = "NotificationShade", active = true)))
        assertTrue(open(win(title = "QuickSettings", focused = true)))
        assertTrue(open(win(title = "Notification shade.", active = true)))
        assertTrue(open(win(title = "Status bar", active = true)))
        // Untitled tall active window counts (some builds leave the shade unnamed).
        assertTrue(open(win(active = true)))
    }

    @Test
    fun shortOrInactiveWindowsDoNot() {
        assertFalse(open(win(title = "NotificationShade", active = true, bottom = 120)))
        assertFalse(open(win(title = "NotificationShade")))
        assertFalse(open(win(title = "Navigation bar", active = true, top = 2250)))
        assertFalse(open(win(pkg = "com.example.app", active = true)))
        assertFalse(open(win(system = false, active = true)))
        assertFalse(open(win(pkg = null, active = true)))
    }

    @Test
    fun lockScreenHandling() {
        assertFalse(open(win(title = "Lock screen.", active = true), locked = true))
        assertFalse(open(win(title = "Lock screen.", active = true)))
        assertTrue(open(win(title = "NotificationShade", active = true), locked = true))
        // Locked: a title is required, geometry alone is not enough.
        assertFalse(open(win(active = true), locked = true))
    }
}
