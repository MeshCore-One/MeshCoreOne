package one.meshcore.settings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import one.meshcore.battery.LowBatteryAlertPolicy
import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.SideloadDistribution
import one.meshcore.chat.translation.platformLanguageDisplayName
import one.meshcore.chat.translation.platformPreferredLanguage
import one.meshcore.connection.RadioCleanupItem
import one.meshcore.connection.RadioCleanupState
import one.meshcore.contact.ui.toComposeColor
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.notification.NotificationPreferencesSnapshot
import one.meshcore.notification.StoredNotificationPreferences
import one.meshcore.settings.ChatDisplayPreferencesStore
import one.meshcore.settings.TranslationTargetPreferencesStore
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.AppTheme
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.theme.ThemeAccess
import one.meshcore.theme.ThemeRegistry
import one.meshcore.theme.platformDefaultThemeUsesWallpaperColors
import one.meshcore.theme.platformDynamicColorHandlesContrast
import one.meshcore.theme.platformDynamicColorScheme
import one.meshcore.theme.resolveAppIsDark
import one.meshcore.theme.withHighContrast
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalHighContrast
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionUiState
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedRadioRow
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.preferenceHubSegmentedColors
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberReduceMotion
import java.text.NumberFormat
import java.util.Locale

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppearanceSettingsScreen(
    store: AppearancePreferencesStore,
    entitlements: EntitlementStore? = null,
    onPurchaseMoreThemes: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    billingEnabled: Boolean = SideloadDistribution.BILLING_ENABLED,
) {
    val scheme by store.colorScheme.collectAsStateWithLifecycle()
    val themeId by store.selectedThemeId.collectAsStateWithLifecycle()
    val ownedProducts = entitlements?.ownedProducts?.collectAsStateWithLifecycle()?.value.orEmpty()
    // Collected, not just read: a query that answers "nothing owned" leaves the owned set unchanged,
    // so this flag is the only signal that the revert may now run.
    val entitlementsAuthoritative = entitlements?.isAuthoritative?.collectAsStateWithLifecycle()?.value ?: true
    val haptics = rememberAppHaptics()
    val systemDark = isSystemInDarkTheme()
    var previewThemeId by rememberSaveable { mutableStateOf<String?>(null) }

    val unlockedById = remember(entitlements, ownedProducts, billingEnabled) {
        ThemeRegistry.all.associate { theme ->
            theme.id to ThemeAccess.isAccessible(theme.id, entitlements, billingEnabled)
        }
    }
    val displayState = resolveAppearanceDisplayState(
        activeThemeId = themeId,
        previewThemeId = previewThemeId,
        storedScheme = scheme,
        systemDark = systemDark,
        isThemeOwned = { unlockedById[it] == true },
    )

    LaunchedEffect(themeId, ownedProducts, entitlementsAuthoritative, billingEnabled) {
        ThemeAccess.persistAccessibleThemeId(themeId, entitlements, store, billingEnabled)
    }

    LaunchedEffect(previewThemeId, unlockedById) {
        val auditioned = previewThemeId ?: return@LaunchedEffect
        if (unlockedById[auditioned] == true) {
            store.setSelectedThemeId(auditioned)
            previewThemeId = null
        }
    }

    Column(modifier.preferenceHubScroll()) {
        val displayedThemeName = appearanceThemeDisplayName(displayState.displayedTheme.id)
        AppearanceChatPreviewCard(
            theme = displayState.displayedTheme,
            useDark = displayState.effectiveDarkTheme,
            isAuditioning = displayState.isAuditioning,
            themeDisplayName = displayedThemeName,
            modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding, vertical = 8.dp),
        )

        val schemeChoices = colorSchemeChoices()
        PreferenceHubSegmentedSection(
            title = stringResource(R.string.settings_appearance_scheme_header),
            contentModifier = Modifier.selectableGroup(),
        ) {
            schemeChoices.forEachIndexed { index, (pref, label) ->
                val optionEnabled = !displayState.isDarkOnly || pref == AppColorSchemePreference.DARK
                PreferenceHubSegmentedRadioRow(
                    label = label,
                    selected = displayState.displayedSchemePreference == pref,
                    enabled = optionEnabled,
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = schemeChoices.size),
                    onSelect = {
                        if (!displayState.isDarkOnly) {
                            haptics.selection()
                            store.setColorScheme(pref)
                        }
                    },
                )
            }
        }

        AppearanceThemeSectionHeader(
            displayedThemeName = displayedThemeName,
            isDarkOnly = displayState.isDarkOnly,
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
        )
        PreferenceHubSegmentedSection(
            title = null,
            contentModifier = Modifier.selectableGroup(),
        ) {
            ThemeRegistry.all.forEachIndexed { index, theme ->
                val unlocked = unlockedById.getValue(theme.id)
                val isDisplayed = displayState.displayedTheme.id == theme.id
                val isPreviewing = displayState.isAuditioning && isDisplayed
                val label = appearanceThemeDisplayName(theme.id)
                val spokenName = themeSwatchSpokenName(
                    themeName = label,
                    isDualMode = theme.isDualMode,
                    dualTemplate = stringResource(R.string.settings_appearance_accessibility_swatch_dual_mode),
                    darkOnlyTemplate = stringResource(
                        R.string.settings_appearance_accessibility_swatch_dark_only,
                    ),
                )
                val lockedDescription = formatTemplate(
                    stringResource(R.string.settings_support_accessibility_theme_card_locked_label),
                    listOf(spokenName),
                )
                val selectedDescription = formatTemplate(
                    stringResource(R.string.settings_appearance_accessibility_theme_card_selected_label),
                    listOf(spokenName),
                )
                val ownedDescription = formatTemplate(
                    stringResource(R.string.settings_appearance_accessibility_theme_card_owned_label),
                    listOf(spokenName),
                )
                val clickHint = stringResource(
                    if (unlocked) {
                        R.string.settings_appearance_accessibility_theme_card_owned_hint
                    } else {
                        R.string.settings_appearance_accessibility_theme_card_locked_hint
                    },
                )
                ThemeCardRow(
                    theme = theme,
                    label = label,
                    selected = isDisplayed,
                    unlocked = unlocked,
                    isPreviewing = isPreviewing,
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = ThemeRegistry.all.size),
                    description = when {
                        !unlocked -> lockedDescription
                        isDisplayed && !isPreviewing -> selectedDescription
                        else -> ownedDescription
                    },
                    clickHint = if (isDisplayed) null else clickHint,
                    caption = if (theme.id == AppTheme.DEFAULT_ID && platformDefaultThemeUsesWallpaperColors()) {
                        stringResource(R.string.android_appearance_default_uses_wallpaper)
                    } else {
                        null
                    },
                    onSelect = {
                        haptics.selection()
                        if (unlocked) {
                            previewThemeId = null
                            store.setSelectedThemeId(theme.id)
                        } else {
                            previewThemeId = theme.id
                        }
                    },
                )
            }
        }
        if (billingEnabled) {
            val hasLockedThemes = unlockedById.values.any { !it }
            if (hasLockedThemes && onPurchaseMoreThemes != null) {
                OutlinedButton(
                    onClick = onPurchaseMoreThemes,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = PreferenceHubHorizontalPadding,
                            end = PreferenceHubHorizontalPadding,
                            top = PreferenceHubCardPadding,
                        ),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.FavoriteBorder),
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp).size(18.dp),
                    )
                    Text(stringResource(R.string.settings_appearance_more_themes_link))
                }
                PreferenceHubFooter(stringResource(R.string.settings_appearance_themes_footer))
            } else if (!hasLockedThemes) {
                PreferenceHubFooter(stringResource(R.string.settings_appearance_themes_all_unlocked_footer))
            }
        }
    }
}

