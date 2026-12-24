package one.meshcore.whatsnew.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import one.meshcore.core.resources.R
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.icons.AppIcons
import one.meshcore.whatsnew.WhatsNewCopy
import one.meshcore.whatsnew.WhatsNewItem
import one.meshcore.whatsnew.WhatsNewRelease
import one.meshcore.whatsnew.WhatsNewSymbols

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhatsNewSheet(
    release: WhatsNewRelease,
    onDismiss: () -> Unit,
    onSupport: () -> Unit,
    onOpenReleaseNotes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
        ) {
            Text(
                text = stringResource(R.string.whatsnew_whats_new_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = PreferenceHubCardPadding),
            )
            PreferenceHubCard {
                Column(
                    Modifier.padding(PreferenceHubCardPadding),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    release.items.forEach { item ->
                        WhatsNewRow(item = item)
                    }
                }
            }
            TextButton(
                onClick = onOpenReleaseNotes,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubCardPadding),
            ) {
                Text(stringResource(R.string.whatsnew_whats_new_full_release_notes))
            }
            OutlinedButton(
                onClick = onSupport,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubCardPadding),
            ) {
                ButtonIconLabel(
                    title = stringResource(R.string.settings_support_title),
                    icon = AppIcons.Favorite,
                )
            }
            Button(
                onClick = sheetDismiss::dismiss,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubCardPadding),
            ) {
                Text(stringResource(R.string.whatsnew_whats_new_continue_button))
            }
        }
    }
}

private val WhatsNewSymbolColumnWidth = 40.dp
private val WhatsNewSymbolToTextSpacing = 16.dp
private val WhatsNewSymbolSize = 28.dp
private val WhatsNewTitleToBodySpacing = 4.dp

