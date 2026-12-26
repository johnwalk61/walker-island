package com.walker.walkerisland

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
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
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

/** Camera geometry in pixels, measured from the display cutout.
 *  camHeightPx is the *effective* camera diameter: the cutout bounding
 *  rect's height spans the whole status strip on punch-hole displays
 *  (e.g. 173px tall vs an 84px camera circle on Pixel 9), so the smaller
 *  of width/height is the honest diameter proxy. camCenterYPx is the
 *  rect centre, used to vertically centre the pill on the camera. */
data class IslandSpec(
    val camCenterXPx: Int,
    val camCenterYPx: Int,
    val camWidthPx: Int,
    val camHeightPx: Int,
    val camTopPx: Int,
    val screenWidthPx: Int,
    val density: Float
) {
    fun dp(value: Float): Int = (value * density).toInt()
    val camWidthDp: Float get() = camWidthPx / density
    val camHeightDp: Float get() = max(camHeightPx, dp(24f)) / density
}

/** Compact-stage selection, shared by host (width) and UI (cells):
 *  pinned items first (next to the camera), then by priority, up to
 *  5 cells total, and — when [budgetDp] is given — only while the
 *  estimated content width fits the budget. Items that don't fit are
 *  skipped (later, narrower ones may still fit) so the pill shows fewer
 *  readable cells instead of ellipsizing every cell. The first item is
 *  always admitted. */
fun compactSelection(items: Collection<IslandItem>, budgetDp: Float = Float.MAX_VALUE): List<IslandItem> {
    val sorted = items.sortedWith(
        compareBy<IslandItem> { if (it.pinned) 0 else 1 }.thenBy { it.priority }
    )
    var cells = 0
    var estWidth = 0f
    val out = mutableListOf<IslandItem>()
    for (item in sorted) {
        val itemCells = item.compact.size.coerceAtLeast(1)
        val itemEst = item.compact.fold(0f) { acc, c -> acc + c.estimatedWidthDp() }
        if (out.isNotEmpty() && (cells + itemCells > 5 || estWidth + itemEst > budgetDp)) continue
        out += item
        cells += itemCells
        estWidth += itemEst
        if (cells >= 5) break
    }
    return out
}

/** Width budget (dp) for compact cell content: screen minus window
 *  margins, the camera gap, row padding and slack. */
fun compactBudgetDp(spec: IslandSpec): Float =
    spec.screenWidthPx / spec.density - 16f - spec.camWidthDp - 32f

/** Owns the overlay window: one ComposeView in a TYPE_APPLICATION_OVERLAY
 *  window whose width follows the island stage and stays centred on the
 *  camera cutout. The host (accessibility service) starts/stops it. */
class IslandWindowHost(
    private val context: Context,
    private val controller: IslandController,
    private val settings: IslandSettings
) : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    private val windowManager = context.getSystemService(WindowManager::class.java)

    val spec = MutableStateFlow(computeSpec())
    val compactHeightDp = MutableStateFlow(settings.compactHeightDp)
    val islandOpacityPct = MutableStateFlow(settings.islandOpacityPct)

    private var composeView: ComposeView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var touchView: ComposeView? = null
    private var touchParams: WindowManager.LayoutParams? = null
    private var capsuleView: ComposeView? = null
    private var capsuleParams: WindowManager.LayoutParams? = null
    private val capsuleState = MutableStateFlow<CapsuleNotification?>(null)
    private val capsuleQueue = ArrayDeque<CapsuleNotification>()
    private var capsuleJob: Job? = null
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
                    density = density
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
                    density = density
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
                density = density
            )
        )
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
                        onOpenItem = { item -> openItemTarget(item) }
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
                            detectTapGestures {
                                controller.touchActivity()
                                controller.expandFocusedOrTop()
                            }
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
        tView.visibility = when (controller.stage.value) {
            IslandStage.Compact, IslandStage.Line -> View.VISIBLE
            else -> View.GONE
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
        view.visibility = if (controller.stage.value == IslandStage.Hidden) View.GONE else View.VISIBLE
        showing = true
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        scope.launch {
            controller.stage.collect { applyLayout() }
        }
        scope.launch {
            controller.items.collect { applyLayout() }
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
        applyLayout()
    }

    /** Pill top Y: vertically centred on the camera centre for the given
     *  pill height, plus the user's vertical nudge. */
    private fun yForSpec(s: IslandSpec, heightPx: Int): Int =
        max(0, s.camCenterYPx - heightPx / 2 + s.dp(settings.camOffsetYDp.toFloat()))

    private fun xForWidth(widthPx: Int, s: IslandSpec): Int {
        val centered = s.camCenterXPx - widthPx / 2 + s.dp(settings.camOffsetXDp.toFloat())
        return centered.coerceIn(0, max(0, s.screenWidthPx - widthPx))
    }

    private fun widthForStage(stage: IslandStage, s: IslandSpec): Int {
        val items = controller.items.value.values
        val widthDp = when (stage) {
            IslandStage.Hidden -> s.camWidthDp
            IslandStage.Compact -> {
                val selected = compactSelection(items, compactBudgetDp(s))
                val cells = selected.sumOf { it.compact.size.coerceAtLeast(1) }
                val slotDp = s.camWidthDp + cells * settings.compactCellDp.toFloat() + 24f
                // Content estimate: a fixed per-cell slot undercounts wide
                // cells (e.g. a notification title), which then push the
                // rightmost cells off the pill edge. Estimate from actual
                // text, take the larger of slot/content.
                val contentDp = s.camWidthDp + 32f + selected.flatMap { it.compact }
                    .fold(0f) { acc, cell -> acc + cell.estimatedWidthDp() }
                maxOf(slotDp, contentDp).coerceAtMost(s.screenWidthPx / s.density - 16f)
            }
            IslandStage.Line -> min(360f, s.screenWidthPx / s.density - 24f)
            IslandStage.Expanded -> min(368f, s.screenWidthPx / s.density - 24f)
        }
        return s.dp(widthDp.coerceAtLeast(s.camWidthDp))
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
            tView.visibility = if (stage == IslandStage.Compact || stage == IslandStage.Line) {
                View.VISIBLE
            } else {
                View.GONE
            }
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
        applyCapsuleLayout()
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
    }

    private fun restartCapsuleTimer() {
        capsuleJob?.cancel()
        capsuleJob = scope.launch {
            delay(CAPSULE_DURATION_MS)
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
        const val CAPSULE_DURATION_MS = 4_500L
        const val MAX_QUEUED_CAPSULES = 5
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