@Immutable
internal data class AppearanceDisplayState(
    val displayedTheme: AppTheme,
    val isAuditioning: Boolean,
    val isDarkOnly: Boolean,
    val displayedSchemePreference: AppColorSchemePreference,
    val effectiveDarkTheme: Boolean,
)

internal fun resolveAppearanceDisplayState(
    activeThemeId: String,
    previewThemeId: String?,
    storedScheme: AppColorSchemePreference,
    systemDark: Boolean,
    isThemeOwned: (String) -> Boolean,
): AppearanceDisplayState {
    val activeTheme = ThemeRegistry.byId(activeThemeId)
    val previewTheme = previewThemeId?.let { id ->
        if (isThemeOwned(id)) null else ThemeRegistry.byId(id)
    }
    val displayedTheme = previewTheme ?: activeTheme
    val isAuditioning = previewTheme != null
    val isDarkOnly = displayedTheme.forceDark == true
    val displayedSchemePreference = if (isDarkOnly) AppColorSchemePreference.DARK else storedScheme
    val effectiveDarkTheme = resolveAppIsDark(storedScheme, systemDark, displayedTheme.forceDark)
    return AppearanceDisplayState(
        displayedTheme = displayedTheme,
        isAuditioning = isAuditioning,
        isDarkOnly = isDarkOnly,
        displayedSchemePreference = displayedSchemePreference,
        effectiveDarkTheme = effectiveDarkTheme,
    )
}

