package one.meshcore.chat.ui

import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeNestedScroll
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.offset
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import coil3.gif.repeatCount
import coil3.request.ImageRequest

val LocalInteractivePopActive = compositionLocalOf { false }

private class HeldImeLiftState {
    var currentPx: Int = 0
}

@Composable
fun Modifier.chatImePadding(): Modifier {
    val imeInsets = WindowInsets.ime
    val navInsets = WindowInsets.navigationBars
    val view = LocalView.current
    val interactivePopActive = rememberUpdatedState(LocalInteractivePopActive.current)
    val heldLift = remember(view) { HeldImeLiftState() }
    return this.layout { measurable, constraints ->
        val proposedIme = maxOf(imeInsets.getBottom(this), rootImeBottomPx(view))
        val resolvedIme = ChatKeyboardLift.resolvedLift(
            current = heldLift.currentPx.toFloat(),
            proposed = proposedIme.toFloat(),
            isInteractivePopActive = interactivePopActive.value,
        ).toInt()
        heldLift.currentPx = resolvedIme
        val navBottom = navInsets.getBottom(this)
        val bottomPx = resolvedIme + navigationInsetOutsideIme(resolvedIme, navBottom)
        val constrained = constraints.offset(vertical = -bottomPx)
        val placeable = measurable.measure(constrained)
        layout(
            width = constraints.constrainWidth(placeable.width),
            height = constraints.constrainHeight(placeable.height + bottomPx),
        ) {
            placeable.placeRelative(0, 0)
        }
    }
}

@Composable
fun Modifier.cliImePadding(): Modifier = windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars))

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Modifier.platformImeNestedScroll(): Modifier = imeNestedScroll()

@Composable
fun rememberImeVisible(): Boolean {
    val view = LocalView.current
    var visible by remember(view) { mutableStateOf(rootImeVisible(view)) }
    DisposableEffect(view) {
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            val next = rootImeVisible(view)
            if (next != visible) visible = next
        }
        view.viewTreeObserver.addOnGlobalLayoutListener(listener)
        onDispose {
            view.viewTreeObserver.removeOnGlobalLayoutListener(listener)
        }
    }
    return visible
}

private fun rootImeBottomPx(view: View): Int {
    val insets = ViewCompat.getRootWindowInsets(view) ?: return 0
    return insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
}

private fun rootImeVisible(view: View): Boolean {
    val insets = ViewCompat.getRootWindowInsets(view) ?: return false
    return insets.isVisible(WindowInsetsCompat.Type.ime())
}

private const val GIF_STATIC_FRAME_REPEAT_COUNT = 0

fun ImageRequest.Builder.applyGifAutoplay(autoPlay: Boolean): ImageRequest.Builder =
    if (autoPlay) this else repeatCount(GIF_STATIC_FRAME_REPEAT_COUNT)
