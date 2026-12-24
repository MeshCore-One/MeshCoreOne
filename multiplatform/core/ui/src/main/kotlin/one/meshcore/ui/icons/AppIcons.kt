package one.meshcore.ui.icons

import androidx.annotation.DrawableRes
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import one.meshcore.core.resources.R
import one.meshcore.navigation.AppTab
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA

object AppIcons {
    @get:DrawableRes
    val Chats: Int get() = R.drawable.ic_sym_outlined_auto_chat

    @get:DrawableRes
    val ChatsSelected: Int get() = R.drawable.ic_sym_filled_auto_chat

    @get:DrawableRes
    val Nodes: Int get() = R.drawable.ic_sym_outlined_cell_tower

    @get:DrawableRes
    val NodesSelected: Int get() = R.drawable.ic_sym_filled_cell_tower

    @get:DrawableRes
    val Map: Int get() = R.drawable.ic_sym_outlined_map

    @get:DrawableRes
    val MapSelected: Int get() = R.drawable.ic_sym_filled_map

    @get:DrawableRes
    val Tools: Int get() = R.drawable.ic_sym_outlined_build

    @get:DrawableRes
    val ToolsSelected: Int get() = R.drawable.ic_sym_filled_build

    @get:DrawableRes
    val Settings: Int get() = R.drawable.ic_sym_outlined_settings

    @get:DrawableRes
    val SettingsSelected: Int get() = R.drawable.ic_sym_filled_settings

    @get:DrawableRes
    val Back: Int get() = R.drawable.ic_sym_filled_auto_arrow_back

    @get:DrawableRes
    val Close: Int get() = R.drawable.ic_sym_filled_close

    @get:DrawableRes
    val Clear: Int get() = R.drawable.ic_sym_filled_clear

    @get:DrawableRes
    val Add: Int get() = R.drawable.ic_sym_filled_add

    @get:DrawableRes
    val AddCircle: Int get() = R.drawable.ic_sym_outlined_add_circle

    @get:DrawableRes
    val AddCircleFill: Int get() = R.drawable.ic_sym_filled_add_circle

    @get:DrawableRes
    val Remove: Int get() = R.drawable.ic_sym_filled_remove

    @get:DrawableRes
    val Search: Int get() = R.drawable.ic_sym_filled_search

    @get:DrawableRes
    val MoreVert: Int get() = R.drawable.ic_sym_filled_more_vert

    @get:DrawableRes
    val Edit: Int get() = R.drawable.ic_sym_filled_edit

    @get:DrawableRes
    val Info: Int get() = R.drawable.ic_sym_filled_info

    @get:DrawableRes
    val Delete: Int get() = R.drawable.ic_sym_filled_delete

    @get:DrawableRes
    val Check: Int get() = R.drawable.ic_sym_filled_check

    @get:DrawableRes
    val CheckCircle: Int get() = R.drawable.ic_sym_filled_check_circle

    @get:DrawableRes
    val Circle: Int get() = R.drawable.ic_sym_filled_circle

    @get:DrawableRes
    val Code: Int get() = R.drawable.ic_sym_filled_code

    @get:DrawableRes
    val Warning: Int get() = R.drawable.ic_sym_filled_warning

    @get:DrawableRes
    val Error: Int get() = R.drawable.ic_sym_filled_error

    @get:DrawableRes
    val Sync: Int get() = R.drawable.ic_sym_filled_sync

    @get:DrawableRes
    val Wifi: Int get() = R.drawable.ic_sym_filled_wifi

    @get:DrawableRes
    val WifiTethering: Int get() = R.drawable.ic_sym_filled_wifi_tethering

    @get:DrawableRes
    val Bluetooth: Int get() = R.drawable.ic_sym_filled_bluetooth

    @get:DrawableRes
    val Bolt: Int get() = R.drawable.ic_sym_filled_bolt

    @get:DrawableRes
    val Refresh: Int get() = R.drawable.ic_sym_filled_refresh

    @get:DrawableRes
    val Repeat: Int get() = R.drawable.ic_sym_filled_repeat

    @get:DrawableRes
    val RecordVoiceOver: Int get() = R.drawable.ic_sym_filled_record_voice_over

    @get:DrawableRes
    val Sort: Int get() = R.drawable.ic_sym_filled_auto_sort