@Composable
internal fun rememberThemePreviewColorScheme(theme: AppTheme, useDark: Boolean, highContrast: Boolean): ColorScheme {
    val dynamicScheme = if (theme.id == AppTheme.DEFAULT_ID) {
        platformDynamicColorScheme(useDark)
    } else {
        null
    }
    return remember(theme.id, useDark, highContrast, dynamicScheme) {
        dynamicScheme?.let {
            if (highContrast && !platformDynamicColorHandlesContrast()) it.withHighContrast(useDark) else it
        } ?: theme.materialColorScheme(useDark, highContrast)
    }
}

@Composable
internal fun AppearanceChatPreviewCard(
    theme: AppTheme,
    useDark: Boolean,
    isAuditioning: Boolean,
    themeDisplayName: String,
    modifier: Modifier = Modifier,
) {
    val highContrast = LocalHighContrast.current
    val previewScheme = rememberThemePreviewColorScheme(theme, useDark, highContrast)
    val senderName = stringResource(R.string.settings_appearance_preview_sample_sender)
    val sampleMessage = stringResource(R.string.settings_appearance_preview_sample_message)
    val sampleOutgoing = stringResource(R.string.settings_appearance_preview_sample_outgoing)
    val previewBadge = stringResource(R.string.settings_appearance_preview_badge)
    val accessibilityLabel = formatTemplate(
        stringResource(R.string.settings_appearance_preview_accessibility_sample_label),
        listOf(themeDisplayName),
    )
    val senderColor = remember(theme, senderName, useDark, highContrast) {
        theme.identityGamut.colorForName(
            name = senderName,
            backgroundLuminances = theme.identitySurfaceLuminances(useDark),
            highContrast = highContrast,
        ).toComposeColor()
    }

    MaterialTheme(colorScheme = previewScheme) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .clearAndSetSemantics { contentDescription = accessibilityLabel },
            shape = MaterialTheme.shapes.extraLarge,
            color = previewScheme.background,
            border = BorderStroke(1.dp, previewScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = senderName,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = senderColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(start = 4.dp),
                        )
                        if (isAuditioning) {
                            Surface(
                                shape = CircleShape,
                                color = previewScheme.primary,
                            ) {
                                Text(
                                    text = previewBadge,
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = previewScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = previewScheme.surfaceContainerHigh,
                            modifier = Modifier.widthIn(max = PREVIEW_BUBBLE_MAX_WIDTH),
                        ) {
                            Text(
                                text = sampleMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = previewScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = previewScheme.primary,
                        modifier = Modifier.widthIn(max = PREVIEW_BUBBLE_MAX_WIDTH),
                    ) {
                        Text(
                            text = sampleOutgoing,
                            style = MaterialTheme.typography.bodyMedium,
                            color = previewScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppearanceThemeSectionHeader(
    displayedThemeName: String,
    isDarkOnly: Boolean,
    modifier: Modifier = Modifier,
) {
    val modeLabel = stringResource(
        if (isDarkOnly) {
            R.string.settings_appearance_preview_dark_only
        } else {
            R.string.settings_appearance_preview_dual_mode
        },
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubHorizontalPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.settings_appearance_themes_header),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = "$displayedThemeName · $modeLabel",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun appearanceThemeDisplayName(id: String): String = appearanceThemeDisplayName(
    id = id,
    names = AppearanceThemeNames(
        default = stringResource(R.string.settings_support_theme_default),
        ember = stringResource(R.string.settings_support_theme_ember),
        fern = stringResource(R.string.settings_support_theme_fern),
        marine = stringResource(R.string.settings_support_theme_marine),
        olive = stringResource(R.string.settings_support_theme_olive),
        lavender = stringResource(R.string.settings_support_theme_lavender),
        spruce = stringResource(R.string.settings_support_theme_spruce),
    ),
)

internal fun appearanceThemeDisplayName(id: String, names: AppearanceThemeNames): String = when (id) {
    AppTheme.DEFAULT_ID -> names.default
    "ember" -> names.ember
    "fern" -> names.fern
    "marine" -> names.marine
    "olive" -> names.olive
    "lavender" -> names.lavender
    "spruce" -> names.spruce
    "sakura" -> APPEARANCE_THEME_SAKURA
    "solarized" -> APPEARANCE_THEME_SOLARIZED
    "nord" -> APPEARANCE_THEME_NORD
    "catppuccin" -> APPEARANCE_THEME_CATPPUCCIN
    else -> id
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ThemeCardRow(
    theme: AppTheme,
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    unlocked: Boolean = true,
    isPreviewing: Boolean = false,
    description: String,
    clickHint: String? = null,
    caption: String? = null,
    shapes: ListItemShapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
) {
    val supportingVisible = caption != null || !unlocked || isPreviewing
    SegmentedListItem(
        selected = selected,
        onClick = { if (!selected) onSelect() },
        shapes = shapes,
        colors = preferenceHubSegmentedColors(),
        supportingContent = if (supportingVisible) {
            {
                Column {
                    if (caption != null) {
                        Text(caption)
                    }
                    if (isPreviewing) {
                        Text(
                            text = stringResource(R.string.settings_appearance_preview_badge),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else if (!unlocked) {
                        Text(stringResource(R.string.settings_appearance_more_themes_link))
                    }
                }
            }
        } else {
            null
        },
        leadingContent = { ThemeSwatch(theme = theme, selected = selected) },
        trailingContent = if (!unlocked) {
            {
                Icon(
                    painter = painterResource(AppIcons.Lock),
                    contentDescription = null,
                    tint = if (isPreviewing) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        } else {
            {
                RadioButton(
                    selected = selected,
                    onClick = null,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (!unlocked && !isPreviewing) LOCKED_THEME_ALPHA else 1f)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                role = Role.RadioButton
                if (clickHint != null) {
                    onClick(label = clickHint) {
                        if (!selected) onSelect()
                        true
                    }
                }
            },
    ) {
        Text(label)
    }
}

@Composable
private fun ThemeSwatch(theme: AppTheme, selected: Boolean) {
    ThemeColorSwatch(
        theme = theme,
        diameter = APPEARANCE_THEME_SWATCH_DIAMETER,
        dotSize = APPEARANCE_THEME_SWATCH_DOT,
        borderWidth = if (selected) APPEARANCE_THEME_SWATCH_SELECTED_BORDER else APPEARANCE_THEME_SWATCH_REST_BORDER,
        borderColor = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outlineVariant
        },
    )
}

private val APPEARANCE_THEME_SWATCH_DIAMETER = 40.dp
private val APPEARANCE_THEME_SWATCH_DOT = 10.dp
private val APPEARANCE_THEME_SWATCH_SELECTED_BORDER = 2.dp
private val APPEARANCE_THEME_SWATCH_REST_BORDER = 1.dp

private const val LOCKED_THEME_ALPHA = 0.55f
private val PREVIEW_BUBBLE_MAX_WIDTH = 280.dp

internal const val APPEARANCE_THEME_SAKURA = "Sakura"
internal const val APPEARANCE_THEME_SOLARIZED = "Solarized"
internal const val APPEARANCE_THEME_NORD = "Nord"
internal const val APPEARANCE_THEME_CATPPUCCIN = "Catppuccin"

internal val AppTheme.isDualMode: Boolean get() = forceDark == null

internal fun themeSwatchSpokenName(
    themeName: String,
    isDualMode: Boolean,
    dualTemplate: String,
    darkOnlyTemplate: String,
): String = formatTemplate(
    if (isDualMode) dualTemplate else darkOnlyTemplate,
    listOf(themeName),
)

@Composable
fun ChatSettingsScreen(
    store: ChatDisplayPreferencesStore,
    modifier: Modifier = Modifier,
    radioCleanup: List<RadioCleanupItem> = emptyList(),
    onRetryRadioCleanup: (Uuid) -> Unit = {},
    onOpenQuickReplies: (() -> Unit)? = null,
) {
    val prefs by store.state.collectAsStateWithLifecycle()
    val reduceMotion = rememberReduceMotion()

    Column(modifier.preferenceHubScroll()) {
        PreferenceHubSegmentedGroup {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_reply_with_quote_toggle),
                    checked = prefs.replyWithQuote,
                    onCheckedChange = store::setReplyWithQuote,
                    leadingIcon = AppIcons.FormatQuote,
                )
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_reply_with_quote_footer))

        if (onOpenQuickReplies != null) {
            PreferenceHubSegmentedGroup(modifier = Modifier.padding(top = PreferenceHubSectionGap)) {
                row {
                    ListItem(
                        leadingContent = {
                            Icon(
                                painter = painterResource(AppIcons.Chat),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        trailingContent = {
                            Icon(
                                painter = painterResource(AppIcons.ChevronRight),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenQuickReplies),
                    ) {
                        Text(stringResource(R.string.settings_quick_replies_title))
                    }
                }
            }
        }

        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
            title = stringResource(R.string.settings_link_previews_header),
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_link_previews_toggle),
                    checked = prefs.linkPreviewsEnabled,
                    onCheckedChange = store::setLinkPreviewsEnabled,
                    leadingIcon = AppIcons.Link,
                )
            }
            if (prefs.linkPreviewsEnabled) {
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_link_previews_show_in_d_ms),
                        checked = prefs.linkPreviewsAutoResolveDM,
                        onCheckedChange = store::setLinkPreviewsAutoResolveDM,
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_link_previews_show_in_channels),
                        checked = prefs.linkPreviewsAutoResolveChannels,
                        onCheckedChange = store::setLinkPreviewsAutoResolveChannels,
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_inline_images_auto_play_gifs),
                        checked = prefs.autoPlayGIFs,
                        onCheckedChange = store::setAutoPlayGIFs,
                    )
                }
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_link_previews_footer))
        if (prefs.linkPreviewsEnabled && reduceMotion) {
            PreferenceHubFooter(stringResource(R.string.settings_link_previews_reduce_motion_note))
        }

        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
            title = stringResource(R.string.settings_map_previews_header),
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_map_previews_toggle),
                    checked = prefs.showMapPreviewThumbnails,
                    onCheckedChange = store::setShowMapPreviewThumbnails,
                    leadingIcon = AppIcons.MapSelected,
                )
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_map_previews_footer))

        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
            title = stringResource(R.string.settings_messages_header),
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_messages_show_incoming_path),
                    checked = prefs.showIncomingPath,
                    onCheckedChange = store::setShowIncomingPath,
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_messages_show_incoming_hop_count),
                    checked = prefs.showIncomingHopCount,
                    onCheckedChange = store::setShowIncomingHopCount,
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_messages_show_incoming_region),
                    checked = prefs.showIncomingRegion,
                    onCheckedChange = store::setShowIncomingRegion,
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_messages_show_incoming_heard_count),
                    checked = prefs.showIncomingHeardCount,
                    onCheckedChange = store::setShowIncomingHeardCount,
                )
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_messages_footer))

        if (radioCleanup.isNotEmpty()) {
            RadioCleanupSegmentedSection(
                items = radioCleanup,
                onRetryRadioCleanup = onRetryRadioCleanup,
            )
        }
    }
}

