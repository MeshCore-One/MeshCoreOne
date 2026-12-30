package one.meshcore.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.battery.OCVPreset
import one.meshcore.chat.ChatShareLogic
import one.meshcore.chat.NewChatContactFilter
import one.meshcore.chat.SendDMViewModel
import one.meshcore.chat.sharePickerTitle
import one.meshcore.contact.ContactService
import one.meshcore.contact.UserLocation
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.ui.ContactAvatar
import one.meshcore.contact.ui.kindLabel
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.LocationService
import one.meshcore.map.LocationServiceError
import one.meshcore.map.isAuthorized
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.ButtonProgressIndicator
import one.meshcore.ui.EmptyMessageColumn
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.expressiveListItem
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.pickerSheetSizeModifier
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
fun BlockSenderSheet(
    senderName: String,
    radioID: Uuid,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    userLocation: UserLocation? = null,
    onBlocked: () -> Unit = {},
    viewModel: BlockSenderViewModel = metroViewModel(
        key = "block-sender:${radioID.value}:$senderName",
    ),
) {
    val serviceOwner = viewModel.currentServiceOwner()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val nowSeconds = remember { Clock.System.now().epochSeconds }
    val commitScope = viewModel.viewModelScope

    LaunchedEffect(viewModel, serviceOwner, senderName, radioID) {
        viewModel.load(senderName, radioID)
    }
    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        LaunchedEffect(state.blockCompleted) {
            if (state.blockCompleted) {
                onBlocked()
                sheetDismiss.dismiss()
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(BLOCK_SENDER_SHEET_HEIGHT)
                .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
        ) {
            Text(
                text = stringResource(R.string.chats_block_sender_title, senderName),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier
                    .padding(horizontal = PreferenceHubHorizontalPadding)
                    .padding(bottom = 8.dp),
            )
            Text(
                text = stringResource(R.string.chats_block_sender_limitation),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = PreferenceHubHorizontalPadding)
                    .padding(bottom = 12.dp),
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.isLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    state.matchingContacts.isNotEmpty() -> {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            PreferenceHubSegmentedGroup(
                                title = stringResource(R.string.chats_block_sender_matching_contacts),
                            ) {
                                for (contact in state.matchingContacts) {
                                    row(key = contact.id) {
                                        ContactMatchRow(
                                            contact = contact,
                                            selection = ContactMatchSelection.Toggle(
                                                contact.id in state.selectedContactIDs,
                                            ),
                                            userLocation = userLocation,
                                            nowSeconds = nowSeconds,
                                            onClick = { viewModel.toggleContact(contact.id) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .padding(horizontal = PreferenceHubHorizontalPadding),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.android_block_sender_no_matches),
                                style = MaterialTheme.typography.titleMedium,
                            )
                        }
                    }
                }
            }
            Button(
                onClick = { commitScope.launch { viewModel.blockAnyway(senderName, radioID) } },
                enabled = !state.isBlocking && !state.isLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding, vertical = 12.dp),
            ) {
                if (state.isBlocking) {
                    ButtonProgressIndicator()
                } else {
                    Text(stringResource(R.string.chats_block_sender_block_anyway))
                }
            }
        }
    }
}

