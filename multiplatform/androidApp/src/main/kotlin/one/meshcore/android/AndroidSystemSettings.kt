package one.meshcore.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat

internal val SUPPORTED_APP_LANGUAGE_TAGS: List<String> = listOf(
    "en",
    "de",
    "es",
    "fr",
    "nl",
    "pl",
    "ru",
    "uk",
    "zh-CN",
    "it",
    "pt",
    "ko",
)

internal fun shouldUseSystemAppLocaleSettings(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    sdkInt >= Build.VERSION_CODES.TIRAMISU

internal fun currentAppLanguageTag(): String? =
    AppCompatDelegate.getApplicationLocales().takeUnless { it.isEmpty }?.get(0)?.toLanguageTag()

internal fun applyAppLanguageTag(tag: String?) {
    val locales = if (tag.isNullOrBlank()) {
        LocaleListCompat.getEmptyLocaleList()
    } else {
        LocaleListCompat.forLanguageTags(tag)
    }
    AppCompatDelegate.setApplicationLocales(locales)
}

internal interface AndroidSystemSettings {
    fun openAppSettings()

    fun openAppLanguageSettings()

    fun openBluetoothSettings()

    fun openLocationSettings()

    fun openBatteryOptimizationSettings()

    fun presentSystemTranslation(text: String)

    fun openSystemNotificationSettings()
}

internal class AndroidSystemSettingsLinks(private val activity: ComponentActivity) : AndroidSystemSettings {
    override fun openAppSettings() {
        val intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launch(intent)
    }

    override fun openAppLanguageSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val pkg = Uri.fromParts("package", activity.packageName, null)
            val intent = Intent(Settings.ACTION_APP_LOCALE_SETTINGS, pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (launch(intent)) return
        }
        openAppSettings()
    }

    override fun openBluetoothSettings() {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launch(intent)
    }

    override fun openLocationSettings() {
        val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launch(intent)
    }

    @SuppressLint("BatteryLife")
    override fun openBatteryOptimizationSettings() {
        val pkg = activity.packageName
        if (DistributionFlavor.ALLOW_DIRECT_BATTERY_OPTIMIZATION_PROMPT) {
            val powerManager = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (powerManager != null && !powerManager.isIgnoringBatteryOptimizations(pkg)) {
                val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData("package:$pkg".toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launch(request)) return
            }
        }
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch(list)) return
        openAppSettings()
    }

    override fun presentSystemTranslation(text: String) {
        if (text.isBlank()) return
        val processText = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, text)
            putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        }
        val hasHandler = runCatching {
            val pm = activity.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(processText, PackageManager.ResolveInfoFlags.of(0)).isNotEmpty()
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(processText, 0).isNotEmpty()
            }
        }.getOrDefault(false)
        if (hasHandler) launch(Intent.createChooser(processText, null))
    }

    override fun openSystemNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launch(intent)
    }

    private fun launch(intent: Intent): Boolean = runCatching { activity.startActivity(intent) }.isSuccess
}
