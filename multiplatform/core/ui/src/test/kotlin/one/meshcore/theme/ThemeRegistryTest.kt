package one.meshcore.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import one.meshcore.avatar.WcagContrast
import one.meshcore.ui.statusPillWarningColor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ThemeRegistryTest {
    @Test
    fun identityGamutsAreNonEmpty() {
        ThemeRegistry.all.forEach { theme ->
            assertTrue(theme.identityGamut.hueAnchors.isNotEmpty(), theme.id)
            val luminances = theme.identitySurfaceLuminances(useDark = false)
            assertEquals(2, luminances.size, theme.id)
        }
    }

    @Test
    fun allRegisteredThemesMeetWcagAaContrastInLightDarkAndHighContrast() {
        for (theme in ThemeRegistry.all) {
            for (useDark in listOf(false, true)) {
                for (highContrast in listOf(false, true)) {
                    val scheme = theme.materialColorScheme(useDark = useDark, highContrast = highContrast)
                    val tag = "${theme.id}(dark=$useDark,hc=$highContrast)"
                    assertContrastPairs(tag, scheme)
                    val isDark = theme.forceDark ?: useDark
                    val warning = statusPillWarningColor(isDark)
                    val warningRatio = contrast(warning, scheme.surfaceContainerHigh)
                    assertTrue(
                        warningRatio >= WcagContrast.AA_FLOOR,
                        "$tag warning/surfaceContainerHigh contrast $warningRatio < ${WcagContrast.AA_FLOOR}",
                    )
                }
            }
        }
    }

    private fun assertContrastPairs(tag: String, scheme: ColorScheme) {
        val pairs = listOf(
            "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
            "onSecondary/secondary" to (scheme.onSecondary to scheme.secondary),
            "onTertiary/tertiary" to (scheme.onTertiary to scheme.tertiary),
            "onPrimaryContainer/primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
            "onSecondaryContainer/secondaryContainer" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
            "onTertiaryContainer/tertiaryContainer" to (scheme.onTertiaryContainer to scheme.tertiaryContainer),
            "onBackground/background" to (scheme.onBackground to scheme.background),
            "onSurface/surface" to (scheme.onSurface to scheme.surface),
            "onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface),
            "onSurfaceVariant/surfaceContainer" to (scheme.onSurfaceVariant to scheme.surfaceContainer),
            "onSurfaceVariant/surfaceContainerHigh" to (scheme.onSurfaceVariant to scheme.surfaceContainerHigh),
            "onError/error" to (scheme.onError to scheme.error),
            "onErrorContainer/errorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
            "onPrimaryFixed/primaryFixed" to (scheme.onPrimaryFixed to scheme.primaryFixed),
            "onPrimaryFixedVariant/primaryFixedDim" to (scheme.onPrimaryFixedVariant to scheme.primaryFixedDim),
            "onSecondaryFixed/secondaryFixed" to (scheme.onSecondaryFixed to scheme.secondaryFixed),
            "onSecondaryFixedVariant/secondaryFixedDim" to (scheme.onSecondaryFixedVariant to scheme.secondaryFixedDim),
            "onTertiaryFixed/tertiaryFixed" to (scheme.onTertiaryFixed to scheme.tertiaryFixed),
            "onTertiaryFixedVariant/tertiaryFixedDim" to (scheme.onTertiaryFixedVariant to scheme.tertiaryFixedDim),
        )
        for ((name, colors) in pairs) {
            val (fg, bg) = colors
            assertNotEquals(Color.Unspecified, fg, "$tag $name fg unspecified")
            assertNotEquals(Color.Unspecified, bg, "$tag $name bg unspecified")
            val ratio = contrast(fg, bg)
            assertTrue(ratio >= WcagContrast.AA_FLOOR, "$tag $name contrast $ratio < ${WcagContrast.AA_FLOOR}")
        }
    }

    @Test
    fun lightThemeSurfaceContainerLadderIsMonotonic() {
        for (theme in ThemeRegistry.all) {
            val scheme = theme.materialColorScheme(useDark = false, highContrast = false)
            if (theme.forceDark == true) continue
            val tiers = listOf(
                scheme.surfaceContainerLowest,
                scheme.surfaceContainerLow,
                scheme.surfaceContainer,
                scheme.surfaceContainerHigh,
                scheme.surfaceContainerHighest,
            ).map(::luminance)
            for (index in 0 until tiers.lastIndex) {
                assertTrue(
                    tiers[index] >= tiers[index + 1] - LUMINANCE_EPSILON,
                    "${theme.id} light surfaceContainer[$index]=${tiers[index]} < [${index + 1}]=${tiers[index + 1]}",
                )
            }
        }
    }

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

    private fun contrast(fg: Color, bg: Color): Double = WcagContrast.contrastRatio(
        luminance(fg),
        luminance(bg),
    )

    private companion object {
        const val LUMINANCE_EPSILON = 1e-4
    }
}
