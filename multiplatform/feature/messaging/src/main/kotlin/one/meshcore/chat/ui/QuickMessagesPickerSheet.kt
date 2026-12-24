@file:OptIn(ExperimentalMaterial3Api::class)

package one.meshcore.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.isAuthorized
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.Uuid
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.quickreplies.QuickReplyContext
import one.meshcore.quickreplies.QuickReplyPathFormat
import one.meshcore.quickreplies.QuickReplyResolver
import one.meshcore.quickreplies.QuickReplyTemplate
import one.meshcore.quickreplies.QuickReplyTemplateKind
import one.meshcore.quickreplies.QuickReplyTextCodec
import one.meshcore.quickreplies.ui.QuickRepliesSettingsSheet
import one.meshcore.quickreplies.ui.QuickReplyDisplay
import one.meshcore.quickreplies.ui.QuickReplyEditorDialog
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PlaceholderPane
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberAccessibilityAnnouncer
import java.time.Instant

@Immutable
internal data class QuickMessagesPickerItem(
    val id: Uuid,
    val template: QuickReplyTemplate,
    val resolution: QuickReplyResolver.Resolution,
    val searchableText: String,
)

internal object QuickMessagesPickerLogic {
    private const val SEARCH_THRESHOLD = 6

    fun showsSearch(itemCount: Int): Boolean = itemCount >= SEARCH_THRESHOLD

    fun buildItems(
        templates: List<QuickReplyTemplate>,
        context: QuickReplyContext,
        format: QuickReplyPathFormat,
    ): List<QuickMessagesPickerItem> = templates.mapNotNull { template ->
        val resolution = QuickReplyResolver.resolveDetailed(template, context, format)
        if (resolution is QuickReplyResolver.Resolution.Unavailable && resolution.missingToken == null) {
            return@mapNotNull null
        }
        val searchableText = when (resolution) {
            is QuickReplyResolver.Resolution.Resolved -> resolution.text
            is QuickReplyResolver.Resolution.Unavailable -> QuickReplyTextCodec.formatForEditor(template.segments)
        }
        QuickMessagesPickerItem(
            id = template.id,
            template = template,
            resolution = resolution,
            searchableText = searchableText,
        )
    }

    fun filteredItems(items: List<QuickMessagesPickerItem>, query: String): List<QuickMessagesPickerItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return items
        return items.filter { it.searchableText.contains(trimmed, ignoreCase = true) }
    }
}

private const val MINUTE_MILLIS = 60_000L

