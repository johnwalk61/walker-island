package com.walker.walkerisland

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class IslandStage { Hidden, Compact, Line, Expanded }

/** Lower wins. Pinned time/battery sit next to the camera first. */
object IslandPriority {
    const val PINNED_TIME = 0
    const val PINNED_BATTERY = 1
    const val CALL = 2
    const val NOTIFICATION = 3
    const val WEATHER = 4
    const val MEDIA = 5
    const val CONNECTIVITY = 6
    const val TORCH = 7
    const val DEFAULT = 10
}

/** One compact cell: an icon (emoji/glyph text or bitmap) plus optional value text. */
data class CompactCell(
    val key: String,
    val iconText: String? = null,
    val iconBitmap: Bitmap? = null,
    val text: String? = null
)

/** Rough intrinsic width estimate (dp) used for compact budget/window
 *  sizing: icon slot + spacer + ~7dp per text char + cell padding. */
fun CompactCell.estimatedWidthDp(): Float {
    val iconDp = if (iconBitmap != null || !iconText.isNullOrBlank()) 23f else 0f
    val spacerDp = if (iconDp > 0f && !text.isNullOrBlank()) 5f else 0f
    return iconDp + spacerDp + (text?.length ?: 0) * 7f + 10f
}

/** A transient notification shown in the lower capsule window (below the
 *  island pill) for a few seconds instead of squatting a compact slot.
 *  [key] is the notification's StatusBarNotification key, for dismissal
 *  when the notification is removed. */
data class CapsuleNotification(
    val key: String,
    val iconBitmap: Bitmap? = null,
    val iconText: String? = null,
    val title: String,
    val text: String = "",
    /** Upcoming events for today ("h:mm a Title"), shown under the notification. */
    val todayEvents: List<String> = emptyList(),
    val onTap: () -> Unit = {}
)

/** The single-line peek layout: icon, start text, camera gap, end text. */
data class LineContent(
    val iconText: String? = null,
    val iconBitmap: Bitmap? = null,
    val start: String = "",
    val end: String = ""
)

class IslandExpandedScope(
    val collapse: () -> Unit,
    val dismiss: () -> Unit,
    val openApp: () -> Unit
)

class ExpandedContent(val composable: @Composable (IslandExpandedScope) -> Unit)

data class IslandItem(
    val key: String,
    val priority: Int = IslandPriority.DEFAULT,
    val pinned: Boolean = false,
    val compact: List<CompactCell> = emptyList(),
    val line: LineContent? = null,
    val expanded: ExpandedContent? = null,
    val onOpen: (() -> Unit)? = null,
    val dismissible: Boolean = false,
    val onDismiss: (() -> Unit)? = null,
    val peekOnPublish: Boolean = false,
    val sourcePackage: String? = null
)

/** What plugins receive: app context, a scope cancelled on stop, and publish(). */
class PluginContext(
    val context: Context,
    val scope: CoroutineScope,
    private val publishFn: (String, IslandItem?) -> Unit
) {
    fun publish(item: IslandItem) = publishFn(item.key, item)
    fun clear(itemKey: String) = publishFn(itemKey, null)
}

interface IslandPlugin {
    val id: String
    fun onStart(ctx: PluginContext)
    fun onStop()
    fun refresh()
}

/** Stage machine + focused item + timers. Plugins publish items; the
 *  controller decides the stage. Expanded is sticky (updates never steal
 *  focus); peeks show Line briefly; auto-collapse returns to Compact. */
class IslandController(private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)) {

    private val _items = MutableStateFlow<Map<String, IslandItem>>(emptyMap())
    val items: StateFlow<Map<String, IslandItem>> = _items.asStateFlow()

    private val _stage = MutableStateFlow(IslandStage.Hidden)
    val stage: StateFlow<IslandStage> = _stage.asStateFlow()

