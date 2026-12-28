package com.walker.walkerisland

/** One accessibility window reduced to what shade detection needs (no Android types, so it can be unit tested). */
data class ShadeWin(
    val packageName: String?,
    val title: String?,
    val isSystemType: Boolean,
    val isActive: Boolean,
    val isFocused: Boolean,
    val heightPx: Int
)

/**
 * Fallback shade detection by window geometry/title, for cases the content check misses (Quick Settings
 * pulled down with no notification cards visible). A SystemUI system window covering most of the screen
 * height, active or focused, titled as the shade — or untitled on builds that leave it unnamed.
 */
object ShadeDetection {
    const val SYSTEM_UI = "com.android.systemui"

    /** Shade window covers at least this much of the screen height; the status/navigation bars do not. */
    const val MIN_HEIGHT_FRACTION = 0.4f

    private val HOST_TITLES = listOf("Status bar", "Notification panel", "Notifications")

    fun isOpen(
        windows: List<ShadeWin>,
        displayHeightPx: Int,
        locked: Boolean,
        shadeTitles: List<String>,
        lockTitles: List<String>
    ): Boolean = windows.any { w ->
        if (w.packageName != SYSTEM_UI || !w.isSystemType) return@any false
        if (displayHeightPx <= 0 || w.heightPx < displayHeightPx * MIN_HEIGHT_FRACTION) return@any false
        val title = w.title.orEmpty()
        if (lockTitles.any { it.isNotBlank() && title.contains(it, ignoreCase = true) }) return@any false
        if (locked) {
            isShadeTitle(title, shadeTitles)
        } else {
            (w.isActive || w.isFocused) &&
                (title.isBlank() || isShadeTitle(title, shadeTitles) || isHostTitle(title))
        }
    }

    private fun isShadeTitle(title: String, shadeTitles: List<String>): Boolean {
        if (shadeTitles.any { it.isNotBlank() && title.contains(it, ignoreCase = true) }) return true
        // Newer SystemUI builds (Compose shade) name the window without spaces, e.g. NotificationShade.
        val compact = title.lowercase().replace(Regex("[\\s_-]"), "")
        return compact.contains("notificationshade") || compact.contains("quicksettings")
    }

    private fun isHostTitle(title: String): Boolean {
        val host = title.substringBefore(',').trim().trimEnd('.')
        return HOST_TITLES.any { it.equals(host, ignoreCase = true) }
    }
}
