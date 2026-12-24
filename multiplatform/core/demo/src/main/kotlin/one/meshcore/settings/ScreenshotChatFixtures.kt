package one.meshcore.settings

import one.meshcore.model.Uuid

object ScreenshotChatFixtures {
    val RADIO_ID: Uuid = Uuid.normalized("D0000000-0000-0000-0000-0000000000DE")
    val CHANNEL_ID: Uuid = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
    val ALICE_A_ID: Uuid = Uuid.normalized("A0000000-0000-0000-0000-0000000000A1")
    val ALICE_B_ID: Uuid = Uuid.normalized("A0000000-0000-0000-0000-0000000000A2")
    val BOB_ID: Uuid = Uuid.normalized("B0000000-0000-0000-0000-0000000000B1")
    val ROOM_CONTACT_ID: Uuid = Uuid.normalized("R0000000-0000-0000-0000-0000000000C1")
    val ROOM_SESSION_ID: Uuid = Uuid.normalized("R0000000-0000-0000-0000-0000000000S1")
    val REPEATER_CONTACT_ID: Uuid = Uuid.normalized("E0000000-0000-0000-0000-0000000000E1")
    val CHANNEL_MSG_ID: Uuid = Uuid.normalized("M0000000-0000-0000-0000-0000000000C1")
    val CHANNEL_MENTION_MSG_ID: Uuid = Uuid.normalized("M0000000-0000-0000-0000-0000000000C2")
    val CHANNEL_MAP_MSG_ID: Uuid = Uuid.normalized("M0000000-0000-0000-0000-0000000000C3")
    val DM_MSG_ID: Uuid = Uuid.normalized("M0000000-0000-0000-0000-0000000000D1")
    val ROOM_MSG_ID: Uuid = Uuid.normalized("M0000000-0000-0000-0000-0000000000R1")

    const val CHANNEL_INDEX: Int = 0
    const val CHANNEL_NAME: String = "Public"
    const val NODE_NAME: String = "Demo Node"
    const val ALICE_NAME: String = "Alice"
    const val BOB_NAME: String = "Bob"
    const val ROOM_NAME: String = "Ops Room"
    const val REPEATER_NAME: String = "Hilltop Rpt"

    const val BASE_EPOCH: Double = 1_720_000_000.0

    private const val PUBLIC_KEY_LENGTH: Int = 32

    const val MAP_PREVIEW_MESSAGE_TEXT: String = "RV at 37.7749, -122.4194"

    fun alicePublicKeyA(): ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xA1.toByte() }
    fun alicePublicKeyB(): ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xA2.toByte() }
    fun bobPublicKey(): ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xB1.toByte() }
    fun roomPublicKey(): ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xC1.toByte() }
    fun repeaterPublicKey(): ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xE1.toByte() }
    fun selfPublicKey(): ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { 0xD0.toByte() }
}