@Composable
private fun RadioCleanupSegmentedSection(items: List<RadioCleanupItem>, onRetryRadioCleanup: (Uuid) -> Unit) {
    PreferenceHubSegmentedGroup(
        modifier = Modifier.padding(top = PreferenceHubSectionGap),
        title = stringResource(R.string.settings_radio_cleanup_title),
    ) {
        items.forEach { item ->
            row {
                ListItem(
                    supportingContent = {
                        when (item.state) {
                            RadioCleanupState.RUNNING -> Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CLEANUP_STATUS_GAP),
                            ) {
                                CircularProgressIndicator(
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(CLEANUP_SPINNER_SIZE),
                                    strokeWidth = CLEANUP_SPINNER_STROKE,
                                )
                                Text(stringResource(R.string.settings_radio_cleanup_running))
                            }
                            RadioCleanupState.FAILED -> Text(stringResource(R.string.settings_radio_cleanup_failed))
                            RadioCleanupState.COMPLETED ->
                                Text(stringResource(R.string.settings_radio_cleanup_completed))
                        }
                    },
                    trailingContent = if (item.state == RadioCleanupState.FAILED) {
                        {
                            val retryDescription = stringResource(
                                R.string.settings_radio_cleanup_retry_accessibility,
                                item.radioName,
                            )
                            TextButton(
                                onClick = { onRetryRadioCleanup(item.radioId) },
                                modifier = Modifier.semantics { contentDescription = retryDescription },
                            ) {
                                Text(stringResource(R.string.localizable_common_try_again))
                            }
                        }
                    } else {
                        null
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                ) { Text(item.radioName) }
            }
        }
    }
}

