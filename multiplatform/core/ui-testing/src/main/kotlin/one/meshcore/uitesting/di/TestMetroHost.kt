package one.meshcore.uitesting.di

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import dev.zacsweers.metrox.viewmodel.LocalMetroViewModelFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.MetroViewModelFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.NoOpActivityUiHost
import kotlin.reflect.KClass

@Composable
fun TestMetroHost(
    viewModelProviders: Map<KClass<out ViewModel>, () -> ViewModel> = emptyMap(),
    assistedFactories: Map<KClass<out ViewModel>, () -> ViewModelAssistedFactory> = emptyMap(),
    manualFactories: Map<KClass<out ManualViewModelAssistedFactory>, () -> ManualViewModelAssistedFactory> = emptyMap(),
    uiBridge: ActivityUiHost = NoOpActivityUiHost,
    content: @Composable () -> Unit,
) {
    val factory = remember(viewModelProviders, assistedFactories, manualFactories) {
        object : MetroViewModelFactory() {
            override val viewModelProviders: Map<KClass<out ViewModel>, () -> ViewModel> = viewModelProviders
            override val assistedFactoryProviders: Map<KClass<out ViewModel>, () -> ViewModelAssistedFactory> =
                assistedFactories
            override val manualAssistedFactoryProviders:
                Map<KClass<out ManualViewModelAssistedFactory>, () -> ManualViewModelAssistedFactory> = manualFactories
        }
    }
    val existingOwner = LocalViewModelStoreOwner.current
    val fallbackOwner = remember {
        object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = ViewModelStore()
        }
    }
    if (existingOwner == null) {
        DisposableEffect(fallbackOwner) {
            onDispose { fallbackOwner.viewModelStore.clear() }
        }
    }
    CompositionLocalProvider(
        LocalMetroViewModelFactory provides factory,
        LocalActivityUiHost provides uiBridge,
        LocalViewModelStoreOwner provides (existingOwner ?: fallbackOwner),
        content = content,
    )
}
