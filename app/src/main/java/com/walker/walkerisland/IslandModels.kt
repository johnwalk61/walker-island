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

/** Lower wins. Pinned time/battery sit next to the camera first.
 *  Overrides (Essentials-style) rank just after the pinned pair. */
object IslandPriority {
    const val PINNED_TIME = 0
    const val PINNED_BATTERY = 1
    const val CALENDAR_OVERRIDE = 2
    const val TIMER_OVERRIDE = 2
    const val CALL = 3
    const val NOTIFICATION = 4
    const val WEATHER = 5
    const val MEDIA = 6
    const val CONNECTIVITY = 7
    const val TORCH = 8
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
 *  sizing, symmetric layout, and tap hit-mapping: icon slot + spacer +
 *  ~8dp per text char + cell padding. Icon/text are sp-sized, so those
 *  parts scale with the system font scale. Deliberately conservative:
 *  underestimating lets admission approve sets that overflow the fixed
 *  pill width and clip at the right edge. */
fun CompactCell.estimatedWidthDp(fontScale: Float = 1f): Float {
    val iconDp = if (iconBitmap != null || !iconText.isNullOrBlank()) 20f * fontScale else 0f
    val spacerDp = if (iconDp > 0f && !text.isNullOrBlank()) 5f else 0f
    return iconDp + spacerDp + (text?.length ?: 0) * 8f * fontScale + 10f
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
    /** One-time code detected in the notification, if any (tap copies it). */
    val otpCode: String? = null,
    val onTap: () -> Unit = {}
)

/** One active notification (or per-app group of them) as a single
 *  overflow/side-stack representation: [itemKey] is the full controller
 *  key when the notification is published as a compact item (in capsule
 *  mode regular notifications are tracked but not published, so the key
 *  names the unpublished single-item slot). [count] is how many
 *  individual notifications it stands for. */
data class NotificationRep(
    val itemKey: String,
    val primarySbnKey: String,
    val count: Int,
    val iconBitmap: Bitmap? = null,
    val timeMs: Long = 0L
)

/** Full controller key of the synthetic all-notifications item (its
 *  expanded content lists every tracked notification). */
const val ALL_NOTIFICATIONS_ITEM_KEY = "notifications/notif/all"

/** Compact-cell key of the synthetic "+N" overflow cell. */
const val NOTIFICATION_OVERFLOW_CELL_KEY = "notif/all.cell"

/** UI state for the side stack of hidden-notification icons. */
data class SideStackUi(
    val reps: List<NotificationRep>,
    /** Total individual notifications not shown in the compact pill. */
    val overflowCount: Int
)

/** UI state for the download second pill below the main island. */
data class ProgressPillUi(
    val title: String,
    val pct: Int?,
    val fraction: Float,
    val indeterminate: Boolean
)

/** Compact category of an item, for user-orderable compact priority
 *  (notification items are keyed per-notification). */
fun IslandItem.compactCategory(): String = when {
    key.startsWith("notif/") -> "notifications"
    else -> key
}

/** Built-in compact order (most important first), mirroring the
 *  IslandPriority constants; the setup screen lets users re-order. */
val DEFAULT_COMPACT_ORDER = listOf(
    "time", "battery", "house", "notifications", "weather", "navigation",
    "media", "connectivity", "hotspot", "torch", "calendar", "alarm",
    "timer", "soundmode", "progress", "devicestate"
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
    /** State-driven priority replacing [priority] while set (e.g. a
     *  calendar event starting within 15 minutes). */
    val priorityOverride: Int? = null,
    val pinned: Boolean = false,
    val compact: List<CompactCell> = emptyList(),
    val line: LineContent? = null,
    val expanded: ExpandedContent? = null,
    val onOpen: (() -> Unit)? = null,
    val dismissible: Boolean = false,
    val onDismiss: (() -> Unit)? = null,
    val peekOnPublish: Boolean = false,
    val sourcePackage: String? = null
) {
    val effectivePriority: Int get() = priorityOverride ?: priority
}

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