@Composable
private fun WhatsNewRow(item: WhatsNewItem) {
    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(WhatsNewSymbolToTextSpacing),
    ) {
        Box(
            modifier = Modifier.width(WhatsNewSymbolColumnWidth),
            contentAlignment = Alignment.TopCenter,
        ) {
            Icon(
                painter = painterResource(whatsNewRowIcon(item.symbol)),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(WhatsNewSymbolSize),
            )
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(WhatsNewTitleToBodySpacing),
        ) {
            Text(
                text = stringResource(item.copy.titleResource()),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(item.copy.descriptionResource()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@StringRes private fun WhatsNewCopy.titleResource(): Int = when (this) {
    WhatsNewCopy.BLOCKS_AND_FILTERS -> R.string.whatsnew_whats_new_blocks_and_filters_title
    WhatsNewCopy.DIRECT_MESSAGES -> R.string.whatsnew_whats_new_direct_messages_title
    WhatsNewCopy.NODE_TELEMETRY -> R.string.whatsnew_whats_new_node_telemetry_title
    WhatsNewCopy.PINNED_CHATS -> R.string.whatsnew_whats_new_pinned_chats_title
    WhatsNewCopy.READ_AND_UNREAD -> R.string.whatsnew_whats_new_read_and_unread_title
    WhatsNewCopy.ADVANCED_MAP_FILTERS -> R.string.whatsnew_whats_new_advanced_map_filters_title
    WhatsNewCopy.BLUETOOTH_AND_WIFI -> R.string.whatsnew_whats_new_bluetooth_and_wi_fi_title
    WhatsNewCopy.MORE_CHANGES -> R.string.whatsnew_whats_new_more_changes_title
    WhatsNewCopy.PATH_DETAILS -> R.string.whatsnew_whats_new_path_details_title
    WhatsNewCopy.WHO_REACTED -> R.string.whatsnew_whats_new_who_reacted_title
    WhatsNewCopy.MESSAGE_TRANSLATION -> R.string.android_whatsnew_whats_new_message_translation_title
    WhatsNewCopy.SENDER_AVATARS -> R.string.android_whatsnew_whats_new_sender_avatars_title
    WhatsNewCopy.FAILED_SENDS -> R.string.android_whatsnew_whats_new_failed_sends_title
    WhatsNewCopy.WATCHLIST -> R.string.whatsnew_whats_new_watchlist_title
    WhatsNewCopy.LIVE_MAP -> R.string.whatsnew_whats_new_live_map_title
    WhatsNewCopy.PIXEL_PAINT -> R.string.whatsnew_whats_new_pixel_paint_title
    WhatsNewCopy.RX_LOG -> R.string.whatsnew_whats_new_rx_log_title
    WhatsNewCopy.MESSAGE_SEARCH -> R.string.whatsnew_whats_new_message_search_title
    WhatsNewCopy.QUICK_REPLIES -> R.string.whatsnew_whats_new_quick_replies_title
    WhatsNewCopy.MAIDENHEAD_GRID -> R.string.whatsnew_whats_new_maidenhead_grid_title
    WhatsNewCopy.MESSAGE_ACTIONS -> R.string.whatsnew_whats_new_message_actions_title
    WhatsNewCopy.SPRUCE -> R.string.whatsnew_whats_new_spruce_title
}

@StringRes private fun WhatsNewCopy.descriptionResource(): Int = when (this) {
    WhatsNewCopy.BLOCKS_AND_FILTERS -> R.string.whatsnew_whats_new_blocks_and_filters_description
    WhatsNewCopy.DIRECT_MESSAGES -> R.string.whatsnew_whats_new_direct_messages_description
    WhatsNewCopy.NODE_TELEMETRY -> R.string.whatsnew_whats_new_node_telemetry_description
    WhatsNewCopy.PINNED_CHATS -> R.string.whatsnew_whats_new_pinned_chats_description
    WhatsNewCopy.READ_AND_UNREAD -> R.string.whatsnew_whats_new_read_and_unread_description
    WhatsNewCopy.ADVANCED_MAP_FILTERS -> R.string.whatsnew_whats_new_advanced_map_filters_description
    WhatsNewCopy.BLUETOOTH_AND_WIFI -> R.string.whatsnew_whats_new_bluetooth_and_wi_fi_description
    WhatsNewCopy.MORE_CHANGES -> R.string.whatsnew_whats_new_more_changes_description
    WhatsNewCopy.PATH_DETAILS -> R.string.whatsnew_whats_new_path_details_description
    WhatsNewCopy.WHO_REACTED -> R.string.whatsnew_whats_new_who_reacted_description
    WhatsNewCopy.MESSAGE_TRANSLATION -> R.string.android_whatsnew_whats_new_message_translation_description
    WhatsNewCopy.SENDER_AVATARS -> R.string.android_whatsnew_whats_new_sender_avatars_description
    WhatsNewCopy.FAILED_SENDS -> R.string.android_whatsnew_whats_new_failed_sends_description
    WhatsNewCopy.WATCHLIST -> R.string.whatsnew_whats_new_watchlist_description
    WhatsNewCopy.LIVE_MAP -> R.string.whatsnew_whats_new_live_map_description
    WhatsNewCopy.PIXEL_PAINT -> R.string.whatsnew_whats_new_pixel_paint_description
    WhatsNewCopy.RX_LOG -> R.string.whatsnew_whats_new_rx_log_description
    WhatsNewCopy.MESSAGE_SEARCH -> R.string.whatsnew_whats_new_message_search_description
    WhatsNewCopy.QUICK_REPLIES -> R.string.whatsnew_whats_new_quick_replies_description
    WhatsNewCopy.MAIDENHEAD_GRID -> R.string.whatsnew_whats_new_maidenhead_grid_description
    WhatsNewCopy.MESSAGE_ACTIONS -> R.string.whatsnew_whats_new_message_actions_description
    WhatsNewCopy.SPRUCE -> R.string.whatsnew_whats_new_spruce_description
}

private val WHATS_NEW_SYMBOL_ICONS: Map<String, Int> = mapOf(
    WhatsNewSymbols.TRANSLATE to AppIcons.Translate,
    WhatsNewSymbols.PERSON to AppIcons.Person,
    WhatsNewSymbols.REFRESH to AppIcons.Refresh,
    WhatsNewSymbols.ROUTE to AppIcons.Route,
    WhatsNewSymbols.REACTIONS to AppIcons.SentimentSatisfied,
    WhatsNewSymbols.PIN to AppIcons.PushPin,
    WhatsNewSymbols.ENVELOPE to AppIcons.Chat,
    WhatsNewSymbols.SLIDERS to AppIcons.FilterList,
    WhatsNewSymbols.SWAP to AppIcons.Sync,
    WhatsNewSymbols.LIST to AppIcons.ListAlt,
    WhatsNewSymbols.FILTER to AppIcons.FilterList,
    WhatsNewSymbols.PAPERPLANE to AppIcons.Send,
    WhatsNewSymbols.GAUGE to AppIcons.Sensors,
    WhatsNewSymbols.WATCHLIST to AppIcons.Storage,
    WhatsNewSymbols.LIVE_MAP to AppIcons.MapSelected,
    WhatsNewSymbols.PIXEL_PAINT to AppIcons.Palette,
    WhatsNewSymbols.RX_LOG to AppIcons.GraphicEq,
    WhatsNewSymbols.SEARCH to AppIcons.Search,
    WhatsNewSymbols.TEXT_BUBBLE to AppIcons.Chat,
    WhatsNewSymbols.GRID to AppIcons.GridOn,
    WhatsNewSymbols.HAND_TAP to AppIcons.FrontHand,
    WhatsNewSymbols.PAINTBRUSH to AppIcons.Brush,
    WhatsNewSymbols.SPARKLES to AppIcons.ListAlt,
)

@DrawableRes
internal fun whatsNewRowIcon(symbol: String): Int = WHATS_NEW_SYMBOL_ICONS[symbol] ?: AppIcons.Info
