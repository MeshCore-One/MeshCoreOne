package one.meshcore.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

@Stable
class AppHaptics(private val delegate: HapticFeedback) {
    fun success() = delegate.performHapticFeedback(HapticFeedbackType.Confirm)

    fun failure() = delegate.performHapticFeedback(HapticFeedbackType.Reject)

    fun warning() = delegate.performHapticFeedback(HapticFeedbackType.ContextClick)

    fun selection() = delegate.performHapticFeedback(HapticFeedbackType.SegmentTick)

    fun start() = delegate.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)

    fun tap() = delegate.performHapticFeedback(HapticFeedbackType.VirtualKey)

    fun longPress() = delegate.performHapticFeedback(HapticFeedbackType.LongPress)
}

val LocalAppHaptics = staticCompositionLocalOf<AppHaptics?> { null }

@Composable
fun rememberAppHaptics(): AppHaptics {
    LocalAppHaptics.current?.let { return it }
    val delegate = LocalHapticFeedback.current
    return remember(delegate) { AppHaptics(delegate) }
}
