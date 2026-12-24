package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import one.meshcore.core.resources.R
import one.meshcore.model.toSpacedUppercaseHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.rememberAppHaptics
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@Composable
internal fun PublicKeyScreen(publicKey: ByteArray, modifier: Modifier = Modifier) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val hex = publicKey.toUppercaseHex()
    val spaced = publicKey.toSpacedUppercaseHex()
    Column(modifier.preferenceHubScroll()) {
        PreferenceHubCard(title = stringResource(R.string.settings_public_key_header)) {
            Column(Modifier.padding(PreferenceHubCardPadding)) {
                Text(
                    text = spaced,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(bottom = 4.dp),
                )
                Button(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(plainTextClipEntry(hex))
                            haptics.success()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.ContentCopy),
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp).size(18.dp),
                    )
                    Text(stringResource(R.string.settings_public_key_copy))
                }
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_public_key_footer))
        PreferenceHubCard(
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
            title = stringResource(R.string.settings_public_key_base64_header),
        ) {
            Text(
                text = publicKey.toBase64Display(),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(PreferenceHubCardPadding),
            )
        }
    }
}

@OptIn(ExperimentalEncodingApi::class)
private fun ByteArray.toBase64Display(): String = Base64.encode(this)
