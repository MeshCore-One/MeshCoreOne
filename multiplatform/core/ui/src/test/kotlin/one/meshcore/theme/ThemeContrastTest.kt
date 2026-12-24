package one.meshcore.theme

import androidx.compose.ui.graphics.Color
import one.meshcore.avatar.WcagContrast
import kotlin.test.Test
import kotlin.test.assertTrue

class ThemeContrastTest {
    @Test
    fun allThemePalettesMeetPrimaryAndSurfaceContrastFloors() {
        for (theme in ThemeRegistry.all) {
            if (theme.id == AppTheme.DEFAULT_ID) continue
            for (dark in listOf(false, true)) {
                if (theme.light == null && !dark) continue
                for (highContrast in listOf(false, true)) {
                    val scheme = theme.materialColorScheme(useDark = dark, highContrast = highContrast)
                    val primaryLum = luminance(scheme.primary)
                    val onPrimaryLum = luminance(scheme.onPrimary)
                    val bgLum = luminance(scheme.background)
                    val onBgLum = luminance(scheme.onBackground)
                    val containerLowLum = luminance(scheme.surfaceContainerLow)

                    val primaryVsBg = WcagContrast.contrastRatio(primaryLum, bgLum)
                    val primaryVsContainer = WcagContrast.contrastRatio(primaryLum, containerLowLum)
                    val onPrimaryVsPrimary = WcagContrast.contrastRatio(onPrimaryLum, primaryLum)
                    val onBgVsBg = WcagContrast.contrastRatio(onBgLum, bgLum)

                    assertTrue(
                        primaryVsBg >= WcagContrast.AA_FLOOR,
                        "${theme.id} dark=$dark hc=$highContrast primary/bg contrast=$primaryVsBg",
                    )
                    assertTrue(
                        primaryVsContainer >= WcagContrast.AA_FLOOR,
                        "${theme.id} dark=$dark hc=$highContrast primary/containerLow contrast=$primaryVsContainer",
                    )
                    assertTrue(
                        onPrimaryVsPrimary >= WcagContrast.AA_FLOOR,
                        "${theme.id} dark=$dark hc=$highContrast onPrimary/primary contrast=$onPrimaryVsPrimary",
                    )
                    assertTrue(
                        onBgVsBg >= WcagContrast.AA_FLOOR,
                        "${theme.id} dark=$dark hc=$highContrast onBg/bg contrast=$onBgVsBg",
                    )
                }
            }
        }
    }

    private fun luminance(color: Color): Double =
        WcagContrast.relativeLuminance(color.red.toDouble(), color.green.toDouble(), color.blue.toDouble())
}
