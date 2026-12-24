package one.meshcore.android.di

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import one.meshcore.android.AndroidCompanionDeviceRegistry
import one.meshcore.android.DocumentPickWaiter
import one.meshcore.android.NodeConfigDocumentPickWaiter
import one.meshcore.android.appBuildNumber
import one.meshcore.android.appVersionNameOrMissing
import one.meshcore.di.AppClock
import one.meshcore.settings.PlatformDiagnostics

@Inject
@SingleIn(AppScope::class)
class ActivityBridge(private val companionDevices: AndroidCompanionDeviceRegistry) {
    private class AttachedState(val activity: ComponentActivity, val requestLocationPermission: () -> Boolean)

    @Volatile
    private var attached: AttachedState? = null

    val billingActivity: android.app.Activity?
        get() = attached?.activity

    fun requestLocationPermission(): Boolean = attached?.requestLocationPermission?.invoke() ?: false

    fun attach(
        activity: ComponentActivity,
        requestLocationPermission: () -> Boolean,
        launchCompanionChooser: (IntentSenderRequest) -> Unit,
        launchCompanionCancellation: (IntentSenderRequest) -> Unit = {},
    ) {
        attached = AttachedState(activity, requestLocationPermission)
        companionDevices.attachChooser(activity, launchCompanionChooser, launchCompanionCancellation)
    }

    fun detach(activity: ComponentActivity) {
        if (attached?.activity !== activity) return
        attached = null
        companionDevices.detachChooser(activity)
    }
}

@Inject
@SingleIn(AppScope::class)
class AndroidDocumentRelays {
    val backupCreateWaiter = DocumentPickWaiter<Uri>()
    val backupPickWaiter = DocumentPickWaiter<Uri>()
    internal val nodeConfigPickWaiter = NodeConfigDocumentPickWaiter<Uri>()
}

@Inject
@SingleIn(AppScope::class)
class AndroidPlatformDiagnostics(private val appContext: Context, private val clock: AppClock) {
    fun platformDiagnostics(): PlatformDiagnostics {
        val packageInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        return PlatformDiagnostics(
            appVersion = packageInfo.appVersionNameOrMissing(),
            buildNumber = packageInfo.appBuildNumber(),
            deviceModel = Build.MODEL,
            osName = "Android",
            osVersion = Build.VERSION.RELEASE,
            exportedAtEpochMillis = clock.nowEpochMillis(),
            lastExitReason = readLastExitReason(),
        )
    }

    private fun readLastExitReason(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val activityManager = appContext.getSystemService(ActivityManager::class.java) ?: return null
            val info = activityManager.getHistoricalProcessExitReasons(appContext.packageName, 0, 1).firstOrNull()
                ?: return null
            val reasonLabel = exitReasonLabel(info.reason)
            val importanceLabel = importanceLabel(info.importance)
            "$reasonLabel (status=${info.status}, importance=$importanceLabel)"
        }.getOrNull()
    }

    private fun exitReasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            reason == ApplicationExitInfo.REASON_FREEZER
        ) {
            "FREEZER"
        } else {
            "REASON_$reason"
        }
    }

    private fun importanceLabel(importance: Int): String = when (importance) {
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FOREGROUND_SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_TOP_SLEEPING -> "TOP_SLEEPING"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "PERCEPTIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE -> "GONE"
        else -> importance.toString()
    }
}
