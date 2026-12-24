package one.meshcore.uitesting.avatar

import one.meshcore.avatar.AvatarCategory
import one.meshcore.avatar.CategoryAvatarColors
import one.meshcore.avatar.IdentityGamut
import one.meshcore.avatar.RgbColor
import one.meshcore.avatar.WcagContrast

object NeutralAvatarPalette {
    val gamut = IdentityGamut(
        hueAnchors = listOf(18.0, 25.0, 44.0, 77.0, 120.0, 180.0, 215.0, 255.0, 307.0, 343.0),
        saturation = 0.45..0.70,
    )

    val categoryColors = CategoryAvatarColors.SYSTEM_DEFAULT

    fun identityColor(name: String, dark: Boolean, highContrast: Boolean = false): RgbColor =
        gamut.colorForName(name, identitySurfaceLuminances(dark), highContrast)

    fun categoryColor(category: AvatarCategory): RgbColor = categoryColors.colorFor(category)

    fun categoryGamutColor(category: AvatarCategory, dark: Boolean, highContrast: Boolean = false): RgbColor {
        val hue = categoryHue(category)
        return gamut.colorForName(
            name = category.gamutSeed,
            backgroundLuminances = listOf(canvasLuminance(dark)),
            highContrast = highContrast,
            atHue = hue,
            atVariety = IdentityGamut.CATEGORY_DARKEST_VARIETY,
        )
    }

    fun categoryHue(category: AvatarCategory): Double {
        val hues = gamut.distinctAnchorHues(AvatarCategory.anchorPriority.map { it.gamutSeed })
        return hues[AvatarCategory.anchorPriority.indexOf(category)]
    }

    fun glyphIsWhite(fill: RgbColor): Boolean = IdentityGamut.glyphIsWhite(fill.luminance)

    private const val LIGHT_BUBBLE_CHANNEL = 242.0 / 255.0
    private const val LIGHT_BUBBLE_BLUE = 247.0 / 255.0
    private const val DARK_BUBBLE_CHANNEL = 28.0 / 255.0
    private const val DARK_BUBBLE_BLUE = 30.0 / 255.0

    private fun canvasLuminance(dark: Boolean): Double =
        if (dark) WcagContrast.relativeLuminance(0.0, 0.0, 0.0) else WcagContrast.relativeLuminance(1.0, 1.0, 1.0)

    private fun bubbleLuminance(dark: Boolean): Double = if (dark) {
        WcagContrast.relativeLuminance(DARK_BUBBLE_CHANNEL, DARK_BUBBLE_CHANNEL, DARK_BUBBLE_BLUE)
    } else {
        WcagContrast.relativeLuminance(LIGHT_BUBBLE_CHANNEL, LIGHT_BUBBLE_CHANNEL, LIGHT_BUBBLE_BLUE)
    }

    private fun identitySurfaceLuminances(dark: Boolean): List<Double> =
        listOf(canvasLuminance(dark), bubbleLuminance(dark))
}
