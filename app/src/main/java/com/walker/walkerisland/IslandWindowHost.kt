package com.walker.walkerisland

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

/** Camera geometry in pixels, measured from the display cutout.
 *  camHeightPx is the *effective* camera diameter: the cutout bounding
 *  rect's height spans the whole status strip on punch-hole displays
 *  (e.g. 173px tall vs an 84px camera circle on Pixel 9), so the smaller
 *  of width/height is the honest diameter proxy. camCenterYPx is the
 *  rect centre, used to vertically centre the pill on the camera. */
/** Extra window padding (dp) around the pill when the light glow is on, so the shadow is not clipped. */
internal const val GLOW_PAD_DP = 12f

data class IslandSpec(
    val camCenterXPx: Int,
    val camCenterYPx: Int,
    val camWidthPx: Int,
    val camHeightPx: Int,
    val camTopPx: Int,
    val screenWidthPx: Int,
    val density: Float,
    /** Fixed compact pill width (dp), clamped to the screen at measure time. */
    val compactWidthDp: Float = 344f,
    /** Soft light glow around the pill (adds [GLOW_PAD_DP] of window padding on every side). */
    val lightGlow: Boolean = false
) {
    fun dp(value: Float): Int = (value * density).toInt()
    val camWidthDp: Float get() = camWidthPx / density
    val camHeightDp: Float get() = max(camHeightPx, dp(24f)) / density
}

/** Hard cap on compact items shown at once (and on total compact
 *  cells, since items are single-cell today). The width budget below
 *  can still drop items sooner on narrow screens. */
const val MAX_COMPACT_ITEMS = 6

/** Compact-stage selection, shared by host (width) and UI (cells):
 *  pinned items first (next to the camera), then by priority (or the
 *  user's compact order), up to [MAX_COMPACT_ITEMS] items/cells, and
 *  only while the symmetric layout (lead/trail spacers mirroring the
 *  narrower side) fits [fixedWidthDp] — items that don't fit are
 *  skipped (later, narrower ones may still fit) so the pill shows
 *  fewer readable cells instead of clipping icons at the edge. The
 *  first item is always admitted. */
fun compactSelection(
    items: Collection<IslandItem>,
    fixedWidthDp: Float = Float.MAX_VALUE,
    order: List<String>? = null,
    fontScale: Float = 1f,
    camWidthDp: Float = 42f,
    spread: Boolean = true
): List<IslandItem> {
    // Pinned tier first (beside the camera), then active progress (a
    // running download should always surface), then user order if set
    // (unlisted categories last), then built-in effective priority.
    val sorted = items.sortedWith(
        compareBy<IslandItem> {
            if (it.pinned) 0 else if (it.compactCategory() == "progress") 1 else 2
        }
            .thenBy { item ->
                if (order == null) item.effectivePriority
                else {
                    val idx = order.indexOf(item.compactCategory())
                    if (idx >= 0) idx else order.size
                }
            }
            .thenBy { it.effectivePriority }
    )
    var cells = 0
    val out = mutableListOf<IslandItem>()
    for (item in sorted) {
        if (item.compact.isEmpty()) continue // e.g. house: peek/expand only
        val itemCells = item.compact.size.coerceAtLeast(1)
        if (out.isNotEmpty()) {
            if (out.size + 1 > MAX_COMPACT_ITEMS ||
                cells + itemCells > MAX_COMPACT_ITEMS
            ) continue
            val layout = compactLayout(out + item, camWidthDp, fontScale, fixedWidthDp, spread)
            val fits = if (spread) {
                // Each side has its own fixed half of the pill; only that
                // side's own width matters (no mirrored slack needed).
                layout.leftEstDp <= layout.sideWidthDp &&
                    layout.rightEstDp <= layout.sideWidthDp
            } else {
                val required = 20f + layout.leadSpacerDp + layout.leftEstDp + camWidthDp +
                    layout.rightEstDp + layout.trailSpacerDp
                required <= fixedWidthDp
            }
            if (!fits) continue
        }
        out += item
        cells += itemCells
        if (cells >= MAX_COMPACT_ITEMS || out.size >= MAX_COMPACT_ITEMS) break
    }
    return out
}

const val MAX_SIDE_STACK_ITEMS = 5

/** Individual notifications not represented by the selected compact
 *  items (summed over their representations). */
fun notificationOverflowCount(reps: List<NotificationRep>, selectedKeys: Set<String>): Int =
    reps.filter { it.itemKey !in selectedKeys }.sumOf { it.count }

/** Overflow representations, newest first, capped at [max]. */
fun hiddenNotificationReps(
    reps: List<NotificationRep>,
    selectedKeys: Set<String>,
    max: Int
): List<NotificationRep> =
    reps.filter { it.itemKey !in selectedKeys }.sortedByDescending { it.timeMs }.take(max)

/** The synthetic "+N" overflow cell, or null when nothing overflows. */
fun overflowCellFor(count: Int): CompactCell? =
    if (count > 0) CompactCell(NOTIFICATION_OVERFLOW_CELL_KEY, text = "+$count") else null

enum class OverflowPlacement { LEFT, RIGHT, NONE }