private val CLEANUP_STATUS_GAP = 8.dp
private val CLEANUP_SPINNER_SIZE = 16.dp
private val CLEANUP_SPINNER_STROKE = 2.dp

@Composable
fun LanguageSettingsScreen(
    store: TranslationTargetPreferencesStore,
    onOpenAppLanguage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val prefs by store.state.collectAsStateWithLifecycle()
    val uiBridge = LocalActivityUiHost.current
    val pickerTags = uiBridge.appLanguagePickerTags
    val selectedTag = uiBridge.selectedAppLanguageTag
    var showLanguagePicker by remember { mutableStateOf(false) }
    val displayLocale = LocalLocale.current.language
    val appLanguageName = if (selectedTag != null) {
        platformLanguageDisplayName(code = selectedTag, inLocale = displayLocale)
    } else {
        platformLanguageDisplayName(code = platformPreferredLanguage(), inLocale = displayLocale)
    }

    if (showLanguagePicker) {
        AppLanguagePickerDialog(
            tags = pickerTags,
            selectedTag = selectedTag,
            displayLocale = displayLocale,
            onSelect = { tag ->
                uiBridge.setAppLanguageTag(tag)
                showLanguagePicker = false
            },
            onDismiss = { showLanguagePicker = false },
        )
    }

    Column(modifier.preferenceHubScroll()) {
        PreferenceHubSegmentedGroup {
            row {
                ListItem(
                    trailingContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(LANGUAGE_LINK_GAP),
                        ) {
                            Text(
                                text = appLanguageName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Icon(
                                painter = painterResource(AppIcons.Link),
                                contentDescription = stringResource(
                                    R.string.android_settings_language_app_language_accessibility_hint,
                                ),
                            )
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth().clickable {
                        if (pickerTags.isNotEmpty()) showLanguagePicker = true else onOpenAppLanguage()
                    },
                ) { Text(stringResource(R.string.settings_language_app_language_title)) }
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_language_app_language_footer))

        PreferenceHubSegmentedGroup(modifier = Modifier.padding(top = PreferenceHubSectionGap)) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_language_translation_offers_title),
                    checked = prefs.translationOffersEnabled,
                    onCheckedChange = store::setTranslationOffersEnabled,
                )
            }
        }
        PreferenceHubFooter(
            stringResource(
                if (prefs.translationOffersEnabled) {
                    R.string.android_settings_language_default_translation_app_footer
                } else {
                    R.string.settings_language_translation_offers_off_footer
                },
            ),
        )
    }
}

