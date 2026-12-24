package one.meshcore.transport.android

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import no.nordicsemi.kotlin.ble.client.android.CentralManager
import no.nordicsemi.kotlin.ble.client.android.native
import no.nordicsemi.kotlin.ble.environment.android.NativeAndroidEnvironment
import one.meshcore.di.AppCoroutineScope
import one.meshcore.transport.BluetoothUnauthorizedException
import java.io.Closeable
import java.util.WeakHashMap

@Inject
@SingleIn(AppScope::class)
class AndroidCentralManagerProvider(
    private val appContext: Context,
    @param:AppCoroutineScope private val appScope: CoroutineScope,
) : Closeable {
    private val lock = Any()
    private var manager: CentralManager? = null
    private var closed = false

    init {
        appScope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    internal fun getOrCreate(): CentralManager = synchronized(lock) {
        check(!closed) { "AndroidCentralManagerProvider is closed" }
        manager ?: createNativeCentralManager(appContext, appScope).also { manager = it }
    }

    override fun close() {
        val toClose = synchronized(lock) {
            if (closed) return
            closed = true
            manager.also { manager = null }
        }
        toClose?.let { runCatching { it.close() } }
    }

    internal companion object {
        private val fallbackLock = Any()
        private val fallbackByContext = WeakHashMap<Context, AndroidCentralManagerProvider>()

        fun sharedFor(context: Context, scope: CoroutineScope): CentralManager {
            val key = context.applicationContext ?: context
            val provider = synchronized(fallbackLock) {
                fallbackByContext[key]?.takeUnless { it.isClosed() }
                    ?: AndroidCentralManagerProvider(key, scope).also { fallbackByContext[key] = it }
            }
            return provider.getOrCreate()
        }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }
}

internal fun createNativeCentralManager(appContext: Context, managerScope: CoroutineScope): CentralManager = try {
    val environment = NativeAndroidEnvironment.getInstance(appContext, isNeverForLocationFlagSet = true)
    CentralManager.Factory.native(environment, managerScope)
} catch (error: SecurityException) {
    throw BluetoothUnauthorizedException(error)
}
