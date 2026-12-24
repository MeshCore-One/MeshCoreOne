package one.meshcore.mecp

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalLocale

@Composable
fun currentMecpLanguage(): String {
    val locale = LocalLocale.current
    return mecpPreferredLocalization(locale.language, locale.region)
}