    @get:DrawableRes
    val Send: Int get() = R.drawable.ic_sym_filled_auto_send

    @get:DrawableRes
    val ExpandMore: Int get() = R.drawable.ic_sym_filled_expand_more

    @get:DrawableRes
    val KeyboardArrowUp: Int get() = R.drawable.ic_sym_filled_keyboard_arrow_up

    @get:DrawableRes
    val KeyboardArrowDown: Int get() = R.drawable.ic_sym_filled_keyboard_arrow_down

    @get:DrawableRes
    val KeyboardArrowLeft: Int get() = R.drawable.ic_sym_filled_auto_keyboard_arrow_left

    @get:DrawableRes
    val KeyboardArrowRight: Int get() = R.drawable.ic_sym_filled_auto_keyboard_arrow_right

    @get:DrawableRes
    val KeyboardTab: Int get() = R.drawable.ic_sym_filled_auto_keyboard_tab

    @get:DrawableRes
    val KeyboardHide: Int get() = R.drawable.ic_sym_filled_keyboard_hide

    @get:DrawableRes
    val ContentPaste: Int get() = R.drawable.ic_sym_filled_content_paste

    @get:DrawableRes
    val StopCircle: Int get() = R.drawable.ic_sym_filled_stop_circle

    @get:DrawableRes
    val Lock: Int get() = R.drawable.ic_sym_filled_lock

    @get:DrawableRes
    val LockOpen: Int get() = R.drawable.ic_sym_filled_lock_open

    @get:DrawableRes
    val Key: Int get() = R.drawable.ic_sym_filled_key

    @get:DrawableRes
    val QrCodeScanner: Int get() = R.drawable.ic_sym_filled_qr_code_scanner

    @get:DrawableRes
    val Star: Int get() = R.drawable.ic_sym_filled_star

    @get:DrawableRes
    val StarSlash: Int get() = R.drawable.ic_sym_filled_star_slash

    @get:DrawableRes
    val PushPin: Int get() = R.drawable.ic_sym_filled_push_pin

    @get:DrawableRes
    val Favorite: Int get() = R.drawable.ic_sym_filled_favorite

    @get:DrawableRes
    val FavoriteBorder: Int get() = R.drawable.ic_sym_outlined_favorite

    @get:DrawableRes
    val Feedback: Int get() = R.drawable.ic_sym_filled_feedback

    @get:DrawableRes
    val Block: Int get() = R.drawable.ic_sym_filled_block

    @get:DrawableRes
    val DoNotTouch: Int get() = R.drawable.ic_sym_filled_do_not_touch

    @get:DrawableRes
    val NoAccounts: Int get() = R.drawable.ic_sym_filled_no_accounts

    @get:DrawableRes
    val Bookmark: Int get() = R.drawable.ic_sym_filled_bookmark

    @get:DrawableRes
    val Business: Int get() = R.drawable.ic_sym_filled_business

    @get:DrawableRes
    val CalendarMonth: Int get() = R.drawable.ic_sym_filled_calendar_month

    @get:DrawableRes
    val LocationOn: Int get() = R.drawable.ic_sym_filled_location_on

    @get:DrawableRes
    val LooksOne: Int get() = R.drawable.ic_sym_filled_looks_one

    @get:DrawableRes
    val MeetingRoom: Int get() = R.drawable.ic_sym_filled_meeting_room

    @get:DrawableRes
    val Memory: Int get() = R.drawable.ic_sym_filled_memory

    @get:DrawableRes
    val Straighten: Int get() = R.drawable.ic_sym_filled_straighten

    @get:DrawableRes
    val MyLocation: Int get() = R.drawable.ic_sym_filled_my_location

    @get:DrawableRes
    val Layers: Int get() = R.drawable.ic_sym_filled_layers

    @get:DrawableRes
    val Person: Int get() = R.drawable.ic_sym_filled_person

    @get:DrawableRes
    val PersonAdd: Int get() = R.drawable.ic_sym_filled_person_add

    @get:DrawableRes
    val PersonOff: Int get() = R.drawable.ic_sym_filled_person_off

    @get:DrawableRes
    val Place: Int get() = R.drawable.ic_sym_filled_place

    @get:DrawableRes
    val AccessTime: Int get() = R.drawable.ic_sym_filled_access_time

