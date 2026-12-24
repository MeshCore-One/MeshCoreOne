package one.meshcore.chat.ui

import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FullScreenImageDismissTest {
    @Test
    fun dismissesWhenDraggedPastThresholdAtOneX() {
        assertTrue(dismiss(dragY = 150f, velocityY = 0f, scale = 1f))
        assertTrue(dismiss(dragY = -200f, velocityY = 0f, scale = 1f))
    }

    @Test
    fun dismissesOnFastFlingBelowTheOffsetThreshold() {
        assertTrue(dismiss(dragY = 40f, velocityY = 1000f, scale = 1f))
        assertTrue(dismiss(dragY = -10f, velocityY = -1200f, scale = 1f))
    }

    @Test
    fun keepsTheViewerWhenTheDragAndFlingAreShort() {
        assertFalse(dismiss(dragY = 149f, velocityY = 999f, scale = 1f))
        assertFalse(dismiss(dragY = 0f, velocityY = 0f, scale = 1f))
    }

    @Test
    fun neverDismissesWhileZoomed() {
        assertFalse(dismiss(dragY = 400f, velocityY = 2000f, scale = 2f))
    }

    @Test
    fun viewerScrimUsesThemeScrimNotHardcodedBlack() {
        val scrim = Color(0xFF000000)
        assertEquals(scrim.copy(alpha = 0.7f), fullscreenImageScrim(scrim, fade = 0.7f))
    }

    @Test
    fun stationaryFingerUpKeepsAFastFlick() {
        val changes = verticalChanges(stepPx = FAST_STEP_PX, stepMs = FAST_STEP_MS, pauseBeforeUpMs = UP_GAP_MS)
        assertEquals(Offset.Zero, PointerEvent(listOf(changes.last())).calculatePan())
        assertTrue(release(changes, eventPointerCount = 1, dragY = BELOW_DISTANCE_PX))
    }

    @Test
    fun shortSlowDragStaysOpen() {
        val changes = verticalChanges(stepPx = SLOW_STEP_PX, stepMs = FAST_STEP_MS, pauseBeforeUpMs = UP_GAP_MS)
        assertFalse(release(changes, eventPointerCount = 1, dragY = SLOW_STEP_PX * MOVE_COUNT))
    }

    @Test
    fun longSlowDragDismissesByDistance() {
        val changes = verticalChanges(stepPx = SLOW_STEP_PX, stepMs = FAST_STEP_MS, pauseBeforeUpMs = UP_GAP_MS)
        assertTrue(release(changes, eventPointerCount = 1, dragY = DISTANCE_PX))
    }

    @Test
    fun pauseBeforeFingerUpDropsTheFlick() {
        val changes = verticalChanges(stepPx = FAST_STEP_PX, stepMs = FAST_STEP_MS, pauseBeforeUpMs = PAUSE_MS)
        assertFalse(release(changes, eventPointerCount = 1, dragY = BELOW_DISTANCE_PX))
    }

    @Test
    fun secondPointerClearsTheFlick() {
        val changes = verticalChanges(stepPx = FAST_STEP_PX, stepMs = FAST_STEP_MS, pauseBeforeUpMs = UP_GAP_MS)
        assertFalse(release(changes, eventPointerCount = 1, dragY = BELOW_DISTANCE_PX, secondPointerAtEnd = true))
    }

    @Test
    fun zoomedFlickStaysOpen() {
        val changes = verticalChanges(stepPx = FAST_STEP_PX, stepMs = FAST_STEP_MS, pauseBeforeUpMs = UP_GAP_MS)
        assertFalse(release(changes, eventPointerCount = 1, dragY = DISTANCE_PX, scale = FULLSCREEN_DOUBLE_TAP_SCALE))
    }

    private fun release(
        changes: List<PointerInputChange>,
        eventPointerCount: Int,
        dragY: Float,
        scale: Float = FULLSCREEN_MIN_SCALE,
        secondPointerAtEnd: Boolean = false,
    ): Boolean {
        val tracker = FullscreenReleaseTracker()
        changes.forEachIndexed { index, change ->
            val pointers = if (secondPointerAtEnd && index == changes.lastIndex) 2 else eventPointerCount
            if (index == 0) {
                tracker.addDown(change)
            } else {
                tracker.add(change, pointers)
            }
        }
        return tracker.shouldDismiss(
            dragY = dragY,
            scale = scale,
            thresholdPx = DISTANCE_PX,
            velocityThresholdPxPerSec = SPEED_PX_PER_SEC,
        )
    }

    private fun verticalChanges(stepPx: Float, stepMs: Long, pauseBeforeUpMs: Long): List<PointerInputChange> {
        val changes = mutableListOf<PointerInputChange>()
        var time = 0L
        var y = 0f
        changes += pointerChange(
            time = time,
            y = y,
            pressed = true,
            previousTime = time,
            previousY = y,
            previousPressed = false,
        )
        repeat(MOVE_COUNT) {
            val nextTime = time + stepMs
            val nextY = y + stepPx
            changes += pointerChange(
                time = nextTime,
                y = nextY,
                pressed = true,
                previousTime = time,
                previousY = y,
                previousPressed = true,
            )
            time = nextTime
            y = nextY
        }
        changes += pointerChange(
            time = time + pauseBeforeUpMs,
            y = y,
            pressed = false,
            previousTime = time,
            previousY = y,
            previousPressed = true,
        )
        return changes
    }

    private fun pointerChange(
        time: Long,
        y: Float,
        pressed: Boolean,
        previousTime: Long,
        previousY: Float,
        previousPressed: Boolean,
    ): PointerInputChange {
        val position = Offset(0f, y)
        val change = PointerInputChange(
            id = PointerId(POINTER_ID),
            uptimeMillis = time,
            position = position,
            pressed = pressed,
            previousUptimeMillis = previousTime,
            previousPosition = Offset(0f, previousY),
            previousPressed = previousPressed,
            isInitiallyConsumed = false,
            type = PointerType.Touch,
        )
        // VelocityTracker reads the platform event position. The public constructor leaves it unset.
        val setter = change.javaClass.methods.first { it.name.startsWith("setOriginalEventPosition") }
        setter.invoke(change, position.packedValue)
        return change
    }

    private fun dismiss(dragY: Float, velocityY: Float, scale: Float): Boolean = shouldDismissFullScreenImage(
        dragY = dragY,
        velocityY = velocityY,
        scale = scale,
        thresholdPx = 150f,
        velocityThresholdPxPerSec = 1000f,
    )

    private companion object {
        const val POINTER_ID = 1L
        const val MOVE_COUNT = 3
        const val FAST_STEP_MS = 16L
        const val FAST_STEP_PX = 80f
        const val SLOW_STEP_PX = 5f
        const val UP_GAP_MS = 1L
        const val PAUSE_MS = 120L
        const val DISTANCE_PX = 150f
        const val BELOW_DISTANCE_PX = 40f
        const val SPEED_PX_PER_SEC = 1000f
    }
}