/** Where the overflow cell fits: in spread mode prefer the right side,
 *  then the left; in legacy mode the right end if the outer slack
 *  absorbs it. NONE = don't show it this frame. Shared by the UI row
 *  and the tap hit-mapping so they always agree. */
fun overflowPlacement(
    cell: CompactCell,
    layout: CompactLayout,
    spread: Boolean,
    fontScale: Float
): OverflowPlacement {
    val w = cell.estimatedWidthDp(fontScale)
    return if (spread) {
        when {
            layout.rightEstDp + w <= layout.sideWidthDp -> OverflowPlacement.RIGHT
            layout.leftEstDp + w <= layout.sideWidthDp -> OverflowPlacement.LEFT
            else -> OverflowPlacement.NONE
        }
    } else {
        if (layout.outerSpacerDp * 2f >= w) OverflowPlacement.RIGHT else OverflowPlacement.NONE
    }
}

/** Fixed-width compact layout: dynamic cells split across both sides
 *  of the camera gap minimising estimated imbalance; lead/trail
 *  spacers mirror the narrower side and outer spacers split the
 *  remaining fixed-width slack equally, so both pill sides are equal
 *  around the centred camera. Shared by the UI row and tap hit-mapping
 *  in the touch window. Row padding is 10dp each side. */
data class CompactLayout(
    val leftDyn: List<CompactCell>,
    val rightDyn: List<CompactCell>,
    val leftEstDp: Float,
    val rightEstDp: Float,
    val leadSpacerDp: Float,
    val trailSpacerDp: Float,
    val outerSpacerDp: Float,
    /** Width available on each side of the camera (inside the 10dp edge
     *  padding), used to spread cells evenly in spread mode. */
    val sideWidthDp: Float = 0f
)

fun compactLayout(
    selected: List<IslandItem>,
    camWidthDp: Float,
    fontScale: Float = 1f,
    fixedWidthDp: Float = 344f,
    spread: Boolean = false
): CompactLayout {
    val pinnedCells = selected.filter { it.pinned }.flatMap { it.compact }
    val dynCells = selected.filter { !it.pinned }.flatMap { it.compact }
    val pinnedEst = pinnedCells.fold(0f) { acc, c -> acc + c.estimatedWidthDp(fontScale) }
    val dynEsts = dynCells.map { it.estimatedWidthDp(fontScale) }
    val sideWidth = ((fixedWidthDp - 20f - camWidthDp) / 2f).coerceAtLeast(0f)
    var leftDyn: List<CompactCell>
    var rightDyn: List<CompactCell>
    if (spread && dynCells.size <= 12) {
        // Spread mode: pinned cells sit on the left, so pick the subset of
        // dynamic cells for the left that keeps both halves within their
        // half-width (when possible), preferring the most even split.
        // Contiguous splitting can fail needlessly: a wide first dynamic
        // item (weather) overflows the left while a narrower later one
        // (connectivity) fits there and the wide one fits on the right.
        val n = dynCells.size
        var bestMask = 0
        var bestMetric = Float.MAX_VALUE
        for (mask in 0 until (1 shl n)) {
            var l = pinnedEst
            var r = 0f
            for (i in 0 until n) {
                if ((mask shr i) and 1 == 1) l += dynEsts[i] else r += dynEsts[i]
            }
            val fits = l <= sideWidth && r <= sideWidth
            val metric = if (fits) kotlin.math.abs(l - r) else 1e9f + maxOf(l, r)
            if (metric < bestMetric) {
                bestMetric = metric
                bestMask = mask
            }
        }
        leftDyn = dynCells.filterIndexed { i, _ -> (bestMask shr i) and 1 == 1 }
        rightDyn = dynCells.filterIndexed { i, _ -> (bestMask shr i) and 1 != 1 }
    } else {
        var bestK = 0
        var bestDiff = Float.MAX_VALUE
        for (k in 0..dynEsts.size) {
            val left = pinnedEst + dynEsts.take(k).fold(0f) { acc, e -> acc + e }
            val right = dynEsts.drop(k).fold(0f) { acc, e -> acc + e }
            val d = left - right
            val diff = if (d < 0) -d else d
            if (diff < bestDiff) {
                bestDiff = diff
                bestK = k
            }
        }
        leftDyn = dynCells.take(bestK)
        rightDyn = dynCells.drop(bestK)
    }
    val leftEst = pinnedEst + leftDyn.fold(0f) { acc, c -> acc + c.estimatedWidthDp(fontScale) }
    val rightEst = rightDyn.fold(0f) { acc, c -> acc + c.estimatedWidthDp(fontScale) }
    // 12dp slack on each side so rendered content wider than the
    // estimate never clips at the pill's rounded edge; outer spacers
    // split whatever fixed-width slack remains, equally.
    val lead = maxOf(0f, rightEst - leftEst) + 12f
    val trail = maxOf(0f, leftEst - rightEst) + 12f
    val outer = maxOf(
        0f,
        (fixedWidthDp - (20f + lead + leftEst + camWidthDp + rightEst + trail)) / 2f
    )
    return CompactLayout(
        leftDyn = leftDyn,
        rightDyn = rightDyn,
        leftEstDp = leftEst,
        rightEstDp = rightEst,
        leadSpacerDp = lead,
        trailSpacerDp = trail,
        outerSpacerDp = outer,
        sideWidthDp = sideWidth
    )
}

