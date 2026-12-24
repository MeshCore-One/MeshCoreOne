package one.meshcore.uitesting.ui.testing

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@OptIn(ExperimentalTestApi::class)
fun runSizedComposeUiTest(
    widthDp: Int,
    heightDp: Int,
    content: @Composable () -> Unit,
    assertions: ComposeUiTest.() -> Unit,
) {
    runSizedComposeUiTest(
        size = Size(widthDp.toFloat(), heightDp.toFloat()),
    ) {
        setContent(content)
        assertions()
    }
}

@OptIn(ExperimentalTestApi::class)
fun runSizedComposeUiTest(
    size: Size = DEFAULT_SCENE_SIZE,
    density: Density = Density(1f),
    block: suspend ComposeUiTest.() -> Unit,
) {
    val widthDp = (size.width / density.density).roundToInt().coerceAtLeast(1)
    val heightDp = (size.height / density.density).roundToInt().coerceAtLeast(1)
    runComposeUiTest {
        val delegate = this
        val sized = object : ComposeUiTest by delegate {
            override fun setContent(composable: @Composable () -> Unit) {
                delegate.setContent {
                    val base = LocalConfiguration.current
                    val sizedConfig = Configuration(base).apply {
                        screenWidthDp = widthDp
                        screenHeightDp = heightDp
                        smallestScreenWidthDp = minOf(widthDp, heightDp)
                    }
                    CompositionLocalProvider(
                        LocalConfiguration provides sizedConfig,
                        LocalDensity provides density,
                    ) {
                        Box(Modifier.requiredSize(widthDp.dp, heightDp.dp)) {
                            composable()
                        }
                    }
                }
            }
        }
        sized.block()
    }
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.assertAccessibilityInvariants(minTouchTarget: Dp = 48.dp, density: Density = this.density) {
    val minPx = with(density) { minTouchTarget.toPx() } - 0.5f
    val violations = mutableListOf<String>()

    fun visit(node: SemanticsNode) {
        val isInteractive = SemanticsActions.OnClick in node.config ||
            SemanticsProperties.ToggleableState in node.config ||
            SemanticsProperties.Selected in node.config
        val isDisabled = SemanticsProperties.Disabled in node.config
        val bounds = node.boundsInRoot
        val hasPositiveArea = bounds.width > 0f && bounds.height > 0f
        if (isInteractive && !isDisabled && hasPositiveArea) {
            if (bounds.width < minPx || bounds.height < minPx) {
                violations +=
                    "Node ${node.id} touch target ${bounds.width}x${bounds.height}px < ${minTouchTarget.value}dp"
            }
            if (!hasAccessibleLabel(node)) {
                violations += "Node ${node.id} lacks accessible text or contentDescription"
            }
        }
        node.children.forEach(::visit)
    }

    onAllNodes(isRoot(), useUnmergedTree = false).fetchSemanticsNodes().forEach(::visit)
    check(violations.isEmpty()) { violations.joinToString("\n") }
}

private fun hasAccessibleLabel(node: SemanticsNode): Boolean {
    val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription)
    if (descriptions?.any { it.isNotBlank() } == true) return true
    val text = node.config.getOrNull(SemanticsProperties.Text)
    if (text?.any { it.text.isNotBlank() } == true) return true
    val editable = node.config.getOrNull(SemanticsProperties.EditableText)
    if (editable?.text?.isNotBlank() == true) return true
    return node.children.any(::hasAccessibleLabel)
}

private val DEFAULT_SCENE_SIZE = Size(1024f, 768f)