@Composable
private fun AppLanguagePickerDialog(
    tags: List<String>,
    selectedTag: String?,
    displayLocale: String,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_language_app_language_title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                AppLanguageOptionRow(
                    label = stringResource(R.string.settings_appearance_scheme_system),
                    selected = selectedTag == null,
                    onClick = { onSelect(null) },
                )
                tags.forEach { tag ->
                    AppLanguageOptionRow(
                        label = platformLanguageDisplayName(code = tag, inLocale = displayLocale),
                        selected = selectedTag.equals(tag, ignoreCase = true),
                        onClick = { onSelect(tag) },
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}

@Composable
private fun AppLanguageOptionRow(label: String, selected: Boolean, onClick: () -> Unit) {
    ListItem(
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().selectable(
            selected = selected,
            onClick = onClick,
            role = Role.RadioButton,
        ),
    ) { Text(label) }
}

private val LANGUAGE_LINK_GAP = 4.dp

@Composable
fun NotificationSettingsScreen(
    preferences: StoredNotificationPreferences,
    isNotificationsAuthorized: () -> Boolean = { true },
    isNotificationPermissionDetermined: () -> Boolean = { true },
    onRequestNotificationPermission: () -> Unit = {},
    onOpenSystemNotificationSettings: () -> Unit = {},
    permissionState: StateFlow<PermissionUiState>? = null,
    modifier: Modifier = Modifier,
    onSetLowBatteryThreshold: ((Int) -> Unit)? = null,
) {
    var snapshot by remember { mutableStateOf(NotificationPreferencesSnapshot.AllEnabled) }
    val scope = rememberCoroutineScope()
    val osPermission = permissionState?.collectAsStateWithLifecycle()?.value
    val authorized = isNotificationsAuthorized()
    val determined = if (osPermission != null) {
        OnboardingPermission.NOTIFICATIONS in osPermission.determined
    } else {
        isNotificationPermissionDetermined()
    }

    LaunchedEffect(preferences) {
        snapshot = preferences.snapshot()
    }

    Column(modifier.preferenceHubScroll()) {
        val permission = notificationPermission(authorized, determined)
        if (permission != NotificationPermissionState.GRANTED) {
            PreferenceHubCard {
                Column(Modifier.padding(PreferenceHubCardPadding)) {
                    NotificationPermissionPrompt(
                        state = permission,
                        onRequest = onRequestNotificationPermission,
                        onOpenSystemSettings = onOpenSystemNotificationSettings,
                    )
                }
            }
            PreferenceHubFooter(stringResource(R.string.android_settings_notifications_footer))
            return
        }

        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.settings_notifications_messages_header),
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_notifications_contact_messages),
                    checked = snapshot.contactMessagesEnabled,
                    onCheckedChange = { value ->
                        snapshot = snapshot.copy(contactMessagesEnabled = value)
                        scope.launch { preferences.setContactMessagesEnabled(value) }
                    },
                    leadingIcon = AppIcons.Chat,
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_notifications_channel_messages),
                    checked = snapshot.channelMessagesEnabled,
                    onCheckedChange = { value ->
                        snapshot = snapshot.copy(channelMessagesEnabled = value)
                        scope.launch { preferences.setChannelMessagesEnabled(value) }
                    },
                    leadingIcon = AppIcons.Groups,
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_notifications_room_messages),
                    checked = snapshot.roomMessagesEnabled,
                    onCheckedChange = { value ->
                        snapshot = snapshot.copy(roomMessagesEnabled = value)
                        scope.launch { preferences.setRoomMessagesEnabled(value) }
                    },
                    leadingIcon = AppIcons.ChatsSelected,
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_notifications_reactions),
                    checked = snapshot.reactionsEnabled,
                    onCheckedChange = { value ->
                        snapshot = snapshot.copy(reactionsEnabled = value)
                        scope.launch { preferences.setReactionsEnabled(value) }
                    },
                    leadingIcon = AppIcons.SentimentSatisfied,
                )
            }
        }

        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
            title = stringResource(R.string.settings_notifications_discovery_header),
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_notifications_new_contact_discovered),
                    checked = snapshot.newContactDiscoveredEnabled,
                    onCheckedChange = { value ->
                        snapshot = snapshot.copy(newContactDiscoveredEnabled = value)
                        scope.launch {
                            preferences.setNewContactDiscoveredEnabled(value)
                            snapshot = preferences.snapshot()
                        }
                    },
                    leadingIcon = AppIcons.PersonAdd,
                )
            }
            if (snapshot.newContactDiscoveredEnabled) {
                row(modifier = Modifier.padding(start = DISCOVERY_CHILD_INDENT)) {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_notifications_discovery_companions_and_sensors),
                        checked = snapshot.discoveryContactEnabled,
                        onCheckedChange = { value ->
                            snapshot = snapshot.copy(discoveryContactEnabled = value)
                            scope.launch { preferences.setDiscoveryContactEnabled(value) }
                        },
                        leadingIcon = AppIcons.Person,
                    )
                }
                row(modifier = Modifier.padding(start = DISCOVERY_CHILD_INDENT)) {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_notifications_discovery_repeater),
                        checked = snapshot.discoveryRepeaterEnabled,
                        onCheckedChange = { value ->
                            snapshot = snapshot.copy(discoveryRepeaterEnabled = value)
                            scope.launch { preferences.setDiscoveryRepeaterEnabled(value) }
                        },
                        leadingIcon = AppIcons.CellTower,
                    )
                }
                row(modifier = Modifier.padding(start = DISCOVERY_CHILD_INDENT)) {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_notifications_discovery_room),
                        checked = snapshot.discoveryRoomEnabled,
                        onCheckedChange = { value ->
                            snapshot = snapshot.copy(discoveryRoomEnabled = value)
                            scope.launch { preferences.setDiscoveryRoomEnabled(value) }
                        },
                        leadingIcon = AppIcons.MeetingRoom,
                    )
                }
            }
        }

        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
            title = stringResource(R.string.settings_radio_header),
        ) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_notifications_low_battery),
                    checked = snapshot.lowBatteryEnabled,
                    onCheckedChange = { value ->
                        snapshot = snapshot.copy(lowBatteryEnabled = value)
                        scope.launch { preferences.setLowBatteryEnabled(value) }
                    },
                    leadingIcon = AppIcons.BatteryFull,
                )
            }
            if (snapshot.lowBatteryEnabled) {
                row {
                    LowBatteryThresholdPickerRow(
                        selectedThreshold = snapshot.lowBatteryThreshold,
                        onSelectThreshold = { value ->
                            val normalized = LowBatteryAlertPolicy.normalizedThreshold(value)
                            snapshot = snapshot.copy(lowBatteryThreshold = normalized)
                            if (onSetLowBatteryThreshold != null) {
                                onSetLowBatteryThreshold(normalized)
                            } else {
                                scope.launch { preferences.setLowBatteryThreshold(normalized) }
                            }
                        },
                    )
                }
            }
        }
        PreferenceHubFooter(
            lowBatteryFooterText(
                enabled = snapshot.lowBatteryEnabled,
                threshold = snapshot.lowBatteryThreshold,
            ),
        )
    }
}

