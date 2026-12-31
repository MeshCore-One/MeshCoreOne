package one.meshcore.settings

import one.meshcore.meshcore.SelfInfo
import one.meshcore.meshcore.toImmutableBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeConfigTest {
    @Test
    fun fullConfigPreviewExtractsAllSectionsWithoutMutatingRawJson() {
        val json = """
            {
              "name": "MyNode",
              "public_key": "aa",
              "radio_settings": {"frequency": 910525, "bandwidth": 62500, "spreading_factor": 7,
                "coding_rate": 5, "tx_power": -9},
              "position_settings": {"latitude": "12.0", "longitude": "-3.0"},
              "other_settings": {"manual_add_contacts": 1, "advert_location_policy": 2},
              "channels": [{"name": "Public", "secret": "cd"}],
              "contacts": [{"type": 2, "name": "R", "custom_name": null, "public_key": "ff",
                "flags": 0, "latitude": "0", "longitude": "0", "last_advert": 5, "last_modified": 6,
                "out_path": null}]
            }
        """.trimIndent()
        val preview = parseNodeConfigPreview(json)

        assertEquals(json, preview.rawJson)
        assertEquals("MyNode", preview.name)
        assertTrue(preview.hasIdentity)
        assertFalse(preview.hasPrivateKey)
        assertEquals(910525u, preview.radioSettings?.frequency)
        assertEquals((-9).toByte(), preview.radioSettings?.txPower)
        assertEquals(false, preview.positionSettings?.isZero)
        assertTrue(preview.hasOtherSettings)
        assertEquals(1, preview.channelCount)
        assertEquals(1, preview.contactCount)
    }

    @Test
    fun channelsOnlyConfigHasNullForAbsentSections() {
        val preview = parseNodeConfigPreview("""{"channels": [{"name": "P", "secret": "cd"}]}""")
        assertNull(preview.name)
        assertFalse(preview.hasIdentity)
        assertNull(preview.radioSettings)
        assertNull(preview.contactCount)
        assertEquals(1, preview.channelCount)
    }

    @Test
    fun emptyObjectDecodesAllAbsent() {
        val preview = parseNodeConfigPreview("{}")
        assertNull(preview.name)
        assertFalse(preview.hasIdentity)
        assertNull(preview.radioSettings)
        assertNull(preview.channelCount)
        assertNull(preview.contactCount)
    }

    @Test
    fun positionIsZero() {
        assertTrue(NodePositionSettings("0", "0").isZero)
        assertTrue(NodePositionSettings("0.0", "0.0").isZero)
        assertFalse(NodePositionSettings("1.5", "0").isZero)
    }

    @Test
    fun configSectionsSelection() {
        assertFalse(ConfigSections().anySectionSelected)
        assertFalse(ConfigSections().allSelected)
        assertTrue(ConfigSections().selectAll().allSelected)
        assertFalse(ConfigSections(nodeIdentity = true).allSelected)
        assertTrue(ConfigSections(nodeIdentity = true).anySectionSelected)
        assertFalse(ConfigSections().selectAll().deselectAll().anySectionSelected)
    }

    @Test
    fun buildRadioSettingsConvertsUnitsAndRoundsNearestKhz() {
        val info = SelfInfo(
            advertisementType = 1,
            txPower = 22,
            maxTxPower = 30,
            publicKey = ByteArray(32) { 0xAB.toByte() }.toImmutableBytes(),
            latitude = 47.6062,
            longitude = -122.3321,
            multiAcks = 2,
            advertisementLocationPolicy = 1,
            telemetryModeEnvironment = 3,
            telemetryModeLocation = 2,
            telemetryModeBase = 1,
            manualAddContacts = false,
            radioFrequency = 910.525,
            radioBandwidth = 62.5,
            radioSpreadingFactor = 7,
            radioCodingRate = 5,
            name = "TestNode",
        )
        val radio = buildRadioSettings(info)
        assertEquals(910_525u, radio.frequency)
        assertEquals(62_500u, radio.bandwidth)
        assertEquals(7u.toUByte(), radio.spreadingFactor)
        assertEquals(5u.toUByte(), radio.codingRate)
        assertEquals(22.toByte(), radio.txPower)

        val rounded = buildRadioSettings(info.copy(radioFrequency = 512.002))
        assertEquals(512_002u, rounded.frequency)
    }
}
