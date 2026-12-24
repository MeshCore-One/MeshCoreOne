@file:Suppress("MatchingDeclarationName")

package one.meshcore.chat.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberReduceMotion

internal const val MESSAGE_BUBBLE_LONG_PRESS_IN_DELAY_MS = 100L

internal const val MESSAGE_BUBBLE_LONG_PRESS_SCALE = 0.95f

internal fun messageBubblePressInDelayMs(isPressing: Boolean, reduceMotion: Boolean): Long =
    if (!reduceMotion && isPressing) MESSAGE_BUBBLE_LONG_PRESS_IN_DELAY_MS else 0L

@Composable
fun Modifier.messageBubbleLongPress(onLongPress: () -> Unit, onClick: () -> Unit = {}, role: Role? = null): Modifier {
    val reduceMotion = rememberReduceMotion()
    return messageBubblePressFeedback(
        onLongPress = onLongPress,
        onClick = onClick,
        role = role,
        reduceMotion = reduceMotion,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.messageBubblePressFeedback(
    onLongPress: () -> Unit,
    onClick: () -> Unit,
    role: Role?,
    reduceMotion: Boolean,
): Modifier {
    val indication = remember(reduceMotion) { MessageBubblePressIndicationNodeFactory(reduceMotion) }
    val haptics = rememberAppHaptics()
    return this.combinedClickable(
        interactionSource = null,
        indication = indication,
        role = role,
        onClick = onClick,
        onLongClick = {
            haptics.longPress()
            onLongPress()
        },
    )
}

private class MessageBubblePressIndicationNodeFactory(private val reduceMotion: Boolean) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        MessageBubblePressNode(interactionSource, reduceMotion)

    override fun equals(other: Any?): Boolean =
        other is MessageBubblePressIndicationNodeFactory && other.reduceMotion == reduceMotion

    override fun hashCode(): Int = reduceMotion.hashCode()
}

private class MessageBubblePressNode(
    private val interactionSource: InteractionSource,
    private val reduceMotion: Boolean,
) : Modifier.Node(),
    DrawModifierNode {
    private var activePressCount = 0
    private val scaleAnim = Animatable(1f)
    private var collectJob: Job? = null
    private var pressJob: Job? = null

    override fun onAttach() {
        collectJob?.cancel()
        collectJob = coroutineScope.launch {
            interactionSource.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> {
                        activePressCount += 1
                        updateScale(isPressing = true)
                    }
                    is PressInteraction.Release,
                    is PressInteraction.Cancel,
                    -> {
                        activePressCount = (activePressCount - 1).coerceAtLeast(0)
                        if (activePressCount == 0) updateScale(isPressing = false)
                    }
                }
            }
        }
    }

    private fun updateScale(isPressing: Boolean) {
        pressJob?.cancel()
        pressJob = coroutineScope.launch {
            val delayMs = messageBubblePressInDelayMs(isPressing = isPressing, reduceMotion = reduceMotion)
            if (delayMs > 0L) delay(delayMs)
            val target = if (isPressing) MESSAGE_BUBBLE_LONG_PRESS_SCALE else 1f
            if (reduceMotion) {
                scaleAnim.snapTo(target)
                invalidateDraw()
            } else {
                scaleAnim.animateTo(target, spring()) { invalidateDraw() }
            }
        }
    }

    override fun onDetach() {
        activePressCount = 0
        pressJob?.cancel()
        pressJob = null
        collectJob?.cancel()
        collectJob = null
    }

    override fun onReset() {
        activePressCount = 0
        pressJob?.cancel()
        pressJob = null
    }

    override fun ContentDrawScope.draw() {
        val current = scaleAnim.value
        if (current != 1f) {
            scale(scaleX = current, scaleY = current, pivot = center) {
                this@draw.drawContent()
            }
        } else {
            drawContent()
        }
    }
}
