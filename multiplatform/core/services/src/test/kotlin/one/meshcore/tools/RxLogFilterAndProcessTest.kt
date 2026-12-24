package one.meshcore.tools

import one.meshcore.model.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals

class RxLogFilterAndProcessTest {
    private val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000001")

    @Test
    fun filterRouteAndDecrypt() {
        val floodOk = entry(route = 1, decrypt = DecryptStatus.SUCCESS)
        val floodFail = entry(route = 0, decrypt = DecryptStatus.NO_MATCHING_KEY)
        val directOk = entry(route = 2, decrypt = DecryptStatus.SUCCESS)
        val directDm = entry(route = 2, decrypt = DecryptStatus.DM_NO_MATCHING_KEY)
        val all = listOf(floodOk, floodFail, directOk, directDm)

        fun count(route: RxLogRouteFilter, decrypt: RxLogDecryptFilter) =
            all.count { RxLogFilter(route = route, decrypt = decrypt).matches(it) }
        assertEquals(2, count(RxLogRouteFilter.FLOOD_ONLY, RxLogDecryptFilter.ALL))
        assertEquals(2, count(RxLogRouteFilter.DIRECT_ONLY, RxLogDecryptFilter.ALL))
        assertEquals(2, count(RxLogRouteFilter.ALL, RxLogDecryptFilter.DECRYPTED))
        assertEquals(2, count(RxLogRouteFilter.ALL, RxLogDecryptFilter.FAILED))
        assertEquals(1, count(RxLogRouteFilter.FLOOD_ONLY, RxLogDecryptFilter.FAILED))
    }

    private fun entry(route: Int, decrypt: DecryptStatus): RxLogEntry = RxLogEntry(
        id = newRxLogEntryId(),
        radioID = radio,
        receivedAtEpochMs = 0L,
        snr = null,
        rssi = null,
        routeType = route,
        payloadType = 0,
        pathLength = 0,
        packetHash = "H",
        packetPayloadSize = 0,
        decryptStatus = decrypt,
    )
}
