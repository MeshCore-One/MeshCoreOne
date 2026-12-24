package one.meshcore.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import one.meshcore.connection.CompanionAssociation
import one.meshcore.connection.troubleshootingFactoryResetEnabled
import one.meshcore.core.resources.R
import one.meshcore.ui.PreferenceHubBulletRow
import one.meshcore.ui.PreferenceHubBulletRowGap
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.formatTemplate

@Composable
internal fun TroubleshootingDialog(
    onDismiss: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    associations: List<CompanionAssociation>,
    onClearStalePairings: () -> Unit,
) {
    val pairingCount = associations.size
    ShellCoverDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.onboarding_troubleshooting_title),
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(top = TroubleshootingMetrics.topPadding, bottom = TroubleshootingMetrics.sectionGap),
        ) {
            PreferenceHubCard(
                title = stringResource(R.string.onboarding_troubleshooting_basic_checks_header),
            ) {
                Column(
                    Modifier.padding(TroubleshootingMetrics.groupInset),
                    verticalArrangement = Arrangement.spacedBy(PreferenceHubBulletRowGap),
                ) {
                    PreferenceHubBulletRow(
                        stringResource(R.string.onboarding_troubleshooting_basic_checks_power_on),
                    )
                    PreferenceHubBulletRow(
                        stringResource(R.string.onboarding_troubleshooting_basic_checks_move_closer),
                    )
                    PreferenceHubBulletRow(
                        stringResource(R.string.onboarding_troubleshooting_basic_checks_not_connected_elsewhere),
                    )
                    PreferenceHubBulletRow(
                        stringResource(R.string.onboarding_troubleshooting_basic_checks_restart),
                    )
                }
            }

            PreferenceHubCard(
                title = stringResource(R.string.onboarding_troubleshooting_factory_reset_header),
                modifier = Modifier.padding(top = TroubleshootingMetrics.sectionGap),
            ) {
                Column(
                    Modifier.padding(TroubleshootingMetrics.groupInset),
                    verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
                ) {
                    Text(
                        text = stringResource(R.string.android_onboarding_troubleshooting_factory_reset_explanation),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = onClearStalePairings,
                        enabled = troubleshootingFactoryResetEnabled(pairingCount),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.onboarding_troubleshooting_factory_reset_clear_pairing))
                    }
                }
            }
            PreferenceHubFooter(
                text = stringResource(R.string.onboarding_troubleshooting_factory_reset_confirmation_note),
            )
            PreferenceHubFooter(
                text = if (pairingCount == 0) {
                    stringResource(R.string.onboarding_troubleshooting_factory_reset_no_pairings)
                } else {
                    formatTemplate(
                        stringResource(R.string.onboarding_troubleshooting_factory_reset_pairings_found),
                        listOf(pairingCount),
                    )
                },
            )

            PreferenceHubCard(
                title = stringResource(R.string.android_onboarding_troubleshooting_system_settings_header),
                modifier = Modifier.padding(top = TroubleshootingMetrics.sectionGap),
            ) {
                Column(
                    Modifier.padding(TroubleshootingMetrics.groupInset),
                    verticalArrangement = Arrangement.spacedBy(MEDIUM_SPACING),
                ) {
                    Text(
                        text = stringResource(
                            R.string.android_onboarding_troubleshooting_system_settings_manage_accessories,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.android_onboarding_troubleshooting_system_settings_path),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = onOpenBluetoothSettings,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.onboarding_troubleshooting_system_settings_open_settings))
                    }
                }
            }

            PreferenceHubCard(
                title = stringResource(R.string.onboarding_troubleshooting_still_not_appearing_header),
                modifier = Modifier.padding(top = TroubleshootingMetrics.sectionGap),
            ) {
                Text(
                    text = stringResource(R.string.onboarding_troubleshooting_still_not_appearing_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(TroubleshootingMetrics.groupInset),
                )
            }
        }
    }
}
