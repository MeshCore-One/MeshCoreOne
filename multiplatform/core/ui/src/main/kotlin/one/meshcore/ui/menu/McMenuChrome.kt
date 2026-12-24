package one.meshcore.ui.menu

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonMenu
import androidx.compose.material3.FloatingActionButtonMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleFloatingActionButton
import androidx.compose.material3.ToggleFloatingActionButtonDefaults.animateIcon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import one.meshcore.ui.AnimatedSheetDismissState
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.icons.AppIcons

val LocalActionSheetDismiss = staticCompositionLocalOf<AnimatedSheetDismissState?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McActionSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    McModalBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier,
    ) { sheetDismiss ->
        CompositionLocalProvider(LocalActionSheetDismiss provides sheetDismiss) {
            ExpressiveSheetContent(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = SHEET_BOTTOM_PADDING),
            ) {
                if (title != null) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .padding(horizontal = SHEET_H_PADDING, vertical = SHEET_TITLE_V_PADDING)
                            .semantics { heading() },
                    )
                }
                content()
            }
        }
    }
}

@Composable
fun McActionSheetItem(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes leadingIcon: Int? = null,
    @DrawableRes trailingIcon: Int? = null,
    trailingRotationDegrees: Float = 0f,
    stateDescription: String? = null,
    role: McMenuRole = McMenuRole.Default,
    enabled: Boolean = true,
    selected: Boolean = false,
    dismissOnClick: Boolean = true,
) {
    val actionSheetDismiss = LocalActionSheetDismiss.current
    val effectiveOnClick = if (dismissOnClick && actionSheetDismiss != null) {
        {
            actionSheetDismiss.dismiss()
            onClick()
        }
    } else {
        onClick
    }
    val effectiveRole = mcMenuEffectiveRole(role, selected)
    val labelColor = mcMenuLabelColor(effectiveRole).mcMenuEnabledColor(enabled)
    val iconColor = mcMenuIconColor(effectiveRole).mcMenuEnabledColor(enabled)
    val spokenState = stateDescription
    val showCheck = mcMenuShowsCheck(role, selected)
    ListItem(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                if (spokenState != null) {
                    this.stateDescription = spokenState
                }
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = effectiveOnClick),
        leadingContent = leadingIcon?.let { icon ->
            {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    tint = iconColor,
                )
            }
        },
        trailingContent = when {
            trailingIcon != null -> {
                {
                    Icon(
                        painter = painterResource(trailingIcon),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(TRAILING_ICON_SIZE)
                            .rotate(trailingRotationDegrees),
                    )
                }
            }
            showCheck -> {
                {
                    Icon(
                        painter = painterResource(AppIcons.Check),
                        contentDescription = null,
                        tint = iconColor,
                    )
                }
            }
            else -> null
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = labelColor,
        )
    }
}

@Composable
fun McActionSheetDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.padding(vertical = DIVIDER_V_PADDING),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
fun McActionSheetSectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .fillMaxWidth()
            .semantics { heading() }
            .padding(
                start = SECTION_HEADER_H_PADDING,
                end = SECTION_HEADER_H_PADDING,
                top = SECTION_HEADER_TOP_PADDING,
                bottom = SECTION_HEADER_BOTTOM_PADDING,
            ),
    )
}

@Composable
fun McActionSheetHeader(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = SHEET_H_PADDING, vertical = HEADER_V_PADDING),
        content = content,
    )
}

private val SHEET_H_PADDING = 24.dp
private val SHEET_BOTTOM_PADDING = 16.dp
private val SHEET_TITLE_V_PADDING = 8.dp
private val TRAILING_ICON_SIZE = 16.dp
private val DIVIDER_V_PADDING = 4.dp
private val HEADER_V_PADDING = 12.dp
private val SECTION_HEADER_H_PADDING = 16.dp
private val SECTION_HEADER_TOP_PADDING = 12.dp
private val SECTION_HEADER_BOTTOM_PADDING = 8.dp