    /** User compact order (most important first), mirrored from settings;
     *  null = built-in priorities. Governs tap-to-expand/long-press
     *  targets so the user's top item is what a tap opens. */
    @Volatile var compactOrder: List<String>? = null

    private fun rankOf(item: IslandItem): Int {
        val order = compactOrder
        val primary = if (order == null) item.effectivePriority else {
            val idx = order.indexOf(item.compactCategory())
            if (idx >= 0) idx else order.size
        }
        // Packed lexicographic rank: primary tier, then built-in priority.
        return primary * 1000 + item.effectivePriority
    }

    private var peekJob: Job? = null
    private var collapseJob: Job? = null

    fun setSuppressed(value: Boolean) {
        suppressed = value
        recomputeStage()
    }

    /** True during quiet hours: new items stay in the pill without popping up. */
    var isQuietNow: () -> Boolean = { false }

    private val snoozedUntil = mutableMapOf<String, Long>()

    fun upsert(fullKey: String, rawItem: IslandItem?) {
        val snoozed = (snoozedUntil[fullKey] ?: 0L) > System.currentTimeMillis()
        val item = if (snoozed) null else rawItem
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
        if (item != null && item.peekOnPublish && !suppressed && !isQuietNow() && _stage.value != IslandStage.Expanded) {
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
            ?: if (compactOrder != null) {
                // Explicit user order governs tap expansion across all
                // items (including pinned battery if ranked first).
                withExpanded.minByOrNull { rankOf(it.value) }?.key
            } else {
                withExpanded.filter { !it.value.pinned }.minByOrNull { rankOf(it.value) }?.key
                    ?: withExpanded.minByOrNull { rankOf(it.value) }?.key
            }
            ?: return
        expand(target)
    }

    /** Camera-hole/gap tap target: the old top-item pop-up, explicitly
     *  ignoring any focused item (which could be the clock from a peek)
     *  and the user's compact order (which may rank the clock first):
     *  built-in priority among non-pinned expanded items, pinned as
     *  fallback — exactly the pre-order tap behaviour. */
    fun expandTopForHoleTap() {
        val withExpanded = _items.value.entries.filter { it.value.expanded != null }
        val target = withExpanded.filter { !it.value.pinned }
            .minByOrNull { it.value.effectivePriority }?.key
            ?: withExpanded.minByOrNull { it.value.effectivePriority }?.key
            ?: return
        expand(target)
    }

    /** Top item a long-press should open (non-pinned first, by effective
     *  priority): items with an explicit onOpen or a source package. */
    fun topOpenableItem(): IslandItem? {
        val candidates = _items.value.values.filter {
            it.onOpen != null || it.sourcePackage != null
        }
        return candidates.filter { !it.pinned }.minByOrNull { rankOf(it) }
            ?: candidates.minByOrNull { rankOf(it) }
    }

    fun collapse() {
        cancelTimers()
        _focusedKey.value = null
        recomputeStage()
    }

    /** Hides the focused item for [ms] without dismissing its source (e.g. a
     *  notification stays in the shade); it returns when the snooze ends. */
    fun snoozeFocused(ms: Long = 15 * 60_000L) {
        val key = _focusedKey.value ?: return
        snoozedUntil[key] = System.currentTimeMillis() + ms
        _items.value = _items.value - key
        _focusedKey.value = null
        cancelTimers()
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
    /** Quiet hours: new items don't pop up while on; they still show in the
     *  compact pill. Start/end are whole hours (0–23); the window may cross
     *  midnight (e.g. 22 → 7). */
    var quietHoursOn: Boolean
        get() = prefs.getBoolean("quiet_hours_on", false)
        set(v) = prefs.edit().putBoolean("quiet_hours_on", v).apply()
    var quietStartHour: Int
        get() = prefs.getInt("quiet_start_hour", 22)
        set(v) = prefs.edit().putInt("quiet_start_hour", v.coerceIn(0, 23)).apply()
    var quietEndHour: Int
        get() = prefs.getInt("quiet_end_hour", 7)
        set(v) = prefs.edit().putInt("quiet_end_hour", v.coerceIn(0, 23)).apply()

    fun isQuietNow(nowHour: Int = java.time.LocalTime.now().hour): Boolean {
        if (!quietHoursOn) return false
        val start = quietStartHour
        val end = quietEndHour
        return if (start <= end) nowHour in start until end else nowHour >= start || nowHour < end
    }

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
    /** Capsule peek style: 0 = Full, 1 = Condensed (no body text),
     *  2 = Minimal (icon only). */
    var capsuleStyle: Int
        get() = prefs.getInt("capsule_style", 0)
        set(v) = prefs.edit().putInt("capsule_style", v).apply()
    /** How long a notification pop-up capsule stays visible (ms). */
    var capsuleDurationMs: Int
        get() = prefs.getInt("capsule_duration_ms", 4500)
        set(v) = prefs.edit().putInt("capsule_duration_ms", v).apply()
    /** Suppress the system heads-up popup so only our capsule shows.
     *  Needs WRITE_SECURE_SETTINGS granted (adb pm grant). */
    var suppressSystemHeadsUp: Boolean
        get() = prefs.getBoolean("suppress_system_heads_up", false)
        set(v) = prefs.edit().putBoolean("suppress_system_heads_up", v).apply()
    var showCalendar: Boolean
        get() = prefs.getBoolean("show_calendar", true)
        set(v) = prefs.edit().putBoolean("show_calendar", v).apply()
    var showAlarm: Boolean
        get() = prefs.getBoolean("show_alarm", true)
        set(v) = prefs.edit().putBoolean("show_alarm", v).apply()
    var showTimer: Boolean
        get() = prefs.getBoolean("show_timer", true)
        set(v) = prefs.edit().putBoolean("show_timer", v).apply()
    var showSoundMode: Boolean
        get() = prefs.getBoolean("show_sound_mode", true)
        set(v) = prefs.edit().putBoolean("show_sound_mode", v).apply()
    var showProgress: Boolean
        get() = prefs.getBoolean("show_progress", true)
        set(v) = prefs.edit().putBoolean("show_progress", v).apply()
    /** Packages excluded from the progress second pill (e.g. Syncthing,
     *  whose sync notification is always present). */
    var progressIgnoredPkgs: Set<String>
        get() = prefs.getStringSet("progress_ignored_pkgs", emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet("progress_ignored_pkgs", v).apply()
    /** Packages ever seen posting progress notifications (picker list). */
    var progressSeenPkgs: Set<String>
        get() = prefs.getStringSet("progress_seen_pkgs", emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet("progress_seen_pkgs", v).apply()
    var showNavigation: Boolean
        get() = prefs.getBoolean("show_navigation", true)
        set(v) = prefs.edit().putBoolean("show_navigation", v).apply()
    var showDeviceState: Boolean
        get() = prefs.getBoolean("show_device_state", true)
        set(v) = prefs.edit().putBoolean("show_device_state", v).apply()
    var hapticsEnabled: Boolean
        get() = prefs.getBoolean("haptics_enabled", true)
        set(v) = prefs.edit().putBoolean("haptics_enabled", v).apply()
    /** User-ordered compact categories, most important first; null =
     *  built-in order (DEFAULT_COMPACT_ORDER). When space is tight,
     *  lower items drop out of compact first. */
    var compactOrder: List<String>?
        get() = prefs.getString("compact_order", null)
            ?.split(',')?.filter { it.isNotBlank() }
        set(v) {
            val editor = prefs.edit()
            if (v == null) editor.remove("compact_order")
            else editor.putString("compact_order", v.joinToString(","))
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
    var autoCopyCodes: Boolean
        get() = prefs.getBoolean("auto_copy_codes", true)
        set(v) = prefs.edit().putBoolean("auto_copy_codes", v).apply()
    var showReply: Boolean
        get() = prefs.getBoolean("show_reply", true)
        set(v) = prefs.edit().putBoolean("show_reply", v).apply()
    var lightGlow: Boolean
        get() = prefs.getBoolean("light_glow", false)
        set(v) = prefs.edit().putBoolean("light_glow", v).apply()
    var groupNotifications: Boolean
        get() = prefs.getBoolean("group_notifications", true)
        set(v) = prefs.edit().putBoolean("group_notifications", v).apply()
    /** Show notifications that don't fit the compact pill as a tappable
     *  icon stack hanging below the pill's right end. */
    var sideNotificationStack: Boolean
        get() = prefs.getBoolean("side_notification_stack", false)
        set(v) = prefs.edit().putBoolean("side_notification_stack", v).apply()
    var mutedPackages: Set<String>
        get() = prefs.getStringSet("muted_packages", emptySet())?.toSet() ?: emptySet()
        set(v) = prefs.edit().putStringSet("muted_packages", v).apply()
    var notifAutoClearMinutes: Int
        get() = prefs.getInt("notif_auto_clear_minutes", 0).coerceIn(0, 120)
        set(v) = prefs.edit().putInt("notif_auto_clear_minutes", v.coerceIn(0, 120)).apply()
    var idleRotation: Boolean
        get() = prefs.getBoolean("idle_rotation", false)
        set(v) = prefs.edit().putBoolean("idle_rotation", v).apply()
    var idleKinds: Set<String>
        get() = prefs.getStringSet(
            "idle_kinds",
            setOf("clock", "date", "battery", "weather", "house")
        )?.toSet() ?: setOf("clock", "date", "battery", "weather", "house")
        set(v) = prefs.edit().putStringSet("idle_kinds", v).apply()
    var idleCycleSeconds: Int
        get() = prefs.getInt("idle_cycle_seconds", 6).coerceIn(3, 30)
        set(v) = prefs.edit().putInt("idle_cycle_seconds", v.coerceIn(3, 30)).apply()
    /** House status from Walker Info (which gets it from Home Assistant). */
    var showWalkerInfo: Boolean
        get() = prefs.getBoolean("show_walker_info", true)
        set(v) = prefs.edit().putBoolean("show_walker_info", v).apply()
    var hideInOwnApp: Boolean
        get() = prefs.getBoolean("hide_in_own_app", true)
        set(v) = prefs.edit().putBoolean("hide_in_own_app", v).apply()
    var showConnectivity: Boolean
        get() = prefs.getBoolean("show_connectivity", true)
        set(v) = prefs.edit().putBoolean("show_connectivity", v).apply()
    /** Spread compact cells evenly across each side of the camera instead
     *  of clustering them next to the camera. */
    var spreadCompactIcons: Boolean
        get() = prefs.getBoolean("spread_compact_icons", true)
        set(v) = prefs.edit().putBoolean("spread_compact_icons", v).apply()
    /** Fixed compact pill width in dp (clamped to the screen in the
     *  host spec); the pill no longer resizes with content. */
    var compactWidthDp: Int
        get() = prefs.getInt("compact_width_dp", 344)
        set(v) = prefs.edit().putInt("compact_width_dp", v).apply()
    var hideStatusIcons: Boolean
        get() = prefs.getBoolean("hide_status_icons", false)
        set(v) = prefs.edit().putBoolean("hide_status_icons", v).apply()
    /** Hide status-bar icons whenever the island is visible (not just
     *  while expanded), restoring them while the shade is open. */
    var hideStatusIconsAlways: Boolean
        get() = prefs.getBoolean("hide_status_icons_always", false)
        set(v) = prefs.edit().putBoolean("hide_status_icons_always", v).apply()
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
