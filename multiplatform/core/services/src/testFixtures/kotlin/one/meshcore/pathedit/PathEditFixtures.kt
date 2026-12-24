package one.meshcore.pathedit

import one.meshcore.backup.ContactDto
import one.meshcore.map.LatLng
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.testing.testContactDto

object PathEditFixtures {
    const val PUBLIC_KEY_LENGTH = 32
    const val FLOOD_SENTINEL = 0xFF

    fun key(vararg prefix: Int): ByteArray =
        ByteArray(PUBLIC_KEY_LENGTH) { i -> if (i < prefix.size) prefix[i].toByte() else 0 }

    fun uuid(index: Int): Uuid = Uuid.normalized("A0000000-0000-0000-0000-${index.toString().padStart(12, '0')}")

    @Suppress("LongParameterList")
    fun contact(
        name: String = "Test Repeater",
        publicKey: ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xAA.toByte() },
        type: ContactType = ContactType.REPEATER,
        isFavorite: Boolean = false,
        radioID: Uuid = uuid(1),
        outPathLength: Int = FLOOD_SENTINEL,
        outPath: ByteArray = ByteArray(0),
        id: Uuid = uuid(2),
    ): ContactDto = testContactDto(
        id = id,
        radioID = radioID,
        publicKey = publicKey,
        name = name,
        typeRawValue = type.raw,
        outPathLength = outPathLength,
        outPath = outPath,
        isFavorite = isFavorite,
    )

    fun discovered(
        name: String = "Test Discovered",
        publicKey: ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xBB.toByte() },
        isRepeater: Boolean = true,
        id: Uuid = uuid(3),
        location: LatLng? = null,
    ): DiscoveredNode = DiscoveredNode(
        id = id,
        publicKey = publicKey,
        name = name,
        isRepeater = isRepeater,
        location = location,
    )
}
