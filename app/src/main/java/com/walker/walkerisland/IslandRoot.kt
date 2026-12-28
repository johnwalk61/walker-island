package com.walker.walkerisland

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow

/** Floor for transient popup surfaces (expanded island, capsule,
 *  progress pill, side stack): popups stay readable over any wallpaper
 *  even when the always-on compact pill is set translucent. */
private const val POPUP_MIN_OPACITY_PCT = 92

/** The island surface: one black rounded surface whose stage (Compact /
 *  Line / Expanded) is decided by the controller. The overlay window is
 *  sized by the host per stage; here we animate corners/content inside it. */
@Composable
fun IslandRoot(
    controller: IslandController,
    spec: StateFlow<IslandSpec>,
    compactHeightDp: StateFlow<Int>,
    opacityPct: StateFlow<Int>,
    compactOrder: StateFlow<List<String>?>,
    spreadCompactIcons: StateFlow<Boolean>,
    notificationReps: StateFlow<List<NotificationRep>>,
    onOpenItem: (IslandItem) -> Unit,
    onOpenSettings: () -> Unit
) {
    val stage by controller.stage.collectAsState()
    val items by controller.items.collectAsState()
    val focusedKey by controller.focusedKey.collectAsState()
    val islandSpec by spec.collectAsState()
    val customHeightDp by compactHeightDp.collectAsState()
    val opacity by opacityPct.collectAsState()
    val order by compactOrder.collectAsState()
    val spreadIcons by spreadCompactIcons.collectAsState()

    val hostContext = LocalContext.current
    val audioManager = remember(hostContext) {
        hostContext.getSystemService(android.media.AudioManager::class.java)
    }

    val focused = focusedKey?.let { items[it] }
        ?: items.values.minByOrNull { it.effectivePriority }
    val corner by animateDpAsState(
        targetValue = if (stage == IslandStage.Expanded) 28.dp else 24.dp,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 300f),
        label = "island-corner"
    )
    // Height pref is an offset from auto: 0 = auto, negative = shorter,
    // positive = taller (floored at 28dp).
    val autoHeightDp = maxOf(islandSpec.camHeightDp + 14f, 46f)
    val compactHeight = if (customHeightDp != 0) {
        (autoHeightDp + customHeightDp).coerceAtLeast(28f).dp
    } else {
        autoHeightDp.dp
    }

    Box(
        Modifier
            .fillMaxWidth()
            .padding(if (islandSpec.lightGlow) GLOW_PAD_DP.dp else 0.dp)
            .shadow(
                elevation = if (islandSpec.lightGlow) 24.dp else 0.dp,
                shape = RoundedCornerShape(corner),
                ambientColor = Color.White.copy(alpha = 0.85f),
                spotColor = Color.White.copy(alpha = 0.65f)
            )
            .background(
                Color.Black.copy(
                    alpha = (
                        if (stage == IslandStage.Expanded || stage == IslandStage.Line) {
                            maxOf(opacity.coerceIn(0, 100), POPUP_MIN_OPACITY_PCT)
                        } else {
                            opacity.coerceIn(0, 100)
                        }
                    ) / 100f
                ),
                RoundedCornerShape(corner)
            )
            .pointerInput(stage, focusedKey, items) {
                detectTapGestures(
                    onLongPress = {
                        // Long-press anywhere on the island opens Walker Island settings.
                        onOpenSettings()
                    },
                    onTap = {
                        controller.touchActivity()
                        when (stage) {
                            IslandStage.Compact, IslandStage.Line -> controller.expandFocusedOrTop()
                            IslandStage.Expanded -> controller.collapse()
                            else -> Unit
                        }
                    }
                )
            }
            .pointerInput(stage, focusedKey) {
                var totalDrag = 0f
                detectVerticalDragGestures(
                    onDragStart = { totalDrag = 0f },
                    onVerticalDrag = { change, amount ->
                        totalDrag += amount
                        change.consume()
                    },
                    onDragEnd = {
                        controller.touchActivity()
                        when {
                            totalDrag > 60f && stage == IslandStage.Compact -> controller.expandFocusedOrTop()
                            totalDrag < -60f && stage == IslandStage.Expanded -> controller.collapse()
                            totalDrag > 60f && stage == IslandStage.Line -> controller.expandFocusedOrTop()
                        }
                    }
                )
            }
            // Compact horizontal slide (Essentials-style): volume steps
            // while sliding, or track skip on release when media is live.
            .pointerInput(stage) {
                if (stage == IslandStage.Compact) {
                    var totalSlide = 0f
                    var stepped = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { totalSlide = 0f; stepped = 0f },
                        onHorizontalDrag = { change, amount ->
                            totalSlide += amount
                            change.consume()
                            if (!MediaControlBus.hasMedia) {
                                stepped += amount
                                while (stepped > 70f) {
                                    runCatching {
                                        audioManager?.adjustStreamVolume(
                                            android.media.AudioManager.STREAM_MUSIC,
                                            android.media.AudioManager.ADJUST_RAISE,
                                            android.media.AudioManager.FLAG_SHOW_UI
                                        )
                                    }
                                    stepped -= 70f
                                }
                                while (stepped < -70f) {
                                    runCatching {
                                        audioManager?.adjustStreamVolume(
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
            }
    ) {
        when (stage) {
            IslandStage.Hidden -> {
                Spacer(Modifier.height(compactHeight))
            }
            IslandStage.Compact -> {
                CompactRow(items.values, islandSpec, compactHeight, order, spreadIcons, notificationReps)
            }
            IslandStage.Line -> {
                focused?.let { item ->
                    LineRow(item, islandSpec.camWidthDp, compactHeight) {
                        controller.expand(item.key)
                    }
                }
            }
            IslandStage.Expanded -> {
                val item = focused
                Column(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                ) {
                    // Keep the camera row clear; content starts below it.
                    Spacer(Modifier.height((islandSpec.camHeightDp + 12f).dp))
                    if (item?.expanded != null) {
                        val scope = IslandExpandedScope(
                            collapse = { controller.collapse() },
                            dismiss = { controller.dismissFocused() },
                            openApp = { onOpenItem(item) }
                        )
                        item.expanded.composable(scope)
                    } else if (item != null) {
                        Text(
                            item.line?.start ?: item.key,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        item.line?.end?.takeIf { it.isNotBlank() }?.let {
                            Text(it, color = Color(0xFFB0B0B0), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Tap or swipe up to close · Hold for settings",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF777777)
                        )
                        if (item != null && focusedKey != ALL_NOTIFICATIONS_ITEM_KEY) {
                            androidx.compose.material3.TextButton(
                                onClick = { controller.snoozeFocused() },
                                modifier = Modifier.padding(start = 8.dp)
                            ) {
                                Text("Snooze 15m", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactRow(
    items: Collection<IslandItem>,
    spec: IslandSpec,
    height: androidx.compose.ui.unit.Dp,
    order: List<String>?,
    spreadIcons: Boolean,
    notificationReps: StateFlow<List<NotificationRep>>
) {
    val camWidthDp = spec.camWidthDp
    val fontScale = LocalContext.current.resources.configuration.fontScale
    val selected = compactSelection(
        items, spec.compactWidthDp, order, fontScale, spec.camWidthDp, spreadIcons
    )
    val pinnedCells = selected.filter { it.pinned }.flatMap { it.compact }
    val layout = compactLayout(selected, camWidthDp, fontScale, spec.compactWidthDp, spreadIcons)
    val reps by notificationReps.collectAsState()
    val overflowCount = notificationOverflowCount(reps, selected.map { it.key }.toSet())
    val overflowCell = overflowCellFor(overflowCount)
    val placement = if (overflowCell != null) {
        overflowPlacement(overflowCell, layout, spreadIcons, fontScale)
    } else OverflowPlacement.NONE
    val overflowLeft = if (placement == OverflowPlacement.LEFT) listOfNotNull(overflowCell) else emptyList()
    val overflowRight = if (placement == OverflowPlacement.RIGHT) listOfNotNull(overflowCell) else emptyList()
    Row(
        Modifier.fillMaxWidth().height(height).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (spreadIcons) {
            // Each side fills its half of the pill width: cells get equal
            // gaps from the outer edge, between each other, and up to the
            // camera, so they spread out instead of hugging the camera.
            Row(
                Modifier.weight(1f).height(height),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SpreadCells(layout.leftDyn + pinnedCells + overflowLeft)
            }
            Spacer(Modifier.width(camWidthDp.dp))
            Row(
                Modifier.weight(1f).height(height),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SpreadCells(layout.rightDyn + overflowRight)
            }
        } else {
            // Legacy symmetric layout: dynamic cells split across both sides
            // of the gap; lead/trail spacers mirror the narrower side so both
            // pill halves have the same width.
            Spacer(Modifier.weight(1f))
            if (layout.leadSpacerDp > 0f) Spacer(Modifier.width(layout.leadSpacerDp.dp))
            layout.leftDyn.forEach { CompactCellView(it) }
            pinnedCells.forEach { CompactCellView(it) }
            overflowLeft.forEach { CompactCellView(it) }
            Spacer(Modifier.width(camWidthDp.dp))
            layout.rightDyn.forEach { CompactCellView(it) }
            overflowRight.forEach { CompactCellView(it) }
            if (layout.trailSpacerDp > 0f) Spacer(Modifier.width(layout.trailSpacerDp.dp))
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.SpreadCells(cells: List<CompactCell>) {
    if (cells.isEmpty()) return
    Spacer(Modifier.weight(1f))
    cells.forEachIndexed { index, cell ->
        CompactCellView(cell)
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun LineRow(item: IslandItem, camWidthDp: Float, height: androidx.compose.ui.unit.Dp, onTap: () -> Unit) {
    val line = item.line
    Row(
        Modifier.fillMaxWidth().height(height).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (line?.iconBitmap != null) {
            Image(line.iconBitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        } else if (!line?.iconText.isNullOrBlank()) {
            Text(line!!.iconText!!, fontSize = 16.sp(), color = Color.White)
            Spacer(Modifier.width(8.dp))
        }
        Text(
            line?.start ?: item.key,
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.weight(1f).basicMarquee()
        )
        Spacer(Modifier.width(camWidthDp.dp))
        if (!line?.end.isNullOrBlank()) {
            Text(
                line!!.end,
                color = Color(0xFFB0B0B0),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CompactCellView(cell: CompactCell) {
    // The rotating idle entry flips up like a dice face on every switch.
    if (cell.key.startsWith("idle.cell")) {
        AnimatedContent(
            targetState = cell.iconText.orEmpty() to cell.text.orEmpty(),
            transitionSpec = {
                (slideInVertically(tween(280)) { it } + fadeIn(tween(200))) togetherWith
                    (slideOutVertically(tween(280)) { -it } + fadeOut(tween(160)))
            },
            label = "idleFlip"
        ) { (icon, value) ->
            CompactCellRow(cell.copy(iconText = icon.ifBlank { null }, text = value.ifBlank { null }))
        }
        return
    }
    CompactCellRow(cell)
}

@Composable
private fun CompactCellRow(cell: CompactCell) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 5.dp)
    ) {
        if (cell.iconBitmap != null) {
            Image(cell.iconBitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(18.dp))
        } else if (!cell.iconText.isNullOrBlank()) {
            Text(cell.iconText, fontSize = 15.sp(), color = Color.White)
        }
        if (!cell.text.isNullOrBlank()) {
            if (cell.iconBitmap != null || !cell.iconText.isNullOrBlank()) {
                Spacer(Modifier.width(5.dp))
            }
            Text(
                cell.text,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                softWrap = false
            )
        }
    }
}

/** Side stack of hidden-notification icons, hanging below the pill's
 *  right end in its own window. Each icon taps through to that
 *  notification (or its group); a trailing "+N" opens the
 *  all-notifications list. */
@Composable
fun SideStackContent(
    state: StateFlow<SideStackUi?>,
    opacityPct: StateFlow<Int>,
    onRepTap: (NotificationRep) -> Unit,
    onOverflowTap: () -> Unit
) {
    val ui by state.collectAsState()
    val opacity by opacityPct.collectAsState()
    val u = ui ?: return
    if (u.reps.isEmpty()) return
    val shownCount = u.reps.sumOf { it.count }
    Column(
        Modifier
            .background(
                Color.Black.copy(
                    alpha = maxOf(opacity.coerceIn(0, 100), POPUP_MIN_OPACITY_PCT) / 100f
                ),
                RoundedCornerShape(22.dp)
            )
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        u.reps.forEach { rep ->
            Box(
                Modifier.size(44.dp).clickable { onRepTap(rep) },
                contentAlignment = Alignment.Center
            ) {
                if (rep.iconBitmap != null) {
                    Image(
                        rep.iconBitmap.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.size(26.dp)
                    )
                } else {
                    Text("🔔", fontSize = 20.sp(), color = Color.White)
                }
                if (rep.count > 1) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .background(Color.White, RoundedCornerShape(8.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    ) {
                        Text(
                            "${rep.count}",
                            fontSize = 10.sp(),
                            color = Color.Black,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
        if (u.overflowCount > shownCount) {
            Box(
                Modifier.size(44.dp).clickable { onOverflowTap() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "+${u.overflowCount - shownCount}",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/** Download second pill: title + percentage over a progress bar,
 *  shown below the main pill only while a download is active. */
@Composable
fun ProgressPillContent(
    state: StateFlow<ProgressPillUi?>,
    opacityPct: StateFlow<Int>,
    onTap: () -> Unit
) {
    val pill by state.collectAsState()
    val opacity by opacityPct.collectAsState()
    val p = pill ?: return
    Column(
        Modifier
            .fillMaxWidth()
            .background(
                Color.Black.copy(
                    alpha = maxOf(opacity.coerceIn(0, 100), POPUP_MIN_OPACITY_PCT) / 100f
                ),
                RoundedCornerShape(24.dp)
            )
            .clickable { onTap() }
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                p.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                if (p.indeterminate || p.pct == null) "…" else "${p.pct}%",
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFB0B0B0)
            )
        }
        Spacer(Modifier.height(6.dp))
        if (p.indeterminate) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(
                progress = { p.fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** The transient lower capsule: icon, title and one line of text in its
 *  own rounded surface below the island pill. Rendered in a separate
 *  window owned by IslandWindowHost; tap opens the notification. */
@Composable
fun NotificationCapsuleContent(
    state: StateFlow<CapsuleNotification?>,
    opacityPct: StateFlow<Int>,
    stylePct: StateFlow<Int>,
    onTap: () -> Unit
) {
    val capsule by state.collectAsState()
    val opacity by opacityPct.collectAsState()
    // 0 = Full, 1 = Condensed (no body text), 2 = Minimal (icon only)
    val style by stylePct.collectAsState()
    val c = capsule ?: return
    Column(
        Modifier
            .fillMaxWidth()
            .background(
                Color.Black.copy(
                    alpha = maxOf(opacity.coerceIn(0, 100), POPUP_MIN_OPACITY_PCT) / 100f
                ),
                RoundedCornerShape(24.dp)
            )
            .clickable { onTap() }
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (c.iconBitmap != null) {
                Image(c.iconBitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.size(24.dp))
            } else if (!c.iconText.isNullOrBlank()) {
                Text(c.iconText!!, fontSize = 18.sp(), color = Color.White)
            }
            if (style != 2) {
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        c.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (c.text.isNotBlank() && style == 0) {
                        Text(
                            c.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFD6D6D6),
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    c.otpCode?.let { code ->
                        Text(
                            "🔢 Code $code — tap to copy",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFFFCA28),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        if (style != 2 && c.todayEvents.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().height(1.dp)
                    .background(Color.White.copy(alpha = 0.18f))
            )
            Spacer(Modifier.height(6.dp))
            val shown = c.todayEvents.take(2).joinToString(" · ")
            val more = if (c.todayEvents.size > 2) " · +${c.todayEvents.size - 2} more" else ""
            Text(
                "🗓 Today: $shown$more",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp()),
                color = Color(0xFFD6D6D6),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun Int.sp() = androidx.compose.ui.unit.TextUnit(this.toFloat(), androidx.compose.ui.unit.TextUnitType.Sp)
