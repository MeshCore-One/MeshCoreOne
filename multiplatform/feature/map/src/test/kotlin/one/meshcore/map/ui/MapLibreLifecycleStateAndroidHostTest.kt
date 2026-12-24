package one.meshcore.map.ui

import androidx.lifecycle.Lifecycle
import kotlin.test.Test
import kotlin.test.assertEquals

class MapLibreLifecycleStateAndroidHostTest {
    @Test
    fun visibleTabPassesParentLifecycleThrough() {
        for (state in Lifecycle.State.entries) {
            assertEquals(state, effectiveMapLifecycleState(state, visible = true))
        }
    }

    @Test
    fun hiddenTabClampsStartedAndResumedToCreated() {
        assertEquals(Lifecycle.State.DESTROYED, effectiveMapLifecycleState(Lifecycle.State.DESTROYED, visible = false))
        assertEquals(
            Lifecycle.State.INITIALIZED,
            effectiveMapLifecycleState(Lifecycle.State.INITIALIZED, visible = false),
        )
        assertEquals(Lifecycle.State.CREATED, effectiveMapLifecycleState(Lifecycle.State.CREATED, visible = false))
        assertEquals(Lifecycle.State.CREATED, effectiveMapLifecycleState(Lifecycle.State.STARTED, visible = false))
        assertEquals(Lifecycle.State.CREATED, effectiveMapLifecycleState(Lifecycle.State.RESUMED, visible = false))
    }
}
