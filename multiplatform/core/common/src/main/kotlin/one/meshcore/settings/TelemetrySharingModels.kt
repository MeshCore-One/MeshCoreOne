package one.meshcore.settings

import androidx.compose.runtime.Immutable
import one.meshcore.backup.DeviceDto

object TelemetryContactFlagBits {
    const val BASE: Int = 0x02
    const val LOCATION: Int = 0x04
    const val ENVIRONMENT: Int = 0x08
    const val ALL: Int = BASE or LOCATION or ENVIRONMENT
}

@Immutable
enum class TelemetryCategory(val flagBit: Int) {
    BASE(TelemetryContactFlagBits.BASE),
    LOCATION(TelemetryContactFlagBits.LOCATION),
    ENVIRONMENT(TelemetryContactFlagBits.ENVIRONMENT),
}

@Immutable
enum class TelemetryAudience(val rawValue: Int) {
    OFF(0),
    CONTACTS(1),
    EVERYONE(2),
    ;

    companion object {
        fun fromMode(mode: Int): TelemetryAudience = entries.firstOrNull { it.rawValue == mode } ?: OFF
    }
}

@Immutable
data class TelemetryModes(val base: Int = 0, val location: Int = 0, val environment: Int = 0) {
    init {
        require(base == base and MODE_MASK) { "base must be 2-bit" }
        require(location == location and MODE_MASK) { "location must be 2-bit" }
        require(environment == environment and MODE_MASK) { "environment must be 2-bit" }
    }

    val packed: Int
        get() = (environment shl ENVIRONMENT_SHIFT) or (location shl LOCATION_SHIFT) or base

    fun audience(category: TelemetryCategory): TelemetryAudience = when (category) {
        TelemetryCategory.BASE -> TelemetryAudience.fromMode(base)
        TelemetryCategory.LOCATION -> TelemetryAudience.fromMode(location)
        TelemetryCategory.ENVIRONMENT -> TelemetryAudience.fromMode(environment)
    }

    fun updating(category: TelemetryCategory, audience: TelemetryAudience): TelemetryModes = when (category) {
        TelemetryCategory.BASE -> copy(base = audience.rawValue)
        TelemetryCategory.LOCATION -> copy(location = audience.rawValue)
        TelemetryCategory.ENVIRONMENT -> copy(environment = audience.rawValue)
    }

    companion object {
        private const val MODE_MASK = 0b11
        private const val LOCATION_SHIFT = 2
        private const val ENVIRONMENT_SHIFT = 4

        fun masked(base: Int, location: Int, environment: Int): TelemetryModes =
            TelemetryModes(base and MODE_MASK, location and MODE_MASK, environment and MODE_MASK)

        fun fromPacked(packed: Int): TelemetryModes = TelemetryModes(
            base = packed and MODE_MASK,
            location = (packed shr LOCATION_SHIFT) and MODE_MASK,
            environment = (packed shr ENVIRONMENT_SHIFT) and MODE_MASK,
        )
    }
}

val DeviceDto.telemetryModes: TelemetryModes
    get() = TelemetryModes.masked(telemetryModeBase, telemetryModeLoc, telemetryModeEnv)

@Immutable
sealed interface TelemetrySharingSummary {
    data object Unavailable : TelemetrySharingSummary

    data object RepliesOff : TelemetrySharingSummary

    data object NoAccess : TelemetrySharingSummary

    @Immutable
    data class Allowed(val categories: List<TelemetryCategory>) : TelemetrySharingSummary

    companion object {
        fun summarize(flags: Int, modes: TelemetryModes?): TelemetrySharingSummary {
            if (modes == null) return Unavailable
            val baseAudience = modes.audience(TelemetryCategory.BASE)
            if (baseAudience == TelemetryAudience.OFF) return RepliesOff
            if (baseAudience == TelemetryAudience.CONTACTS && (flags and TelemetryContactFlagBits.BASE) == 0) {
                return NoAccess
            }

            val categories = mutableListOf(TelemetryCategory.BASE)
            val locationAudience = modes.audience(TelemetryCategory.LOCATION)
            if (locationAudience == TelemetryAudience.EVERYONE ||
                (locationAudience == TelemetryAudience.CONTACTS && (flags and TelemetryContactFlagBits.LOCATION) != 0)
            ) {
                categories.add(TelemetryCategory.LOCATION)
            }
            val environmentAudience = modes.audience(TelemetryCategory.ENVIRONMENT)
            if (environmentAudience == TelemetryAudience.EVERYONE ||
                (
                    environmentAudience == TelemetryAudience.CONTACTS &&
                        (flags and TelemetryContactFlagBits.ENVIRONMENT) != 0
                    )
            ) {
                categories.add(TelemetryCategory.ENVIRONMENT)
            }
            return Allowed(categories)
        }
    }
}

@Immutable
sealed interface TelemetrySettingsSummary {
    data object Unavailable : TelemetrySettingsSummary

    data object Off : TelemetrySettingsSummary

    @Immutable
    data class Audiences(val everyone: List<TelemetryCategory>, val contacts: List<TelemetryCategory>) :
        TelemetrySettingsSummary

