package com.walker.walkerisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotificationOverflowTest {

    private fun rep(itemKey: String, count: Int = 1, timeMs: Long = 0L) =
        NotificationRep(itemKey = itemKey, primarySbnKey = "sbn-$itemKey", count = count, timeMs = timeMs)

    private val reps = listOf(
        rep("notifications/notif/a"),
        rep("notifications/notif-group/pkg", count = 3, timeMs = 30),
        rep("notifications/notif/b", timeMs = 20)
    )

    @Test
    fun overflowCountsIndividualNotificationsNotSelected() {
        // group counts as 3 individuals; 'a' is shown, so 3 + 1 = 4
        assertEquals(4, notificationOverflowCount(reps, setOf("notifications/notif/a")))
    }

    @Test
    fun noOverflowWhenEverythingSelected() {
        assertEquals(0, notificationOverflowCount(reps, reps.map { it.itemKey }.toSet()))
        assertEquals(0, notificationOverflowCount(emptyList(), emptySet()))
    }

    @Test
    fun hiddenRepsAreNewestFirstAndCapped() {
        val hidden = hiddenNotificationReps(reps, setOf("notifications/notif/a"), max = 1)
        assertEquals(listOf("notifications/notif-group/pkg"), hidden.map { it.itemKey })
        val all = hiddenNotificationReps(reps, setOf("notifications/notif/a"), max = 5)
        assertEquals(
            listOf("notifications/notif-group/pkg", "notifications/notif/b"),
            all.map { it.itemKey }
        )
    }

    @Test
    fun overflowCellOnlyWhenCountPositive() {
        assertNull(overflowCellFor(0))
        val cell = overflowCellFor(5)!!
        assertEquals(NOTIFICATION_OVERFLOW_CELL_KEY, cell.key)
        assertEquals("+5", cell.text)
    }

    private fun layout(leftEst: Float, rightEst: Float, outer: Float, side: Float) =
        CompactLayout(
            leftDyn = emptyList(), rightDyn = emptyList(),
            leftEstDp = leftEst, rightEstDp = rightEst,
            leadSpacerDp = 0f, trailSpacerDp = 0f,
            outerSpacerDp = outer, sideWidthDp = side
        )

    @Test
    fun spreadPlacementPrefersRightThenLeftThenNone() {
        val cell = overflowCellFor(3)!! // width 26dp at fontScale 1
        assertEquals(OverflowPlacement.RIGHT,
            overflowPlacement(cell, layout(leftEst = 50f, rightEst = 90f, outer = 0f, side = 120f), true, 1f))
        assertEquals(OverflowPlacement.LEFT,
            overflowPlacement(cell, layout(leftEst = 50f, rightEst = 100f, outer = 0f, side = 120f), true, 1f))
        assertEquals(OverflowPlacement.NONE,
            overflowPlacement(cell, layout(leftEst = 100f, rightEst = 100f, outer = 0f, side = 120f), true, 1f))
    }

    @Test
    fun legacyPlacementNeedsOuterSlack() {
        val cell = overflowCellFor(3)!!
        assertEquals(OverflowPlacement.RIGHT,
            overflowPlacement(cell, layout(leftEst = 0f, rightEst = 0f, outer = 20f, side = 0f), false, 1f))
        assertEquals(OverflowPlacement.NONE,
            overflowPlacement(cell, layout(leftEst = 0f, rightEst = 0f, outer = 10f, side = 0f), false, 1f))
    }
}