@Composable
fun McMenuSectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(
            horizontal = MENU_SECTION_H_PADDING,
            vertical = MENU_SECTION_V_PADDING,
        ),
    )
}

@Composable
fun McMenuDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier = modifier.padding(vertical = MENU_DIVIDER_V_PADDING))
}

private val MENU_SECTION_H_PADDING = 12.dp
private val MENU_SECTION_V_PADDING = 8.dp
private val MENU_DIVIDER_V_PADDING = 4.dp

object McMenuColors {
    fun labelColor(role: McMenuRole, onSurface: Color, error: Color): Color = when (role) {
        McMenuRole.Default, McMenuRole.Selected -> onSurface
        McMenuRole.Destructive -> error
    }

    fun iconColor(role: McMenuRole, onSurfaceVariant: Color, error: Color): Color = when (role) {
        McMenuRole.Default, McMenuRole.Selected -> onSurfaceVariant
        McMenuRole.Destructive -> error
    }
}

@Composable
internal fun mcMenuLabelColor(role: McMenuRole): Color = McMenuColors.labelColor(
    role = role,
    onSurface = MaterialTheme.colorScheme.onSurface,
    error = MaterialTheme.colorScheme.error,
)

@Composable
internal fun mcMenuIconColor(role: McMenuRole): Color = McMenuColors.iconColor(
    role = role,
    onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant,
    error = MaterialTheme.colorScheme.error,
)

internal fun Color.mcMenuEnabledColor(enabled: Boolean): Color =
    if (enabled) this else copy(alpha = MC_MENU_DISABLED_ALPHA)

internal const val MC_MENU_DISABLED_ALPHA = 0.38f

@Composable
fun McMenuItem(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes leadingIcon: Int? = null,
    role: McMenuRole = McMenuRole.Default,
    enabled: Boolean = true,
    selected: Boolean? = null,
) {
    val isSelected = selected == true
    val effectiveRole = mcMenuEffectiveRole(role, isSelected)
    val labelColor = mcMenuLabelColor(effectiveRole)
    val iconColor = mcMenuIconColor(effectiveRole)
    val shownLabel = labelColor.mcMenuEnabledColor(enabled)
    val shownIcon = iconColor.mcMenuEnabledColor(enabled)
    val showCheck = mcMenuShowsCheck(role, isSelected)
    val itemModifier = if (selected != null) {
        modifier.semantics { this.selected = selected }
    } else {
        modifier
    }
    DropdownMenuItem(
        text = { Text(text = text, color = shownLabel) },
        onClick = onClick,
        modifier = itemModifier,
        leadingIcon = leadingIcon?.let { vector ->
            {
                Icon(painter = painterResource(vector), contentDescription = null, tint = shownIcon)
            }
        },
        trailingIcon = if (showCheck) {
            {
                Icon(
                    painter = painterResource(AppIcons.Check),
                    contentDescription = null,
                    tint = shownIcon,
                )
            }
        } else {
            null
        },
        enabled = enabled,
        colors = MenuDefaults.itemColors(
            textColor = labelColor,
            leadingIconColor = iconColor,
            trailingIconColor = iconColor,
            disabledTextColor = labelColor.copy(alpha = MC_MENU_DISABLED_ALPHA),
            disabledLeadingIconColor = iconColor.copy(alpha = MC_MENU_DISABLED_ALPHA),
            disabledTrailingIconColor = iconColor.copy(alpha = MC_MENU_DISABLED_ALPHA),
        ),
    )
}

enum class McMenuRole {
    Default,
    Destructive,
    Selected,
}

internal fun mcMenuEffectiveRole(role: McMenuRole, selected: Boolean): McMenuRole = when {
    role == McMenuRole.Destructive -> McMenuRole.Destructive
    selected || role == McMenuRole.Selected -> McMenuRole.Selected
    else -> McMenuRole.Default
}

internal fun mcMenuShowsCheck(role: McMenuRole, selected: Boolean): Boolean = selected || role == McMenuRole.Selected