    @get:DrawableRes
    val AccountCircle: Int get() = R.drawable.ic_sym_filled_account_circle

    @get:DrawableRes
    val Group: Int get() = R.drawable.ic_sym_filled_group

    @get:DrawableRes
    val GroupOff: Int get() = R.drawable.ic_sym_filled_group_off

    @get:DrawableRes
    val Groups: Int get() = R.drawable.ic_sym_filled_groups

    @get:DrawableRes
    val HighlightOff: Int get() = R.drawable.ic_sym_filled_highlight_off

    @get:DrawableRes
    val History: Int get() = R.drawable.ic_sym_filled_history

    @get:DrawableRes
    val Forum: Int get() = R.drawable.ic_sym_filled_forum

    @get:DrawableRes
    val FormatQuote: Int get() = R.drawable.ic_sym_filled_format_quote

    @get:DrawableRes
    val FrontHand: Int get() = R.drawable.ic_sym_filled_front_hand

    @get:DrawableRes
    val GraphicEq: Int get() = R.drawable.ic_sym_filled_graphic_eq

    @get:DrawableRes
    val Hearing: Int get() = R.drawable.ic_sym_filled_hearing

    @get:DrawableRes
    val Tag: Int get() = R.drawable.ic_sym_filled_tag

    @get:DrawableRes
    val AlternateEmail: Int get() = R.drawable.ic_sym_filled_alternate_email

    @get:DrawableRes
    val CellTower: Int get() = R.drawable.ic_sym_filled_cell_tower

    @get:DrawableRes
    val CellTowerOff: Int get() = R.drawable.ic_sym_filled_sensors_off

    @get:DrawableRes
    val BatteryFull: Int get() = R.drawable.ic_sym_filled_battery_full

    @get:DrawableRes
    val Sensors: Int get() = R.drawable.ic_sym_filled_sensors

    @get:DrawableRes
    val SentimentSatisfied: Int get() = R.drawable.ic_sym_filled_sentiment_satisfied

    @get:DrawableRes
    val Notifications: Int get() = R.drawable.ic_sym_filled_notifications

    @get:DrawableRes
    val Palette: Int get() = R.drawable.ic_sym_filled_palette

    @get:DrawableRes
    val Brush: Int get() = R.drawable.ic_sym_filled_brush

    @get:DrawableRes
    val InkEraser: Int get() = R.drawable.ic_sym_filled_ink_eraser

    @get:DrawableRes
    val FormatColorFill: Int get() = R.drawable.ic_sym_filled_format_color_fill

    @get:DrawableRes
    val GridOn: Int get() = R.drawable.ic_sym_filled_grid_on

    @get:DrawableRes
    val GridOff: Int get() = R.drawable.ic_sym_filled_grid_off

    @get:DrawableRes
    val BrokenImage: Int get() = R.drawable.ic_sym_filled_broken_image

    @get:DrawableRes
    val ImageNotSupported: Int get() = R.drawable.ic_sym_filled_image_not_supported

    @get:DrawableRes
    val CloudDownload: Int get() = R.drawable.ic_sym_filled_cloud_download

    @get:DrawableRes
    val Archive: Int get() = R.drawable.ic_sym_filled_archive

    @get:DrawableRes
    val BugReport: Int get() = R.drawable.ic_sym_filled_bug_report

    @get:DrawableRes
    val ChevronRight: Int get() = R.drawable.ic_sym_filled_auto_chevron_right

    @get:DrawableRes
    val Timeline: Int get() = R.drawable.ic_sym_filled_timeline

    @get:DrawableRes
    val Visibility: Int get() = R.drawable.ic_sym_filled_visibility

    @get:DrawableRes
    val VisibilityOff: Int get() = R.drawable.ic_sym_filled_visibility_off

    @get:DrawableRes
    val ListAlt: Int get() = R.drawable.ic_sym_filled_auto_list_alt

    @get:DrawableRes
    val Terminal: Int get() = R.drawable.ic_sym_filled_terminal

    @get:DrawableRes
    val Link: Int get() = R.drawable.ic_sym_filled_link

    @get:DrawableRes
    val LinkOff: Int get() = R.drawable.ic_sym_filled_link_off

    @get:DrawableRes
    val Share: Int get() = R.drawable.ic_sym_filled_share