@Composable
private fun LowBatteryThresholdPickerRow(selectedThreshold: Int, onSelectThreshold: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val locale = LocalLocale.current.platformLocale
    val normalized = LowBatteryAlertPolicy.normalizedThreshold(selectedThreshold)
    Box {
        ListItem(
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(LOW_BATTERY_PICKER_GAP),
                ) {
                    Text(
                        text = formatLowBatteryThreshold(normalized, locale),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        painter = painterResource(AppIcons.ExpandMore),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = true },
        ) {
            Text(stringResource(R.string.settings_notifications_low_battery_threshold))
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            LowBatteryAlertPolicy.ALLOWED_THRESHOLDS.forEach { threshold ->
                McMenuItem(
                    text = formatLowBatteryThreshold(threshold, locale),
                    selected = threshold == normalized,
                    onClick = {
                        expanded = false
                        onSelectThreshold(threshold)
                    },
                )
            }
        }
    }
}

@Composable
internal fun lowBatteryFooterText(enabled: Boolean, threshold: Int): String {
    if (!enabled) return stringResource(R.string.settings_notifications_low_battery_footer_off)
    val locale = LocalLocale.current.platformLocale
    val normalized = LowBatteryAlertPolicy.normalizedThreshold(threshold)
    val chosen = formatLowBatteryThreshold(normalized, locale)
    if (normalized == LowBatteryAlertPolicy.CRITICAL_FLOOR) {
        return stringResource(R.string.settings_notifications_low_battery_footer_single_alert, chosen)
    }
    val floor = formatLowBatteryThreshold(LowBatteryAlertPolicy.CRITICAL_FLOOR, locale)
    return stringResource(R.string.settings_notifications_low_battery_footer_two_alerts, chosen, floor)
}

