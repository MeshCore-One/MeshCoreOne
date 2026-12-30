package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.billing.SideloadDistribution
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.SavedRadioDevice
import one.meshcore.core.resources.R
import one.meshcore.map.ui.LocalMapTabVisibility
import one.meshcore.map.ui.MapTabVisibility
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.navigateToSettings
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.SensorAdminService
import one.meshcore.remotenode.addressingPrefix
import one.meshcore.room.RoomServerService
import one.meshcore.room.getConnectedSession
import one.meshcore.runExceptionFallback
import one.meshcore.ui.ActivityUiHost
import one.meshcore.whatsnew.shouldPresentWhatsNew
import one.meshcore.whatsnew.ui.WhatsNewSheet

@Composable
internal fun WhatsNewDialogHost(viewModel: AppRootViewModel, showOnboarding: Boolean) {
    if (showOnboarding) return
    val store = viewModel.whatsNewStore ?: return
    val pending by store.pendingRelease.collectAsStateWithLifecycle()
    val alert by viewModel.connectionAlert.collectAsStateWithLifecycle()
    val release = pending?.takeIf { shouldPresentWhatsNew(it, connectionAlertPresent = alert != null) } ?: return
    val uriHandler = LocalUriHandler.current
    val openError = stringResource(R.string.android_whats_new_open_link_failed)
    var errorMessage by remember(release.version) { mutableStateOf<String?>(null) }

    fun openLink(url: String): Boolean = try {
        uriHandler.openUri(url)
        true
    } catch (_: IllegalArgumentException) {
        errorMessage = openError
        false
    }

    WhatsNewSheet(
        release = release,
        onDismiss = { store.markShown() },
        onSupport = {
            val handled = if (viewModel.billingEnabled) {
                viewModel.coordinator.navigateToSettings(SettingsDestination.App.Support)
                true
            } else {
                openLink(SideloadDistribution.SPONSORS_URL)
            }
            if (handled) store.markShown()
        },
        onOpenReleaseNotes = { openLink(release.releaseNotesUrl) },
    )
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

internal class ConnectRadioSheetState(initialSawNonReady: Boolean) {
    var showWiFi by mutableStateOf(false)
    var editingWifi by mutableStateOf<SavedRadioDevice?>(null)
    var showTroubleshooting by mutableStateOf(false)
    var showScanSection by mutableStateOf(false)
    var companionFlowActive by mutableStateOf(false)
    var connecting by mutableStateOf(false)
    var startedConnect by mutableStateOf(false)
    var sawNonReady by mutableStateOf(initialSawNonReady)
    var error by mutableStateOf<String?>(null)
    var savedDevices by mutableStateOf<List<SavedRadioDevice>>(emptyList())
    var needsSetup by mutableStateOf<List<CompanionAssociation>>(emptyList())
    var pendingSetup by mutableStateOf<List<CompanionAssociation>?>(null)
    var pendingForget by mutableStateOf<SavedRadioDevice?>(null)
    var lastConnectedId by mutableStateOf<Uuid?>(null)
}

internal class ConnectSheetCall(
    val scope: CoroutineScope,
    private val host: () -> AppRootViewModel,
    val uiBridge: ActivityUiHost,
    val transportErrorText: (Throwable) -> String?,
    val settingsErrorText: (Throwable) -> String,
    val dismiss: () -> Unit,
    val connectionState: () -> RadioConnectionState,
    val launchConnection: (suspend () -> Unit) -> Unit = {},
    val stopScan: () -> Unit = { host().bleScan.stopScan() },
) {
    val viewModel: AppRootViewModel
        get() = host()
}

internal sealed interface ConnectedSessionLoad<out T> {
    data object Loading : ConnectedSessionLoad<Nothing>
    data object Missing : ConnectedSessionLoad<Nothing>
    data class Ready<T>(val session: T) : ConnectedSessionLoad<T>
}

@Composable
private fun <S : Any, T : Any> rememberConnectedSession(
    contact: ContactDto,
    service: S?,
    fetch: suspend (S, Uuid, ByteArray) -> T?,
): ConnectedSessionLoad<T> {
    val publicKeyHash = contact.publicKey.contentHashCode()
    var load by remember(contact.id, contact.radioID, publicKeyHash, service) {
        mutableStateOf<ConnectedSessionLoad<T>>(ConnectedSessionLoad.Loading)
    }
    LaunchedEffect(contact.id, contact.radioID, publicKeyHash, service) {
        load = ConnectedSessionLoad.Loading
        val session = if (service == null) {
            null
        } else {
            runExceptionFallback({ null }) { fetch(service, contact.radioID, contact.publicKey.addressingPrefix()) }
        }
        load = if (session != null) ConnectedSessionLoad.Ready(session) else ConnectedSessionLoad.Missing
    }
    return load
}

@Composable
internal fun rememberRepeaterSession(
    contact: ContactDto,
    service: () -> RepeaterAdminService?,
): ConnectedSessionLoad<RemoteAdminTargetDto> {
    val currentService = service()
    return rememberConnectedSession(contact, currentService) { owner, radioId, prefix ->
        owner.getConnectedSession(radioId, prefix)
    }
}

@Composable
internal fun rememberSensorSession(
    contact: ContactDto,
    service: () -> SensorAdminService?,
): ConnectedSessionLoad<RemoteAdminTargetDto> {
    val currentService = service()
    return rememberConnectedSession(contact, currentService) { owner, radioId, prefix ->
        owner.getConnectedSession(radioId, prefix)
    }
}

@Composable
internal fun rememberRoomSession(
    contact: ContactDto,
    service: () -> RoomServerService?,
): ConnectedSessionLoad<RoomMembershipDto> {
    val currentService = service()
    return rememberConnectedSession(contact, currentService) { owner, radioId, prefix ->
        owner.getConnectedSession(radioId, prefix)
    }
}

@Composable
internal fun RetainedMap(currentTab: AppTab, mapContent: (@Composable () -> Unit)?) {
    val visible = currentTab == AppTab.MAP
    var mapSeen by rememberSaveable { mutableStateOf(visible) }
    val retainMap = mapSeen || visible
    val mapVisibility = remember { MapTabVisibility(visible = visible) }
    LaunchedEffect(visible, mapContent != null) {
        if (visible && mapContent != null) mapSeen = true
    }
    if (mapContent != null && retainMap) {
        val boxModifier = if (visible) {
            Modifier.fillMaxSize()
        } else {
            Modifier
                .size(0.dp)
                .focusProperties { canFocus = false }
                .clearAndSetSemantics {}
        }
        Box(boxModifier) {
            ProvideTabLifecycle(visible = visible) {
                CompositionLocalProvider(LocalMapTabVisibility provides mapVisibility) {
                    mapContent()
                }
            }
        }
    }
    SideEffect {
        mapVisibility.visible = visible
    }
}