/** Compact admission fits against the fixed pill width directly
 *  (see compactSelection); no separate budget helper needed. */

/** Owns the overlay window: one ComposeView in a TYPE_APPLICATION_OVERLAY
 *  window whose width follows the island stage and stays centred on the
 *  camera cutout. The host (accessibility service) starts/stops it. */
class IslandWindowHost(
    private val context: Context,
    private val controller: IslandController,
    private val settings: IslandSettings,
    private val notificationReps: StateFlow<List<NotificationRep>>,
    private val allListFocus: MutableStateFlow<String?>
) : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    private val windowManager = context.getSystemService(WindowManager::class.java)

    private val fontScale: Float
        get() = context.resources.configuration.fontScale

    val spec = MutableStateFlow(computeSpec())
    val compactHeightDp = MutableStateFlow(settings.compactHeightDp)
    val islandOpacityPct = MutableStateFlow(settings.islandOpacityPct)
    val capsuleStyle = MutableStateFlow(settings.capsuleStyle)
    val compactOrder = MutableStateFlow(settings.compactOrder)
    val spreadCompactIcons = MutableStateFlow(settings.spreadCompactIcons)

    private var composeView: ComposeView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var touchView: ComposeView? = null
    private var touchParams: WindowManager.LayoutParams? = null
    private var capsuleView: ComposeView? = null
    private var capsuleParams: WindowManager.LayoutParams? = null
    private val capsuleState = MutableStateFlow<CapsuleNotification?>(null)
    private val capsuleQueue = ArrayDeque<CapsuleNotification>()
    private var capsuleJob: Job? = null
    private var progressPillView: ComposeView? = null
    private var progressPillParams: WindowManager.LayoutParams? = null
    private val progressPillState = MutableStateFlow<ProgressPillUi?>(null)
    private var sideStackView: ComposeView? = null
    private var sideStackParams: WindowManager.LayoutParams? = null
    private val sideStackState = MutableStateFlow<SideStackUi?>(null)
    @Volatile private var showing = false

    init {
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    fun computeSpec(): IslandSpec {
        val density = context.resources.displayMetrics.density
        return runCatching {
            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            val cutout = metrics.windowInsets.getDisplayCutout()
            val rect = cutout?.boundingRects?.firstOrNull()
            if (rect != null) {
                IslandSpec(
                    camCenterXPx = rect.centerX(),
                    camCenterYPx = rect.centerY(),
                    camWidthPx = rect.width(),
                    camHeightPx = minOf(rect.width(), rect.height()),
                    camTopPx = rect.top,
                    screenWidthPx = bounds.width(),
                    density = density,
                    compactWidthDp = minOf(
                        settings.compactWidthDp.toFloat(), bounds.width() / density - 24f
                    )
                )
            } else {
                val statusTop = metrics.windowInsets
                    .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                IslandSpec(
                    camCenterXPx = bounds.width() / 2,
                    camCenterYPx = statusTop + (14 * density).toInt(),
                    camWidthPx = (110 * density).toInt(),
                    camHeightPx = (28 * density).toInt(),
                    camTopPx = statusTop,
                    screenWidthPx = bounds.width(),
                    density = density,
                    compactWidthDp = minOf(
                        settings.compactWidthDp.toFloat(), bounds.width() / density - 24f
                    )
                )
            }
        }.getOrDefault(
            IslandSpec(
                camCenterXPx = (context.resources.displayMetrics.widthPixels) / 2,
                camCenterYPx = (42 * density).toInt(),
                camWidthPx = (110 * density).toInt(),
                camHeightPx = (28 * density).toInt(),
                camTopPx = (28 * density).toInt(),
                screenWidthPx = context.resources.displayMetrics.widthPixels,
                density = density,
                compactWidthDp = minOf(
                    settings.compactWidthDp.toFloat(),
                    context.resources.displayMetrics.widthPixels / density - 24f
                )
            )
        ).copy(lightGlow = settings.lightGlow)
    }

    fun start() {
        if (showing) return
        spec.value = computeSpec()
        val view = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@IslandWindowHost)
            setViewTreeSavedStateRegistryOwner(this@IslandWindowHost)
            setViewTreeViewModelStoreOwner(this@IslandWindowHost)
            setContent {
                androidx.compose.material3.MaterialTheme(
                    colorScheme = androidx.compose.material3.darkColorScheme()
                ) {
                    IslandRoot(
                        controller = controller,
                        spec = spec,
                        compactHeightDp = compactHeightDp,
                        opacityPct = islandOpacityPct,
                        compactOrder = compactOrder,
                        spreadCompactIcons = spreadCompactIcons,
                        notificationReps = notificationReps,
                        onOpenItem = { item -> openItemTarget(item) },
                        onOpenSettings = { openSettings() }
                    )
                }
            }
        }
        val s = spec.value
        val widthPx = widthForStage(controller.stage.value, s)
        val params = WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = xForWidth(widthPx, s)
            y = yForSpec(s, compactHeightPx(s))
        }
        layoutParams = params
        composeView = view
        runCatching { windowManager.addView(view, params) }
            .onFailure { android.util.Log.w("WalkerIsland", "addView failed: ${it.message}") }
        // Touch window: an accessibility-overlay window floating above the
        // status bar, covering exactly the compact/line pill. Taps in the
        // status-bar strip itself never reach the application-overlay draw
        // window (SystemUI eats them), so without this the most natural tap
        // target — the pill's centre, over the camera — would be dead.
        // Visible only in Compact/Line; hidden when Expanded so the draw
        // window's own buttons receive touches.
        val tView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@IslandWindowHost)
            setViewTreeSavedStateRegistryOwner(this@IslandWindowHost)
            setViewTreeViewModelStoreOwner(this@IslandWindowHost)
            setContent {
                Box(
                    Modifier.fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onLongPress = {
                                    openSettings()
                                },
                                onTap = { offset ->
                                    controller.touchActivity()
                                    handlePillTap(offset.x)
                                }
                            )
                        }
                        .pointerInput(Unit) {
                            var totalDrag = 0f
                            detectVerticalDragGestures(
                                onDragStart = { totalDrag = 0f },
                                onVerticalDrag = { change, amount ->
                                    totalDrag += amount
                                    change.consume()
                                },
                                onDragEnd = {
                                    if (totalDrag > 60f) controller.expandFocusedOrTop()
                                }
                            )
                        }
                        .pointerInput(Unit) {
                            var totalSlide = 0f
                            var stepped = 0f
                            detectHorizontalDragGestures(
                                onDragStart = { totalSlide = 0f; stepped = 0f },
                                onHorizontalDrag = { change, amount ->
                                    totalSlide += amount
                                    change.consume()
                                    if (!MediaControlBus.hasMedia) {
                                        stepped += amount
                                        val am = context.getSystemService(
                                            android.media.AudioManager::class.java
                                        )
                                        while (stepped > 70f) {
                                            android.util.Log.d("WalkerIsland", "slide volume raise")
                                            runCatching {
                                                am?.adjustStreamVolume(
                                                    android.media.AudioManager.STREAM_MUSIC,
                                                    android.media.AudioManager.ADJUST_RAISE,
                                                    android.media.AudioManager.FLAG_SHOW_UI
                                                )
                                            }
                                            stepped -= 70f
                                        }
                                        while (stepped < -70f) {
                                            android.util.Log.d("WalkerIsland", "slide volume lower")
                                            runCatching {
                                                am?.adjustStreamVolume(
                                                    android.media.AudioManager.STREAM_MUSIC,
                                                    android.media.AudioManager.ADJUST_LOWER,
                                                    android.media.AudioManager.FLAG_SHOW_UI
                                                )
                                            }
                                            stepped += 70f
                                        }
                                    }
                                },
                                onDragEnd = {
                                    controller.touchActivity()
                                    if (MediaControlBus.hasMedia) {
                                        when {
                                            totalSlide > 60f -> MediaControlBus.skipNext?.invoke()
                                            totalSlide < -60f -> MediaControlBus.skipPrevious?.invoke()
                                        }
                                    }
                                }
                            )
                        }
                )
            }
        }
        val tParams = WindowManager.LayoutParams(
            widthPx,
            compactHeightPx(s),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = xForWidth(widthPx, s)
            y = yForSpec(s, compactHeightPx(s))
        }
        touchView = tView
        touchParams = tParams
        runCatching { windowManager.addView(tView, tParams) }
            .onFailure { android.util.Log.w("WalkerIsland", "touch window addView failed: ${it.message}") }
        // Visible in every non-hidden stage: in Expanded it shrinks to
        // the camera-row strip (compact height) so taps on the camera
        // hole itself still register (draw-window hole taps fall through).
        tView.visibility = if (controller.stage.value == IslandStage.Hidden) {
            View.GONE
        } else {
            View.VISIBLE
        }
        // Lower capsule window: transient notification popups below the
        // island pill (queued, a few seconds each, tap opens). Separate
        // TYPE_APPLICATION_OVERLAY window, heads-up style.
        val cView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@IslandWindowHost)
            setViewTreeSavedStateRegistryOwner(this@IslandWindowHost)
            setViewTreeViewModelStoreOwner(this@IslandWindowHost)
            setContent {
                androidx.compose.material3.MaterialTheme(
                    colorScheme = androidx.compose.material3.darkColorScheme()
                ) {
                    NotificationCapsuleContent(
                        state = capsuleState,
                        opacityPct = islandOpacityPct,
                        stylePct = capsuleStyle,
                        onTap = { dismissCurrentCapsule(open = true) }
                    )
                }
            }
        }
        val cWidth = capsuleWidthPx(s)
        val cParams = WindowManager.LayoutParams(
            cWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = xForWidth(cWidth, s)
            y = capsuleY(s)
        }
        capsuleView = cView
        capsuleParams = cParams
        runCatching { windowManager.addView(cView, cParams) }
            .onFailure { android.util.Log.w("WalkerIsland", "capsule addView failed: ${it.message}") }
        cView.visibility = View.GONE
        // Download second pill: progress line below the main pill while
        // a download is active (hidden while a capsule shows or the
        // island is expanded/hidden).
        val pView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@IslandWindowHost)
            setViewTreeSavedStateRegistryOwner(this@IslandWindowHost)
            setViewTreeViewModelStoreOwner(this@IslandWindowHost)
            setContent {
                androidx.compose.material3.MaterialTheme(
                    colorScheme = androidx.compose.material3.darkColorScheme()
                ) {
                    ProgressPillContent(
                        state = progressPillState,
                        opacityPct = islandOpacityPct,
                        onTap = { onProgressPillTap() }
                    )
                }
            }
        }
        val pWidth = s.dp(s.compactWidthDp)
        val pParams = WindowManager.LayoutParams(
            pWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = xForWidth(pWidth, s)
            y = progressPillY(s)
        }
        progressPillView = pView
        progressPillParams = pParams
        runCatching { windowManager.addView(pView, pParams) }
            .onFailure { android.util.Log.w("WalkerIsland", "progress pill addView failed: ${it.message}") }
        pView.visibility = View.GONE
        // Side stack: icons of notifications that don't fit the compact
        // pill, hanging below the pill's right end (opt-in; hidden while
        // a capsule or the progress pill occupies that space).
        val stView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@IslandWindowHost)
            setViewTreeSavedStateRegistryOwner(this@IslandWindowHost)
            setViewTreeViewModelStoreOwner(this@IslandWindowHost)
            setContent {
                androidx.compose.material3.MaterialTheme(
                    colorScheme = androidx.compose.material3.darkColorScheme()
                ) {
                    SideStackContent(
                        state = sideStackState,
                        opacityPct = islandOpacityPct,
                        onRepTap = { onSideRepTap(it) },
                        onOverflowTap = { onSideOverflowTap() }
                    )
                }
            }
        }
        val stWidth = s.dp(52f)
        val stParams = WindowManager.LayoutParams(
            stWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = xForWidth(stWidth, s)
            y = progressPillY(s)
        }
        sideStackView = stView
        sideStackParams = stParams
        runCatching { windowManager.addView(stView, stParams) }
            .onFailure { android.util.Log.w("WalkerIsland", "side stack addView failed: ${it.message}") }
        stView.visibility = View.GONE
        view.visibility = if (controller.stage.value == IslandStage.Hidden) View.GONE else View.VISIBLE
        showing = true
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        scope.launch {
            controller.stage.collect { applyLayout() }
        }
        scope.launch {
            controller.items.collect { applyLayout() }
        }
        scope.launch {
            notificationReps.collect { applySideStackLayout() }
        }
    }

    fun stop() {
        if (!showing) return
        showing = false
        composeView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        touchView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        capsuleJob?.cancel()
        capsuleJob = null
        capsuleQueue.clear()
        capsuleState.value = null
        capsuleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        capsuleView = null
        capsuleParams = null
        progressPillState.value = null
        progressPillView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        progressPillView = null
        progressPillParams = null
        sideStackState.value = null
        sideStackView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        sideStackView = null
        sideStackParams = null
        composeView = null
        touchView = null
        touchParams = null
        layoutParams = null
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        scope.cancel()
    }

    fun refreshSpec() {
        spec.value = computeSpec()
        compactHeightDp.value = settings.compactHeightDp
        islandOpacityPct.value = settings.islandOpacityPct
        capsuleStyle.value = settings.capsuleStyle
        compactOrder.value = settings.compactOrder
        spreadCompactIcons.value = settings.spreadCompactIcons
        applyLayout()
    }

    /** Pill top Y: vertically centred on the camera centre for the given
     *  pill height, plus the user's vertical nudge. */
    private fun yForSpec(s: IslandSpec, heightPx: Int): Int {
        val base = s.camCenterYPx - heightPx / 2 + s.dp(settings.camOffsetYDp.toFloat())
        // Glow padding sits above the pill inside the window; shift the window up by it so the pill
        // itself stays centred on the camera (negative y is fine with FLAG_LAYOUT_NO_LIMITS).
        return if (s.lightGlow) base - (GLOW_PAD_DP * s.density).toInt() else max(0, base)
    }

    private fun xForWidth(widthPx: Int, s: IslandSpec): Int {
        val centered = s.camCenterXPx - widthPx / 2 + s.dp(settings.camOffsetXDp.toFloat())
        return centered.coerceIn(0, max(0, s.screenWidthPx - widthPx))
    }

    private fun widthForStage(stage: IslandStage, s: IslandSpec): Int {
        val items = controller.items.value.values
        val widthDp = when (stage) {
            IslandStage.Hidden -> s.camWidthDp
            // Fixed width (clamped to the screen in the spec): the pill
            // never resizes with content; spacers inside absorb slack.
            IslandStage.Compact -> s.compactWidthDp
            IslandStage.Line -> min(360f, s.screenWidthPx / s.density - 24f)
            IslandStage.Expanded -> min(368f, s.screenWidthPx / s.density - 24f)
        }
        val base = s.dp(widthDp.coerceAtLeast(s.camWidthDp))
        return if (s.lightGlow) base + 2 * (GLOW_PAD_DP * s.density).toInt() else base
    }

    private fun applyLayout() {
        val view = composeView ?: return
        if (!showing) return
        val s = spec.value
        val stage = controller.stage.value
        val params = layoutParams ?: return
        val widthPx = widthForStage(stage, s)
        params.width = widthPx
        params.x = xForWidth(widthPx, s)
        params.y = yForSpec(s, compactHeightPx(s))
        view.visibility = if (stage == IslandStage.Hidden) View.GONE else View.VISIBLE
        runCatching { windowManager.updateViewLayout(view, params) }
        // Keep the touch window glued to the pill in Compact/Line only.
        val tView = touchView
        val tParams = touchParams
        if (tView != null && tParams != null) {
            tParams.width = widthPx
            tParams.height = compactHeightPx(s)
            tParams.x = params.x
            tParams.y = params.y
            tView.visibility = if (stage == IslandStage.Hidden) View.GONE else View.VISIBLE
            runCatching { windowManager.updateViewLayout(tView, tParams) }
        }
        // Capsule: keep it glued below the pill; suspend it (re-queue at
        // front) while Expanded so it never covers the expanded card,
        // resume the queue on any other stage.
        if (stage == IslandStage.Expanded) {
            val current = capsuleState.value
            if (current != null) {
                capsuleJob?.cancel()
                capsuleJob = null
                capsuleQueue.addFirst(current)
                capsuleState.value = null
                capsuleView?.visibility = View.GONE
            }
        } else if (capsuleState.value == null) {
            showNextCapsule()
        }
        applyCapsuleLayout()
        applyProgressPillLayout()
        applySideStackLayout()
    }

    private fun compactHeightPx(s: IslandSpec): Int {
        val autoPx = max(s.camHeightPx + s.dp(14f), s.dp(46f))
        val pref = settings.compactHeightDp
        return if (pref != 0) max(autoPx + s.dp(pref.toFloat()), s.dp(28f)) else autoPx
    }

    // --- Lower notification capsule (queue of transient popups) ---

    fun showCapsule(capsule: CapsuleNotification) {
        if (!showing) return
        scope.launch {
            if (controller.suppressed) return@launch
            val current = capsuleState.value
            if (current?.key == capsule.key) {
                capsuleState.value = capsule
                restartCapsuleTimer()
                return@launch
            }
            capsuleQueue.removeAll { it.key == capsule.key }
            capsuleQueue.addLast(capsule)
            while (capsuleQueue.size > MAX_QUEUED_CAPSULES) capsuleQueue.removeFirst()
            if (current == null) showNextCapsule()
        }
    }

    fun dismissCapsule(key: String) {
        scope.launch {
            capsuleQueue.removeAll { it.key == key }
            if (capsuleState.value?.key == key) dismissCurrentCapsule(open = false)
        }
    }

    private fun showNextCapsule() {
        if (controller.stage.value == IslandStage.Expanded) return
        val next = capsuleQueue.removeFirstOrNull() ?: return
        capsuleState.value = next
        capsuleView?.visibility = View.VISIBLE
        buzz(8)
        applyCapsuleLayout()
        applyProgressPillLayout()
        restartCapsuleTimer()
    }

    private fun dismissCurrentCapsule(open: Boolean) {
        val current = capsuleState.value ?: return
        capsuleJob?.cancel()
        capsuleJob = null
        capsuleState.value = null
        capsuleView?.visibility = View.GONE
        if (open) runCatching { current.onTap() }
        showNextCapsule()
        applyProgressPillLayout()
    }

    private fun restartCapsuleTimer() {
        capsuleJob?.cancel()
        capsuleJob = scope.launch {
            // Long messages get extra reading time (+1s per ~180 chars,
            // capped at 30s total) on top of the configured duration.
            val base = settings.capsuleDurationMs.toLong().coerceIn(1_000L, 30_000L)
            val extra = ((capsuleState.value?.text?.length ?: 0) / 180) * 1_000L
            delay(minOf(base + extra, 30_000L))
            dismissCurrentCapsule(open = false)
        }
    }

    private fun applyCapsuleLayout() {
        val cView = capsuleView ?: return
        val cParams = capsuleParams ?: return
        if (!showing) return
        val s = spec.value
        val w = capsuleWidthPx(s)
        cParams.width = w
        cParams.x = xForWidth(w, s)
        cParams.y = capsuleY(s)
        runCatching { windowManager.updateViewLayout(cView, cParams) }
    }

    private fun capsuleWidthPx(s: IslandSpec): Int =
        s.dp(min(360f, s.screenWidthPx / s.density - 24f))

    /** Capsule top Y: just below the island pill. */
    private fun capsuleY(s: IslandSpec): Int =
        yForSpec(s, compactHeightPx(s)) + compactHeightPx(s) + s.dp(10f)

    private companion object {
        const val MAX_QUEUED_CAPSULES = 5
    }

    private fun buzz(ms: Long) {
        if (!settings.hapticsEnabled) return
        runCatching {
            val vm = context.getSystemService(VibratorManager::class.java)
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        }
    }

    // --- Download second pill (below the main pill while active) ---

    fun showProgressPill(ui: ProgressPillUi) {
        if (!showing) return
        val wasShowing = progressPillState.value != null
        progressPillState.value = ui
        if (!wasShowing) buzz(6)
        applyProgressPillLayout()
    }

    fun hideProgressPill() {
        progressPillState.value = null
        progressPillView?.visibility = View.GONE
    }

    private fun onProgressPillTap() {
        val entry = controller.items.value.entries
            .firstOrNull { it.value.key == "progress" }
        if (entry != null && entry.value.expanded != null) {
            controller.expand(entry.key)
        }
    }

    private fun applyProgressPillLayout() {
        val pView = progressPillView ?: return
        val pParams = progressPillParams ?: return
        if (!showing) return
        val s = spec.value
        val stage = controller.stage.value
        val visible = progressPillState.value != null &&
            capsuleState.value == null &&
            (stage == IslandStage.Compact || stage == IslandStage.Line)
        pView.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            applySideStackLayout()
            return
        }
        val w = s.dp(s.compactWidthDp)
        pParams.width = w
        pParams.x = xForWidth(w, s)
        pParams.y = progressPillY(s)
        runCatching { windowManager.updateViewLayout(pView, pParams) }
        applySideStackLayout()
    }

    private fun progressPillY(s: IslandSpec): Int =
        yForSpec(s, compactHeightPx(s)) + compactHeightPx(s) + s.dp(8f)

    private fun computeSideStack(): SideStackUi? {
        if (!settings.sideNotificationStack) return null
        if (controller.stage.value != IslandStage.Compact) return null
        val s = spec.value
        val selected = compactSelection(
            controller.items.value.values, s.compactWidthDp, settings.compactOrder,
            fontScale, s.camWidthDp, settings.spreadCompactIcons
        )
        val selectedKeys = selected.map { it.key }.toSet()
        val hidden = hiddenNotificationReps(
            notificationReps.value, selectedKeys, MAX_SIDE_STACK_ITEMS
        )
        if (hidden.isEmpty()) return null
        return SideStackUi(hidden, notificationOverflowCount(notificationReps.value, selectedKeys))
    }

    private fun applySideStackLayout() {
        val v = sideStackView ?: return
        val p = sideStackParams ?: return
        if (!showing) return
        val s = spec.value
        // Capsule / progress pill already occupy the below-pill space.
        val blocked = capsuleState.value != null || progressPillState.value != null
        val ui = if (blocked) null else computeSideStack()
        sideStackState.value = ui
        v.visibility = if (ui != null) View.VISIBLE else View.GONE
        if (ui == null) return
        val widthPx = s.dp(52f)
        val pillWidthPx = widthForStage(IslandStage.Compact, s)
        val glowInset = if (s.lightGlow) (GLOW_PAD_DP * s.density).toInt() else 0
        val pillRightPx = (layoutParams?.x ?: xForWidth(pillWidthPx, s)) + pillWidthPx - glowInset
        p.width = widthPx
        p.x = (pillRightPx - widthPx).coerceIn(0, max(0, s.screenWidthPx - widthPx))
        p.y = yForSpec(s, compactHeightPx(s)) + compactHeightPx(s) + s.dp(8f)
        runCatching { windowManager.updateViewLayout(v, p) }
    }

    private fun onSideRepTap(rep: NotificationRep) {
        val item = controller.items.value[rep.itemKey]
        if (item?.expanded != null) {
            controller.expand(rep.itemKey)
        } else {
            // Tracked but unpublished (capsule mode): open the all-list
            // with this notification pre-expanded.
            allListFocus.value = rep.primarySbnKey
            controller.expand(ALL_NOTIFICATIONS_ITEM_KEY)
        }
    }

    private fun onSideOverflowTap() {
        allListFocus.value = null
        controller.expand(ALL_NOTIFICATIONS_ITEM_KEY)
    }

    /** Compact taps hit the tapped cell's item directly (tap 🗓 to open
     *  Today's list, tap ☀️ for weather, …); taps on the camera gap,
     *  padding, or outside Compact fall back to the top item. Segment
     *  boundaries use the same estimates as the symmetric layout. */
    private fun handlePillTap(xPx: Float) {
        when (controller.stage.value) {
            IslandStage.Expanded -> {
                controller.collapse()
                return
            }
            IslandStage.Compact -> Unit
            else -> {
                controller.expandFocusedOrTop()
                return
            }
        }
        // Taps centred on the camera hole itself always mean the old
        // top-item pop-up, regardless of estimated segment drift.
        run {
            val s0 = spec.value
            val relCentreDp = (s0.camCenterXPx - (touchParams?.x ?: 0)) / s0.density.toFloat()
            val dx = xPx / s0.density - relCentreDp
            android.util.Log.d(
                "WalkerIsland",
                "pill tap stage=${controller.stage.value} xPx=$xPx dx=$dx"
            )
            if (dx > -20f && dx < 20f) {
                controller.expandTopForHoleTap()
                return
            }
        }
        val s = spec.value
        val selected = compactSelection(
            controller.items.value.values, s.compactWidthDp, settings.compactOrder,
            fontScale, s.camWidthDp, settings.spreadCompactIcons
        )
        if (selected.isEmpty()) return
        val layout = compactLayout(selected, s.camWidthDp, fontScale, s.compactWidthDp, settings.spreadCompactIcons)
        val overflowCount = notificationOverflowCount(
            notificationReps.value, selected.map { it.key }.toSet()
        )
        val overflowCell = overflowCellFor(overflowCount)
        val overflowPlc = if (overflowCell != null) {
            overflowPlacement(overflowCell, layout, settings.spreadCompactIcons, fontScale)
        } else OverflowPlacement.NONE
        // Local dummy item purely so the overflow cell can ride along in
        // the pair lists; a hit on it is recognised by reference below.
        val overflowItem = IslandItem(
            key = ALL_NOTIFICATIONS_ITEM_KEY,
            compact = listOfNotNull(overflowCell)
        )
        val overflowPair: Pair<IslandItem, CompactCell>? =
            if (overflowCell != null && overflowPlc != OverflowPlacement.NONE) {
                overflowItem to overflowCell
            } else null
        val xDp = xPx / s.density
        val pinnedItems = selected.filter { it.pinned }
        val dynItems = selected.filter { !it.pinned }
        val dynPairs = dynItems.flatMap { item -> item.compact.map { item to it } }
        val pinnedPairs = pinnedItems.flatMap { item -> item.compact.map { item to it } }
        val leftKeys = layout.leftDyn.map { it.key }.toSet()
        val leftPairs = dynPairs.filter { it.second.key in leftKeys }
        val rightPairs = dynPairs.filter { it.second.key !in leftKeys }
        val target: IslandItem? = if (settings.spreadCompactIcons) {
            // Mirrors CompactRow's spread layout: each side spans from the
            // 10dp inner edge to the camera gap, cells separated by equal
            // weighted gaps.
            val gapLeft = 10f + layout.sideWidthDp
            val gapRight = gapLeft + s.camWidthDp
            if (xDp >= gapLeft && xDp < gapRight) {
                null
            } else {
                var hit: IslandItem? = null
                var bestDist = Float.MAX_VALUE
                fun consider(cells: List<Pair<IslandItem, CompactCell>>, start: Float) {
                    if (cells.isEmpty()) return
                    val totalW = cells.fold(0f) { acc, (_, cell) ->
                        acc + cell.estimatedWidthDp(fontScale)
                    }
                    val gap = ((layout.sideWidthDp - totalW) / (cells.size + 1)).coerceAtLeast(0f)
                    var cursor = start + gap
                    cells.forEach { (item, cell) ->
                        val w = cell.estimatedWidthDp(fontScale)
                        val centre = cursor + w / 2f
                        val dist = kotlin.math.abs(xDp - centre)
                        if (dist < bestDist) {
                            bestDist = dist
                            hit = item
                        }
                        cursor += w + gap
                    }
                }
                consider(
                    leftPairs + pinnedPairs +
                        listOfNotNull(if (overflowPlc == OverflowPlacement.LEFT) overflowPair else null),
                    10f
                )
                consider(
                    rightPairs +
                        listOfNotNull(if (overflowPlc == OverflowPlacement.RIGHT) overflowPair else null),
                    gapRight
                )
                hit
            }
        } else {
            val renderPairs = leftPairs + pinnedPairs +
                listOfNotNull(if (overflowPlc == OverflowPlacement.LEFT) overflowPair else null) +
                rightPairs +
                listOfNotNull(if (overflowPlc == OverflowPlacement.RIGHT) overflowPair else null)
            val gapAfter = leftPairs.size + pinnedPairs.size +
                if (overflowPlc == OverflowPlacement.LEFT && overflowPair != null) 1 else 0
            // Nearest estimated cell centre wins (robust to estimate drift);
            // taps inside the camera gap fall back to the top item.
            var cursor = 10f + layout.outerSpacerDp + layout.leadSpacerDp
            var hit: IslandItem? = null
            var bestDist = Float.MAX_VALUE
            var gapLeft = -1f
            var gapRight = -1f
            renderPairs.forEachIndexed { idx, (item, cell) ->
                if (idx == gapAfter) {
                    gapLeft = cursor
                    cursor += s.camWidthDp
                    gapRight = cursor
                }
                val w = cell.estimatedWidthDp(fontScale)
                val centre = cursor + w / 2f
                val dist = if (xDp < centre) centre - xDp else xDp - centre
                if (dist < bestDist) {
                    bestDist = dist
                    hit = item
                }
                cursor += w
            }
            if (xDp >= gapLeft && xDp < gapRight) null else hit
        }
        if (target === overflowItem) {
            allListFocus.value = null
            controller.expand(ALL_NOTIFICATIONS_ITEM_KEY)
            return
        }
        if (target == null) {
            controller.expandTopForHoleTap()
            return
        }
        val fullKey = controller.items.value.entries
            .firstOrNull { it.value === target }?.key
        if (target.expanded != null && fullKey != null) {
            controller.expand(fullKey)
        } else if (target.onOpen != null || target.sourcePackage != null) {
            openItemTarget(target)
        } else {
            controller.expandFocusedOrTop()
        }
    }

    private fun openSettings() {
        controller.collapse()
        val intent = Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        )
        runCatching { context.startActivity(intent) }
            .onFailure { android.util.Log.w("WalkerIsland", "open settings failed: ${it.message}") }
    }

    private fun openItemTarget(item: IslandItem) {
        val target = item.onOpen
        if (target != null) {
            runCatching { target.invoke() }
            return
        }
        val pkg = item.sourcePackage ?: return
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent != null) {
            runCatching { context.startActivity(intent) }
        }
    }
}
