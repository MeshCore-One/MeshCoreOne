@file:OptIn(ExperimentalMaterial3Api::class)

package one.meshcore.ui

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatConversationID
import one.meshcore.connection.BleSignalTier
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.core.resources.R
import one.meshcore.layout.SidebarLayout
import one.meshcore.map.LatLng
import one.meshcore.map.SnrQuality
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.navigation.ShellModalRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.settings.LocationSettingsSnapshot
import one.meshcore.theme.DialogSystemBarAppearance
import one.meshcore.ui.icons.AppIcons
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun AppNavigationRail(
    selectedTab: AppTab,
    unreadCount: Int,
    onSelectTab: (AppTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.widthIn(min = SidebarLayout.SIDEBAR_COLUMN_WIDTH_DP.dp).fillMaxHeight(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
    ) {
        NavigationRail(
            modifier = Modifier
                .windowInsetsPadding(NavigationRailDefaults.windowInsets)
                .verticalScroll(rememberScrollState()),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            windowInsets = WindowInsets(0),
        ) {
            Spacer(Modifier.height(RAIL_HEADER_SPACER_DP.dp))
            AppTab.entries.forEach { tab ->
                NavigationRailItem(
                    selected = tab == selectedTab,
                    onClick = { onSelectTab(tab) },
                    modifier = Modifier.testTag(tab.testTag),
                    icon = {
                        RailIcon(
                            tab = tab,
                            selected = tab == selectedTab,
                            unreadCount = unreadCount,
                        )
                    },
                    label = {
                        Text(
                            text = tabLabel(tab),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun RailIcon(tab: AppTab, selected: Boolean, unreadCount: Int) {
    val vector = tabIcon(tab, selected)
    if (tab == AppTab.CHATS && unreadCount > 0) {
        val unreadLabel = stringResource(
            R.string.localizable_tabs_chats_unread_accessibility_value,
            unreadCount,
        )
        BadgedBox(badge = {
            Badge {
                Text(
                    text = if (unreadCount > BADGE_OVERFLOW_THRESHOLD) "99+" else unreadCount.toString(),
                    modifier = Modifier.clearAndSetSemantics { contentDescription = unreadLabel },
                )
            }
        }) {
            Icon(painter = painterResource(vector), contentDescription = null)
        }
    } else {
        Icon(painter = painterResource(vector), contentDescription = null)
    }
}

private const val RAIL_HEADER_SPACER_DP = 8
private const val BADGE_OVERFLOW_THRESHOLD = 99

@Composable
fun Modifier.selectedRowHighlight(isSelected: Boolean, selectable: Boolean = false): Modifier {
    val fill = MaterialTheme.colorScheme.secondaryContainer
    return selectedRowHighlight(isSelected = isSelected, fill = fill, selectable = selectable)
}

internal fun Modifier.selectedRowHighlight(isSelected: Boolean, fill: Color, selectable: Boolean = false): Modifier {
    val highlighted = if (!isSelected) this else background(fill)
    return if (selectable) highlighted.semantics { selected = isSelected } else highlighted
}

val LocalShareImageBytes = staticCompositionLocalOf<(ByteArray) -> Unit> { {} }

@Immutable
@Suppress("LongParameterList")
data class ShellConnectionChromeState(
    val visible: Boolean,
    val connectionState: RadioConnectionState,
    val transportType: TransportType? = null,
    val battery: BatteryInfo?,
    val batteryOcvArray: List<Int>,
    val nodeName: String?,
    val clientRepeat: Boolean,
    val onConnect: () -> Unit,
    val onDisconnect: () -> Unit,
    val onChangeDevice: () -> Unit,
    val onSendAdvert: suspend (flood: Boolean) -> SendAdvertShortcutOutcome,
    val onAdvancedSettings: () -> Unit,
)

val LocalShellConnectionChrome = compositionLocalOf<ShellConnectionChromeState?> { null }

@Composable
fun ShellConnectionAction() {
    val chrome = LocalShellConnectionChrome.current ?: return
    if (!chrome.visible) return
    ConnectionChrome(
        connectionState = chrome.connectionState,
        transportType = chrome.transportType,
        battery = chrome.battery,
        batteryOcvArray = chrome.batteryOcvArray,
        nodeName = chrome.nodeName,
        clientRepeat = chrome.clientRepeat,
        onConnect = chrome.onConnect,
        onDisconnect = chrome.onDisconnect,
        onChangeDevice = chrome.onChangeDevice,
        onSendAdvert = chrome.onSendAdvert,
        onAdvancedSettings = chrome.onAdvancedSettings,
    )
}

enum class ShellContentRole {
    CompactStacked,
    WideList,
    WideDetail,
}

val LocalShellContentRole = staticCompositionLocalOf { ShellContentRole.CompactStacked }

val LocalWatchlistBoard = staticCompositionLocalOf<
    (
        @UiComposable
        @Composable () -> Unit
    )?,
    > { null }

fun shellNodeFix(snapshot: LocationSettingsSnapshot?): LatLng? =
    snapshot?.takeIf { it.hasLocation }?.let { LatLng(it.latitude, it.longitude) }

@Immutable
class ShellOverlayNavigator(
    val push: (ShellModalRoute) -> Unit,
    val pop: () -> Unit,
    val remove: ((ShellModalRoute) -> Boolean) -> Unit,
)

val LocalShellOverlayNavigator = staticCompositionLocalOf<ShellOverlayNavigator?> { null }

val LocalOverlayBackLock = staticCompositionLocalOf<((Boolean) -> Unit)?> { null }

val LocalShellSnackbarHostState = staticCompositionLocalOf<SnackbarHostState?> { null }

internal fun platformShowsSystemClipboardToast(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

@Composable
fun rememberShellCopyAction(
    onCopy: (String) -> Unit,
    snackbarHostState: SnackbarHostState? = LocalShellSnackbarHostState.current,
): (String) -> Unit {
    val scope = rememberCoroutineScope()
    val copiedLabel = stringResource(R.string.contacts_qr_copied)
    return remember(onCopy, snackbarHostState, scope, copiedLabel) {
        { text ->
            onCopy(text)
            if (snackbarHostState != null && !platformShowsSystemClipboardToast()) {
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(
                        message = copiedLabel,
                        duration = SnackbarDuration.Short,
                    )
                }
            }
        }
    }
}

const val SIGNAL_BAR_COUNT = 4

private val SIGNAL_BAR_WIDTH = 3.dp
private val SIGNAL_BAR_GAP = 2.dp
private val SIGNAL_BAR_MAX_HEIGHT = 14.dp
private val SIGNAL_BAR_MIN_HEIGHT = 4.dp
private val SIGNAL_BAR_CORNER = 1.dp
private const val SIGNAL_BAR_INACTIVE_ALPHA = 0.24f

@Composable
fun SignalBarMeter(filledBars: Int, tint: Color, modifier: Modifier = Modifier) {
    val inactive = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = SIGNAL_BAR_INACTIVE_ALPHA)
    val filled = filledBars.coerceIn(0, SIGNAL_BAR_COUNT)
    Canvas(
        modifier.size(
            width = SIGNAL_BAR_WIDTH * SIGNAL_BAR_COUNT + SIGNAL_BAR_GAP * (SIGNAL_BAR_COUNT - 1),
            height = SIGNAL_BAR_MAX_HEIGHT,
        ),
    ) {
        val barWidth = SIGNAL_BAR_WIDTH.toPx()
        val gap = SIGNAL_BAR_GAP.toPx()
        val maxH = size.height
        val minH = SIGNAL_BAR_MIN_HEIGHT.toPx()
        val corner = CornerRadius(SIGNAL_BAR_CORNER.toPx())
        for (index in 0 until SIGNAL_BAR_COUNT) {
            val t = (index + 1).toFloat() / SIGNAL_BAR_COUNT
            val height = minH + (maxH - minH) * t
            drawRoundRect(
                color = if (index < filled) tint else inactive,
                topLeft = Offset(x = index * (barWidth + gap), y = maxH - height),
                size = Size(barWidth, height),
                cornerRadius = corner,
            )
        }
    }
}

val BleSignalTier.filledBarCount: Int
    get() = when (this) {
        BleSignalTier.STRONG -> SIGNAL_BAR_COUNT
        BleSignalTier.MEDIUM -> 3
        BleSignalTier.WEAK -> 2
    }

val SnrQuality.filledBarCount: Int
    get() = when (this) {
        SnrQuality.EXCELLENT -> SIGNAL_BAR_COUNT
        SnrQuality.GOOD -> 3
        SnrQuality.FAIR -> 2
        SnrQuality.POOR -> 1
        SnrQuality.UNKNOWN -> 0
    }

enum class SignalChromeRole {
    PRIMARY,
    SECONDARY,
    TERTIARY,
    ERROR,
    MUTED,
}

val FAVORITE_STAR_ROLE = SignalChromeRole.TERTIARY

internal fun SnrQuality.signalChromeRole(): SignalChromeRole = when (this) {
    SnrQuality.EXCELLENT, SnrQuality.GOOD -> SignalChromeRole.PRIMARY
    SnrQuality.FAIR -> SignalChromeRole.TERTIARY
    SnrQuality.POOR -> SignalChromeRole.ERROR
    SnrQuality.UNKNOWN -> SignalChromeRole.MUTED
}

@Composable
fun SignalChromeRole.tint(muted: Color = MaterialTheme.colorScheme.onSurfaceVariant): Color {
    val scheme = MaterialTheme.colorScheme
    return when (this) {
        SignalChromeRole.PRIMARY -> scheme.primary
        SignalChromeRole.SECONDARY -> scheme.secondary
        SignalChromeRole.TERTIARY -> scheme.tertiary
        SignalChromeRole.ERROR -> scheme.error
        SignalChromeRole.MUTED -> muted
    }
}

@Composable
fun SignalChromeRole.onTint(): Color {
    val scheme = MaterialTheme.colorScheme
    return when (this) {
        SignalChromeRole.PRIMARY -> scheme.onPrimary
        SignalChromeRole.SECONDARY -> scheme.onSecondary
        SignalChromeRole.TERTIARY -> scheme.onTertiary
        SignalChromeRole.ERROR -> scheme.onError
        SignalChromeRole.MUTED -> scheme.onSurface
    }
}

@Composable
fun SnrQuality.barTint(unknown: Color = MaterialTheme.colorScheme.onSurfaceVariant): Color =
    signalChromeRole().tint(muted = unknown)

val modalSheetExpandedValues: Set<SheetValue> = setOf(
    SheetValue.Hidden,
    SheetValue.Expanded,
)

@Composable
fun McModalBottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    enabledValues: Set<SheetValue> = modalSheetExpandedValues,
    dismissEnabled: Boolean = true,
    sheetState: SheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = enabledValues,
    ),
    content: @Composable ColumnScope.(AnimatedSheetDismissState) -> Unit,
) {
    val sheetDismiss = rememberAnimatedSheetDismiss(sheetState, onDismiss)
    ModalBottomSheet(
        onDismissRequest = sheetDismiss::onDismissRequest,
        sheetState = sheetState,
        sheetGesturesEnabled = dismissEnabled,
        properties = androidx.compose.material3.ModalBottomSheetProperties(
            shouldDismissOnBackPress = dismissEnabled,
            shouldDismissOnClickOutside = dismissEnabled,
        ),
        modifier = modifier,
    ) {
        CompositionLocalProvider(LocalAnimatedSheetDismiss provides sheetDismiss) {
            content(sheetDismiss)
        }
    }
}

internal data class InlineCoverEntry(
    val id: Any,
    val onDismiss: () -> Unit,
    val modifier: Modifier,
    val title: String?,
    val dismissEnabled: Boolean,
    val content: @Composable (PaddingValues) -> Unit,
)

@Stable
class ShellInlineCoverHostState {
    internal val entries = mutableStateListOf<InlineCoverEntry>()
    val hasEntries: Boolean get() = entries.isNotEmpty()

    internal fun upsert(entry: InlineCoverEntry) {
        val index = entries.indexOfFirst { it.id == entry.id }
        if (index >= 0) {
            entries[index] = entry
        } else {
            entries.add(entry)
        }
    }

    internal fun remove(id: Any) {
        entries.removeAll { it.id == id }
    }
}

val LocalShellInlineCoverHost = staticCompositionLocalOf<ShellInlineCoverHostState?> { null }

@Composable
fun ShellInlineCoverHost(state: ShellInlineCoverHostState) {
    for (entry in state.entries) {
        key(entry.id) {
            ShellCoverScaffold(
                onDismiss = entry.onDismiss,
                modifier = entry.modifier,
                title = entry.title,
                dismissEnabled = entry.dismissEnabled,
                installBackHandler = true,
                content = entry.content,
            )
        }
    }
}

@Composable
fun ShellCoverDialog(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    dismissEnabled: Boolean = true,
    content:
    @UiComposable
    @Composable (PaddingValues) -> Unit,
) {
    val inlineHost = LocalShellInlineCoverHost.current
    if (inlineHost != null) {
        val entryId = remember { Any() }
        val entry = InlineCoverEntry(
            id = entryId,
            onDismiss = onDismiss,
            modifier = modifier,
            title = title,
            dismissEnabled = dismissEnabled,
            content = content,
        )
        SideEffect { inlineHost.upsert(entry) }
        DisposableEffect(inlineHost, entryId) {
            onDispose { inlineHost.remove(entryId) }
        }
        return
    }
    Dialog(
        onDismissRequest = { if (dismissEnabled) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = dismissEnabled,
            dismissOnClickOutside = false,
        ),
    ) {
        DialogSystemBarAppearance()
        ShellCoverScaffold(
            onDismiss = onDismiss,
            modifier = modifier,
            title = title,
            dismissEnabled = dismissEnabled,
            installBackHandler = false,
            content = content,
        )
    }
}

@Composable
fun ShellCoverScaffold(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    dismissEnabled: Boolean = true,
    installBackHandler: Boolean = false,
    content:
    @UiComposable
    @Composable (PaddingValues) -> Unit,
) {
    if (installBackHandler) {
        val currentOnDismiss by rememberUpdatedState(onDismiss)
        val currentDismissEnabled by rememberUpdatedState(dismissEnabled)
        val backState = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(
            state = backState,
            isBackEnabled = true,
            onBackCompleted = { if (currentDismissEnabled) currentOnDismiss() },
        )
    }
    Surface(
        modifier = Modifier.fillMaxSize().then(modifier),
        color = MaterialTheme.colorScheme.surface,
    ) {
        if (title == null) {
            CompositionLocalProvider(
                LocalShowShellStatusBanner provides false,
                LocalShellConnectionChrome provides null,
            ) {
                Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    content(PaddingValues(0.dp))
                }
            }
        } else {
            CompositionLocalProvider(
                LocalShowShellStatusBanner provides false,
                LocalShellConnectionChrome provides null,
            ) {
                Scaffold(
                    contentWindowInsets = WindowInsets.safeDrawing,
                    topBar = {
                        AppNestedTopBar(title = title, onBack = onDismiss, backEnabled = dismissEnabled)
                    },
                ) { innerPadding ->
                    content(innerPadding)
                }
            }
        }
    }
}

val IMAGE_OVERLAY_CONTENT_COLOR = Color.White

@Composable
fun tabLabel(tab: AppTab): String = stringResource(tabLabelResource(tab))

@StringRes
internal fun tabLabelResource(tab: AppTab): Int = when (tab) {
    AppTab.CHATS -> R.string.localizable_tabs_chats
    AppTab.NODES -> R.string.localizable_tabs_nodes
    AppTab.MAP -> R.string.localizable_tabs_map
    AppTab.TOOLS -> R.string.localizable_tabs_tools
    AppTab.SETTINGS -> R.string.localizable_tabs_settings
}

@DrawableRes
fun tabIcon(tab: AppTab, selected: Boolean): Int = AppIcons.tab(tab, selected)

typealias ChannelQrScanner = @Composable (
    onDecoded: (String) -> Unit,
    onPermissionDenied: () -> Unit,
    onCameraUnavailable: () -> Unit,
) -> Unit

data class ChatDestination(
    val conversationID: ChatConversationID,
    val title: String,
    val contact: ContactDto?,
    val channel: ChannelDto? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Stable
class AnimatedSheetDismissState internal constructor(
    private val sheetState: SheetState,
    private val scope: CoroutineScope,
    private val currentOnDismiss: () -> Unit,
) {
    private val dismissed = AtomicBoolean(false)

    fun dismiss(afterHide: () -> Unit = {}) {
        if (!dismissed.compareAndSet(false, true)) return
        scope.launch {
            try {
                sheetState.hide()
            } finally {
                withContext(NonCancellable) {
                    currentOnDismiss()
                    afterHide()
                }
            }
        }
    }

    fun onDismissRequest() {
        if (!dismissed.compareAndSet(false, true)) return
        currentOnDismiss()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
val LocalAnimatedSheetDismiss = staticCompositionLocalOf<AnimatedSheetDismissState?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberAnimatedSheetDismiss(sheetState: SheetState, onDismiss: () -> Unit): AnimatedSheetDismissState {
    val scope = rememberCoroutineScope()
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    return remember(sheetState, scope) {
        AnimatedSheetDismissState(
            sheetState = sheetState,
            scope = scope,
            currentOnDismiss = { latestOnDismiss() },
        )
    }
}

object RadioConnectEntry {
    val sheet: ShellSheetRoute = ShellSheetRoute.ConnectRadio
}

fun Modifier.radioConnectionHint(isRadioReady: Boolean, hint: String): Modifier =
    if (isRadioReady) this else semantics { stateDescription = hint }

@Composable
fun Modifier.radioConnectionHint(isRadioReady: Boolean): Modifier = radioConnectionHint(
    isRadioReady,
    stringResource(R.string.localizable_accessibility_requires_radio_connection),
)

fun effectiveTabLifecycleState(parentState: Lifecycle.State, visible: Boolean): Lifecycle.State =
    if (visible) parentState else minOf(parentState, Lifecycle.State.CREATED)

private class TabLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)

    override val lifecycle: Lifecycle get() = registry

    fun sync(parentState: Lifecycle.State, visible: Boolean) {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        val effective = effectiveTabLifecycleState(parentState, visible)
        val target = when {
            effective == Lifecycle.State.DESTROYED -> Lifecycle.State.CREATED
            registry.currentState != Lifecycle.State.INITIALIZED && effective == Lifecycle.State.INITIALIZED ->
                Lifecycle.State.CREATED
            else -> effective
        }
        if (registry.currentState != target) {
            registry.currentState = target
        }
    }

    fun destroy() {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        if (registry.currentState == Lifecycle.State.INITIALIZED) {
            registry.currentState = Lifecycle.State.CREATED
        }
        registry.currentState = Lifecycle.State.DESTROYED
    }
}

@Composable
fun ProvideTabLifecycle(visible: Boolean, content: @Composable () -> Unit) {
    val parentLifecycle = LocalLifecycleOwner.current.lifecycle
    val tabOwner = remember { TabLifecycleOwner() }
    val currentVisible by rememberUpdatedState(visible)
    DisposableEffect(tabOwner) {
        onDispose { tabOwner.destroy() }
    }
    DisposableEffect(parentLifecycle, tabOwner) {
        val observer = LifecycleEventObserver { _, event ->
            tabOwner.sync(event.targetState, currentVisible)
        }
        parentLifecycle.addObserver(observer)
        tabOwner.sync(parentLifecycle.currentState, currentVisible)
        onDispose {
            parentLifecycle.removeObserver(observer)
            tabOwner.sync(Lifecycle.State.CREATED, visible = false)
        }
    }
    DisposableEffect(parentLifecycle, tabOwner, visible) {
        tabOwner.sync(parentLifecycle.currentState, visible)
        onDispose {}
    }
    CompositionLocalProvider(LocalLifecycleOwner provides tabOwner, content = content)
}
