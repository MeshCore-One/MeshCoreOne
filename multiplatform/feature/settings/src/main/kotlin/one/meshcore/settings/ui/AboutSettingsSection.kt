package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import one.meshcore.core.resources.R
import one.meshcore.mecp.MECPCatalog
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubSegmentedColors

private const val WEBSITE_URL = "https://meshcore.io"
private const val ONLINE_MAP_URL = "https://map.meshcore.io/"
private const val GITHUB_URL = "https://github.com/MeshCore-One/MeshCoreOne"
private const val PRIVACY_POLICY_URL = "https://meshcoreone.com/privacy.html"
private const val MECP_LICENSE_URL = "https://creativecommons.org/licenses/by/4.0/"
private const val UNIFFI_LICENSE_URL = "https://mozilla.org/MPL/2.0/"
private const val UNIFFI_LICENSE_NOTICE =
    "MeshCore One uses UniFFI (https://github.com/mozilla/uniffi-rs), licensed under the Mozilla Public License " +
        "Version 2.0 (MPL-2.0). Source code for the UniFFI components is available at " +
        "https://github.com/mozilla/uniffi-rs."
private val MECP_LICENSE_DIALOG_MAX_HEIGHT = 420.dp

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AboutSection(
    onOpenUrl: (String) -> Unit,
    onOpenFeedback: () -> Unit,
    appVersion: String?,
    appBuild: String?,
    modifier: Modifier = Modifier,
) {
    var showMecpCredit by remember { mutableStateOf(false) }
    var showUniffiCredit by remember { mutableStateOf(false) }
    val mecpCredit = stringResource(R.string.android_about_mecp_credit)
    val uniffiCredit = stringResource(R.string.android_about_uniffi_credit)
    val feedbackLabel = stringResource(R.string.settings_feedback_title)
    val websiteLabel = stringResource(R.string.settings_about_website)
    val onlineMapLabel = stringResource(R.string.settings_about_online_map)
    val githubLabel = stringResource(R.string.settings_about_github)
    val privacyLabel = stringResource(R.string.settings_about_privacy_policy)
    val rows = buildList {
        add(AboutRow(feedbackLabel, AppIcons.Feedback, isExternalLink = false, onOpenFeedback))
        add(AboutRow(websiteLabel, AppIcons.Public, isExternalLink = true) { onOpenUrl(WEBSITE_URL) })
        add(AboutRow(onlineMapLabel, AppIcons.Map, isExternalLink = true) { onOpenUrl(ONLINE_MAP_URL) })
        add(AboutRow(githubLabel, AppIcons.Code, isExternalLink = true) { onOpenUrl(GITHUB_URL) })
        add(AboutRow(privacyLabel, AppIcons.FrontHand, isExternalLink = true) { onOpenUrl(PRIVACY_POLICY_URL) })
        add(AboutRow(mecpCredit, AppIcons.Info, isExternalLink = false) { showMecpCredit = true })
        add(AboutRow(uniffiCredit, AppIcons.Info, isExternalLink = false) { showUniffiCredit = true })
    }
    Column(modifier.fillMaxWidth()) {
        PreferenceHubSegmentedSection(title = stringResource(R.string.settings_about_header)) {
            rows.forEachIndexed { index, row ->
                SegmentedListItem(
                    onClick = row.onClick,
                    shapes = ListItemDefaults.segmentedShapes(index = index, count = rows.size),
                    colors = preferenceHubSegmentedColors(),
                    leadingContent = {
                        Icon(painter = painterResource(row.icon), contentDescription = null)
                    },
                    trailingContent = if (row.isExternalLink) {
                        { Icon(painter = painterResource(AppIcons.Link), contentDescription = null) }
                    } else {
                        null
                    },
                ) {
                    Text(row.label)
                }
            }
        }
        if (showMecpCredit) {
            LicenseNoticeDialog(
                title = mecpCredit,
                license = MECPCatalog.licenseText().orEmpty(),
                licenseUrl = MECP_LICENSE_URL,
                closeLabel = stringResource(R.string.android_localizable_common_close),
                onOpenLicense = { onOpenUrl(MECP_LICENSE_URL) },
                onDismiss = { showMecpCredit = false },
            )
        }
        if (showUniffiCredit) {
            LicenseNoticeDialog(
                title = uniffiCredit,
                license = UNIFFI_LICENSE_NOTICE,
                licenseUrl = UNIFFI_LICENSE_URL,
                closeLabel = stringResource(R.string.android_localizable_common_close),
                onOpenLicense = { onOpenUrl(UNIFFI_LICENSE_URL) },
                onDismiss = { showUniffiCredit = false },
            )
        }
        if (appVersion != null || appBuild != null) {
            Text(
                text = versionFooter(appVersion, appBuild),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp, bottom = 8.dp),
            )
        }
    }
}

@Composable
private fun LicenseNoticeDialog(
    title: String,
    license: String,
    licenseUrl: String,
    closeLabel: String,
    onOpenLicense: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = MECP_LICENSE_DIALOG_MAX_HEIGHT)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(license)
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenLicense) { Text(licenseUrl) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(closeLabel) }
        },
    )
}

private data class AboutRow(val label: String, val icon: Int, val isExternalLink: Boolean, val onClick: () -> Unit)

@Composable
private fun versionFooter(appVersion: String?, appBuild: String?): String {
    val version = appVersion?.let { stringResource(R.string.settings_version, it) }
    val build = appBuild?.let { stringResource(R.string.settings_build, it) }
    return listOfNotNull(version, build).joinToString(", ")
}
