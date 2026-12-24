package one.meshcore.contact.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CancellationException
import one.meshcore.backup.ContactDto
import one.meshcore.battery.BatteryOcv
import one.meshcore.chat.ui.conversationTimestampLabel
import one.meshcore.contact.WatchlistBatteryReading
import one.meshcore.contact.WatchlistBoardState
import one.meshcore.contact.WatchlistDirectory
import one.meshcore.contact.WatchlistFailure
import one.meshcore.contact.WatchlistFailureKind
import one.meshcore.contact.WatchlistPartialMissing
import one.meshcore.contact.WatchlistPartialWarning
import one.meshcore.contact.WatchlistPhase
import one.meshcore.contact.WatchlistRefreshCoordinator
import one.meshcore.contact.WatchlistRouteKind
import one.meshcore.contact.WatchlistScope
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.pathString
import one.meshcore.contact.watchlistBatteryText
import one.meshcore.contact.watchlistDetailLine
import one.meshcore.contact.watchlistRouteKind
import one.meshcore.core.resources.R
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.EmptyMessageColumn
import one.meshcore.ui.LocalShellContentRole
import one.meshcore.ui.ShellContentRole
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McActionSheet
import one.meshcore.ui.menu.McActionSheetItem
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.rememberMinuteTickSeconds
import one.meshcore.ui.selectedRowHighlight

