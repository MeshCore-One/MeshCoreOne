package one.meshcore.ui

import android.app.UiModeManager
import android.content.Context
import android.content.ContextWrapper
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.connection.RadioConnectionState

fun isConnectionLost(previous: RadioConnectionState, current: RadioConnectionState): Boolean =
    previous.isConnected && !current.isConnected

fun isDeviceReconnected(previous: RadioConnectionState, current: RadioConnectionState): Boolean =
    !previous.isConnected && current.isConnected

fun shouldAnnounceCachedData(connectionState: RadioConnectionState, hasKnownRadio: Boolean): Boolean =
    !connectionState.isRadioLinked && hasKnownRadio

fun isRoomReconnected(previouslyConnected: Boolean, isConnected: Boolean): Boolean = isConnected && !previouslyConnected

fun interface AccessibilityAnnouncer {
    fun announce(message: String)
}

@Composable
fun AnnounceOnAppear(announce: Boolean, message: String) {
    val announcer = rememberAccessibilityAnnouncer()
    LaunchedEffect(Unit) {
        if (announce) announcer.announce(message)
    }
}

@Composable
fun rememberAccessibilityAnnouncer(): AccessibilityAnnouncer {
    var spoken by remember { mutableStateOf("") }
    var toggle by remember { mutableStateOf(false) }
    PoliteLiveRegion(spoken)
    return remember {
        AccessibilityAnnouncer { message ->
            if (message.isNotEmpty()) {
                val candidate = if (message == spoken) {
                    toggle = !toggle
                    if (toggle) "$message\u200B" else message
                } else {
                    message
                }
                spoken = candidate
            }
        }
    }
}

@Composable
internal fun rememberAccessibilitySetting(
    vararg uris: Uri,
    extraSubscribe: ((Context, refresh: () -> Unit) -> (() -> Unit))? = null,
    read: (Context) -> Boolean,
): Boolean {
    val context = LocalContext.current
    val appContext = context.applicationContext
    var enabled by remember(appContext) { mutableStateOf(read(appContext)) }

    DisposableEffect(appContext, uris.toList()) {
        fun refresh() {
            enabled = read(appContext)
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = refresh()
            override fun onChange(selfChange: Boolean, uri: Uri?) = refresh()
        }
        val resolver = appContext.contentResolver
        for (uri in uris) {
            resolver.registerContentObserver(uri, false, observer)
        }
        val lifecycleOwner = context.findLifecycleOwner()
        val resumeObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner?.lifecycle?.addObserver(resumeObserver)
        val unsubscribeExtra = extraSubscribe?.invoke(appContext, ::refresh)
        onDispose {
            resolver.unregisterContentObserver(observer)
            lifecycleOwner?.lifecycle?.removeObserver(resumeObserver)
            unsubscribeExtra?.invoke()
        }
    }
    return enabled
}

internal tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.findLifecycleOwner()
    else -> null
}

@Composable
fun PoliteLiveRegion(spoken: String) {
    androidx.compose.material3.Text(
        text = "",
        modifier = Modifier
            .size(0.dp)
            .semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = spoken
            },
    )
}

val LocalHighContrast = staticCompositionLocalOf { false }

internal const val HIGH_TEXT_CONTRAST_ENABLED = "high_text_contrast_enabled"
internal const val CONTRAST_THRESHOLD = 0.34f

@Composable
fun rememberHighContrast(): Boolean = rememberAccessibilitySetting(
    Settings.Secure.getUriFor(HIGH_TEXT_CONTRAST_ENABLED),
    extraSubscribe = ::subscribeSystemContrastChanges,
    read = ::isHighContrastEnabled,
)

internal fun subscribeSystemContrastChanges(context: Context, refresh: () -> Unit): () -> Unit {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return {}
    val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager ?: return {}
    val listener = UiModeManager.ContrastChangeListener { refresh() }
    uiMode.addContrastChangeListener(context.mainExecutor, listener)
    return { uiMode.removeContrastChangeListener(listener) }
}

internal fun isHighContrastEnabled(context: Context): Boolean {
    val highText = Settings.Secure.getInt(
        context.contentResolver,
        HIGH_TEXT_CONTRAST_ENABLED,
        0,
    ) == 1
    val systemContrast = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        uiMode?.contrast ?: 0f
    } else {
        0f
    }
    return isHighContrastEnabled(highTextContrast = highText, systemContrast = systemContrast)
}

internal fun isHighContrastEnabled(highTextContrast: Boolean, systemContrast: Float): Boolean =
    highTextContrast || systemContrast >= CONTRAST_THRESHOLD

val LocalReduceMotion = staticCompositionLocalOf { false }

@Composable
fun rememberReduceMotion(): Boolean = LocalReduceMotion.current

@Composable
fun rememberPlatformReduceMotion(): Boolean = rememberAccessibilitySetting(
    Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
    read = ::isReduceMotionEnabled,
)

internal fun isReduceMotionEnabled(context: Context): Boolean {
    val scale = Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
    return isReduceMotionEnabled(animatorDurationScale = scale)
}

internal fun isReduceMotionEnabled(animatorDurationScale: Float): Boolean = animatorDurationScale == 0f

enum class OnboardingPermission {
    NOTIFICATIONS,
    LOCATION,
    BLUETOOTH,
    CAMERA,
}

interface PermissionController {
    val state: StateFlow<PermissionUiState>

    fun request(permission: OnboardingPermission)

    suspend fun requestAndAwait(permission: OnboardingPermission): Boolean {
        request(permission)
        return state.value.isGranted(permission)
    }

    fun refresh()

    suspend fun awaitWarmup() = Unit
}

@Immutable
data class PermissionUiState(
    val granted: Set<OnboardingPermission> = emptySet(),
    val determined: Set<OnboardingPermission> = emptySet(),
) {
    fun isGranted(permission: OnboardingPermission): Boolean = permission in granted
}
