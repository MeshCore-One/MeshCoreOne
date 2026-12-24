package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.core.resources.R
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedRadioRow
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubScroll

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MapsSettingsScreen(
    store: MapDisplayPreferencesStore,
    onOpenOfflineMaps: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme by store.mapColorScheme.collectAsStateWithLifecycle()

    Column(modifier.preferenceHubScroll()) {
        val choices = colorSchemeChoices()
        PreferenceHubSegmentedSection(
            title = stringResource(R.string.settings_maps_appearance),
            contentModifier = Modifier.selectableGroup(),
        ) {
            choices.forEachIndexed { index, (pref, label) ->
                PreferenceHubSegmentedRadioRow(
                    label = label,
                    selected = scheme == pref,
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = choices.size),
                    onSelect = { store.setMapColorScheme(pref) },
                )
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_maps_appearance_footer))

        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
            title = stringResource(R.string.settings_maps_offline_header),
        ) {
            row {
                ListItem(
                    leadingContent = {
                        Icon(
                            painter = painterResource(AppIcons.CloudDownload),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenOfflineMaps),
                ) { Text(stringResource(R.string.settings_offline_maps_title)) }
            }
        }
    }
}