private val PROGRESS_SPACING = 6.dp
private val PROGRESS_PADDING = 16.dp
private val EMPTY_ARRANGEMENT = Arrangement.spacedBy(8.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatchlistScreen(
    pendingRemovalIds: Set<Uuid> = emptySet(),
    onSelect: (ContactDto) -> Unit,
    onLogIn: (ContactDto) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewModel: WatchlistScreenViewModel = metroViewModel()
    val coordinator = viewModel.coordinator
    val board by coordinator.state.collectAsStateWithLifecycle()
    val connection by viewModel.connectionState.collectAsStateWithLifecycle()
    val nowSeconds by rememberMinuteTickSeconds()
    val sections = rememberWatchlistRows(viewModel, pendingRemovalIds, coordinator)
    val rows = sections.allRows

    val ready = connection.isReady
    val canRefresh = ready && !board.refreshing
    val failedCount = rows.count { board.failures[it.id] != null }
    val activeCount = rows.size - failedCount
    val progress = board.progress
    val progressText = progress?.let { value ->
        stringResource(
            R.string.contacts_watchlist_progress,
            minOf(value.completed + 1, value.total),
            value.total,
        )
    }
    val hideBack = LocalShellContentRole.current == ShellContentRole.WideDetail

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.contacts_list_watchlist),
                onBack = if (hideBack) null else onBack,
                actions = {
                    WatchlistToolbar(
                        refreshing = board.refreshing,
                        ready = ready,
                        rowsEmpty = rows.isEmpty(),
                        failedCount = failedCount,
                        activeCount = activeCount,
                        totalCount = rows.size,
                        progressText = progressText,
                        onCancel = { coordinator.cancelRefresh() },
                        onRefresh = { scope ->
                            coordinator.refresh(rows, scope)
                        },
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier.padding(innerPadding).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(PROGRESS_SPACING),
        ) {
            if (progress != null && progressText != null) {
                Column(
                    modifier = Modifier.padding(horizontal = PROGRESS_PADDING),
                    verticalArrangement = Arrangement.spacedBy(PROGRESS_SPACING),
                ) {
                    Text(text = progressText, style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(
                        progress = {
                            if (progress.total <= 0) 0f else progress.completed.toFloat() / progress.total.toFloat()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (rows.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EmptyMessageColumn(
                        title = stringResource(R.string.contacts_watchlist_empty),
                        description = stringResource(R.string.contacts_watchlist_empty_description),
                        icon = AppIcons.CellTower,
                        verticalArrangement = EMPTY_ARRANGEMENT,
                    )
                }
            } else {
                val repeatersTitle = stringResource(R.string.contacts_segment_repeaters)
                val companionsTitle = stringResource(R.string.contacts_segment_contacts)
                val renderContext = WatchlistSectionRenderContext(
                    board = board,
                    nowSeconds = nowSeconds,
                    canRefresh = canRefresh,
                    onSelect = onSelect,
                    onRefresh = coordinator::refreshContact,
                    onLogIn = onLogIn,
                )
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    watchlistSectionItems(
                        spec = WatchlistSectionSpec(
                            headerKey = "header_repeaters",
                            rowContentType = "watchlist_repeater",
                            title = repeatersTitle,
                            contacts = sections.repeaters,
                            allowsLogin = true,
                        ),
                        context = renderContext,
                    )
                    watchlistSectionItems(
                        spec = WatchlistSectionSpec(
                            headerKey = "header_companions",
                            rowContentType = "watchlist_companion",
                            title = companionsTitle,
                            contacts = sections.companions,
                            allowsLogin = false,
                        ),
                        context = renderContext,
                    )
                }
            }
        }
    }
}

@Composable
private fun rememberWatchlistRows(
    viewModel: WatchlistScreenViewModel,
    pendingRemovalIds: Set<Uuid>,
    coordinator: WatchlistRefreshCoordinator,
): WatchlistDirectory.Sections {
    var contacts by remember { mutableStateOf<List<ContactDto>>(emptyList()) }
    val radio = viewModel.currentRadioId()
    val selfPublicKey by viewModel.selfPublicKeyFlow.collectAsStateWithLifecycle()
    val listInvalidations = viewModel.listInvalidations
    LaunchedEffect(radio, listInvalidations) {
        suspend fun reload() {
            val currentRadio = viewModel.currentRadioId()
            contacts = if (currentRadio == null) {
                emptyList()
            } else {
                runCatching { viewModel.contactStore().fetchContacts(currentRadio) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyList())
            }
        }
        reload()
        listInvalidations.collect { reload() }
    }
    val sections = if (radio == null) {
        WatchlistDirectory.Sections(repeaters = emptyList(), companions = emptyList())
    } else {
        WatchlistDirectory.sections(contacts, radio, selfPublicKey, pendingRemovalIds)
    }
    val rows = sections.allRows
    val rowKey = rows.joinToString(separator = ",") { it.id.value }
    LaunchedEffect(coordinator, radio, rowKey) {
        val currentRadio = radio ?: return@LaunchedEffect
        if (rows.isEmpty()) return@LaunchedEffect
        coordinator.loadReadings(rows, currentRadio)
    }
    return sections
}

private data class WatchlistSectionSpec(
    val headerKey: String,
    val rowContentType: String,
    val title: String,
    val contacts: List<ContactDto>,
    val allowsLogin: Boolean,
)

private data class WatchlistSectionRenderContext(
    val board: WatchlistBoardState,
    val nowSeconds: Long,
    val canRefresh: Boolean,
    val onSelect: (ContactDto) -> Unit,
    val onRefresh: (ContactDto) -> Unit,
    val onLogIn: (ContactDto) -> Unit,
)

private fun LazyListScope.watchlistSectionItems(spec: WatchlistSectionSpec, context: WatchlistSectionRenderContext) {
    if (spec.contacts.isEmpty()) return
    item(key = spec.headerKey, contentType = "watchlist_header") {
        WatchlistSectionHeader(spec.title)
    }
    items(
        items = spec.contacts,
        key = { it.id.value },
        contentType = { spec.rowContentType },
    ) { contact ->
        val isActive = context.board.activeContactId == contact.id
        WatchlistRepeaterRow(
            contact = contact,
            reading = context.board.batteryReadings[contact.id],
            isActive = isActive,
            phase = if (isActive) context.board.activePhase else null,
            nowSeconds = context.nowSeconds,
            failure = context.board.failures[contact.id],
            partial = context.board.partialWarnings[contact.id],
            canRefresh = context.canRefresh,
            logInEnabled = spec.allowsLogin && context.canRefresh,
            onSelect = { context.onSelect(contact) },
            onRefresh = { context.onRefresh(contact) },
            onLogIn = { if (spec.allowsLogin) context.onLogIn(contact) },
        )
    }
}

@Composable
private fun WatchlistSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = TITLE_SPACING, vertical = ROW_SPACING),
    )
}

