package one.meshcore.android.di

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import one.meshcore.android.AndroidPermissionController
import one.meshcore.android.AndroidSystemBridges
import one.meshcore.android.MainActivityDocuments
import one.meshcore.android.QrCameraScanner
import one.meshcore.android.SUPPORTED_APP_LANGUAGE_TAGS
import one.meshcore.android.applyAppLanguageTag
import one.meshcore.android.currentAppLanguageTag
import one.meshcore.android.localExportTimestamp
import one.meshcore.android.shouldUseSystemAppLocaleSettings
import one.meshcore.backup.SavedBackupDocument
import one.meshcore.backup.StagedBackup
import one.meshcore.contact.ui.ContactQrScanner
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.ChannelQrScanner
import one.meshcore.ui.PermissionController
import one.meshcore.urlsafety.isAllowedExternalUrlScheme
import java.util.Locale

internal class AndroidActivityUiHost(
    private val activity: ComponentActivity,
    private val systemBridges: AndroidSystemBridges,
    override val permissions: PermissionController,
    private val documents: MainActivityDocuments,
) : ActivityUiHost {
    override val contactScanner: ContactQrScanner = { onDecoded, onDenied, onUnavailable ->
        QrCameraScanner(
            permissions = permissions as AndroidPermissionController,
            onDecoded = onDecoded,
            onPermissionDenied = onDenied,
            onCameraUnavailable = onUnavailable,
        )
    }

    override val channelScanner: ChannelQrScanner = { onDecoded, onDenied, onUnavailable ->
        QrCameraScanner(
            permissions = permissions as AndroidPermissionController,
            onDecoded = onDecoded,
            onPermissionDenied = onDenied,
            onCameraUnavailable = onUnavailable,
        )
    }

    override val appLanguagePickerTags: List<String>
        get() = if (shouldUseSystemAppLocaleSettings()) emptyList() else SUPPORTED_APP_LANGUAGE_TAGS

    override val selectedAppLanguageTag: String?
        get() = currentAppLanguageTag()

    override fun setAppLanguageTag(tag: String?) = applyAppLanguageTag(tag)

    override fun copyToClipboard(text: String, isSensitive: Boolean) = systemBridges.copyToClipboard(text, isSensitive)

    override fun readClipboard(): String? = systemBridges.readClipboardText()

    override fun shareText(text: String, subject: String?) = systemBridges.shareText(text, subject)

    override fun shareImageBytes(bytes: ByteArray) = systemBridges.shareImageBytes(bytes)

    override fun openExternalUrl(url: String) {
        val trimmed = url.trim()
        if (!isAllowedExternalUrlScheme(trimmed)) return
        val uri = trimmed.toUri()
        val scheme = uri.scheme?.lowercase(Locale.US)
        val launched = if (scheme == "http" || scheme == "https") {
            runCatching { CustomTabsIntent.Builder().build().launchUrl(activity, uri) }.isSuccess
        } else {
            false
        }
        if (!launched) {
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        }
    }

    override fun openAppSettings() = systemBridges.openAppSettings()

    override fun openBluetoothSettings() = systemBridges.openBluetoothSettings()

    override fun openLocationSettings() = systemBridges.openLocationSettings()

    override fun openBatteryOptimizationSettings() = systemBridges.openBatteryOptimizationSettings()

    override fun openAppLanguageSettings() = systemBridges.openAppLanguageSettings()

    override fun openSystemNotificationSettings() = systemBridges.openSystemNotificationSettings()

    override fun shareDebugLogs(text: String) = systemBridges.shareDebugLogFile(text)

    override fun exportTimestamp(): String = localExportTimestamp()

    override fun presentSystemTranslation(text: String) = systemBridges.presentSystemTranslation(text)

    override fun scanHaptic() = systemBridges.performScanHaptic()

    override suspend fun saveBackupDocument(exportToPath: suspend (String) -> Unit): SavedBackupDocument? =
        documents.saveBackupDocument(exportToPath)

    override suspend fun pickStagedBackup(): StagedBackup? = documents.pickStagedBackup()

    override suspend fun shareNodeConfigJson(json: String, suggestedFilename: String): Boolean =
        systemBridges.shareNodeConfigJson(json, suggestedFilename)

    override suspend fun pickNodeConfigJsonText(): String? = documents.pickNodeConfigJsonText()
}
