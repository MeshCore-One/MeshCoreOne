package one.meshcore.onboarding

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.CancellationException
import one.meshcore.backup.RegionSelection
import one.meshcore.settings.RadioPreset
import one.meshcore.settings.RadioPresets
import one.meshcore.settings.ui.isRetryableSettingsError
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberReduceMotion
import kotlin.math.min
import kotlin.math.sin

@Immutable
internal object MeshAnimationSpec {
    const val HEIGHT_DP = 150
    const val NODE_RADIUS_DP = 8f
    const val USER_NODE_RADIUS_DP = 12f
    const val MESSAGE_RADIUS_DP = 4f
    const val EDGE_STROKE_DP = 1.5f

    const val EDGE_FADE_FREQUENCY = 0.8
    const val EDGE_MIN_OPACITY = 0.3
    const val EDGE_FADE_AMPLITUDE = 0.3
    const val EDGE_PHASE_OFFSET = 0.7

    const val NODE_PULSE_FREQUENCY = 1.2
    const val NODE_PULSE_AMPLITUDE = 0.15
    const val NODE_PHASE_OFFSET = 0.5

    const val MESSAGE_CYCLE_SECONDS = 4.0

    val nodes: List<MeshAnimNode> = listOf(
        MeshAnimNode(0.2, 0.3, isUser = false),
        MeshAnimNode(0.5, 0.15, isUser = false),
        MeshAnimNode(0.8, 0.25, isUser = false),
        MeshAnimNode(0.15, 0.7, isUser = false),
        MeshAnimNode(0.5, 0.55, isUser = true),
        MeshAnimNode(0.85, 0.75, isUser = false),
    )

    val edges: List<MeshAnimEdge> = listOf(
        MeshAnimEdge(0, 1),
        MeshAnimEdge(1, 2),
        MeshAnimEdge(0, 4),
        MeshAnimEdge(1, 4),
        MeshAnimEdge(3, 4),
        MeshAnimEdge(4, 5),
        MeshAnimEdge(2, 5),
    )

    val messagePath: List<Int> = listOf(3, 4, 1, 2)
}

internal data class MeshAnimNode(val nx: Double, val ny: Double, val isUser: Boolean)

internal data class MeshAnimEdge(val from: Int, val to: Int)

internal data class MeshMessageSample(val nx: Double, val ny: Double)

internal fun meshEdgeOpacity(index: Int, timeSeconds: Double): Double = MeshAnimationSpec.EDGE_MIN_OPACITY +
    MeshAnimationSpec.EDGE_FADE_AMPLITUDE *
    sin(timeSeconds * MeshAnimationSpec.EDGE_FADE_FREQUENCY + index * MeshAnimationSpec.EDGE_PHASE_OFFSET)

internal fun meshNodeScale(index: Int, timeSeconds: Double): Double = 1.0 + MeshAnimationSpec.NODE_PULSE_AMPLITUDE *
    sin(timeSeconds * MeshAnimationSpec.NODE_PULSE_FREQUENCY + index * MeshAnimationSpec.NODE_PHASE_OFFSET)

internal fun meshMessagePosition(timeSeconds: Double): MeshMessageSample? {
    val cycle = MeshAnimationSpec.MESSAGE_CYCLE_SECONDS
    val progress = (timeSeconds % cycle) / cycle
    val path = MeshAnimationSpec.messagePath
    val segmentCount = path.size - 1
    if (segmentCount <= 0) return null
    val totalProgress = progress * segmentCount
    val segmentIndex = min(totalProgress.toInt(), segmentCount - 1)
    val segmentProgress = totalProgress - segmentIndex
    val from = MeshAnimationSpec.nodes[path[segmentIndex]]
    val to = MeshAnimationSpec.nodes[path[segmentIndex + 1]]
    return MeshMessageSample(
        nx = from.nx + (to.nx - from.nx) * segmentProgress,
        ny = from.ny + (to.ny - from.ny) * segmentProgress,
    )
}

fun onboardingSelectablePresets(region: RegionSelection?): List<RadioPreset> {
    val base = if (region != null) {
        val regional = RadioPresets.presets(region)
        if (regional.isNotEmpty()) regional else RadioPresets.presetsForLocale(region.countryCode)
    } else {
        RadioPresets.presetsForLocale(null)
    }
    return base.filter { RadioPresets.isSelectable(it, region) }.sortedBy { it.name }
}

private val MARKDOWN_LINK = Regex("""\[([^\]]*)]\(([^)]*)\)""")

fun flattenMarkdownLinks(text: String): String = MARKDOWN_LINK.replace(text) { match -> match.groupValues[2] }

data class MarkdownLinkDisplay(val text: String, val url: String? = null, val urlStart: Int = 0, val urlEnd: Int = 0)

fun markdownLinkDisplay(source: String): MarkdownLinkDisplay {
    val text = flattenMarkdownLinks(source)
    val match = MARKDOWN_LINK.find(source) ?: return MarkdownLinkDisplay(text)
    val url = match.groupValues[2]
    val start = match.range.first
    return MarkdownLinkDisplay(text, url, start, start + url.length)
}

internal sealed interface OnboardingPresetApply {
    data object Applied : OnboardingPresetApply

    data class Retryable(val message: String) : OnboardingPresetApply

    data class Failed(val message: String) : OnboardingPresetApply
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun applyOnboardingPreset(
    apply: suspend () -> Unit,
    onApplied: suspend () -> Unit,
    errorText: (Throwable) -> String,
): OnboardingPresetApply = try {
    apply()
    onApplied()
    OnboardingPresetApply.Applied
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    val message = errorText(error)
    if (error.isRetryableSettingsError()) {
        OnboardingPresetApply.Retryable(message)
    } else {
        OnboardingPresetApply.Failed(message)
    }
}

internal enum class PairDialog { NO_DEVICE, DEMO_UNLOCKED, WIFI, TROUBLESHOOTING }

private const val PULSE_MIN_ALPHA = 0.55f
private const val PULSE_DURATION_MS = 1000

@Composable
internal fun PulsingAntenna(modifier: Modifier = Modifier) {
    val reduceMotion = rememberReduceMotion()
    val pulse = if (reduceMotion) {
        remember { mutableStateOf(1f) }
    } else {
        val transition = rememberInfiniteTransition(label = "pulsingAntenna")
        transition.animateFloat(
            initialValue = PULSE_MIN_ALPHA,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(PULSE_DURATION_MS),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "antennaPulse",
        )
    }
    Box(
        modifier = modifier.fillMaxWidth().height(HERO_SIZE),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(AppIcons.Sensors),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(HERO_ICON_SIZE).graphicsLayer { this.alpha = pulse.value },
        )
    }
}

internal object TroubleshootingMetrics {
    val groupInset = PreferenceHubCardPadding
    val topPadding = PreferenceHubTopPadding
    val sectionGap = PreferenceHubSectionGap
}