internal fun formatLowBatteryThreshold(threshold: Int, locale: Locale = Locale.getDefault()): String =
    NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 0 }.format(threshold / PERCENT_DIVISOR)

@Composable
private fun NotificationPermissionPrompt(
    state: NotificationPermissionState,
    onRequest: () -> Unit,
    onOpenSystemSettings: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        if (state == NotificationPermissionState.NOT_ASKED) {
            Button(
                onClick = onRequest,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(painter = painterResource(AppIcons.Notifications), contentDescription = null)
                Text(
                    text = stringResource(R.string.settings_notifications_enable),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            return
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painter = painterResource(AppIcons.NotificationsOff),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.settings_notifications_disabled),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        Button(
            onClick = onOpenSystemSettings,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.settings_notifications_open_settings))
        }
    }
}

internal enum class NotificationPermissionState {
    GRANTED,

    NOT_ASKED,

    DENIED,
}

internal fun notificationPermission(authorized: Boolean, determined: Boolean): NotificationPermissionState = when {
    authorized -> NotificationPermissionState.GRANTED
    determined -> NotificationPermissionState.DENIED
    else -> NotificationPermissionState.NOT_ASKED
}

private val DISCOVERY_CHILD_INDENT = 24.dp
private val LOW_BATTERY_PICKER_GAP = 4.dp
private const val PERCENT_DIVISOR = 100.0
