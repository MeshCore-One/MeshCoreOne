package one.meshcore.android

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.Parcelable
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.annotation.RequiresApi
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.connection.CompanionAssociateResult
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.companionAssociationRemovals
import one.meshcore.connection.companionDeviceManagerCanRemoveBond
import one.meshcore.connection.companionHandleMatches
import one.meshcore.connection.normalizeBleHandle

@OptIn(ExperimentalCoroutinesApi::class)
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class AndroidCompanionDeviceRegistry private constructor(
    private val appContext: Context?,
    private val resolveManager: () -> CompanionDeviceManager?,
    private val forceAvailable: Boolean,
    private val mainHandlerOrNull: Handler?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CompanionDeviceRegistry {
    @Inject
    constructor(context: Context) : this(
        appContext = context.applicationContext,
        resolveManager = {
            context.applicationContext.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager
        },
        forceAvailable = false,
        mainHandlerOrNull = Handler(Looper.getMainLooper()),
    )

    internal constructor(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        resolveManager: () -> CompanionDeviceManager?,
    ) : this(
        appContext = null,
        resolveManager = resolveManager,
        forceAvailable = true,
        mainHandlerOrNull = null,
        ioDispatcher = ioDispatcher,
    )

    private val manager: CompanionDeviceManager? by lazy { resolveManager() }
    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher.limitedParallelism(1))
    private val lock = Any()
    private val presenceSyncLock = Any()

    private var activity: ComponentActivity? = null
    private var launchChooserIntentSender: ((IntentSenderRequest) -> Unit)? = null
    internal var launchCancellationIntentSender: ((IntentSenderRequest) -> Unit)? = null
    private var pending: CompletableDeferred<CompanionAssociateResult>? = null
    internal val attemptGate = CompanionAssociationAttemptGate()
    internal var chooserAttempt: Long? = null
    private var previousAssociations: List<CompanionAssociation> = emptyList()
    private val removals = MutableSharedFlow<List<CompanionAssociation>>(extraBufferCapacity = 8)

    override val isAvailable: Boolean
        get() = forceAvailable ||
            (
                manager != null &&
                    appContext?.packageManager?.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP) == true
                )

    override val canDropOsBond: Boolean
        get() = isAvailable && companionDeviceManagerCanRemoveBond(Build.VERSION.SDK_INT)

    override val associationRemovals: Flow<List<CompanionAssociation>> = removals.asSharedFlow()

    fun attachChooser(
        activity: ComponentActivity,
        launch: (IntentSenderRequest) -> Unit,
        launchCancellation: (IntentSenderRequest) -> Unit = {},
    ) {
        synchronized(lock) {
            this.activity = activity
            this.launchChooserIntentSender = launch
            this.launchCancellationIntentSender = launchCancellation
        }
    }

    fun detachChooser(activity: ComponentActivity) {
        synchronized(lock) {
            if (this.activity !== activity) return
            this.activity = null
            this.launchChooserIntentSender = null
            this.launchCancellationIntentSender = null
        }
    }

    fun onChooserResult(resultCode: Int, data: Intent?) {
        val attempt = synchronized(lock) { chooserAttempt?.also { chooserAttempt = null } } ?: return
        val chosen = if (resultCode == Activity.RESULT_OK) {
            associationFromChooser(data) ?: CompanionAssociateResult.Cancelled
        } else {
            CompanionAssociateResult.Cancelled
        }
        complete(attempt, chosen)
    }

    override fun associations(): List<CompanionAssociation> {
        val cdm = manager ?: return emptyList()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { cdm.myAssociations }.getOrDefault(emptyList()).mapNotNull { info ->
                val handle = associationHandle(info) ?: return@mapNotNull null
                CompanionAssociation(handle = handle, name = associationName(info, handle))
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { cdm.associations }.getOrDefault(emptyList()).mapNotNull { mac ->
                val handle = normalizeBleHandle(mac).takeIf(String::isNotEmpty) ?: return@mapNotNull null
                CompanionAssociation(handle = handle, name = handle)
            }
        }
    }

    override fun refreshAssociationSnapshot(): List<CompanionAssociation> {
        val current = associations()
        val removed = synchronized(lock) {
            companionAssociationRemovals(previousAssociations, current).also { previousAssociations = current }
        }
        if (removed.isNotEmpty()) removals.tryEmit(removed)
        return removed
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun associate(): CompanionAssociateResult {
        if (!isAvailable) return CompanionAssociateResult.Unavailable
        val deferred = CompletableDeferred<CompanionAssociateResult>()
        val attempt = synchronized(lock) {
            if (pending?.isActive == true || chooserAttempt != null) {
                return CompanionAssociateResult.Failed("already in progress")
            }
            attemptGate.begin().also { pending = deferred }
        }
        return try {
            withContext(ioDispatcher) { startAssociate(attempt) }
            val chosen = deferred.await()
            if (chosen is CompanionAssociateResult.Associated) {
                val refreshed = withContext(ioDispatcher) { associations() }
                synchronized(lock) { previousAssociations = refreshed }
            }
            chosen
        } catch (cancelled: CancellationException) {
            cancelAssociate()
            throw cancelled
        } catch (error: Exception) {
            CompanionAssociateResult.Failed(error.message).also { complete(attempt, it) }
        } finally {
            synchronized(lock) { if (pending === deferred) pending = null }
        }
    }

    override fun cancelAssociate() {
        val (pendingDeferred, launchCancellation) = synchronized(lock) {
            if (attemptGate.cancel() == null) return
            chooserAttempt = null
            pending?.takeIf { it.isActive } to launchCancellationIntentSender
        }
        pendingDeferred?.complete(CompanionAssociateResult.Cancelled)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || launchCancellation == null) return
        dispatchOffMain {
            val intentSender = runCatching {
                manager?.buildAssociationCancellationIntent()
            }.getOrNull() ?: return@dispatchOffMain
            runOnMain {
                runCatching { launchCancellation.invoke(IntentSenderRequest.Builder(intentSender).build()) }
            }
        }
    }

    override fun disassociate(handle: String) {
        val key = handle.trim().takeIf(String::isNotEmpty) ?: return
        dispatchOffMain { disassociateNow(key) }
    }

    override fun syncObservedPresence(handles: Collection<String>) {
        val wanted = handles.map(String::trim).filter(String::isNotEmpty)
        dispatchOffMain { syncObservedPresenceNow(wanted) }
    }

    internal fun fromInfo(info: AssociationInfo): CompanionAssociateResult {
        val handle = associationHandle(info) ?: return CompanionAssociateResult.Failed("no bluetooth address")
        return CompanionAssociateResult.Associated(
            CompanionAssociation(handle = handle, name = associationName(info, handle)),
        )
    }

    internal fun associationHandle(info: AssociationInfo): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            info.deviceMacAddress?.toString()?.let(::normalizeBleHandle)?.takeIf(String::isNotEmpty)
        } else {
            null
        }

    private fun disassociateNow(key: String) {
        val cdm = manager ?: return
        var removedAny = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { cdm.myAssociations }.getOrDefault(emptyList()).forEach { info ->
                val associated = associationHandle(info) ?: return@forEach
                if (companionHandleMatches(key, associated)) {
                    updatePresence(cdm, associated, observe = false)
                    dropBondThenDisassociate(cdm, info.id)
                    removedAny = true
                }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { cdm.associations }.getOrDefault(emptyList())
                .filter { companionHandleMatches(key, it) }
                .forEach { mac ->
                    updatePresence(cdm, mac, observe = false)
                    @Suppress("DEPRECATION")
                    runCatching { cdm.disassociate(mac) }
                    removedAny = true
                }
        }
        if (removedAny) {
            val refreshed = associations()
            synchronized(lock) { previousAssociations = refreshed }
        }
    }

    private fun syncObservedPresenceNow(wanted: List<String>) = synchronized(presenceSyncLock) {
        val cdm = manager ?: return@synchronized
        associations().forEach { association ->
            val observe = wanted.any { companionHandleMatches(it, association.handle) }
            updatePresence(cdm, association.handle, observe = observe)
        }
    }

    private fun startAssociate(attempt: Long) {
        val cdm = manager ?: run {
            complete(attempt, CompanionAssociateResult.Unavailable)
            return
        }
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(
                ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(NORDIC_UART_SERVICE_UUID)).build(),
            )
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cdm.associate(
                request,
                ioDispatcher.asExecutor(),
                object : CompanionDeviceManager.Callback() {
                    override fun onAssociationPending(intentSender: IntentSender) = launchChooser(attempt, intentSender)
                    override fun onAssociationCreated(associationInfo: AssociationInfo) =
                        complete(attempt, fromInfo(associationInfo))
                    override fun onFailure(error: CharSequence?) =
                        complete(attempt, classifyCompanionCallbackFailure(error))
                },
            )
        } else {
            @Suppress("DEPRECATION")
            cdm.associate(
                request,
                @Suppress("DEPRECATION")
                object : CompanionDeviceManager.Callback() {
                    @Suppress("OVERRIDE_DEPRECATION")
                    override fun onDeviceFound(intentSender: IntentSender) = launchChooser(attempt, intentSender)
                    override fun onFailure(error: CharSequence?) =
                        complete(attempt, classifyCompanionCallbackFailure(error))
                },
                checkNotNull(mainHandlerOrNull),
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun launchChooser(attempt: Long, intentSender: IntentSender) {
        val launch = synchronized(lock) {
            if (!attemptGate.isActive(attempt)) return
            val activeLaunch = launchChooserIntentSender ?: return@synchronized null
            chooserAttempt = attempt
            activeLaunch
        } ?: run {
            complete(attempt, CompanionAssociateResult.Cancelled)
            return
        }
        runOnMain {
            try {
                launch(IntentSenderRequest.Builder(intentSender).build())
            } catch (cancelled: CancellationException) {
                synchronized(lock) { if (chooserAttempt == attempt) chooserAttempt = null }
                throw cancelled
            } catch (error: Exception) {
                complete(attempt, CompanionAssociateResult.Failed(error.message ?: error.toString()))
            }
        }
    }

    private fun complete(attempt: Long, result: CompanionAssociateResult) {
        val (completion, pendingDeferred) = synchronized(lock) {
            val c = attemptGate.complete(attempt)
            if (c != CompanionAssociationAttemptGate.Completion.INACTIVE && chooserAttempt == attempt) {
                chooserAttempt = null
            }
            c to if (c == CompanionAssociationAttemptGate.Completion.ACCEPTED) pending?.takeIf { it.isActive } else null
        }
        when (completion) {
            CompanionAssociationAttemptGate.Completion.ACCEPTED -> pendingDeferred?.complete(result)
            CompanionAssociationAttemptGate.Completion.CANCELLED ->
                if (result is CompanionAssociateResult.Associated) disassociate(result.association.handle)
            CompanionAssociationAttemptGate.Completion.INACTIVE -> Unit
        }
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun associationFromChooser(data: Intent?): CompanionAssociateResult? {
        if (data == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val info = data.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
            if (info != null) return fromInfo(info)
            return null
        }
        val device = when (val selected = data.getParcelableExtra<Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)) {
            is BluetoothDevice -> selected
            is ScanResult -> selected.device
            else -> null
        } ?: return null
        val handle = device.address?.let(::normalizeBleHandle)?.takeIf(String::isNotEmpty)
            ?: return CompanionAssociateResult.Failed("no bluetooth address")
        val name = runCatching { device.name?.trim()?.takeIf(String::isNotEmpty) }.getOrNull() ?: handle
        return CompanionAssociateResult.Associated(CompanionAssociation(handle = handle, name = name))
    }

    private fun associationName(info: AssociationInfo, handle: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val display = info.displayName?.toString()?.trim().orEmpty()
            if (display.isNotEmpty()) return display
        }
        return handle
    }

    private fun updatePresence(cdm: CompanionDeviceManager, handle: String, observe: Boolean) {
        val address = normalizeBleHandle(handle).takeIf(String::isNotEmpty) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val op = if (observe) "startObservingDevicePresence" else "stopObservingDevicePresence"
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                val request = buildPresenceRequest(cdm, address) ?: return
                if (observe) cdm.startObservingDevicePresence(request) else cdm.stopObservingDevicePresence(request)
            } else {
                @Suppress("DEPRECATION")
                if (observe) cdm.startObservingDevicePresence(address) else cdm.stopObservingDevicePresence(address)
            }
        }.onFailure { error -> Log.w(TAG, "$op failed: ${error::class.simpleName}") }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildPresenceRequest(cdm: CompanionDeviceManager, address: String): ObservingDevicePresenceRequest? {
        val association = runCatching { cdm.myAssociations }.getOrDefault(emptyList()).firstOrNull { info ->
            associationHandle(info)?.let { companionHandleMatches(it, address) } == true
        } ?: return null
        return ObservingDevicePresenceRequest.Builder().setAssociationId(association.id).build()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @Suppress("MissingPermission")
    private fun dropBondThenDisassociate(cdm: CompanionDeviceManager, associationId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            runCatching { cdm.removeBond(associationId) }
        }
        runCatching { cdm.disassociate(associationId) }
    }

    private fun dispatchOffMain(block: () -> Unit) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() == mainLooper) {
            ioScope.launch { block() }
        } else {
            block()
        }
    }

    private fun runOnMain(block: () -> Unit) {
        val handler = mainHandlerOrNull
        if (handler == null || Looper.myLooper() == handler.looper) {
            block()
        } else {
            handler.post(block)
        }
    }

    private companion object {
        const val TAG = "CompanionPresence"
        const val NORDIC_UART_SERVICE_UUID = "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
    }
}

private val CANCELLATION_ERRORS = setOf("user_rejected", "canceled", "cancelled")

internal fun classifyCompanionCallbackFailure(error: CharSequence?): CompanionAssociateResult {
    val message = error?.toString()
    return if (message?.trim()?.lowercase().orEmpty() in CANCELLATION_ERRORS) {
        CompanionAssociateResult.Cancelled
    } else {
        CompanionAssociateResult.Failed(message)
    }
}