    companion object {
        fun from(modes: TelemetryModes?): TelemetrySettingsSummary {
            if (modes == null) return Unavailable
            val baseAudience = modes.audience(TelemetryCategory.BASE)
            if (baseAudience == TelemetryAudience.OFF) return Off
            if (baseAudience == TelemetryAudience.CONTACTS) {
                val contacts = buildList {
                    add(TelemetryCategory.BASE)
                    if (modes.audience(TelemetryCategory.LOCATION) != TelemetryAudience.OFF) {
                        add(TelemetryCategory.LOCATION)
                    }
                    if (modes.audience(TelemetryCategory.ENVIRONMENT) != TelemetryAudience.OFF) {
                        add(TelemetryCategory.ENVIRONMENT)
                    }
                }
                return Audiences(everyone = emptyList(), contacts = contacts)
            }

            val everyone = mutableListOf(TelemetryCategory.BASE)
            val contacts = mutableListOf<TelemetryCategory>()
            when (modes.audience(TelemetryCategory.LOCATION)) {
                TelemetryAudience.OFF -> Unit
                TelemetryAudience.CONTACTS -> contacts.add(TelemetryCategory.LOCATION)
                TelemetryAudience.EVERYONE -> everyone.add(TelemetryCategory.LOCATION)
            }
            when (modes.audience(TelemetryCategory.ENVIRONMENT)) {
                TelemetryAudience.OFF -> Unit
                TelemetryAudience.CONTACTS -> contacts.add(TelemetryCategory.ENVIRONMENT)
                TelemetryAudience.EVERYONE -> everyone.add(TelemetryCategory.ENVIRONMENT)
            }
            return Audiences(everyone = everyone, contacts = contacts)
        }
    }
}

@Immutable
sealed interface TelemetrySharingFooter {
    data object Unavailable : TelemetrySharingFooter

    data object RepliesOff : TelemetrySharingFooter

    @Immutable
    data class NeedsRequests(val dependentCategories: List<TelemetryCategory>) : TelemetrySharingFooter

    @Immutable
    data class RequestsStopsSharing(val categories: List<TelemetryCategory>) : TelemetrySharingFooter

    data object ManagedInTelemetrySettings : TelemetrySharingFooter

    companion object {
        fun notes(flags: Int, modes: TelemetryModes?): List<TelemetrySharingFooter> {
            if (modes == null) return listOf(Unavailable)
            val baseAudience = modes.audience(TelemetryCategory.BASE)
            if (baseAudience == TelemetryAudience.OFF) return listOf(RepliesOff)

            val locationAudience = modes.audience(TelemetryCategory.LOCATION)
            val environmentAudience = modes.audience(TelemetryCategory.ENVIRONMENT)
            val hasFixedCategory = baseAudience != TelemetryAudience.CONTACTS ||
                locationAudience != TelemetryAudience.CONTACTS ||
                environmentAudience != TelemetryAudience.CONTACTS

            if (baseAudience == TelemetryAudience.CONTACTS && (flags and TelemetryContactFlagBits.BASE) == 0) {
                val dependent = buildList {
                    if (locationAudience == TelemetryAudience.CONTACTS) add(TelemetryCategory.LOCATION)
                    if (environmentAudience == TelemetryAudience.CONTACTS) add(TelemetryCategory.ENVIRONMENT)
                }
                return buildList {
                    add(NeedsRequests(dependent))
                    if (hasFixedCategory) add(ManagedInTelemetrySettings)
                }
            }

            return buildList {
                if (baseAudience == TelemetryAudience.CONTACTS) {
                    val stopped = buildList {
                        if (locationAudience == TelemetryAudience.EVERYONE ||
                            (
                                locationAudience == TelemetryAudience.CONTACTS &&
                                    (flags and TelemetryContactFlagBits.LOCATION) != 0
                                )
                        ) {
                            add(TelemetryCategory.LOCATION)
                        }
                        if (environmentAudience == TelemetryAudience.EVERYONE ||
                            (
                                environmentAudience == TelemetryAudience.CONTACTS &&
                                    (flags and TelemetryContactFlagBits.ENVIRONMENT) != 0
                                )
                        ) {
                            add(TelemetryCategory.ENVIRONMENT)
                        }
                    }
                    if (stopped.isNotEmpty()) {
                        add(RequestsStopsSharing(stopped))
                    }
                }
                if (hasFixedCategory) {
                    add(ManagedInTelemetrySettings)
                }
            }
        }
    }
}

object TelemetryShareEdit {
    fun flags(applying: TelemetryCategory, granted: Boolean, modes: TelemetryModes, to: Int): Int {
        val baseAudience = modes.audience(TelemetryCategory.BASE)
        if (baseAudience == TelemetryAudience.CONTACTS && applying == TelemetryCategory.BASE && !granted) {
            return to and TelemetryContactFlagBits.ALL.inv()
        }
        if (baseAudience == TelemetryAudience.CONTACTS && applying != TelemetryCategory.BASE && granted) {
            return to or applying.flagBit or TelemetryContactFlagBits.BASE
        }
        return if (granted) to or applying.flagBit else to and applying.flagBit.inv()
    }

    fun needsBaseGrant(flags: Int, modes: TelemetryModes): Boolean {
        if (modes.audience(TelemetryCategory.BASE) != TelemetryAudience.CONTACTS) return false
        if ((flags and TelemetryContactFlagBits.BASE) != 0) return false
        val needsLocation = modes.audience(TelemetryCategory.LOCATION) == TelemetryAudience.CONTACTS &&
            (flags and TelemetryContactFlagBits.LOCATION) != 0
        val needsEnvironment = modes.audience(TelemetryCategory.ENVIRONMENT) == TelemetryAudience.CONTACTS &&
            (flags and TelemetryContactFlagBits.ENVIRONMENT) != 0
        return needsLocation || needsEnvironment
    }

    fun shareBase(flags: Int): Boolean = (flags and TelemetryContactFlagBits.BASE) != 0

    fun shareLocation(flags: Int): Boolean = (flags and TelemetryContactFlagBits.LOCATION) != 0

    fun shareEnvironment(flags: Int): Boolean = (flags and TelemetryContactFlagBits.ENVIRONMENT) != 0
}
