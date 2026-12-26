package com.walker.walkerisland

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow

/** The island surface: one black rounded surface whose stage (Compact /
 *  Line / Expanded) is decided by the controller. The overlay window is
 *  sized by the host per stage; here we animate corners/content inside it. */
@Composable
fun IslandRoot(
    controller: IslandController,
    spec: StateFlow<IslandSpec>,
    compactHeightDp: StateFlow<Int>,
    opacityPct: StateFlow<Int>,
    onOpenItem: (IslandItem) -> Unit
) {
    val stage by controller.stage.collectAsState()
    val items by controller.items.collectAsState()
    val focusedKey by controller.focusedKey.collectAsState()
    val islandSpec by spec.collectAsState()
    val customHeightDp by compactHeightDp.collectAsState()
    val opacity by opacityPct.collectAsState()

    val focused = focusedKey?.let { items[it] }
        ?: items.values.minByOrNull { it.priority }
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
            .background(
                Color.Black.copy(alpha = (opacity.coerceIn(0, 100) / 100f)),
                RoundedCornerShape(corner)
            )
            .pointerInput(stage, focusedKey) {
                detectTapGestures {
                    controller.touchActivity()
                    when (stage) {
                        IslandStage.Compact, IslandStage.Line -> controller.expandFocusedOrTop()
                        IslandStage.Expanded -> controller.collapse()
                        else -> Unit
                    }
                }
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
    ) {
        when (stage) {
            IslandStage.Hidden -> {
                Spacer(Modifier.height(compactHeight))
            }
            IslandStage.Compact -> {
                CompactRow(items.values, islandSpec, compactHeight)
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
                    Text(
                        "Tap or swipe up to close",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF777777),
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactRow(items: Collection<IslandItem>, spec: IslandSpec, height: androidx.compose.ui.unit.Dp) {
    val camWidthDp = spec.camWidthDp
    val selected = compactSelection(items, compactBudgetDp(spec))
    val pinnedCells = selected.filter { it.pinned }.flatMap { it.compact }
    val dynamicCells = selected.filter { !it.pinned }.flatMap { it.compact }
    Row(
        Modifier.fillMaxWidth().height(height).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Cells keep intrinsic width: compact selection is width-budgeted
        // (compactSelection/compactBudgetDp) so admitted cells fit the
        // window; the weight spacer absorbs slack around the camera.
        pinnedCells.forEach { CompactCellView(it) }
        Spacer(Modifier.weight(1f))
        Spacer(Modifier.width(camWidthDp.dp))
        dynamicCells.forEach { CompactCellView(it) }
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
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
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

/** The transient lower capsule: icon, title and one line of text in its
 *  own rounded surface below the island pill. Rendered in a separate
 *  window owned by IslandWindowHost; tap opens the notification. */
@Composable
fun NotificationCapsuleContent(
    state: StateFlow<CapsuleNotification?>,
    opacityPct: StateFlow<Int>,
    onTap: () -> Unit
) {
    val capsule by state.collectAsState()
    val opacity by opacityPct.collectAsState()
    val c = capsule ?: return
    Column(
        Modifier
            .fillMaxWidth()
            .background(
                Color.Black.copy(alpha = (opacity.coerceIn(0, 100) / 100f)),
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
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    c.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (c.text.isNotBlank()) {
                    Text(
                        c.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB0B0B0),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (c.todayEvents.isNotEmpty()) {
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
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFD6D6D6),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun Int.sp() = androidx.compose.ui.unit.TextUnit(this.toFloat(), androidx.compose.ui.unit.TextUnitType.Sp)
