package one.meshcore.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.backup.SavedBackupDocument
import one.meshcore.backup.StagedBackup
import one.meshcore.contact.ui.ContactQrScanner
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PermissionController
import one.meshcore.ui.PermissionUiState

@Stable
interface ActivityUiHost {
    val permissions: PermissionController
    val contactScanner: ContactQrScanner? get() = null
    val channelScanner: ChannelQrScanner? get() = null
    val appLanguagePickerTags: List<String> get() = emptyList()
    val selectedAppLanguageTag: String? get() = null

    fun setAppLanguageTag(tag: String?) {}
    fun copyToClipboard(text: String, isSensitive: Boolean = false) {}
    fun readClipboard(): String? = null
    fun shareText(text: String, subject: String? = null) {}
    fun shareImageBytes(bytes: ByteArray) {}
    fun openExternalUrl(url: String) {}
    fun openAppSettings() {}
    fun openBluetoothSettings() {}
    fun openLocationSettings() {}
    fun openBatteryOptimizationSettings() {}
    fun openAppLanguageSettings() {}
    fun openSystemNotificationSettings() {}
    fun shareDebugLogs(text: String) {
        shareText(text)
    }
    fun exportTimestamp(): String = ""
    fun presentSystemTranslation(text: String) {}
    fun scanHaptic() {}

    suspend fun saveBackupDocument(exportToPath: suspend (String) -> Unit): SavedBackupDocument? = null
    suspend fun pickStagedBackup(): StagedBackup? = null
    suspend fun shareNodeConfigJson(json: String, suggestedFilename: String): Boolean = false
    suspend fun pickNodeConfigJsonText(): String? = null
}

object NoOpActivityUiHost : ActivityUiHost {
    override val permissions: PermissionController = object : PermissionController {
        override val state: StateFlow<PermissionUiState> = MutableStateFlow(PermissionUiState())
        override fun request(permission: OnboardingPermission) = Unit
        override fun refresh() = Unit
    }
}

val LocalActivityUiHost = staticCompositionLocalOf<ActivityUiHost> { NoOpActivityUiHost }