@Composable
private fun RowScope.WatchlistToolbar(
    refreshing: Boolean,
    ready: Boolean,
    rowsEmpty: Boolean,
    failedCount: Int,
    activeCount: Int,
    totalCount: Int,
    progressText: String?,
    onCancel: () -> Unit,
    onRefresh: (WatchlistScope) -> Unit,
) {
    val refreshLabel = stringResource(R.string.contacts_watchlist_refresh)
    val cancelLabel = stringResource(R.string.contacts_common_cancel)
    when {
        refreshing -> AppIconButton(
            icon = AppIcons.Close,
            contentDescription = progressText?.let { "$cancelLabel. $it" } ?: cancelLabel,
            onClick = onCancel,
        )
        failedCount > 0 && activeCount > 0 -> WatchlistRefreshMenu(
            ready = ready,
            refreshLabel = refreshLabel,
            activeCount = activeCount,
            failedCount = failedCount,
            totalCount = totalCount,
            onRefresh = onRefresh,
        )
        else -> AppIconButton(
            icon = AppIcons.Refresh,
            contentDescription = refreshLabel,
            onClick = { onRefresh(WatchlistScope.ALL) },
            enabled = ready && !rowsEmpty,
        )
    }
}

@Composable
private fun WatchlistRefreshMenu(
    ready: Boolean,
    refreshLabel: String,
    activeCount: Int,
    failedCount: Int,
    totalCount: Int,
    onRefresh: (WatchlistScope) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AppIconButton(
            icon = AppIcons.Refresh,
            contentDescription = refreshLabel,
            onClick = { expanded = true },
            enabled = ready,
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            McMenuItem(
                text = stringResource(R.string.contacts_watchlist_refresh_active, activeCount),
                leadingIcon = AppIcons.Refresh,
                onClick = {
                    expanded = false
                    onRefresh(WatchlistScope.SKIPPING_FAILED)
                },
            )
            McMenuItem(
                text = stringResource(R.string.contacts_watchlist_retry_failed, failedCount),
                leadingIcon = AppIcons.Sync,
                onClick = {
                    expanded = false
                    onRefresh(WatchlistScope.FAILED_ONLY)
                },
            )
            McMenuItem(
                text = stringResource(R.string.contacts_watchlist_refresh_all, totalCount),
                leadingIcon = AppIcons.Refresh,
                onClick = {
                    expanded = false
                    onRefresh(WatchlistScope.ALL)
                },
            )
        }
    }
}

private val ROW_SPACING = 4.dp
private val TITLE_SPACING = 8.dp
private val INLINE_SPACING = 6.dp
private val FOOTER_SPACING = 8.dp
private val PHASE_INDICATOR = 16.dp
private val PHASE_STROKE = 2.dp

@Composable
internal fun WatchlistEntryRow(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selectable: Boolean = selected,
) {
    ListItem(
        leadingContent = {
            Icon(painter = painterResource(AppIcons.CellTower), contentDescription = null)
        },
        colors = ListItemDefaults.colors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        ),
        modifier = modifier
            .selectedRowHighlight(isSelected = selected, selectable = selectable)
            .combinedClickable(onClick = onClick),
    ) { Text(stringResource(R.string.contacts_list_watchlist)) }
}