    private val _focusedKey = MutableStateFlow<String?>(null)
    val focusedKey: StateFlow<String?> = _focusedKey.asStateFlow()

    @Volatile var suppressed: Boolean = false
        private set

    private var peekJob: Job? = null
    private var collapseJob: Job? = null

    fun setSuppressed(value: Boolean) {
        suppressed = value
        recomputeStage()
    }

    fun upsert(fullKey: String, item: IslandItem?) {
        val map = _items.value.toMutableMap()
        if (item == null) {
            map.remove(fullKey)
            if (_focusedKey.value == fullKey) {
                _focusedKey.value = null
                cancelTimers()
            }
        } else {
            map[fullKey] = item
        }
        _items.value = map
        if (item != null && item.peekOnPublish && !suppressed && _stage.value != IslandStage.Expanded) {
            peek(fullKey)
        } else {
            recomputeStage()
        }
    }

    fun peek(fullKey: String, durationMs: Long = 3_500L) {
        if (suppressed || _stage.value == IslandStage.Expanded) return
        if (!_items.value.containsKey(fullKey)) return
        _focusedKey.value = fullKey
        _stage.value = IslandStage.Line
        peekJob?.cancel()
        peekJob = scope.launch {
            delay(durationMs)
            if (_stage.value == IslandStage.Line) {
                _focusedKey.value = null
                recomputeStage()
            }
        }
    }

    fun expand(fullKey: String) {
        if (!_items.value.containsKey(fullKey)) return
        peekJob?.cancel()
        _focusedKey.value = fullKey
        _stage.value = if (suppressed) IslandStage.Hidden else IslandStage.Expanded
        scheduleAutoCollapse()
    }

    fun expandFocusedOrTop() {
        // Expand the highest-priority item that actually has an expanded
        // view: dynamic (non-pinned) items first, pinned items (e.g. a
        // charging battery, which un-pins for exactly this) as fallback.
        val withExpanded = _items.value.entries.filter { it.value.expanded != null }
        val target = _focusedKey.value?.takeIf { _items.value[it]?.expanded != null }
            ?: withExpanded.filter { !it.value.pinned }.minByOrNull { it.value.priority }?.key
            ?: withExpanded.minByOrNull { it.value.priority }?.key
            ?: return
        expand(target)
    }

    fun collapse() {
        cancelTimers()
        _focusedKey.value = null
        recomputeStage()
    }

    fun dismissFocused() {
        val key = _focusedKey.value ?: return
        val item = _items.value[key]
        item?.onDismiss?.invoke()
        _items.value = _items.value - key
        _focusedKey.value = null
        cancelTimers()
        recomputeStage()
    }

    /** Resets the expanded auto-collapse timer (called on user interaction). */
    fun touchActivity() {
        if (_stage.value == IslandStage.Expanded) scheduleAutoCollapse()
    }

    private fun scheduleAutoCollapse() {
        collapseJob?.cancel()
        collapseJob = scope.launch {
            delay(12_000L)
            if (_stage.value == IslandStage.Expanded) collapse()
        }
    }

    private fun cancelTimers() {
        peekJob?.cancel()
        collapseJob?.cancel()
        peekJob = null
        collapseJob = null
    }

    private fun recomputeStage() {
        if (suppressed || _items.value.isEmpty()) {
            _stage.value = IslandStage.Hidden
            return
        }
        if (_stage.value == IslandStage.Expanded && _focusedKey.value != null &&
            _items.value.containsKey(_focusedKey.value!!)
        ) {
            return // expanded is sticky
        }
        _stage.value = IslandStage.Compact
    }
}

