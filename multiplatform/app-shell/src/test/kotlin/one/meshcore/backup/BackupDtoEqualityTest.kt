package one.meshcore.backup

import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.contact.ContactListState
import one.meshcore.contact.ui.ContactListBodyState
import one.meshcore.meshcore.DeviceCapabilities
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testDiscoveredNodeDto
import one.meshcore.testing.testMessageDto
import one.meshcore.testing.testRoomMessageDto
import one.meshcore.testing.testRoomSessionDto
import one.meshcore.testing.testSavedTracePathDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class BackupDtoEqualityTest {
    private val idA = Uuid.normalized("C1000000-0000-0000-0000-000000000001")
    private val idB = Uuid.normalized("C1000000-0000-0000-0000-000000000002")

    @Test
    fun allByteArrayDtosCompareByContent() {
        assertContentEqualPair(device(byteArrayOf(1, 2)), device(byteArrayOf(1, 2)))
        assertContentEqualPair(contact(byteArrayOf(3, 4)), contact(byteArrayOf(3, 4)))
        assertContentEqualPair(channel(byteArrayOf(5, 6)), channel(byteArrayOf(5, 6)))
        assertContentEqualPair(message(byteArrayOf(7, 8)), message(byteArrayOf(7, 8)))
        assertContentEqualPair(repeat(byteArrayOf(9, 10)), repeat(byteArrayOf(9, 10)))
        assertContentEqualPair(roomMessage(byteArrayOf(11, 12)), roomMessage(byteArrayOf(11, 12)))
        assertContentEqualPair(session(byteArrayOf(13, 14)), session(byteArrayOf(13, 14)))
        assertContentEqualPair(tracePath(byteArrayOf(15, 16)), tracePath(byteArrayOf(15, 16)))
        assertContentEqualPair(snapshot(byteArrayOf(17, 18)), snapshot(byteArrayOf(17, 18)))
        assertContentEqualPair(neighbor(byteArrayOf(19, 20)), neighbor(byteArrayOf(19, 20)))
        assertContentEqualPair(discovered(byteArrayOf(21, 22)), discovered(byteArrayOf(21, 22)))
        assertContentEqualPair(bodyState(byteArrayOf(23, 24)), bodyState(byteArrayOf(23, 24)))
    }

    @Test
    fun contactDtoEqualityIncludesAvatarCacheKey() {
        val base = contact(byteArrayOf(3, 4)).copy(avatarImageData = null, avatarCacheKey = "k1")
        assertNotEquals(base, base.copy(avatarCacheKey = "k2"))
    }

    @Test
    fun blePinBearingModelsRedactPinInToString() {
        val secretPin = 654_321L
        val dto = device(byteArrayOf(1, 2)).copy(blePin = secretPin)
        val snapshot = ConnectionSettingsSnapshot(
            transportType = null,
            blePin = secretPin,
            wifiHost = null,
            wifiPort = null,
            hasBluetoothMethod = true,
            hasWifiMethod = false,
        )
        val capabilities = DeviceCapabilities(
            firmwareVersion = 9,
            maxContacts = 100,
            maxChannels = 8,
            blePin = secretPin,
            firmwareBuild = "1.9",
            model = "T1000-E",
            version = "1.9.0",
            clientRepeat = false,
            pathHashMode = 0,
        )

        listOf(dto.toString(), snapshot.toString(), capabilities.toString()).forEach { rendered ->
            assertTrue(rendered.contains("blePin=[REDACTED]"))
            assertFalse(rendered.contains(secretPin.toString()))
        }
    }

    private fun <T> assertContentEqualPair(first: T, second: T) {
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }

    private fun device(bytes: ByteArray) = testDeviceDto(
        id = idA,
        radioID = idB,
        publicKey = bytes.copyOf(),
        nodeName = "Node",
        firmwareVersion = 1,
        manufacturerName = "M",
    )

    private fun contact(bytes: ByteArray) = testContactDto(
        id = idA,
        radioID = idB,
        publicKey = bytes.copyOf(),
        typeRawValue = 1,
        outPathLength = 1,
        outPath = bytes.copyOf(),
    ).copy(avatarImageData = bytes.copyOf())

    private fun channel(bytes: ByteArray) = testChannelDto(
        id = idA,
        radioID = idB,
        secret = bytes.copyOf(),
    )

    private fun message(bytes: ByteArray) = testMessageDto(
        id = idA,
        radioID = idB,
        text = "hi",
        timestamp = 1L,
        createdAt = 1.0,
        direction = MessageDirection.INCOMING,
        status = MessageStatus.DELIVERED,
        pathLength = 1,
        sendCount = 0,
    ).copy(
        pathNodes = bytes.copyOf(),
        senderKeyPrefix = bytes.copyOf(),
        linkPreviewImageData = bytes.copyOf(),
        linkPreviewIconData = bytes.copyOf(),
    )

    private fun repeat(bytes: ByteArray) = MessageRepeatDto(
        id = idA,
        messageID = idB,
        receivedAt = 1.0,
        pathNodes = bytes.copyOf(),
    )

    private fun roomMessage(bytes: ByteArray) = testRoomMessageDto(
        id = idA,
        sessionID = idB,
        authorKeyPrefix = bytes.copyOf(),
        text = "room",
        timestamp = 1L,
        createdAt = 1.0,
        deduplicationKey = "k",
        statusRawValue = 0,
        maxRetryAttempts = 3,
    )

    private fun session(bytes: ByteArray) = testRoomSessionDto(
        id = idA,
        radioID = idB,
        publicKey = bytes.copyOf(),
    )

    private fun tracePath(bytes: ByteArray) = testSavedTracePathDto(
        id = idA,
        radioID = idB,
        name = "Trace",
        pathBytes = bytes.copyOf(),
        createdDate = 1.0,
    )

    private fun snapshot(bytes: ByteArray) = NodeStatusSnapshotDto(
        id = idA,
        timestamp = 1.0,
        nodePublicKey = bytes.copyOf(),
    )

    private fun neighbor(bytes: ByteArray) = NeighborSnapshotEntry(
        publicKeyPrefix = bytes.copyOf(),
        snr = 5.0,
        secondsAgo = 10,
    )

    private fun discovered(bytes: ByteArray) = testDiscoveredNodeDto(
        id = idA,
        radioID = idB,
        publicKey = bytes.copyOf(),
        name = "Disc",
        typeRawValue = 1,
        lastHeard = 1.0,
        lastAdvertTimestamp = 0L,
        outPathLength = 1,
        outPath = bytes.copyOf(),
    )

    private fun bodyState(bytes: ByteArray) = ContactListBodyState(
        list = ContactListState(),
        filtered = emptyList(),
        searchPlaceholder = "Search",
        isReady = true,
        nowSeconds = 0L,
        hashSize = 1,
        userLocation = null,
        vContactKey = bytes.copyOf(),
        selectedContactId = null,
    )
}