@Composable
internal fun QuickMessagesPickerSheet(
    store: QuickRepliesStore,
    effectiveRegionName: String?,
    isRadioConnected: Boolean,
    battery: BatteryInfo?,
    batteryOcvArray: List<Int>,
    nodeCoordinate: LatLng?,
    locationService: LocationService?,
    onInsert: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val quickState by store.state.collectAsStateWithLifecycle()
    val templates = quickState.standaloneTemplates
    val requiredTokens = quickState.standaloneTokens
    val showsSearch = QuickMessagesPickerLogic.showsSearch(templates.size)

    var searchText by remember { mutableStateOf("") }
    var showNewEditor by remember { mutableStateOf(false) }
    var showManageSettings by remember { mutableStateOf(false) }

    val phoneLocation by (locationService?.currentLocation ?: idlePickerLocation).collectAsStateWithLifecycle()
    val phoneAltitude by (locationService?.currentAltitudeMeters ?: idlePickerAltitude).collectAsStateWithLifecycle()
    val isRequestingLocation by (locationService?.isRequestingLocation ?: idlePickerRequesting)
        .collectAsStateWithLifecycle()

    LaunchedEffect(showsSearch) {
        if (!showsSearch) searchText = ""
    }

    val shouldRequestLocation = requiredTokens.any { it.requiresLocation } &&
        locationService?.isAuthorized == true &&
        phoneLocation == null
    LaunchedEffect(shouldRequestLocation) {
        if (shouldRequestLocation) {
            locationService.requestLocation()
        }
    }

    val needsClock = requiredTokens.any { it.usesCurrentTime }
    val minuteTick by produceState(initialValue = Instant.now(), needsClock) {
        value = Instant.now()
        if (needsClock) {
            while (true) {
                val nowMs = System.currentTimeMillis()
                val sleepMs = MINUTE_MILLIS - (nowMs % MINUTE_MILLIS)
                delay(sleepMs.coerceAtLeast(1L))
                value = Instant.now()
            }
        }
    }

    val announcer = rememberAccessibilityAnnouncer()
    val insertedAnnouncement = stringResource(R.string.chats_quick_reply_inserted_announcement)

    McModalBottomSheet(onDismiss = onDismiss) { sheetDismiss ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = SHEET_MAX_HEIGHT)
                .navigationBarsPadding(),
        ) {
            AppNestedTopBar(
                title = stringResource(R.string.chats_quick_reply_quick_messages_title),
                onClose = { sheetDismiss.dismiss() },
                windowInsets = WindowInsets(0),
                actions = {
                    TextButton(onClick = { showManageSettings = true }) {
                        Text(stringResource(R.string.chats_quick_reply_manage_action))
                    }
                },
            )

            if (templates.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = EMPTY_PADDING_H, vertical = EMPTY_PADDING_V),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(EMPTY_SPACING),
                ) {
                    PlaceholderPane(
                        title = stringResource(R.string.chats_quick_reply_empty_title),
                        subtitle = stringResource(R.string.chats_quick_reply_empty_description),
                        icon = AppIcons.Chat,
                    )
                    Button(onClick = { showNewEditor = true }) {
                        Text(stringResource(R.string.chats_quick_reply_new_quick_message_button))
                    }
                }
            } else {
                if (showsSearch) {
                    AppOutlinedTextField(
                        value = searchText,
                        onValueChange = { searchText = it },
                        placeholder = { Text(stringResource(R.string.chats_quick_reply_search_prompt)) },
                        leadingIcon = {
                            Icon(painter = painterResource(AppIcons.Search), contentDescription = null)
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SEARCH_PADDING_H, vertical = SEARCH_PADDING_V),
                    )
                }

                val context = remember(
                    isRadioConnected,
                    battery,
                    batteryOcvArray,
                    effectiveRegionName,
                    nodeCoordinate,
                    phoneLocation,
                    phoneAltitude,
                    requiredTokens,
                    minuteTick,
                ) {
                    QuickReplyDisplay.buildStandaloneContext(
                        isRadioConnected = isRadioConnected,
                        battery = battery,
                        batteryOcvArray = batteryOcvArray,
                        effectiveRegionName = effectiveRegionName,
                        nodeCoordinate = nodeCoordinate,
                        locationService = locationService,
                        requiredTokens = requiredTokens,
                        now = minuteTick,
                    )
                }

                val items = remember(templates, context, quickState.pathFormat) {
                    QuickMessagesPickerLogic.buildItems(templates, context, quickState.pathFormat)
                }
                val filtered = remember(items, searchText) {
                    QuickMessagesPickerLogic.filteredItems(items, searchText)
                }
                val waitingForLocation = requiredTokens.any { it.requiresLocation } && isRequestingLocation

                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(EMPTY_PADDING_V),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.chats_quick_reply_empty_title),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth()) {
                        items(filtered, key = { it.id.value }) { item ->
                            QuickMessagePickerRow(
                                item = item,
                                hasConnectedRadio = context.hasConnectedRadio,
                                isRequestingLocation = waitingForLocation,
                                onSelect = { text ->
                                    onInsert(text)
                                    announcer.announce(insertedAnnouncement)
                                    sheetDismiss.dismiss()
                                },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }

    if (showNewEditor) {
        QuickReplyEditorDialog(
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            template = null,
            pathFormat = quickState.pathFormat,
            onSave = { saved ->
                store.add(saved)
                showNewEditor = false
            },
            onDelete = null,
            onDismiss = { showNewEditor = false },
        )
    }

    if (showManageSettings) {
        QuickRepliesSettingsSheet(
            store = store,
            onDismiss = { showManageSettings = false },
        )
    }
}

@Composable
private fun QuickMessagePickerRow(
    item: QuickMessagesPickerItem,
    hasConnectedRadio: Boolean,
    isRequestingLocation: Boolean,
    onSelect: (String) -> Unit,
) {
    when (val resolution = item.resolution) {
        is QuickReplyResolver.Resolution.Resolved -> {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(resolution.text) },
            ) {
                Text(
                    text = resolution.text,
                    maxLines = ROW_LINE_LIMIT,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        is QuickReplyResolver.Resolution.Unavailable -> {
            val reasonRes = QuickReplyDisplay.unavailableReasonRes(
                missingToken = resolution.missingToken,
                hasConnectedRadio = hasConnectedRadio,
                isRequestingLocation = isRequestingLocation,
            )
            ListItem(
                supportingContent = {
                    Text(
                        text = stringResource(reasonRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { disabled() },
            ) {
                Text(
                    text = QuickReplyDisplay.annotatedTemplate(
                        segments = item.template.segments,
                        tokenForeground = MaterialTheme.colorScheme.onSurfaceVariant,
                        tokenBackground = MaterialTheme.colorScheme.surfaceContainerHighest,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = ROW_LINE_LIMIT,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val idlePickerLocation = MutableStateFlow<LatLng?>(null)
private val idlePickerAltitude = MutableStateFlow<Double?>(null)
private val idlePickerRequesting = MutableStateFlow(false)

private const val ROW_LINE_LIMIT = 3
private val SHEET_MAX_HEIGHT = 560.dp
private val EMPTY_PADDING_H = 24.dp
private val EMPTY_PADDING_V = 32.dp
private val EMPTY_SPACING = 16.dp
private val SEARCH_PADDING_H = 16.dp
private val SEARCH_PADDING_V = 8.dp
