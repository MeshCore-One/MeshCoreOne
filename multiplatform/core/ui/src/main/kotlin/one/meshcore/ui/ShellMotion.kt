package one.meshcore.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEvent
import kotlinx.coroutines.launch
import one.meshcore.layout.PickerSheetLayout

object ShellMotion {
    const val AXIS_DURATION_MS: Int = 220
    const val FADE_DURATION_MS: Int = 180
    const val SHEET_CONTENT_DURATION_MS: Int = 280

    const val AXIS_SLIDE_FRACTION: Float = 0.08f

    const val PREDICTIVE_BACK_EXIT_SCALE: Float = 0.92f

    val SHEET_CONTENT_SLIDE = 12.dp
}

@Immutable
data class ShellMotionSpecs(
    val effectsSpec: FiniteAnimationSpec<Float>,
    val fastEffectsSpec: FiniteAnimationSpec<Float>,
    val spatialOffsetSpec: FiniteAnimationSpec<IntOffset>,
    val spatialFloatSpec: FiniteAnimationSpec<Float>,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun rememberShellMotionSpecs(): ShellMotionSpecs {
    val scheme = MaterialTheme.motionScheme
    return remember(scheme) {
        ShellMotionSpecs(
            effectsSpec = scheme.defaultEffectsSpec(),
            fastEffectsSpec = scheme.fastEffectsSpec(),
            spatialOffsetSpec = scheme.defaultSpatialSpec(),
            spatialFloatSpec = scheme.defaultSpatialSpec(),
        )
    }
}

fun AnimatedContentTransitionScope<*>.hierarchicalTransform(
    forward: Boolean,
    reduceMotion: Boolean,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    motionSpecs: ShellMotionSpecs? = null,
): ContentTransform {
    if (reduceMotion) {
        return withoutSizeMorph(EnterTransition.None togetherWith ExitTransition.None)
    }
    val rtlSign = if (layoutDirection == LayoutDirection.Rtl) -1 else 1
    val directionSign = (if (forward) 1 else -1) * rtlSign
    return horizontalAxisTransform(directionSign, motionSpecs)
}

fun AnimatedContentTransitionScope<*>.predictivePopTransform(
    reduceMotion: Boolean,
    swipeEdge: Int,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    motionSpecs: ShellMotionSpecs? = null,
): ContentTransform {
    if (reduceMotion) {
        return withoutSizeMorph(EnterTransition.None togetherWith ExitTransition.None)
    }
    val directionSign = when (swipeEdge) {
        NavigationEvent.EDGE_LEFT -> -1
        NavigationEvent.EDGE_RIGHT -> 1
        else -> if (layoutDirection == LayoutDirection.Rtl) 1 else -1
    }
    val duration = ShellMotion.AXIS_DURATION_MS
    val effectsSpec = motionSpecs?.effectsSpec ?: tween(duration)
    val fastEffectsSpec = motionSpecs?.fastEffectsSpec ?: tween(duration)
    val offsetSpec = motionSpecs?.spatialOffsetSpec ?: tween(duration)
    val scaleSpec = motionSpecs?.spatialFloatSpec ?: tween(duration)
    val slide: (Int) -> Int = { full ->
        (full * ShellMotion.AXIS_SLIDE_FRACTION).toInt().coerceAtLeast(1) * directionSign
    }
    val transform = (
        fadeIn(effectsSpec) +
            slideInHorizontally(animationSpec = offsetSpec) { slide(it) }
        ) togetherWith (
        fadeOut(fastEffectsSpec) +
            scaleOut(targetScale = ShellMotion.PREDICTIVE_BACK_EXIT_SCALE, animationSpec = scaleSpec) +
            slideOutHorizontally(animationSpec = offsetSpec) { -slide(it) }
        )
    return withoutSizeMorph(transform)
}

private fun AnimatedContentTransitionScope<*>.horizontalAxisTransform(
    directionSign: Int,
    motionSpecs: ShellMotionSpecs? = null,
): ContentTransform {
    val duration = ShellMotion.AXIS_DURATION_MS
    val effectsSpec = motionSpecs?.effectsSpec ?: tween(duration)
    val fastEffectsSpec = motionSpecs?.fastEffectsSpec ?: tween(duration)
    val offsetSpec = motionSpecs?.spatialOffsetSpec ?: tween(duration)
    val slide: (Int) -> Int = { full ->
        (full * ShellMotion.AXIS_SLIDE_FRACTION).toInt().coerceAtLeast(1) * directionSign
    }
    val transform = (
        fadeIn(effectsSpec) +
            slideInHorizontally(animationSpec = offsetSpec) { slide(it) }
        ) togetherWith (
        fadeOut(fastEffectsSpec) +
            slideOutHorizontally(animationSpec = offsetSpec) { -slide(it) }
        )
    return withoutSizeMorph(transform)
}

fun AnimatedContentTransitionScope<*>.tabSwitchTransform(
    reduceMotion: Boolean,
    motionSpecs: ShellMotionSpecs? = null,
): ContentTransform {
    if (reduceMotion) {
        return withoutSizeMorph(EnterTransition.None togetherWith ExitTransition.None)
    }
    val spec = motionSpecs?.fastEffectsSpec ?: tween(ShellMotion.FADE_DURATION_MS)
    return withoutSizeMorph(fadeIn(spec) togetherWith fadeOut(spec))
}

private fun AnimatedContentTransitionScope<*>.withoutSizeMorph(transform: ContentTransform): ContentTransform =
    transform using null

@Composable
fun LazyItemScope.expressiveListItem(modifier: Modifier = Modifier): Modifier {
    val reduceMotion = rememberReduceMotion()
    if (reduceMotion) return modifier
    return modifier.animateItem(
        fadeInSpec = listItemFadeSpec(),
        fadeOutSpec = listItemFadeSpec(),
        placementSpec = listItemPlacementSpec(),
    )
}

private fun listItemFadeSpec(): FiniteAnimationSpec<Float> = spring(stiffness = Spring.StiffnessMediumLow)

private fun listItemPlacementSpec(): FiniteAnimationSpec<IntOffset> = spring(
    stiffness = Spring.StiffnessMediumLow,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressiveSheetContent(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val reduceMotion = rememberReduceMotion()
    val slideProgress = remember { Animatable(if (reduceMotion) 1f else 0f) }
    val alphaProgress = remember { Animatable(if (reduceMotion) 1f else 0f) }
    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            slideProgress.snapTo(1f)
            alphaProgress.snapTo(1f)
        } else {
            launch { slideProgress.animateTo(1f, animationSpec = spatialSpec) }
            launch { alphaProgress.animateTo(1f, animationSpec = effectsSpec) }
        }
    }
    val slidePx = with(LocalDensity.current) { ShellMotion.SHEET_CONTENT_SLIDE.toPx() }
    Column(
        modifier = modifier.graphicsLayer {
            if (!reduceMotion) {
                alpha = alphaProgress.value
                translationY = (1f - slideProgress.value) * slidePx
            }
        },
        content = content,
    )
}

@Composable
fun pickerSheetSizeModifier(compactHeightFraction: Float): Modifier {
    val widthDp = with(LocalDensity.current) {
        LocalWindowInfo.current.containerSize.width.toDp().value
    }
    return Modifier
        .fillMaxWidth()
        .fillMaxHeight(PickerSheetLayout.heightFraction(widthDp, compactHeightFraction))
}