    @get:DrawableRes
    val Shield: Int get() = R.drawable.ic_sym_filled_shield

    @get:DrawableRes
    val Smartphone: Int get() = R.drawable.ic_sym_filled_smartphone

    @get:DrawableRes
    val ShowChart: Int get() = R.drawable.ic_sym_filled_auto_show_chart

    @get:DrawableRes
    val Pause: Int get() = R.drawable.ic_sym_filled_pause

    @get:DrawableRes
    val PlayArrow: Int get() = R.drawable.ic_sym_filled_play_arrow

    @get:DrawableRes
    val FilterList: Int get() = R.drawable.ic_sym_filled_filter_list

    @get:DrawableRes
    val NotificationsOff: Int get() = R.drawable.ic_sym_filled_notifications_off

    @get:DrawableRes
    val StarBorder: Int get() = R.drawable.ic_sym_outlined_star

    @get:DrawableRes
    val Storage: Int get() = R.drawable.ic_sym_filled_storage

    @get:DrawableRes
    val Route: Int get() = R.drawable.ic_sym_filled_route

    @get:DrawableRes
    val Public: Int get() = R.drawable.ic_sym_filled_public

    @get:DrawableRes
    val Reply: Int get() = R.drawable.ic_sym_filled_auto_reply

    @get:DrawableRes
    val Undo: Int get() = R.drawable.ic_sym_filled_auto_undo

    @get:DrawableRes
    val Redo: Int get() = R.drawable.ic_sym_filled_auto_redo

    @get:DrawableRes
    val ContentCopy: Int get() = R.drawable.ic_sym_filled_content_copy

    @get:DrawableRes
    val Translate: Int get() = R.drawable.ic_sym_filled_translate

    @get:DrawableRes
    val Chat: Int get() = R.drawable.ic_sym_filled_auto_chat

    @DrawableRes
    fun tab(tab: AppTab, selected: Boolean): Int = when (tab) {
        AppTab.CHATS -> if (selected) ChatsSelected else Chats
        AppTab.NODES -> if (selected) NodesSelected else Nodes
        AppTab.MAP -> if (selected) MapSelected else Map
        AppTab.TOOLS -> if (selected) ToolsSelected else Tools
        AppTab.SETTINGS -> if (selected) SettingsSelected else Settings
    }
}

@Composable
fun NavigateBackIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String = stringResource(R.string.android_chats_thread_back_accessibility),
    tint: Color = Color.Unspecified,
) {
    AppIconButton(
        icon = AppIcons.Back,
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        tint = tint,
    )
}

@Composable
fun CloseIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String = stringResource(R.string.android_localizable_common_close),
    tint: Color = Color.Unspecified,
) {
    AppIconButton(
        icon = AppIcons.Close,
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        tint = tint,
    )
}

@Composable
fun ConfirmIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String = stringResource(R.string.localizable_common_save),
    tint: Color = Color.Unspecified,
) {
    AppIconButton(
        icon = AppIcons.Check,
        contentDescription = contentDescription,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        tint = tint,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = Color.Unspecified,
    iconModifier: Modifier = Modifier,
) {
    val button: @Composable (Modifier) -> Unit = { buttonModifier ->
        AppIconButton(onClick = onClick, enabled = enabled, modifier = buttonModifier) {
            val resolvedTint = when {
                tint == Color.Unspecified -> LocalContentColor.current
                !enabled -> tint.copy(alpha = DISABLED_CONTENT_ALPHA)
                else -> tint
            }
            Icon(
                painter = painterResource(icon),
                contentDescription = contentDescription,
                tint = resolvedTint,
                modifier = iconModifier,
            )
        }
    }
    if (contentDescription.isNotBlank()) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
            tooltip = { PlainTooltip { Text(contentDescription) } },
            state = rememberTooltipState(),
        ) {
            button(modifier)
        }
    } else {
        button(modifier)
    }
}

@Composable
fun AppIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = modifier, content = content)
}

@DrawableRes
fun favoriteToggleIcon(isFavorite: Boolean): Int = if (isFavorite) AppIcons.StarSlash else AppIcons.Star

@DrawableRes
fun mapFavoriteToggleIcon(isFavorite: Boolean): Int = if (isFavorite) AppIcons.StarSlash else AppIcons.StarBorder
