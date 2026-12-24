package one.meshcore.connection

import androidx.annotation.StringRes
import one.meshcore.core.resources.R
@StringRes fun BleSignalTier.wordResource(): Int = when (this) {
    BleSignalTier.STRONG -> R.string.localizable_accessibility_signal_strength_strong
    BleSignalTier.MEDIUM -> R.string.localizable_accessibility_signal_strength_medium
    BleSignalTier.WEAK -> R.string.localizable_accessibility_signal_strength_weak
}
