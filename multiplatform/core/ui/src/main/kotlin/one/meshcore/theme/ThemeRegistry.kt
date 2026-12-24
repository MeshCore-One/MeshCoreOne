package one.meshcore.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.materialkolor.dynamiccolor.DynamicScheme
import com.materialkolor.hct.Hct
import com.materialkolor.scheme.SchemeTonalSpot
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import one.meshcore.avatar.AvatarCategory
import one.meshcore.avatar.CategoryAvatarColors
import one.meshcore.avatar.IdentityGamut
import one.meshcore.avatar.RgbColor
import one.meshcore.avatar.WcagContrast
import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.SideloadDistribution
import one.meshcore.di.AppCoroutineScope
import one.meshcore.prefs.ObservedPref
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

@Immutable
object ThemeRegistry {
    val all: List<AppTheme> = listOf(
        AppTheme(
            id = AppTheme.DEFAULT_ID,
            accentArgb = 0xFF6750A4,
            isFree = true,
            identityGamut = IdentityGamut(
                hueAnchors = listOf(18.0, 25.0, 44.0, 77.0, 120.0, 180.0, 215.0, 255.0, 307.0, 343.0),
                saturation = 0.45..0.70,
            ),
            categoryAvatarOverride = CategoryAvatarColors.SYSTEM_DEFAULT,
            hashtag = HashtagColors(
                light = 0xFF007A8F,
                dark = 0xFF5AD2EA,
                highContrastLight = 0xFF006478,
            ),
        ),
        AppTheme(
            id = "ember",
            accentArgb = 0xFFB81A1A,
            forceDark = true,
            dark = ThemePalette(
                primary = 0xFFB81A1A,
                secondary = 0xFFFFBF4C,
                background = 0xFF000000,
                surfaceContainer = null,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(0.0, 8.0, 12.0, 24.0, 18.0, 345.0),
                saturation = 0.50..0.82,
            ),
            categoryHues = CategoryHues(channel = 0.0, repeater = 24.0, room = 345.0),
            hashtag = HashtagColors(
                light = 0xFFFFBF4D,
                dark = 0xFFFFBF4D,
                highContrastLight = 0xFFFFD166,
                highContrastDark = 0xFFFFD166,
            ),
        ),
        AppTheme(
            id = "fern",
            accentArgb = 0xFF2E662E,
            light = ThemePalette(
                primary = 0xFF2E662E,
                secondary = 0xFF2E6B1F,
                background = 0xFFF1F4EE,
                surfaceContainer = 0xFFFCFDFC,
            ),
            dark = ThemePalette(
                primary = 0xFF8CCC80,
                secondary = 0xFF9ED973,
                background = 0xFF0F1410,
                surfaceContainer = 0xFF1F2922,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(72.0, 90.0, 108.0, 128.0, 150.0, 165.0),
                saturation = 0.35..0.65,
            ),
            categoryHues = CategoryHues(channel = 90.0, repeater = 128.0, room = 165.0),
            hashtag = HashtagColors(
                light = 0xFF2E6B1F,
                dark = 0xFF9ED973,
                highContrastLight = 0xFF245C17,
            ),
        ),
        AppTheme(
            id = "marine",
            accentArgb = 0xFF1A408C,
            light = ThemePalette(
                primary = 0xFF1A408C,
                secondary = 0xFF0F6B8F,
                background = 0xFFF0F4F8,
                surfaceContainer = 0xFFFCFCFD,
            ),
            dark = ThemePalette(
                primary = 0xFF456ECC,
                secondary = 0xFF8CD9FF,
                background = 0xFF0E1620,
                surfaceContainer = 0xFF1A2330,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(178.0, 188.0, 200.0, 215.0, 232.0, 245.0),
                saturation = 0.40..0.72,
            ),
            categoryHues = CategoryHues(channel = 215.0, repeater = 188.0, room = 245.0),
            hashtag = HashtagColors(
                light = 0xFF0F6B8F,
                dark = 0xFF8CD9FF,
                highContrastLight = 0xFF0A5C7D,
            ),
        ),
        AppTheme(
            id = "olive",
            accentArgb = 0xFF4C662E,
            light = ThemePalette(
                primary = 0xFF4C662E,
                secondary = 0xFF3D7024,
                background = 0xFFF4F3EC,
                surfaceContainer = 0xFFFDFDFB,
            ),
            dark = ThemePalette(
                primary = 0xFF8CA64C,
                secondary = 0xFF8CF28C,
                background = 0xFF13130C,
                surfaceContainer = 0xFF25241B,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(45.0, 55.0, 70.0, 85.0, 100.0, 112.0),
                saturation = 0.35..0.62,
            ),
            categoryHues = CategoryHues(channel = 85.0, repeater = 112.0, room = 70.0),
            hashtag = HashtagColors(
                light = 0xFF3D7024,
                dark = 0xFF8CF28C,
                highContrastLight = 0xFF30611A,
            ),
        ),
        AppTheme(
            id = "lavender",
            accentArgb = 0xFF6B47AD,
            light = ThemePalette(
                primary = 0xFF6B47AD,
                secondary = 0xFF85529E,
                background = 0xFFF4F1F8,
                surfaceContainer = 0xFFFDFCFD,
            ),
            dark = ThemePalette(
                primary = 0xFFC7A6F2,
                secondary = 0xFFE0B2F2,
                background = 0xFF150F1C,
                surfaceContainer = 0xFF271D33,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(222.0, 238.0, 248.0, 265.0, 285.0, 302.0),
                saturation = 0.35..0.62,
            ),
            categoryHues = CategoryHues(channel = 265.0, repeater = 222.0, room = 302.0),
            hashtag = HashtagColors(
                light = 0xFF85529E,
                dark = 0xFFE0B3F2,
                highContrastLight = 0xFF73458C,
            ),
        ),
        AppTheme(
            id = "spruce",
            accentArgb = 0xFF8D641C,
            light = ThemePalette(
                primary = 0xFF8D641C,
                secondary = 0xFF327057,
                background = 0xFFF7F6F3,
                surfaceContainer = 0xFFFFFFFF,
            ),
            dark = ThemePalette(
                primary = 0xFFE2A43C,
                secondary = 0xFF65C29D,
                background = 0xFF1A2420,
                surfaceContainer = 0xFF314038,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(12.0, 38.0, 156.0, 168.0, 208.0, 348.0),
                saturation = 0.40..0.70,
            ),
            categoryHues = CategoryHues(channel = 12.0, repeater = 208.0, room = 348.0),
            hashtag = HashtagColors(
                light = 0xFF327057,
                dark = 0xFF65C29D,
                highContrastLight = 0xFF30614D,
                highContrastDark = 0xFF7CCFAE,
            ),
        ),
        AppTheme(
            id = "sakura",
            accentArgb = 0xFF8C3373,
            light = ThemePalette(
                primary = 0xFF8C3373,
                secondary = 0xFF9E5C2E,
                background = 0xFFF8F2F4,
                surfaceContainer = 0xFFFDFCFD,
            ),
            dark = ThemePalette(
                primary = 0xFFF2B2D1,
                secondary = 0xFFFFCC8C,
                background = 0xFF1A1014,
                surfaceContainer = 0xFF2C1D24,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(290.0, 305.0, 320.0, 335.0, 350.0, 8.0),
                saturation = 0.40..0.70,
            ),
            categoryHues = CategoryHues(channel = 320.0, repeater = 290.0, room = 350.0),
            hashtag = HashtagColors(
                light = 0xFF9E5C2E,
                dark = 0xFFFFCC8C,
                highContrastLight = 0xFF8A4D24,
            ),
        ),
        AppTheme(
            id = "solarized",
            accentArgb = 0xFF1E77B5,
            light = ThemePalette(
                primary = 0xFF1E77B5,
                secondary = 0xFF207B74,
                background = 0xFFEEE8D5,
                surfaceContainer = 0xFFFDF6E3,
            ),
            dark = ThemePalette(
                primary = 0xFF1E77B5,
                secondary = 0xFF31BCB2,
                background = 0xFF002B36,
                surfaceContainer = 0xFF073642,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(1.0, 18.0, 45.0, 68.0, 175.0, 205.0, 237.0, 331.0),
                saturation = 0.50..0.80,
            ),
            categoryHues = CategoryHues(channel = 205.0, repeater = 175.0, room = 331.0),
            hashtag = HashtagColors(
                light = 0xFF207B74,
                dark = 0xFF31BCB2,
                highContrastLight = 0xFF1E8077,
            ),
        ),
        AppTheme(
            id = "nord",
            accentArgb = 0xFF4C6F9E,
            light = ThemePalette(
                primary = 0xFF4C6F9E,
                secondary = 0xFF567983,
                background = 0xFFECEFF4,
                surfaceContainer = 0xFFFFFFFF,
            ),
            dark = ThemePalette(
                primary = 0xFF88C0D0,
                secondary = 0xFFE2B3DA,
                background = 0xFF2E3440,
                surfaceContainer = 0xFF3B4252,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(14.0, 40.0, 92.0, 178.0, 193.0, 210.0, 213.0, 240.0, 280.0, 311.0, 354.0),
                saturation = 0.25..0.52,
            ),
            categoryHues = CategoryHues(channel = 210.0, repeater = 193.0, room = 280.0),
            hashtag = HashtagColors(
                light = 0xFF567983,
                dark = 0xFFE2B3DA,
                highContrastLight = 0xFF517A86,
            ),
        ),
        AppTheme(
            id = "catppuccin",
            accentArgb = 0xFF8839EF,
            light = ThemePalette(
                primary = 0xFF8839EF,
                secondary = 0xFF174FBE,
                background = 0xFFEFF1F5,
                surfaceContainer = 0xFFCCD0DA,
            ),
            dark = ThemePalette(
                primary = 0xFFCBA6F7,
                secondary = 0xFF89B4FA,
                background = 0xFF1E1E2E,
                surfaceContainer = 0xFF313244,
            ),
            identityGamut = IdentityGamut(
                hueAnchors = listOf(
                    0.0, 10.0, 23.0, 41.0, 115.0, 170.0, 189.0, 199.0, 217.0, 232.0, 267.0, 316.0, 343.0, 351.0,
                ),
                saturation = 0.40..0.70,
            ),
            categoryHues = CategoryHues(channel = 267.0, repeater = 217.0, room = 316.0),
            hashtag = HashtagColors(
                light = 0xFF174FBE,
                dark = 0xFF89B4FA,
                highContrastLight = 0xFF0E43B1,
                highContrastDark = 0xFFA6C8FF,
            ),
        ),
    )