@Composable
internal fun WatchlistRepeaterRow(
    contact: ContactDto,
    reading: WatchlistBatteryReading?,
    isActive: Boolean,
    phase: WatchlistPhase?,
    nowSeconds: Long,
    failure: WatchlistFailure?,
    partial: WatchlistPartialWarning?,
    canRefresh: Boolean,
    logInEnabled: Boolean,
    onSelect: () -> Unit,
    onRefresh: () -> Unit,
    onLogIn: () -> Unit,
) {
    var menuOpen by remember(contact.id) { mutableStateOf(false) }
    val refreshLabel = stringResource(R.string.contacts_watchlist_refresh)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                if (canRefresh) {
                    customActions = listOf(
                        CustomAccessibilityAction(refreshLabel) {
                            onRefresh()
                            true
                        },
                    )
                }
            }
            .combinedClickable(
                onClick = onSelect,
                onLongClick = { menuOpen = true },
            )
            .padding(horizontal = TITLE_SPACING, vertical = ROW_SPACING),
        verticalArrangement = Arrangement.spacedBy(FOOTER_SPACING),
    ) {
        WatchlistRepeaterBody(
            contact = contact,
            reading = reading,
            isActive = isActive,
            phase = phase,
            nowSeconds = nowSeconds,
            canRefresh = canRefresh,
            refreshLabel = refreshLabel,
            onRefresh = onRefresh,
        )
        if (!isActive) {
            val footerFailure = failure
            val footerPartial = partial
            when {
                footerFailure != null -> WatchlistStatusFooter(
                    text = watchlistFailureLabel(footerFailure, nowSeconds),
                    showLogIn = footerFailure.kind == WatchlistFailureKind.NO_REPLY &&
                        contact.contactType == ContactType.REPEATER,
                    logInEnabled = logInEnabled,
                    onLogIn = onLogIn,
                )
                footerPartial != null -> WatchlistStatusFooter(
                    text = watchlistPartialLabel(footerPartial, nowSeconds),
                    showLogIn = false,
                    logInEnabled = false,
                    onLogIn = {},
                )
            }
        }
    }
    if (menuOpen) {
        McActionSheet(onDismiss = { menuOpen = false }) {
            McActionSheetItem(
                text = refreshLabel,
                leadingIcon = AppIcons.Refresh,
                enabled = canRefresh,
                onClick = onRefresh,
            )
        }
    }
}

