package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavMetadataKey
import androidx.navigation3.runtime.get
import androidx.navigation3.runtime.metadata
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.DialogSceneStrategy
import androidx.navigation3.scene.NavigationBackHandler
import androidx.navigation3.scene.OverlayScene
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.scene.rememberNavigationEventState
import androidx.navigation3.scene.rememberSceneState
import androidx.navigation3.ui.NavDisplay
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.ui.LocalInteractivePopActive
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.ShellDialogRoute
import one.meshcore.navigation.ShellModalRoute
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.dismissModals
import one.meshcore.navigation.popModal

@OptIn(ExperimentalMaterial3Api::class)
private object BottomSheetSceneKey : NavMetadataKey<Set<SheetValue>>

@OptIn(ExperimentalMaterial3Api::class)
internal class ModalBottomSheetSceneStrategy<T : Any> : SceneStrategy<T> {
    override fun SceneStrategyScope<T>.calculateScene(entries: List<NavEntry<T>>): Scene<T>? {
        val lastEntry = entries.lastOrNull() ?: return null
        val enabledValues = lastEntry.metadata[BottomSheetSceneKey] ?: return null
        return ModalBottomSheetScene(
            key = lastEntry.contentKey,
            entry = lastEntry,
            previousEntries = entries.dropLast(1),
            overlaidEntries = entries.dropLast(1),
            enabledValues = enabledValues,
            onBack = onBack,
        )
    }

