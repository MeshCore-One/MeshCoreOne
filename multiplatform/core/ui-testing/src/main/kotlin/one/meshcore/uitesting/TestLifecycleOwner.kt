package one.meshcore.uitesting

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

class TestLifecycleOwner(initialState: Lifecycle.State = Lifecycle.State.RESUMED) : LifecycleOwner {
    private val registry = LifecycleRegistry(this).apply { currentState = initialState }

    override val lifecycle: Lifecycle get() = registry

    fun moveTo(state: Lifecycle.State) {
        registry.currentState = state
    }

    fun handleEvent(event: Lifecycle.Event) {
        registry.handleLifecycleEvent(event)
    }

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
    }
}