/** Settings (instant-apply, like other Walker apps' plain prefs). */
class IslandSettings(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("walker_island_prefs", Context.MODE_PRIVATE)

    var showTime: Boolean
        get() = prefs.getBoolean("show_time", true)
        set(v) = prefs.edit().putBoolean("show_time", v).apply()
    var showBattery: Boolean
        get() = prefs.getBoolean("show_battery", true)
        set(v) = prefs.edit().putBoolean("show_battery", v).apply()
    var showNotifications: Boolean
        get() = prefs.getBoolean("show_notifications", true)
        set(v) = prefs.edit().putBoolean("show_notifications", v).apply()
    /** Hide persistent/ongoing notifications (foreground services, sync,
     *  USB debugging, ...) from the island entirely; calls exempt. */
    var hidePersistentNotifications: Boolean
        get() = prefs.getBoolean("hide_persistent_notifications", true)
        set(v) = prefs.edit().putBoolean("hide_persistent_notifications", v).apply()
    /** Show fresh non-ongoing notifications as a transient lower capsule
     *  instead of a permanent compact island item. */
    var notificationCapsule: Boolean
        get() = prefs.getBoolean("notification_capsule", true)
        set(v) = prefs.edit().putBoolean("notification_capsule", v).apply()
    /** Calendars included in the popup's today-events line, by calendar
     *  id; null (unset) = all calendars. */
    var todayCalendarIds: Set<Long>?
        get() {
            val raw = prefs.getString("today_calendar_ids", null) ?: return null
            if (raw.isEmpty()) return emptySet()
            return raw.split(',').mapNotNull { it.toLongOrNull() }.toSet()
        }
        set(v) {
            val editor = prefs.edit()
            if (v == null) editor.remove("today_calendar_ids")
            else editor.putString("today_calendar_ids", v.joinToString(","))
            editor.apply()
        }
    var showMedia: Boolean
        get() = prefs.getBoolean("show_media", true)
        set(v) = prefs.edit().putBoolean("show_media", v).apply()
    var showTorch: Boolean
        get() = prefs.getBoolean("show_torch", false)
        set(v) = prefs.edit().putBoolean("show_torch", v).apply()
    var showWeather: Boolean
        get() = prefs.getBoolean("show_weather", true)
        set(v) = prefs.edit().putBoolean("show_weather", v).apply()
    var hideInOwnApp: Boolean
        get() = prefs.getBoolean("hide_in_own_app", true)
        set(v) = prefs.edit().putBoolean("hide_in_own_app", v).apply()
    var showConnectivity: Boolean
        get() = prefs.getBoolean("show_connectivity", true)
        set(v) = prefs.edit().putBoolean("show_connectivity", v).apply()
    var compactCellDp: Int
        get() = prefs.getInt("compact_cell_dp", 58)
        set(v) = prefs.edit().putInt("compact_cell_dp", v).apply()
    var hideStatusIcons: Boolean
        get() = prefs.getBoolean("hide_status_icons", false)
        set(v) = prefs.edit().putBoolean("hide_status_icons", v).apply()
    /** Compact pill height offset in dp from auto; 0 = auto (camera height
     *  + padding), negative = shorter, positive = taller. */
    var compactHeightDp: Int
        get() = prefs.getInt("compact_height_dp", 0)
        set(v) = prefs.edit().putInt("compact_height_dp", v).apply()
    /** Pill background opacity percent; 100 = solid black. */
    var islandOpacityPct: Int
        get() = prefs.getInt("island_opacity_pct", 100)
        set(v) = prefs.edit().putInt("island_opacity_pct", v).apply()
    var camOffsetXDp: Int
        get() = prefs.getInt("cam_offset_x", 0)
        set(v) = prefs.edit().putInt("cam_offset_x", v).apply()
    var camOffsetYDp: Int
        get() = prefs.getInt("cam_offset_y", 0)
        set(v) = prefs.edit().putInt("cam_offset_y", v).apply()
}

/** Process-wide handles shared between the accessibility/notification
 *  services and the setup activity (all run in the app process). */
object IslandServices {
    @Volatile var coordinator: IslandCoordinator? = null
    @Volatile var notificationListener: IslandNotificationListener? = null
}