    internal companion object {
        fun bottomSheet(enabledValues: Set<SheetValue> = modalSheetExpandedValues): Map<String, Any> = metadata {
            put(BottomSheetSceneKey, enabledValues)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
private class ModalBottomSheetScene<T : Any>(
    override val key: Any,
    private val entry: NavEntry<T>,
    override val previousEntries: List<NavEntry<T>>,
    override val overlaidEntries: List<NavEntry<T>>,
    private val enabledValues: Set<SheetValue>,
    private val onBack: () -> Unit,
) : OverlayScene<T> {
    override val entries: List<NavEntry<T>> = listOf(entry)
    private var sheetState: SheetState? = null

    override val content: @Composable (() -> Unit) = {
        val state = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = enabledValues,
        )
        SideEffect { sheetState = state }
        DisposableEffect(state) {
            onDispose { if (sheetState === state) sheetState = null }
        }
        McModalBottomSheet(
            onDismiss = onBack,
            enabledValues = enabledValues,
            sheetState = state,
        ) {
            CompositionLocalProvider(
                LocalShowShellStatusBanner provides false,
                LocalShellConnectionChrome provides null,
            ) {
                entry.Content()
            }
        }
    }

    override suspend fun onRemove() {
        val state = sheetState ?: return
        if (state.isVisible) {
            state.hide()
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ModalBottomSheetScene<*>) return false
        return key == other.key &&
            entry == other.entry &&
            previousEntries == other.previousEntries &&
            overlaidEntries == other.overlaidEntries
    }

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + entry.hashCode()
        result = 31 * result + previousEntries.hashCode()
        result = 31 * result + overlaidEntries.hashCode()
        return result
    }
}

@Composable
internal fun ShellModalHost(
    viewModel: AppRootViewModel,
    modalStack: List<ShellModalRoute>,
    onLinkTap: (LinkTarget) -> Unit = {},
) {
    ShellModalLayerHost(
        coordinator = viewModel.coordinator,
        modalStack = modalStack,
    ) { route, popOne, dismissAll ->
        when (route) {
            is ShellOverlayRoute -> ShellOverlayContent(
                route = route,
                coordinator = viewModel.coordinator,
                popOne = popOne,
                dismissAll = dismissAll,
                onLinkTap = onLinkTap,
                rootViewModel = viewModel,
            )
            is ShellSheetRoute -> ShellSheetContent(
                route = route,
                viewModel = viewModel,
                popOne = popOne,
            )
            is ShellDialogRoute -> ShellDialogContent(
                route = route,
                viewModel = viewModel,
                popOne = popOne,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShellModalLayerHost(
    coordinator: NavigationCoordinator,
    modalStack: List<ShellModalRoute>,
    routeContent: @Composable (route: ShellModalRoute, popOne: () -> Unit, dismissAll: () -> Unit) -> Unit,
) {
    val reduceMotion = LocalReduceMotion.current
    val motionSpecs = rememberShellMotionSpecs()
    val dismissAll: () -> Unit = { coordinator.dismissModals() }
    val lockedRoutes = remember { mutableStateMapOf<String, Boolean>() }
    val topKey = modalStack.lastOrNull()?.modalContentKey
    val canDismissTop = topKey == null || lockedRoutes[topKey] != true
    val popOne: () -> Unit = {
        val currentTopKey = modalStack.lastOrNull()?.modalContentKey
        if (currentTopKey == null || lockedRoutes[currentTopKey] != true) {
            coordinator.popModal()
        }
    }

    val displayStack = if (modalStack.isEmpty()) {
        emptyList()
    } else {
        listOf(ShellOverlayRoute.UnderlyingShell) + modalStack
    }

    // Decorate before the empty-stack early return so popping the last modal still invokes
    // onPop on the decorators and clears its ViewModelStore.
    val saveableDecorator = rememberSaveableStateHolderNavEntryDecorator<ShellModalRoute>()
    val viewModelStoreDecorator = rememberViewModelStoreNavEntryDecorator<ShellModalRoute>()
    val entries = rememberDecoratedNavEntries(
        backStack = displayStack,
        entryDecorators = listOf(saveableDecorator, viewModelStoreDecorator),
        entryProvider = { route ->
            val contentKey = route.modalContentKey
            val entryMetadata = when (route) {
                is ShellSheetRoute -> ModalBottomSheetSceneStrategy.bottomSheet()
                is ShellDialogRoute -> DialogSceneStrategy.dialog(DialogProperties())
                is ShellOverlayRoute -> emptyMap()
            }
            NavEntry(
                key = route,
                contentKey = contentKey,
                metadata = entryMetadata,
            ) {
                if (route == ShellOverlayRoute.UnderlyingShell) {
                    Box(Modifier.fillMaxSize())
                } else {
                    val setBackLocked: (Boolean) -> Unit = remember(contentKey) {
                        { locked ->
                            if (locked) lockedRoutes[contentKey] = true else lockedRoutes.remove(contentKey)
                        }
                    }
                    DisposableEffect(contentKey) {
                        onDispose { lockedRoutes.remove(contentKey) }
                    }
                    CompositionLocalProvider(
                        LocalOverlayBackLock provides setBackLocked,
                        LocalShowShellStatusBanner provides false,
                        LocalShellConnectionChrome provides null,
                    ) {
                        if (route is ShellOverlayRoute) {
                            Surface(modifier = Modifier.fillMaxSize()) {
                                routeContent(route, popOne, dismissAll)
                            }
                        } else {
                            routeContent(route, popOne, dismissAll)
                        }
                    }
                }
            }
        },
    )
    if (entries.isEmpty()) return

    val bottomSheetStrategy = remember { ModalBottomSheetSceneStrategy<ShellModalRoute>() }
    val dialogStrategy = remember { DialogSceneStrategy<ShellModalRoute>() }
    val sceneState = rememberSceneState(
        entries = entries,
        sceneStrategies = listOf(bottomSheetStrategy, dialogStrategy, SinglePaneSceneStrategy()),
        onBack = popOne,
    )
    val navigationEventState = rememberNavigationEventState(sceneState)
    if (canDismissTop) {
        NavigationBackHandler(
            sceneState = sceneState,
            state = navigationEventState,
            onBackCompleted = popOne,
        )
    } else {
        val absorbState = androidx.navigationevent.compose.rememberNavigationEventState(NavigationEventInfo.None)
        androidx.navigationevent.compose.NavigationBackHandler(
            state = absorbState,
            isBackEnabled = true,
            onBackCompleted = {},
        )
    }

    val inProgress = navigationEventState.transitionState is NavigationEventTransitionState.InProgress
    CompositionLocalProvider(
        LocalInteractivePopActive provides (LocalInteractivePopActive.current || inProgress),
    ) {
        val layoutDirection = LocalLayoutDirection.current
        NavDisplay(
            sceneState = sceneState,
            navigationEventState = navigationEventState,
            sizeTransform = null,
            transitionSpec = {
                hierarchicalTransform(
                    forward = true,
                    reduceMotion = reduceMotion,
                    layoutDirection = layoutDirection,
                    motionSpecs = motionSpecs,
                )
            },
            popTransitionSpec = {
                hierarchicalTransform(
                    forward = false,
                    reduceMotion = reduceMotion,
                    layoutDirection = layoutDirection,
                    motionSpecs = motionSpecs,
                )
            },
            predictivePopTransitionSpec = { swipeEdge ->
                predictivePopTransform(
                    reduceMotion = reduceMotion,
                    swipeEdge = swipeEdge,
                    layoutDirection = layoutDirection,
                    motionSpecs = motionSpecs,
                )
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}