@Composable
private fun WatchlistRepeaterBody(
    contact: ContactDto,
    reading: WatchlistBatteryReading?,
    isActive: Boolean,
    phase: WatchlistPhase?,
    nowSeconds: Long,
    canRefresh: Boolean,
    refreshLabel: String,
    onRefresh: () -> Unit,
) {
    val routeDescription = watchlistRouteDescription(contact)
    Column(verticalArrangement = Arrangement.spacedBy(ROW_SPACING)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(TITLE_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = contact.displayName,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            reading?.let { saved ->
                Text(
                    text = watchlistBatteryText(saved.millivolts, BatteryOcv.activeArray(contact)),
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = if (isActive) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
            }
            IconButton(onClick = onRefresh, enabled = canRefresh) {
                Icon(
                    painter = painterResource(AppIcons.Refresh),
                    contentDescription = refreshLabel,
                )
            }
        }
        Text(
            text = watchlistHeardLine(contact, nowSeconds),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = watchlistRouteLabel(contact),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { contentDescription = routeDescription },
        )
        if (!isActive) {
            Text(
                text = watchlistCheckedLabel(reading, nowSeconds),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (isActive) {
            WatchlistPhaseLine(phase)
        }
    }
}

@Composable
private fun WatchlistPhaseLine(phase: WatchlistPhase?) {
    val shown = phase ?: WatchlistPhase.CHECKING_STATUS
    Row(
        horizontalArrangement = Arrangement.spacedBy(INLINE_SPACING),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(PHASE_INDICATOR), strokeWidth = PHASE_STROKE)
        Text(
            text = watchlistPhaseLabel(shown),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun WatchlistStatusFooter(text: String, showLogIn: Boolean, logInEnabled: Boolean, onLogIn: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(FOOTER_SPACING)) {
        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(TITLE_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(AppIcons.Warning),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.weight(1f),
            )
            if (showLogIn) {
                FilledTonalButton(onClick = onLogIn, enabled = logInEnabled) {
                    Text(stringResource(R.string.contacts_watchlist_log_in_and_retry))
                }
            }
        }
    }
}

@Composable
internal fun watchlistPhaseLabel(phase: WatchlistPhase): String = when (phase) {
    WatchlistPhase.CHECKING_STATUS ->
        stringResource(R.string.contacts_watchlist_phase_checking_status)
    WatchlistPhase.LOGGING_IN_DIRECT ->
        stringResource(R.string.contacts_watchlist_phase_logging_in_direct)
    WatchlistPhase.FETCHING_STATUS ->
        stringResource(R.string.contacts_watchlist_phase_fetching_status)
    WatchlistPhase.FETCHING_TELEMETRY ->
        stringResource(R.string.contacts_watchlist_phase_fetching_telemetry)
    WatchlistPhase.FETCHING_FIRMWARE ->
        stringResource(R.string.contacts_watchlist_phase_fetching_firmware)
}

@Composable
private fun watchlistRouteLabel(contact: ContactDto): String = when (watchlistRouteKind(contact)) {
    WatchlistRouteKind.FLOOD -> stringResource(R.string.contacts_route_flood)
    WatchlistRouteKind.DIRECT -> stringResource(R.string.contacts_route_direct)
    WatchlistRouteKind.PATH -> contact.pathString
}

@Composable
private fun watchlistRouteDescription(contact: ContactDto): String = when (watchlistRouteKind(contact)) {
    WatchlistRouteKind.FLOOD -> stringResource(R.string.contacts_detail_route_flood)
    WatchlistRouteKind.DIRECT -> stringResource(R.string.contacts_detail_route_direct)
    WatchlistRouteKind.PATH -> stringResource(R.string.contacts_detail_route_prefix, contact.pathString)
}

@Composable
private fun watchlistHeardLine(contact: ContactDto, nowSeconds: Long): String {
    val heardStamp = contact.lastHeardTimestamp?.takeIf { it > 0L }
    val heard = if (heardStamp == null) {
        stringResource(R.string.contacts_watchlist_not_heard)
    } else {
        stringResource(
            R.string.contacts_watchlist_heard,
            conversationTimestampLabel(heardStamp, nowSeconds),
        )
    }
    val separator = stringResource(R.string.contacts_watchlist_detail_separator)
    val firmwareTemplate = stringResource(R.string.contacts_watchlist_firmware_version)
    return watchlistDetailLine(
        firmwareVersion = contact.myNodeFirmwareVersion,
        heard = heard,
        firmware = { version -> formatTemplate(firmwareTemplate, listOf(version)) },
        join = { left, right -> formatTemplate(separator, listOf(left, right)) },
    )
}

@Composable
private fun watchlistCheckedLabel(reading: WatchlistBatteryReading?, nowSeconds: Long): String {
    if (reading == null) return stringResource(R.string.contacts_watchlist_not_checked)
    return stringResource(
        R.string.contacts_watchlist_checked,
        conversationTimestampLabel(reading.savedAtEpochSeconds, nowSeconds),
    )
}

@Composable
private fun watchlistFailureLabel(failure: WatchlistFailure, nowSeconds: Long): String {
    val status = if (failure.kind == WatchlistFailureKind.NO_REPLY) {
        stringResource(R.string.contacts_watchlist_no_reply)
    } else {
        stringResource(R.string.contacts_watchlist_could_not_refresh)
    }
    return watchlistElapsedLabel(status, failure.failedAtEpochSeconds, nowSeconds)
}

@Composable
private fun watchlistPartialLabel(warning: WatchlistPartialWarning, nowSeconds: Long): String {
    val status = when (warning.missing) {
        WatchlistPartialMissing.BATTERY ->
            stringResource(R.string.contacts_watchlist_could_not_fetch_battery)
        WatchlistPartialMissing.FIRMWARE ->
            stringResource(R.string.contacts_watchlist_could_not_fetch_firmware)
    }
    return watchlistElapsedLabel(status, warning.failedAtEpochSeconds, nowSeconds)
}

@Composable
private fun watchlistElapsedLabel(status: String, failedAtEpochSeconds: Double, nowSeconds: Long): String {
    val separator = stringResource(R.string.contacts_watchlist_detail_separator)
    val elapsed = conversationTimestampLabel(failedAtEpochSeconds, nowSeconds)
    return formatTemplate(separator, listOf(status, elapsed))
}