data class McFabMenuItem(val label: String, val icon: Int, val onClick: () -> Unit, val enabled: Boolean = true)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun McFabMenu(
    expandedContentDescription: String,
    @DrawableRes collapsedIcon: Int,
    items: List<McFabMenuItem>,
    modifier: Modifier = Modifier,
    collapsedContentDescription: String = expandedContentDescription,
    expanded: Boolean? = null,
    onExpandedChange: ((Boolean) -> Unit)? = null,
) {
    require(items.size in FAB_MENU_MIN_ITEMS..FAB_MENU_MAX_ITEMS) {
        "McFabMenu requires $FAB_MENU_MIN_ITEMS–$FAB_MENU_MAX_ITEMS items, got ${items.size}"
    }
    var internalExpanded by remember { mutableStateOf(false) }
    val isExpanded = expanded ?: internalExpanded
    val setExpanded: (Boolean) -> Unit = { next ->
        if (onExpandedChange != null) onExpandedChange(next) else internalExpanded = next
    }
    val backState = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        state = backState,
        isBackEnabled = isExpanded,
        onBackCompleted = { setExpanded(false) },
    )

    FloatingActionButtonMenu(
        expanded = isExpanded,
        modifier = modifier,
        button = {
            ToggleFloatingActionButton(
                checked = isExpanded,
                onCheckedChange = setExpanded,
                modifier = Modifier.semantics {
                    contentDescription = if (isExpanded) expandedContentDescription else collapsedContentDescription
                },
            ) {
                val iconVector by remember {
                    derivedStateOf { if (checkedProgress > ICON_SWITCH_THRESHOLD) AppIcons.Close else collapsedIcon }
                }
                Icon(
                    painter = painterResource(iconVector),
                    contentDescription = null,
                    modifier = Modifier.animateIcon(
                        checkedProgress = { checkedProgress },
                    ),
                )
            }
        },
    ) {
        items.forEach { item ->
            val containerColor = if (item.enabled) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = DISABLED_ALPHA)
            }
            val contentColor = if (item.enabled) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = DISABLED_ALPHA)
            }
            if (item.enabled) {
                FloatingActionButtonMenuItem(
                    onClick = {
                        setExpanded(false)
                        item.onClick()
                    },
                    text = { Text(text = item.label) },
                    icon = { Icon(painter = painterResource(item.icon), contentDescription = null) },
                    containerColor = containerColor,
                    contentColor = contentColor,
                    modifier = Modifier.semantics { contentDescription = item.label },
                )
            } else {
                Surface(
                    enabled = false,
                    onClick = {},
                    shape = CircleShape,
                    color = containerColor,
                    contentColor = contentColor,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    modifier = Modifier
                        .defaultMinSize(minHeight = FAB_ITEM_MIN_HEIGHT_DP.dp)
                        .semantics(mergeDescendants = true) {
                            contentDescription = item.label
                            disabled()
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = FAB_ITEM_H_PADDING_DP.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(FAB_ITEM_ICON_GAP_DP.dp),
                    ) {
                        Icon(painter = painterResource(item.icon), contentDescription = null)
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.semantics { hideFromAccessibility() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun McFabDismissScrim(expanded: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    if (!expanded) return
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = FAB_SCRIM_ALPHA))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
    )
}

object McFabMenuRules {
    const val MIN_ITEMS: Int = 2
    const val MAX_ITEMS: Int = 6

    fun isValidItemCount(count: Int): Boolean = count in MIN_ITEMS..MAX_ITEMS
}

private const val FAB_MENU_MIN_ITEMS = McFabMenuRules.MIN_ITEMS
private const val FAB_MENU_MAX_ITEMS = McFabMenuRules.MAX_ITEMS
private const val ICON_SWITCH_THRESHOLD = 0.5f
private const val DISABLED_ALPHA = 0.38f
private const val FAB_SCRIM_ALPHA = 0.32f
private const val FAB_ITEM_MIN_HEIGHT_DP = 56
private const val FAB_ITEM_H_PADDING_DP = 24
private const val FAB_ITEM_ICON_GAP_DP = 8