    fun byId(id: String): AppTheme = all.firstOrNull { it.id == id } ?: all.first { it.id == AppTheme.DEFAULT_ID }
}

fun resolveAppIsDark(preference: AppColorSchemePreference, systemDark: Boolean, forceDark: Boolean?): Boolean =
    if (forceDark == true) {
        true
    } else {
        when (preference) {
            AppColorSchemePreference.SYSTEM -> systemDark
            AppColorSchemePreference.LIGHT -> false
            AppColorSchemePreference.DARK -> true
        }
    }

@Inject
@SingleIn(AppScope::class)
class AppearancePreferencesStore(private val preferences: PreferencesStore, @AppCoroutineScope scope: CoroutineScope) {
    private val colorSchemePref = ObservedPref(
        initial = AppColorSchemePreference.SYSTEM,
        scope = scope,
        flow = preferences.observeString(PersistenceKeys.APP_COLOR_SCHEME_PREFERENCE)
            .map(AppColorSchemePreference::fromRaw),
        write = { preferences.putString(PersistenceKeys.APP_COLOR_SCHEME_PREFERENCE, it.rawValue) },
    )
    val colorScheme: StateFlow<AppColorSchemePreference> = colorSchemePref.state

    private val selectedThemeIdPref = ObservedPref(
        initial = PersistenceKeys.DEFAULT_THEME_ID,
        scope = scope,
        flow = preferences.observeString(PersistenceKeys.SELECTED_THEME_ID)
            .map { it ?: PersistenceKeys.DEFAULT_THEME_ID },
        write = { preferences.putString(PersistenceKeys.SELECTED_THEME_ID, it) },
    )
    val selectedThemeId: StateFlow<String> = selectedThemeIdPref.state

