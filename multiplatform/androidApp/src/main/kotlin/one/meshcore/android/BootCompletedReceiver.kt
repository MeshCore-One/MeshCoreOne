package one.meshcore.android

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.android.di.AndroidAppGraph
import java.util.concurrent.atomic.AtomicBoolean
import one.meshcore.core.resources.R as CoreR

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (!shouldStartConnectionAfterBoot(action)) return
        val app = context.applicationContext as? MeshCoreApplication ?: return
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                runCatching { pendingResult.finish() }
            }
        }
        val appGraph = app.appGraph
        appGraph.appScope.launch(appGraph.ioDispatcher) {
            try {
                withPartialWakeLock(app, WAKE_LOCK_TAG, BOOT_WAKE_LOCK_TIMEOUT_MS) {
                    try {
                        val wanted = withTimeoutOrNull(BOOT_GATE_TIMEOUT_MS) {
                            appGraph.radioTransport.isConnectionWanted()
                        } ?: false
                        if (!wanted) return@withPartialWakeLock
                        val allowed = canStartForegroundAfterAction(app, appGraph, action)
                        if (!allowed) {
                            appGraph.appLoggers.connectionLogger.warning(
                                "Skipping background FGS after $action: " +
                                    "no battery or CDM exemption on API ${Build.VERSION.SDK_INT}",
                            )
                            postReconnectPromptNotification(app)
                            return@withPartialWakeLock
                        }
                        val started = runCatching { ConnectionService.startAfterBoot(app) }.getOrDefault(false)
                        if (!started) {
                            postReconnectPromptNotification(app)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                        logBootFailure(appGraph, error)
                    }
                }
            } finally {
                finishOnce()
            }
        }.invokeOnCompletion { finishOnce() }
    }

    private fun logBootFailure(appGraph: AndroidAppGraph, error: Throwable) {
        runCatching {
            appGraph.appLoggers.connectionLogger.warning(
                "Boot reconnect handling failed: ${error.message ?: error}",
            )
        }
    }

    private companion object {
        const val BOOT_GATE_TIMEOUT_MS = 8_000L
        const val BOOT_WAKE_LOCK_TIMEOUT_MS = 10_000L
        const val WAKE_LOCK_TAG = "meshcore:boot-reconnect"
    }
}

private const val RECONNECT_PROMPT_NOTIFICATION_ID = 7

internal fun postReconnectPromptNotification(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    MessageNotificationChannels.ensureConnectionAlertsChannel(context)
    val openIntent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val pendingIntent = PendingIntent.getActivity(
        context,
        RECONNECT_PROMPT_NOTIFICATION_ID,
        openIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val notification = NotificationCompat.Builder(context, MessageNotificationChannels.CONNECTION_ALERTS_CHANNEL_ID)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(context.getString(CoreR.string.android_boot_reconnect_body))
        .setSmallIcon(R.drawable.ic_stat_meshcore)
        .setColor(NOTIFICATION_ACCENT_COLOR)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .setAutoCancel(true)
        .setContentIntent(pendingIntent)
        .build()
    runCatching {
        NotificationManagerCompat.from(context).notify(RECONNECT_PROMPT_NOTIFICATION_ID, notification)
    }
}

internal fun canStartForegroundAfterAction(context: Context, appGraph: AndroidAppGraph, action: String?): Boolean {
    val restricted = when (action) {
        ACTION_MY_PACKAGE_REPLACED -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        else -> false
    }
    if (!restricted) {
        return true
    }
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    if (powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true) {
        return true
    }
    val registry = appGraph.companionDeviceRegistry
    return registry.isAvailable && registry.associations().isNotEmpty()
}
