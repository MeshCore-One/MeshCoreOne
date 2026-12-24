package one.meshcore.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionController
import one.meshcore.ui.PermissionUiState

class AskedPermissionsCache(
    context: Context,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AskedPermissionsStore {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val warmupDone = CompletableDeferred<Unit>()
    private var diskAsked: Set<OnboardingPermission>? = null
    private var memoryAsked: Set<OnboardingPermission> = emptySet()

    init {
        scope.launch(ioDispatcher) {
            try {
                val prefs = appContext.getSharedPreferences(ASKED_PERMISSIONS_PREFS_FILE, Context.MODE_PRIVATE)
                val loaded = OnboardingPermission.entries.filter { prefs.getBoolean(it.name, false) }.toSet()
                synchronized(lock) {
                    diskAsked = loaded
                }
            } finally {
                warmupDone.complete(Unit)
            }
        }
    }

    fun isWarmedUp(): Boolean = warmupDone.isCompleted

    suspend fun awaitWarmup() {
        warmupDone.await()
    }

    fun isLocationAsked(): Boolean = OnboardingPermission.LOCATION in asked()

    override fun asked(): Set<OnboardingPermission> = synchronized(lock) {
        diskAsked.orEmpty() + memoryAsked
    }

    override fun markAsked(permission: OnboardingPermission) {
        synchronized(lock) {
            memoryAsked = memoryAsked + permission
        }
        scope.launch(ioDispatcher) {
            appContext.getSharedPreferences(ASKED_PERMISSIONS_PREFS_FILE, Context.MODE_PRIVATE)
                .edit { putBoolean(permission.name, true) }
        }
    }
}

class AndroidPermissionController(
    private val activity: ComponentActivity,
    private val cache: AskedPermissionsCache = AskedPermissionsCache(
        context = activity.applicationContext,
        scope = activity.lifecycleScope,
    ),
    private val onLocationPermissionResult: () -> Unit = {},
) : PermissionController {
    private val reader = PermissionStateReader(
        store = cache,
        isGranted = { isGranted(it) },
        needsRationale = { needsRationale(it) },
    )
    private val _state = MutableStateFlow(reader.read())
    override val state: StateFlow<PermissionUiState> = _state

    private var pendingWaiter: Pair<OnboardingPermission, CompletableDeferred<Boolean>>? = null
    private val requestMutex = Mutex()

    // Registered during Activity onCreate as the contract requires. One launcher per permission
    // keeps distinct ActivityResultRegistry request codes so overlapping requests cannot collide.
    private val launchers: Map<OnboardingPermission, ActivityResultLauncher<Array<String>>> =
        OnboardingPermission.entries.associateWith { permission ->
            activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                val isLocation = permission == OnboardingPermission.LOCATION
                refresh()
                val waiter = pendingWaiter
                if (waiter != null && waiter.first == permission) {
                    pendingWaiter = null
                    waiter.second.complete(state.value.isGranted(permission))
                }
                if (isLocation) {
                    onLocationPermissionResult()
                }
            }
        }

    init {
        if (!cache.isWarmedUp()) {
            activity.lifecycleScope.launch {
                cache.awaitWarmup()
                refresh()
            }
        }
    }

    override suspend fun awaitWarmup() {
        cache.awaitWarmup()
        refresh()
    }

    override fun request(permission: OnboardingPermission) {
        val manifest = manifestPermissions(permission)
        if (manifest.isEmpty()) {
            reader.markAsked(permission)
            refresh()
            return
        }
        // Stamp asked before launching the system dialog so a refusal is preserved if the Activity
        // is recreated before the result arrives.
        reader.markAsked(permission)
        launchers.getValue(permission).launch(manifest.toTypedArray())
    }

    override suspend fun requestAndAwait(permission: OnboardingPermission): Boolean = requestMutex.withLock {
        val manifest = manifestPermissions(permission)
        if (isGranted(permission) || manifest.isEmpty()) {
            reader.markAsked(permission)
            refresh()
            return@withLock true
        }
        val deferred = CompletableDeferred<Boolean>()
        pendingWaiter = permission to deferred
        try {
            request(permission)
            deferred.await()
        } finally {
            if (pendingWaiter?.second === deferred) {
                pendingWaiter = null
            }
        }
    }

    override fun refresh() {
        _state.value = reader.read()
    }

    private fun isGranted(permission: OnboardingPermission): Boolean {
        val manifest = manifestPermissions(permission)
        if (manifest.isEmpty()) return true
        return isSatisfied(
            permission,
            manifest.map { ContextCompat.checkSelfPermission(activity, it) == PackageManager.PERMISSION_GRANTED },
        )
    }

    private fun needsRationale(permission: OnboardingPermission): Boolean =
        manifestPermissions(permission).any { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }

    private fun manifestPermissions(permission: OnboardingPermission): List<String> = when (permission) {
        OnboardingPermission.NOTIFICATIONS ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                listOf(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                emptyList()
            }
        // API 31+ ignores a fine-only request; both must be asked for together or the system never
        // shows the precise/approximate choice.
        OnboardingPermission.LOCATION -> listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        OnboardingPermission.CAMERA -> listOf(Manifest.permission.CAMERA)
        OnboardingPermission.BLUETOOTH -> bluetoothManifestPermissions(Build.VERSION.SDK_INT)
    }
}

// Below API 31, BLE scan requires Location; an empty list treats the card as install-granted.
@SuppressLint("InlinedApi")
internal fun bluetoothManifestPermissions(sdkInt: Int): List<String> = if (sdkInt >= Build.VERSION_CODES.S) {
    listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
} else {
    listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
}

internal const val ASKED_PERMISSIONS_PREFS_FILE = "onboarding-permissions-asked"

internal interface AskedPermissionsStore {
    fun asked(): Set<OnboardingPermission>

    fun markAsked(permission: OnboardingPermission)
}

internal class PermissionStateReader(
    private val store: AskedPermissionsStore,
    private val isGranted: (OnboardingPermission) -> Boolean,
    private val needsRationale: (OnboardingPermission) -> Boolean,
) {
    fun read(): PermissionUiState {
        val asked = store.asked()
        val granted = OnboardingPermission.entries.filter { isGranted(it) }.toSet()
        val answered = OnboardingPermission.entries.filter { it in asked || needsRationale(it) }.toSet()
        return PermissionUiState(granted = granted, determined = granted + answered)
    }

    fun markAsked(permission: OnboardingPermission) {
        store.markAsked(permission)
    }
}

internal fun isSatisfied(permission: OnboardingPermission, grants: List<Boolean>): Boolean =
    if (permission == OnboardingPermission.LOCATION) {
        grants.any { it }
    } else {
        grants.all { it }
    }
