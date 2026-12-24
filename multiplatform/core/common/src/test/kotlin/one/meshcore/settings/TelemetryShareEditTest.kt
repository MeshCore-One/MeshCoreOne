package one.meshcore.settings

import one.meshcore.navigation.SettingsDestination
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TelemetryShareEditTest {
    private val preservedMask = 0x01 or 0x10

    @Test
    fun flagsApplyingUpdatesOnlyExpectedTelemetryBits() {
        data class Case(
            val category: TelemetryCategory,
            val granted: Boolean,
            val baseMode: Int,
            val startFlags: Int,
            val expectedFlags: Int,
        )

        val cases = listOf(
            Case(TelemetryCategory.BASE, true, 1, 0x11 or 0x04, 0x11 or 0x06),
            Case(TelemetryCategory.BASE, false, 1, 0x11 or 0x0E, 0x11),
            Case(TelemetryCategory.LOCATION, true, 1, 0x11 or 0x08, 0x11 or 0x0E),
            Case(TelemetryCategory.LOCATION, false, 1, 0x11 or 0x0E, 0x11 or 0x0A),
            Case(TelemetryCategory.ENVIRONMENT, true, 1, 0x11 or 0x04, 0x11 or 0x0E),
            Case(TelemetryCategory.ENVIRONMENT, false, 1, 0x11 or 0x0E, 0x11 or 0x06),
            Case(TelemetryCategory.BASE, true, 0, 0x11 or 0x04, 0x11 or 0x06),
            Case(TelemetryCategory.BASE, false, 0, 0x11 or 0x0E, 0x11 or 0x0C),
            Case(TelemetryCategory.LOCATION, true, 0, 0x11 or 0x08, 0x11 or 0x0C),
            Case(TelemetryCategory.LOCATION, false, 0, 0x11 or 0x0E, 0x11 or 0x0A),
            Case(TelemetryCategory.ENVIRONMENT, true, 0, 0x11 or 0x04, 0x11 or 0x0C),
            Case(TelemetryCategory.ENVIRONMENT, false, 0, 0x11 or 0x0E, 0x11 or 0x06),
            Case(TelemetryCategory.BASE, true, 2, 0x11 or 0x04, 0x11 or 0x06),
            Case(TelemetryCategory.BASE, false, 2, 0x11 or 0x0E, 0x11 or 0x0C),
            Case(TelemetryCategory.LOCATION, true, 2, 0x11 or 0x08, 0x11 or 0x0C),
            Case(TelemetryCategory.LOCATION, false, 2, 0x11 or 0x0E, 0x11 or 0x0A),
            Case(TelemetryCategory.ENVIRONMENT, true, 2, 0x11 or 0x04, 0x11 or 0x0C),
            Case(TelemetryCategory.ENVIRONMENT, false, 2, 0x11 or 0x0E, 0x11 or 0x06),
        )

        for (case in cases) {
            val modes = TelemetryModes(base = case.baseMode, location = 1, environment = 1)
            val result = TelemetryShareEdit.flags(
                applying = case.category,
                granted = case.granted,
                modes = modes,
                to = case.startFlags,
            )
            assertEquals(case.expectedFlags, result, "Case $case failed")
            assertEquals(case.startFlags and preservedMask, result and preservedMask)
        }
    }

    @Test
    fun needsBaseGrantMatchesBaseContactsAndOrphanContactBits() {
        data class Case(val flags: Int, val modes: TelemetryModes, val expected: Boolean)

        val cases = listOf(
            Case(0x00, TelemetryModes(1, 1, 1), false),
            Case(0x02, TelemetryModes(1, 1, 1), false),
            Case(0x06, TelemetryModes(1, 1, 1), false),
            Case(0x04, TelemetryModes(1, 0, 0), false),
            Case(0x04, TelemetryModes(1, 2, 0), false),
            Case(0x04, TelemetryModes(1, 1, 0), true),
            Case(0x08, TelemetryModes(1, 0, 0), false),
            Case(0x08, TelemetryModes(1, 0, 2), false),
            Case(0x08, TelemetryModes(1, 0, 1), true),
            Case(0x04, TelemetryModes(0, 1, 1), false),
            Case(0x04, TelemetryModes(2, 1, 1), false),
        )

        for (case in cases) {
            assertEquals(case.expected, TelemetryShareEdit.needsBaseGrant(case.flags, case.modes))
        }
    }

    @Test
    fun summariesAndFooterFollowFirmwareAudienceRules() {
        data class Case(
            val flags: Int,
            val modes: TelemetryModes?,
            val sharing: TelemetrySharingSummary,
            val settings: TelemetrySettingsSummary,
            val footer: List<TelemetrySharingFooter>,
        )

        val cases = listOf(
            Case(
                flags = 0x0E,
                modes = null,
                sharing = TelemetrySharingSummary.Unavailable,
                settings = TelemetrySettingsSummary.Unavailable,
                footer = listOf(TelemetrySharingFooter.Unavailable),
            ),
            Case(
                flags = 0x0E,
                modes = TelemetryModes(3, 2, 2),
                sharing = TelemetrySharingSummary.RepliesOff,
                settings = TelemetrySettingsSummary.Off,
                footer = listOf(TelemetrySharingFooter.RepliesOff),
            ),
            Case(
                flags = 0x0E,
                modes = TelemetryModes(0, 1, 2),
                sharing = TelemetrySharingSummary.RepliesOff,
                settings = TelemetrySettingsSummary.Off,
                footer = listOf(TelemetrySharingFooter.RepliesOff),
            ),
            Case(
                flags = 0x00,
                modes = TelemetryModes(2, 0, 0),
                sharing = TelemetrySharingSummary.Allowed(listOf(TelemetryCategory.BASE)),
                settings = TelemetrySettingsSummary.Audiences(
                    everyone = listOf(TelemetryCategory.BASE),
                    contacts = emptyList(),
                ),
                footer = listOf(TelemetrySharingFooter.ManagedInTelemetrySettings),
            ),
            Case(
                flags = 0x04,
                modes = TelemetryModes(2, 1, 0),
                sharing = TelemetrySharingSummary.Allowed(
                    listOf(TelemetryCategory.BASE, TelemetryCategory.LOCATION),
                ),
                settings = TelemetrySettingsSummary.Audiences(
                    everyone = listOf(TelemetryCategory.BASE),
                    contacts = listOf(TelemetryCategory.LOCATION),
                ),
                footer = listOf(TelemetrySharingFooter.ManagedInTelemetrySettings),
            ),
            Case(
                flags = 0x04,
                modes = TelemetryModes(1, 1, 0),
                sharing = TelemetrySharingSummary.NoAccess,
                settings = TelemetrySettingsSummary.Audiences(
                    everyone = emptyList(),
                    contacts = listOf(TelemetryCategory.BASE, TelemetryCategory.LOCATION),
                ),
                footer = listOf(
                    TelemetrySharingFooter.NeedsRequests(listOf(TelemetryCategory.LOCATION)),
                    TelemetrySharingFooter.ManagedInTelemetrySettings,
                ),
            ),
            Case(
                flags = 0x02,
                modes = TelemetryModes(1, 1, 1),
                sharing = TelemetrySharingSummary.Allowed(listOf(TelemetryCategory.BASE)),
                settings = TelemetrySettingsSummary.Audiences(
                    everyone = emptyList(),
                    contacts = listOf(
                        TelemetryCategory.BASE,
                        TelemetryCategory.LOCATION,
                        TelemetryCategory.ENVIRONMENT,
                    ),
                ),
                footer = emptyList(),
            ),
            Case(
                flags = 0x0E,
                modes = TelemetryModes(1, 1, 2),
                sharing = TelemetrySharingSummary.Allowed(
                    listOf(TelemetryCategory.BASE, TelemetryCategory.LOCATION, TelemetryCategory.ENVIRONMENT),
                ),
                settings = TelemetrySettingsSummary.Audiences(
                    everyone = emptyList(),
                    contacts = listOf(
                        TelemetryCategory.BASE,
                        TelemetryCategory.LOCATION,
                        TelemetryCategory.ENVIRONMENT,
                    ),
                ),
                footer = listOf(
                    TelemetrySharingFooter.RequestsStopsSharing(
                        listOf(TelemetryCategory.LOCATION, TelemetryCategory.ENVIRONMENT),
                    ),
                    TelemetrySharingFooter.ManagedInTelemetrySettings,
                ),
            ),
            Case(
                flags = 0x0A,
                modes = TelemetryModes(2, 2, 1),
                sharing = TelemetrySharingSummary.Allowed(
                    listOf(TelemetryCategory.BASE, TelemetryCategory.LOCATION, TelemetryCategory.ENVIRONMENT),
                ),
                settings = TelemetrySettingsSummary.Audiences(
                    everyone = listOf(TelemetryCategory.BASE, TelemetryCategory.LOCATION),
                    contacts = listOf(TelemetryCategory.ENVIRONMENT),
                ),
                footer = listOf(TelemetrySharingFooter.ManagedInTelemetrySettings),
            ),
        )

        for (case in cases) {
            assertEquals(case.sharing, TelemetrySharingSummary.summarize(case.flags, case.modes))
            assertEquals(case.settings, TelemetrySettingsSummary.from(case.modes))
            assertEquals(case.footer, TelemetrySharingFooter.notes(case.flags, case.modes))
        }
    }

    @Test
    fun telemetryDestinationStorageKeysRoundTrip() {
        val contactId = "12345678-1234-4234-8234-1234567890AB"
        assertEquals(
            SettingsDestination.Device.Telemetry,
            SettingsDestination.fromStorageKey(SettingsDestination.Device.Telemetry.storageKey),
        )
        val sharing = SettingsDestination.Device.TelemetrySharing(contactId)
        assertEquals(sharing, SettingsDestination.fromStorageKey(sharing.storageKey))
        assertEquals(SettingsDestination.Device.Telemetry, sharing.backParent)
        assertEquals(SettingsDestination.Device.Advanced, SettingsDestination.Device.Telemetry.backParent)
        assertNull(SettingsDestination.fromStorageKey("TELEMETRY_SHARING:"))
    }
}
