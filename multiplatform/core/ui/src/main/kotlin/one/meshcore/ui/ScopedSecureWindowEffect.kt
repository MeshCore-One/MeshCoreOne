@file:Suppress("MatchingDeclarationName")

package one.meshcore.ui

import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import one.meshcore.theme.findActivity
import java.util.WeakHashMap

internal class SecureWindowRefCounter(
    private val hasFlagSecure: (Window) -> Boolean = { window ->
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
    },
    private val addFlagSecure: (Window) -> Unit = { window ->
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    },
    private val clearFlagSecure: (Window) -> Unit = { window ->
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    },
) {
    private val lock = Any()
    private val entries = WeakHashMap<Window, WindowEntry>()

    private class WindowEntry(var count: Int, val owned: Boolean)

    fun acquire(window: Window) {
        val shouldAdd = synchronized(lock) {
            val existing = entries[window]
            if (existing == null) {
                val alreadySecure = hasFlagSecure(window)
                entries[window] = WindowEntry(count = 1, owned = !alreadySecure)
                !alreadySecure
            } else {
                existing.count += 1
                false
            }
        }
        if (shouldAdd) addFlagSecure(window)
    }

    fun release(window: Window) {
        val shouldClear = synchronized(lock) {
            val existing = entries[window] ?: return
            if (existing.count > 1) {
                existing.count -= 1
                false
            } else {
                entries.remove(window)
                existing.owned
            }
        }
        if (shouldClear) clearFlagSecure(window)
    }
}

private val appSecureWindowRefCounter = SecureWindowRefCounter()

@Composable
fun ScopedSecureWindowEffect(enabled: Boolean = true) {
    val view = LocalView.current
    if (!enabled || view.isInEditMode) return
    val dialogWindow = (view.parent as? DialogWindowProvider)?.window
    val activityWindow = view.context.findActivity()?.window
    val windows = listOfNotNull(dialogWindow, activityWindow).distinct()
    DisposableEffect(view, *windows.toTypedArray()) {
        windows.forEach(appSecureWindowRefCounter::acquire)
        onDispose {
            windows.forEach(appSecureWindowRefCounter::release)
        }
    }
}