    fun setColorScheme(preference: AppColorSchemePreference) = colorSchemePref.set(preference)

    fun setSelectedThemeId(id: String) = selectedThemeIdPref.set(id)
}

@Composable
fun platformDynamicColorScheme(useDark: Boolean): ColorScheme? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    val context = LocalContext.current
    return if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
}

fun platformDefaultThemeUsesWallpaperColors(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

fun platformDynamicColorHandlesContrast(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

val LocalAppTheme = compositionLocalOf { ThemeRegistry.byId(AppTheme.DEFAULT_ID) }

val LocalUseDarkTheme = compositionLocalOf { false }

@Composable
fun SystemBarAppearance(useDark: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val activity = view.context.findActivity() ?: return
    DisposableEffect(activity, view, useDark) {
        val barStyle = if (useDark) {
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        }
        val componentActivity = activity as? ComponentActivity
        if (componentActivity != null) {
            componentActivity.enableEdgeToEdge(
                statusBarStyle = barStyle,
                navigationBarStyle = barStyle,
            )
        } else {
            val controller = WindowCompat.getInsetsController(activity.window, view)
            controller.isAppearanceLightStatusBars = !useDark
            controller.isAppearanceLightNavigationBars = !useDark
        }
        onDispose {}
    }
}

@Composable
fun DialogSystemBarAppearance(useDark: Boolean = LocalUseDarkTheme.current) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    DisposableEffect(window, view, useDark) {
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !useDark
        controller.isAppearanceLightNavigationBars = !useDark
        onDispose {}
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

object ThemeAccess {
    fun productIdForTheme(themeId: String): String? = if (themeId == AppTheme.DEFAULT_ID) null else "theme_$themeId"

    fun isAccessible(
        themeId: String,
        entitlements: EntitlementStore?,
        billingEnabled: Boolean = SideloadDistribution.BILLING_ENABLED,
    ): Boolean {
        if (!billingEnabled && ThemeRegistry.all.any { it.id == themeId }) return true
        val theme = ThemeRegistry.byId(themeId)
        val productId = productIdForTheme(themeId)
        return theme.isFree ||
            entitlements == null ||
            productId == null ||
            entitlements.ownsThemeBundle() ||
            entitlements.isOwned(productId)
    }

    fun resolveAccessibleThemeId(
        selectedThemeId: String,
        entitlements: EntitlementStore?,
        billingEnabled: Boolean = SideloadDistribution.BILLING_ENABLED,
    ): String = if (
        isAccessible(selectedThemeId, entitlements, billingEnabled) ||
        entitlements?.isAuthoritative?.value == false
    ) {
        selectedThemeId
    } else {
        AppTheme.DEFAULT_ID
    }

    fun persistAccessibleThemeId(
        selectedThemeId: String,
        entitlements: EntitlementStore?,
        appearance: AppearancePreferencesStore?,
        billingEnabled: Boolean = SideloadDistribution.BILLING_ENABLED,
    ): Boolean {
        val resolved = resolveAccessibleThemeId(selectedThemeId, entitlements, billingEnabled)
        if (resolved != selectedThemeId) {
            appearance?.setSelectedThemeId(resolved)
            return true
        }
        return false
    }
}

data class ThemePalette(
    val primary: Long,
    val secondary: Long,
    val background: Long,
    val surfaceContainer: Long? = null,
)

@Immutable
data class AppTheme(
    val id: String,
    val accentArgb: Long,
    val forceDark: Boolean? = null,
    val isFree: Boolean = false,
    val light: ThemePalette? = null,
    val dark: ThemePalette? = null,
    val identityGamut: IdentityGamut,
    val categoryAvatarOverride: CategoryAvatarColors? = null,
    val categoryHues: CategoryHues? = null,
    val hashtag: HashtagColors,
) {
    val usesCategoryAvatarOverride: Boolean get() = categoryAvatarOverride != null

    fun avatarGlyphIsWhite(fill: RgbColor): Boolean =
        usesCategoryAvatarOverride || IdentityGamut.glyphIsWhite(fill.luminance)

    fun hashtagArgb(useDark: Boolean, highContrast: Boolean = false): Long {
        val isDark = forceDark ?: useDark
        return when {
            highContrast && isDark -> hashtag.highContrastDark
            highContrast -> hashtag.highContrastLight
            isDark -> hashtag.dark
            else -> hashtag.light
        }
    }

    fun materialColorScheme(useDark: Boolean, highContrast: Boolean = false): ColorScheme {
        val isDark = forceDark ?: useDark
        val palette = if (isDark) dark else light
        return if (palette != null) {
            buildColorScheme(palette, isDark, highContrast)
        } else {
            buildTonalColorScheme(accentArgb, isDark, highContrast)
        }
    }

    fun identitySurfaceLuminances(useDark: Boolean): List<Double> {
        val isDark = forceDark ?: useDark
        val palette = if (isDark) dark else light
        if (palette == null) {
            val scheme = SchemeTonalSpot(
                sourceColorHct = Hct.fromInt(accentArgb.toInt()),
                isDark = isDark,
                contrastLevel = DEFAULT_CONTRAST_LEVEL,
            )
            return listOf(
                colorLuminance(Color(scheme.background)),
                colorLuminance(Color(scheme.surfaceContainer)),
            )
        }
        val canvas = Color(palette.background)
        val card = palette.surfaceContainer?.let { Color(it) } ?: canvas
        return listOf(colorLuminance(canvas), colorLuminance(card))
    }

    fun categoryColor(category: AvatarCategory, useDark: Boolean, highContrast: Boolean = false): RgbColor {
        categoryAvatarOverride?.let { return it.colorFor(category) }
        val hues = categoryHues
        val hue = when {
            hues != null -> when (category) {
                AvatarCategory.CHANNEL -> hues.channel
                AvatarCategory.REPEATER -> hues.repeater
                AvatarCategory.ROOM -> hues.room
            }
            else -> {
                val distinct = identityGamut.distinctAnchorHues(
                    AvatarCategory.anchorPriority.map { it.gamutSeed },
                )
                distinct[AvatarCategory.anchorPriority.indexOf(category)]
            }
        }
        val isDark = forceDark ?: useDark
        return identityGamut.colorForName(
            name = category.gamutSeed,
            backgroundLuminances = listOf(identitySurfaceLuminances(isDark).first()),
            highContrast = highContrast,
            atHue = hue,
            atVariety = IdentityGamut.CATEGORY_DARKEST_VARIETY,
        )
    }

    companion object {
        const val DEFAULT_ID = "default"
    }
}

data class CategoryHues(val channel: Double, val repeater: Double, val room: Double)

data class HashtagColors(
    val light: Long,
    val dark: Long,
    val highContrastLight: Long,
    val highContrastDark: Long = dark,
)

internal fun buildColorScheme(palette: ThemePalette, dark: Boolean, highContrast: Boolean = false): ColorScheme {
    val contrastLevel = if (highContrast) HIGH_CONTRAST_LEVEL else DEFAULT_CONTRAST_LEVEL
    val primaryScheme = SchemeTonalSpot(Hct.fromInt(palette.primary.toInt()), dark, contrastLevel)
    val secondaryScheme = SchemeTonalSpot(Hct.fromInt(palette.secondary.toInt()), dark, contrastLevel)
    val surfaceScheme = SchemeTonalSpot(Hct.fromInt(palette.background.toInt()), dark, contrastLevel)
    val background = Color(palette.background)
    val containers = resolveSurfaceContainers(palette.surfaceContainer, background, surfaceScheme, dark)
    val rawPrimary = Color(palette.primary)
    val primary = ensureContrastColor(
        candidate = rawPrimary,
        surfaces = listOf(background, containers.low),
        floor = WcagContrast.AA_FLOOR,
        raiseTone = dark,
    )
    val secondary = Color(palette.secondary)
    val onBackgroundInk = bestContrastInk(background, highContrast)
    val onSurfaceVariant = ensureContrastColor(
        candidate = Color(surfaceScheme.onSurfaceVariant),
        surfaces = listOf(background, containers.container, containers.high),
        floor = WcagContrast.AA_FLOOR,
        raiseTone = dark,
    )
    return primaryScheme.toComposeColorScheme(dark).copy(
        primary = primary,
        onPrimary = bestContrastInk(primary, highContrast),
        secondary = secondary,
        onSecondary = bestContrastInk(secondary, highContrast),
        secondaryContainer = Color(secondaryScheme.secondaryContainer),
        onSecondaryContainer = Color(secondaryScheme.onSecondaryContainer),
        secondaryFixed = Color(secondaryScheme.secondaryFixed),
        secondaryFixedDim = Color(secondaryScheme.secondaryFixedDim),
        onSecondaryFixed = Color(secondaryScheme.onSecondaryFixed),
        onSecondaryFixedVariant = Color(secondaryScheme.onSecondaryFixedVariant),
        background = background,
        onBackground = onBackgroundInk,
        surface = background,
        onSurface = onBackgroundInk,
        surfaceVariant = Color(surfaceScheme.surfaceVariant),
        onSurfaceVariant = onSurfaceVariant,
        surfaceDim = Color(surfaceScheme.surfaceDim),
        surfaceBright = Color(surfaceScheme.surfaceBright),
        surfaceContainerLowest = containers.lowest,
        surfaceContainerLow = containers.low,
        surfaceContainer = containers.container,
        surfaceContainerHigh = containers.high,
        surfaceContainerHighest = containers.highest,
        surfaceTint = primary,
    )
}

private data class SurfaceContainerLadder(
    val lowest: Color,
    val low: Color,
    val container: Color,
    val high: Color,
    val highest: Color,
)

private fun resolveSurfaceContainers(
    surfaceContainerArgb: Long?,
    background: Color,
    surfaceScheme: DynamicScheme,
    dark: Boolean,
): SurfaceContainerLadder {
    if (surfaceContainerArgb == null) {
        return SurfaceContainerLadder(
            lowest = background,
            low = Color(surfaceScheme.surfaceContainerLow),
            container = Color(surfaceScheme.surfaceContainer),
            high = Color(surfaceScheme.surfaceContainerHigh),
            highest = Color(surfaceScheme.surfaceContainerHighest),
        )
    }
    val scHct = Hct.fromInt(surfaceContainerArgb.toInt())
    val scColor = Color(surfaceContainerArgb)
    fun hctColor(tone: Double): Color = Color(Hct.from(scHct.hue, scHct.chroma, tone).toInt())
    return if (dark) {
        SurfaceContainerLadder(
            lowest = hctColor((scHct.tone - DARK_CONTAINER_LOWEST_STEP).coerceAtLeast(MIN_HCT_TONE)),
            low = hctColor((scHct.tone - DARK_CONTAINER_LOW_STEP).coerceAtLeast(MIN_HCT_TONE)),
            container = scColor,
            high = hctColor((scHct.tone + DARK_CONTAINER_HIGH_STEP).coerceAtMost(MAX_DARK_CONTAINER_TONE)),
            highest = hctColor(
                (scHct.tone + DARK_CONTAINER_HIGHEST_STEP).coerceAtMost(MAX_DARK_CONTAINER_HIGHEST_TONE),
            ),
        )
    } else {
        SurfaceContainerLadder(
            lowest = hctColor((scHct.tone + LIGHT_CONTAINER_LOWEST_STEP).coerceAtMost(MAX_LIGHT_TONE)),
            low = hctColor((scHct.tone + LIGHT_CONTAINER_LOW_STEP).coerceAtMost(MAX_LIGHT_TONE)),
            container = scColor,
            high = hctColor((scHct.tone - LIGHT_CONTAINER_HIGH_STEP).coerceAtLeast(MIN_LIGHT_CONTAINER_TONE)),
            highest = hctColor((scHct.tone - LIGHT_CONTAINER_HIGHEST_STEP).coerceAtLeast(MIN_LIGHT_CONTAINER_TONE)),
        )
    }
}

internal fun buildTonalColorScheme(seedArgb: Long, dark: Boolean, highContrast: Boolean = false): ColorScheme {
    val contrastLevel = if (highContrast) HIGH_CONTRAST_LEVEL else DEFAULT_CONTRAST_LEVEL
    return SchemeTonalSpot(Hct.fromInt(seedArgb.toInt()), dark, contrastLevel).toComposeColorScheme(dark)
}

fun ColorScheme.withHighContrast(dark: Boolean): ColorScheme {
    val highOnSurface = bestContrastInk(surface, highContrast = true)
    val highOnBackground = bestContrastInk(background, highContrast = true)
    return copy(
        onPrimary = bestContrastInk(primary, highContrast = true),
        onSecondary = bestContrastInk(secondary, highContrast = true),
        onTertiary = bestContrastInk(tertiary, highContrast = true),
        onPrimaryContainer = bestContrastInk(primaryContainer, highContrast = true),
        onSecondaryContainer = bestContrastInk(secondaryContainer, highContrast = true),
        onTertiaryContainer = bestContrastInk(tertiaryContainer, highContrast = true),
        onPrimaryFixed = bestContrastInk(primaryFixed, highContrast = true),
        onPrimaryFixedVariant = bestContrastInk(primaryFixedDim, highContrast = true),
        onSecondaryFixed = bestContrastInk(secondaryFixed, highContrast = true),
        onSecondaryFixedVariant = bestContrastInk(secondaryFixedDim, highContrast = true),
        onTertiaryFixed = bestContrastInk(tertiaryFixed, highContrast = true),
        onTertiaryFixedVariant = bestContrastInk(tertiaryFixedDim, highContrast = true),
        onBackground = highOnBackground,
        onSurface = highOnSurface,
        onSurfaceVariant = highOnSurface,
        onError = bestContrastInk(error, highContrast = true),
        onErrorContainer = bestContrastInk(errorContainer, highContrast = true),
        outline = if (dark) Color.White else Color.Black,
        outlineVariant = highOnSurface.copy(alpha = HIGH_CONTRAST_OUTLINE_VARIANT_ALPHA),
    )
}

private fun DynamicScheme.toComposeColorScheme(dark: Boolean): ColorScheme = if (dark) {
    darkColorScheme(
        primary = Color(primary),
        onPrimary = Color(onPrimary),
        primaryContainer = Color(primaryContainer),
        onPrimaryContainer = Color(onPrimaryContainer),
        secondary = Color(secondary),
        onSecondary = Color(onSecondary),
        secondaryContainer = Color(secondaryContainer),
        onSecondaryContainer = Color(onSecondaryContainer),
        tertiary = Color(tertiary),
        onTertiary = Color(onTertiary),
        tertiaryContainer = Color(tertiaryContainer),
        onTertiaryContainer = Color(onTertiaryContainer),
        background = Color(background),
        onBackground = Color(onBackground),
        surface = Color(surface),
        onSurface = Color(onSurface),
        surfaceVariant = Color(surfaceVariant),
        onSurfaceVariant = Color(onSurfaceVariant),
        surfaceTint = Color(surfaceTint),
        inverseSurface = Color(inverseSurface),
        inverseOnSurface = Color(inverseOnSurface),
        inversePrimary = Color(inversePrimary),
        error = Color(error),
        onError = Color(onError),
        errorContainer = Color(errorContainer),
        onErrorContainer = Color(onErrorContainer),
        outline = Color(outline),
        outlineVariant = Color(outlineVariant),
        scrim = Color(scrim),
        surfaceBright = Color(surfaceBright),
        surfaceDim = Color(surfaceDim),
        surfaceContainer = Color(surfaceContainer),
        surfaceContainerLow = Color(surfaceContainerLow),
        surfaceContainerHigh = Color(surfaceContainerHigh),
        surfaceContainerHighest = Color(surfaceContainerHighest),
        surfaceContainerLowest = Color(surfaceContainerLowest),
        primaryFixed = Color(primaryFixed),
        primaryFixedDim = Color(primaryFixedDim),
        onPrimaryFixed = Color(onPrimaryFixed),
        onPrimaryFixedVariant = Color(onPrimaryFixedVariant),
        secondaryFixed = Color(secondaryFixed),
        secondaryFixedDim = Color(secondaryFixedDim),
        onSecondaryFixed = Color(onSecondaryFixed),
        onSecondaryFixedVariant = Color(onSecondaryFixedVariant),
        tertiaryFixed = Color(tertiaryFixed),
        tertiaryFixedDim = Color(tertiaryFixedDim),
        onTertiaryFixed = Color(onTertiaryFixed),
        onTertiaryFixedVariant = Color(onTertiaryFixedVariant),
    )
} else {
    lightColorScheme(
        primary = Color(primary),
        onPrimary = Color(onPrimary),
        primaryContainer = Color(primaryContainer),
        onPrimaryContainer = Color(onPrimaryContainer),
        secondary = Color(secondary),
        onSecondary = Color(onSecondary),
        secondaryContainer = Color(secondaryContainer),
        onSecondaryContainer = Color(onSecondaryContainer),
        tertiary = Color(tertiary),
        onTertiary = Color(onTertiary),
        tertiaryContainer = Color(tertiaryContainer),
        onTertiaryContainer = Color(onTertiaryContainer),
        background = Color(background),
        onBackground = Color(onBackground),
        surface = Color(surface),
        onSurface = Color(onSurface),
        surfaceVariant = Color(surfaceVariant),
        onSurfaceVariant = Color(onSurfaceVariant),
        surfaceTint = Color(surfaceTint),
        inverseSurface = Color(inverseSurface),
        inverseOnSurface = Color(inverseOnSurface),
        inversePrimary = Color(inversePrimary),
        error = Color(error),
        onError = Color(onError),
        errorContainer = Color(errorContainer),
        onErrorContainer = Color(onErrorContainer),
        outline = Color(outline),
        outlineVariant = Color(outlineVariant),
        scrim = Color(scrim),
        surfaceBright = Color(surfaceBright),
        surfaceDim = Color(surfaceDim),
        surfaceContainer = Color(surfaceContainer),
        surfaceContainerLow = Color(surfaceContainerLow),
        surfaceContainerHigh = Color(surfaceContainerHigh),
        surfaceContainerHighest = Color(surfaceContainerHighest),
        surfaceContainerLowest = Color(surfaceContainerLowest),
        primaryFixed = Color(primaryFixed),
        primaryFixedDim = Color(primaryFixedDim),
        onPrimaryFixed = Color(onPrimaryFixed),
        onPrimaryFixedVariant = Color(onPrimaryFixedVariant),
        secondaryFixed = Color(secondaryFixed),
        secondaryFixedDim = Color(secondaryFixedDim),
        onSecondaryFixed = Color(onSecondaryFixed),
        onSecondaryFixedVariant = Color(onSecondaryFixedVariant),
        tertiaryFixed = Color(tertiaryFixed),
        tertiaryFixedDim = Color(tertiaryFixedDim),
        onTertiaryFixed = Color(onTertiaryFixed),
        onTertiaryFixedVariant = Color(onTertiaryFixedVariant),
    )
}

private fun bestContrastInk(background: Color, highContrast: Boolean): Color {
    val bgLuminance = colorLuminance(background)
    val blackRatio = WcagContrast.contrastRatio(bgLuminance, 0.0)
    val whiteRatio = WcagContrast.contrastRatio(bgLuminance, 1.0)
    val targetFloor = if (highContrast) WcagContrast.INCREASED_CONTRAST_FLOOR else WcagContrast.AA_FLOOR
    val darkInk = Color(Hct.from(HCT_NEUTRAL_HUE, HCT_NEUTRAL_CHROMA, HCT_DARK_INK_TONE).toInt())
    val lightInk = Color(Hct.from(HCT_NEUTRAL_HUE, HCT_NEUTRAL_CHROMA, HCT_LIGHT_INK_TONE).toInt())
    val darkRatio = WcagContrast.contrastRatio(bgLuminance, colorLuminance(darkInk))
    val lightRatio = WcagContrast.contrastRatio(bgLuminance, colorLuminance(lightInk))
    val preferred = if (darkRatio >= lightRatio) darkInk to darkRatio else lightInk to lightRatio
    if (preferred.second >= targetFloor) return preferred.first
    return if (blackRatio >= whiteRatio) Color.Black else Color.White
}

private fun colorLuminance(color: Color): Double =
    WcagContrast.relativeLuminance(color.red.toDouble(), color.green.toDouble(), color.blue.toDouble())

private fun ensureContrastColor(candidate: Color, surfaces: List<Color>, floor: Double, raiseTone: Boolean): Color {
    val surfaceLuminances = surfaces.map(::colorLuminance)
    fun meetsFloor(color: Color): Boolean {
        val lum = colorLuminance(color)
        return surfaceLuminances.all { surfaceLum -> WcagContrast.contrastRatio(lum, surfaceLum) >= floor }
    }
    if (meetsFloor(candidate)) return candidate
    val hct = Hct.fromInt(candidate.toArgb())
    val step = if (raiseTone) 1.0 else -1.0
    var tone = hct.tone + step
    while (tone in MIN_ADJUSTABLE_TONE..MAX_HCT_TONE) {
        val adjusted = Color(Hct.from(hct.hue, hct.chroma, tone).toInt())
        if (meetsFloor(adjusted)) return adjusted
        tone += step
    }
    return candidate
}

private const val MIN_HCT_TONE = 0.0
private const val MIN_ADJUSTABLE_TONE = 2.0
private const val MAX_HCT_TONE = 98.0
private const val MAX_LIGHT_TONE = 100.0
private const val MAX_DARK_CONTAINER_TONE = 40.0
private const val MAX_DARK_CONTAINER_HIGHEST_TONE = 45.0
private const val MIN_LIGHT_CONTAINER_TONE = 75.0
private const val DARK_CONTAINER_LOWEST_STEP = 4.0
private const val DARK_CONTAINER_LOW_STEP = 2.0
private const val DARK_CONTAINER_HIGH_STEP = 4.0
private const val DARK_CONTAINER_HIGHEST_STEP = 8.0
private const val LIGHT_CONTAINER_LOWEST_STEP = 4.0
private const val LIGHT_CONTAINER_LOW_STEP = 2.0
private const val LIGHT_CONTAINER_HIGH_STEP = 3.0
private const val LIGHT_CONTAINER_HIGHEST_STEP = 6.0
private const val DEFAULT_CONTRAST_LEVEL = 0.0
private const val HIGH_CONTRAST_LEVEL = 1.0
private const val HIGH_CONTRAST_OUTLINE_VARIANT_ALPHA = 0.55f
private const val HCT_NEUTRAL_HUE = 220.0
private const val HCT_NEUTRAL_CHROMA = 4.0
private const val HCT_DARK_INK_TONE = 10.0
private const val HCT_LIGHT_INK_TONE = 95.0