private const val BLOCK_SENDER_SHEET_HEIGHT = 0.85f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewChatSheet(
    state: NewChatState,
    onLoad: suspend () -> Unit,
    serviceOwner: ContactService?,
    radioId: Uuid?,
    onSelect: (ContactDto) -> Unit,
    onDismiss: () -> Unit,
    onSearchTextChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val eligible = remember(state) { NewChatContactFilter.eligibleContacts(state.contacts, state.searchText) }

    LaunchedEffect(serviceOwner, radioId) { onLoad() }

    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        ExpressiveSheetContent(modifier = pickerSheetSizeModifier(SHEET_HEIGHT_FRACTION)) {
            Text(
                text = stringResource(R.string.chats_new_chat_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier
                    .padding(horizontal = 24.dp, vertical = 8.dp)
                    .semantics { heading() },
            )
            AppSearchField(
                value = state.searchText,
                onValueChange = onSearchTextChange,
                placeholder = stringResource(R.string.chats_new_chat_search_placeholder),
            )
            when {
                state.isLoading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }

                state.contacts.isEmpty() -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) { NewChatEmptyState() }

                eligible.isEmpty() -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    NewChatEmptyState(
                        title = stringResource(R.string.contacts_list_empty_search_title),
                        description = stringResource(
                            R.string.contacts_list_empty_search_description,
                            state.searchText,
                        ),
                    )
                }

                else -> LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    items(
                        items = eligible,
                        key = { it.id.value },
                        contentType = { "new-chat-contact" },
                    ) { contact ->
                        NewChatContactRow(
                            contact = contact,
                            onClick = { sheetDismiss.dismiss { onSelect(contact) } },
                            modifier = expressiveListItem(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NewChatContactRow(contact: ContactDto, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ListItem(
        supportingContent = {
            Text(
                contactTypeLabel(contact),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = { ContactAvatar(contact = contact, size = ROW_AVATAR_SIZE) },
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick),
    ) { Text(contact.displayName, fontWeight = FontWeight.Medium) }
}

@Composable
private fun NewChatEmptyState(
    title: String = stringResource(R.string.chats_new_chat_empty_state_title),
    description: String = stringResource(R.string.chats_new_chat_empty_state_description),
) {
    EmptyMessageColumn(
        title = title,
        icon = NEW_CHAT_EMPTY_ICON,
        description = description,
        modifier = Modifier.padding(24.dp),
    )
}

@Composable
private fun contactTypeLabel(contact: ContactDto): String = when (contact.contactType) {
    ContactType.CHAT -> if (contact.isFloodRouted) {
        stringResource(R.string.chats_connection_status_flood_routing)
    } else {
        stringResource(R.string.chats_new_chat_contact_type_direct)
    }

    ContactType.REPEATER -> stringResource(R.string.chats_new_chat_contact_type_repeater)
    ContactType.ROOM -> stringResource(R.string.android_chats_new_chat_contact_type_room)
    ContactType.SENSOR -> stringResource(R.string.contacts_node_kind_sensor)
}

private val ROW_AVATAR_SIZE = 40.dp
private const val SHEET_HEIGHT_FRACTION = 0.9f

internal val NEW_CHAT_EMPTY_ICON get() = AppIcons.Group

@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
fun SendDMSheet(
    viewModel: SendDMViewModel,
    serviceOwner: ContactService?,
    senderName: String,
    radioID: Uuid,
    unverifiedNickname: String?,
    onSelect: (ContactDto) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    userLocation: UserLocation? = null,
    publicKeyPrefix: ByteArray? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val nowSeconds = remember { Clock.System.now().epochSeconds }

    LaunchedEffect(viewModel, serviceOwner, senderName, radioID, publicKeyPrefix?.contentHashCode()) {
        viewModel.load(senderName, radioID, publicKeyPrefix)
    }

    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        ExpressiveSheetContent(modifier = pickerSheetSizeModifier(SHEET_HEIGHT_FRACTION)) {
            Text(
                text = stringResource(
                    R.string.chats_send_dm_title,
                    titleName(senderName, unverifiedNickname),
                ),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier
                    .padding(horizontal = 24.dp, vertical = 8.dp)
                    .semantics { heading() },
            )
            when {
                state.isLoading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }

                state.matchingContacts.isEmpty() -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) { NoMatchesState(senderName) }

                else -> LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    item(key = "send-dm-header", contentType = "send-dm-header") { SendDMHeader() }
                    items(
                        items = state.matchingContacts,
                        key = { it.id.value },
                        contentType = { "send-dm-contact" },
                    ) { contact ->
                        ContactMatchRow(
                            contact = contact,
                            selection = ContactMatchSelection.Tap,
                            userLocation = userLocation,
                            nowSeconds = nowSeconds,
                            onClick = { sheetDismiss.dismiss { onSelect(contact) } },
                            modifier = expressiveListItem(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SendDMHeader() {
    Column(
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.chats_send_dm_limitation),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.chats_send_dm_matching_contacts),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NoMatchesState(senderName: String) {
    EmptyMessageColumn(
        title = stringResource(R.string.chats_send_dm_no_matches, senderName),
        icon = SEND_DM_NO_MATCHES_ICON,
        modifier = Modifier.padding(24.dp),
    )
}

@Composable
private fun titleName(senderName: String, unverifiedNickname: String?): String {
    if (unverifiedNickname == null) return senderName
    val parenthesized = stringResource(R.string.chats_message_sender_unverified_nickname_format, senderName)
    return "$unverifiedNickname $parenthesized"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareContactPickerSheet(
    onInsert: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hashSize: Int = 1,
    viewModel: ShareContactPickerViewModel = assistedMetroViewModel(),
) {
    val serviceOwner = viewModel.currentServiceOwner()
    val radioId = viewModel.currentRadioId()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val searchText by viewModel.searchText.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel, serviceOwner, radioId) { viewModel.load() }

    val filtered = remember(state.contacts, searchText) {
        ChatShareLogic.filterShareContacts(state.contacts, searchText)
    }

    McModalBottomSheet(onDismiss = onDismiss, modifier = modifier) { sheetDismiss ->
        ExpressiveSheetContent(modifier = pickerSheetSizeModifier(SHARE_PICKER_HEIGHT_FRACTION)) {
            Text(
                text = stringResource(R.string.chats_contact_picker_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            AppSearchField(
                value = searchText,
                onValueChange = viewModel::setSearchText,
                placeholder = stringResource(R.string.chats_contact_picker_search_placeholder),
            )
            when {
                state.isLoading -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }

                filtered.isEmpty() -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    EmptyMessageColumn(
                        title = stringResource(R.string.chats_contact_picker_empty_state),
                        icon = SHARE_CONTACT_EMPTY_ICON,
                        modifier = Modifier.padding(24.dp),
                        titleColor = MaterialTheme.colorScheme.onSurface,
                    )
                }

                else -> LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(
                        items = filtered,
                        key = { it.id.value },
                        contentType = { "share-contact" },
                    ) { contact ->
                        ShareContactRow(
                            contact = contact,
                            hashSize = hashSize,
                            onClick = {
                                onInsert(ChatShareLogic.formatContactToken(contact))
                                sheetDismiss.dismiss()
                            },
                            modifier = expressiveListItem(),
                        )
                    }
                }
            }
        }
        if (state.loadFailed) {
            ThreadErrorDialog(
                message = stringResource(R.string.chats_error_load_conversations_failed),
                onDismiss = viewModel::dismissError,
            )
        }
    }
}

@Composable
private fun ShareContactRow(contact: ContactDto, hashSize: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ListItem(
        supportingContent = {
            Text(
                contact.contactType.kindLabel(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = { ContactAvatar(contact = contact, size = ROW_AVATAR_SIZE) },
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = contact.displayName
            },
    ) {
        val title = contact.sharePickerTitle(hashSize)
        val prefix = title.substringBefore(' ')
        val name = title.substringAfter(' ')
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SHARE_PICKER_TITLE_GAP),
        ) {
            Text(
                text = prefix,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = name,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private const val SHARE_PICKER_HEIGHT_FRACTION = 0.85f
private val SHARE_PICKER_TITLE_GAP = 4.dp

internal val SHARE_CONTACT_EMPTY_ICON get() = AppIcons.Group

@Composable
fun ChatShareLeading(
    onInsertShared: (String) -> Unit,
    selfPublicKey: () -> ByteArray?,
    localNodeName: () -> String?,
    nodeCoordinate: () -> LatLng?,
    locationService: () -> LocationService?,
    hashSize: Int = 1,
    onPaint: (() -> Unit)? = null,
    quickRepliesStore: QuickRepliesStore? = null,
    effectiveRegionName: String? = null,
    isRadioConnected: Boolean = false,
    battery: BatteryInfo? = null,
    batteryOcvArray: List<Int> = OCVPreset.LI_ION.ocvArray,
    onInsertQuickMessage: ((String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var showShareContactPicker by remember { mutableStateOf(false) }
    var showQuickMessagesPicker by remember { mutableStateOf(false) }
    val location = locationService()
    val phoneCoordinate by (location?.currentLocation ?: idlePhoneLocation).collectAsStateWithLifecycle()
    val authorization by (location?.authorizationStatus ?: idleAuthorization).collectAsStateWithLifecycle()
    val nodeCoord = nodeCoordinate()
    val canShareLocation = ChatShareLogic.canShareLocation(
        phoneCoordinate = phoneCoordinate,
        nodeCoordinate = nodeCoord,
        locationAuthorized = authorization.isAuthorized,
    )
    val canShareMyInfo = ChatShareLogic.canShareMyInfo(selfPublicKey(), localNodeName())

    ChatShareMenu(
        canShareLocation = canShareLocation,
        canShareMyInfo = canShareMyInfo,
        onShareLocation = {
            scope.launch {
                val loc = locationService()
                val fresh = if (loc != null && loc.isAuthorized) {
                    try {
                        loc.requestCurrentLocation(SHARE_LOCATION_TIMEOUT)
                    } catch (_: LocationServiceError) {
                        null
                    }
                } else {
                    null
                }
                val coord = ChatShareLogic.resolveShareCoordinate(
                    fresh = fresh,
                    phone = loc?.currentLocation?.value,
                    node = nodeCoordinate(),
                ) ?: return@launch
                onInsertShared(
                    ChatShareLogic.formatShareCoordinate(coord.latitude, coord.longitude),
                )
            }
        },
        onShareContact = { showShareContactPicker = true },
        onShareMyInfo = {
            val key = selfPublicKey()
            val name = localNodeName()
            if (ChatShareLogic.canShareMyInfo(key, name) && key != null && name != null) {
                onInsertShared(ChatShareLogic.formatMyInfoToken(key, name))
            }
        },
        onPaint = onPaint,
        onQuickMessages = if (quickRepliesStore != null && onInsertQuickMessage != null) {
            { showQuickMessagesPicker = true }
        } else {
            null
        },
    )

    if (showShareContactPicker) {
        ShareContactPickerSheet(
            onInsert = onInsertShared,
            onDismiss = { showShareContactPicker = false },
            hashSize = hashSize,
        )
    }
    if (showQuickMessagesPicker && quickRepliesStore != null && onInsertQuickMessage != null) {
        QuickMessagesPickerSheet(
            store = quickRepliesStore,
            effectiveRegionName = effectiveRegionName,
            isRadioConnected = isRadioConnected,
            battery = battery,
            batteryOcvArray = batteryOcvArray,
            nodeCoordinate = nodeCoordinate(),
            locationService = locationService(),
            onInsert = onInsertQuickMessage,
            onDismiss = { showQuickMessagesPicker = false },
        )
    }
}

private val SHARE_LOCATION_TIMEOUT = 5.seconds

private val idlePhoneLocation = MutableStateFlow<LatLng?>(null)
private val idleAuthorization = MutableStateFlow(LocationAuthorizationStatus.NOT_DETERMINED)
