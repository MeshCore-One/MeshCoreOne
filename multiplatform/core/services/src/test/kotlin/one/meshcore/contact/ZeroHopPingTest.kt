package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.toDomain
import one.meshcore.rust.stores.toFfi
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.trace.TraceHashWidth
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import uniffi.mc1_codecs.TraceHashWidth as RustTraceHashWidth

class ZeroHopPingTest {
    @Test
    fun successUsesMatchingTraceSnr() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val tag = 42L
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            traceHashWidth = TraceHashWidth.ONE_BYTE,
            events = events,
            sendTrace = { sentTag, _, _ ->
                events.tryEmit(
                    TraceObservation.Data(
                        TraceInfo(
                            tag = sentTag,
                            authCode = 0,
                            flags = 0,
                            pathLength = 2,
                            path = listOf(
                                TraceNode(hashBytes = byteArrayOf(0x01).toImmutableBytes(), snr = 5.5),
                                TraceNode(hashBytes = null, snr = 3.0),
                            ),
                        ),
                    ),
                )
                TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { tag }),
        )
        val success = assertIs<ContactPingResult.Success>(result)
        assertEquals(0, success.latencyMs)
        assertEquals(5.5, success.snrThere)
        assertEquals(3.0, success.snrBack)
    }

    @Test
    fun successInvokesOnHeard() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        var heard = 0
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            traceHashWidth = TraceHashWidth.ONE_BYTE,
            events = events,
            sendTrace = { sentTag, _, _ ->
                events.tryEmit(
                    TraceObservation.Data(
                        TraceInfo(
                            tag = sentTag,
                            authCode = 0,
                            flags = 0,
                            pathLength = 2,
                            path = listOf(
                                TraceNode(hashBytes = byteArrayOf(0x01).toImmutableBytes(), snr = 5.5),
                                TraceNode(hashBytes = null, snr = 3.0),
                            ),
                        ),
                    ),
                )
                TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { 42L }, onHeard = { heard += 1 }),
        )
        assertIs<ContactPingResult.Success>(result)
        assertEquals(1, heard)
    }

    @Test
    fun successUsesMatchingSnrObservation() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val tag = 0x01020304L
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xCD.toByte() },
            traceHashWidth = TraceHashWidth.ONE_BYTE,
            events = events,
            sendTrace = { _, _, _ ->
                events.tryEmit(TraceObservation.Snr(tag = tag, localSnr = 3.0, remoteSnr = 5.5))
                TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { tag }),
        )
        val success = assertIs<ContactPingResult.Success>(result)
        assertEquals(5.5, success.snrThere)
        assertEquals(3.0, success.snrBack)
    }

    @Test
    fun traceWidthAndFlagsFollowExplicitTraceHashWidth() = runTest {
        val key = ByteArray(32) { (it + 1).toByte() }
        val sent = mutableListOf<Pair<Int, ByteArray>>()
        for (width in TraceHashWidth.entries) {
            zeroHopPing(
                publicKey = key,
                traceHashWidth = width,
                events = MutableSharedFlow(),
                sendTrace = { _, flags, path ->
                    sent += flags to path
                    TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 1_000)
                },
                clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 7L }),
            )
            val (flags, path) = sent.last()
            assertEquals(width.wireFlags, flags, "flags must match $width")
            assertEquals(width.byteCount, path.size, "hop width for $width")
            assertContentEquals(key.copyOf(width.byteCount), path)
        }
        assertEquals(TraceHashWidth.EIGHT_BYTE, RustTraceHashWidth.EIGHT_BYTE.toDomain())
        assertEquals(RustTraceHashWidth.EIGHT_BYTE, TraceHashWidth.EIGHT_BYTE.toFfi())
    }

    @Test
    fun threeByteAndReservedRoutingModesComputeOneByteZeroHopTraceWidth() = runTest {
        val targetKey = ByteArray(32) { (0x40 + it).toByte() }
        for (rawPathHashMode in listOf(2, 3)) {
            val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            TestRustRuntime("mc1-active-trace-width-").use { runtime ->
                val connectedRadioId = runtime.connectLink(
                    TestMeshLink(
                        publicKey = ByteArray(32) { 0x21 },
                        pathHashMode = rawPathHashMode,
                    ),
                )
                val session = MutableActiveSessionProvider()
                session.mutableConnectionState.value = RadioConnectionState.Ready("AA:BB:CC:DD:EE:01")
                session.mutableActiveRadioId.value = connectedRadioId
                val activeSettings = ActiveDeviceSettings(
                    scope = settingsScope,
                    deviceStore = runtime.deviceStore,
                    activeSession = session,
                    preferences = InMemoryPreferencesStore(),
                )
                try {
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) {
                            activeSettings.state.first { it.otherParams?.pathHashMode == rawPathHashMode }
                        }
                    }
                    val width = activeSettings.traceHashWidth()
                    assertEquals(TraceHashWidth.ONE_BYTE, width)

                    var capturedFlags: Int? = null
                    var capturedPath: ByteArray? = null
                    zeroHopPing(
                        publicKey = targetKey,
                        traceHashWidth = width,
                        events = MutableSharedFlow(),
                        sendTrace = { _, flags, path ->
                            capturedFlags = flags
                            capturedPath = path
                            TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 1_000)
                        },
                        clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 17L }),
                    )
                    assertEquals(0, capturedFlags)
                    assertContentEquals(targetKey.copyOf(1), capturedPath)
                } finally {
                    settingsScope.cancel()
                }
            }
        }
    }

    @Test
    fun snrObservationRejectsWrongTagAndHandlesNullRemote() {
        assertEquals(SnrPair(0.0, 2.0), snrObservation(TraceObservation.Snr(0x01020304L, 2.0, null), 0x01020304L))
        assertNull(snrObservation(TraceObservation.Snr(0x01020304L, 2.0, 4.0), 99L))
    }

    @Test
    fun aTimeoutIsNoResponseNotEnglish() = runTest {
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xEE.toByte() },
            traceHashWidth = TraceHashWidth.ONE_BYTE,
            events = MutableSharedFlow(),
            sendTrace = { _, _, _ ->
                TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 1_000)
            },
            clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 1L }),
        )
        assertIs<ContactPingResult.NoResponse>(result)
    }

    @Test
    fun aSendFailureIsDistinctFromNoResponse() = runTest {
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xEE.toByte() },
            traceHashWidth = TraceHashWidth.ONE_BYTE,
            events = MutableSharedFlow(),
            sendTrace = { _, _, _ -> error("radio down") },
            clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 1L }),
        )
        assertIs<ContactPingResult.SendFailed>(result)
    }

    @Test
    fun zeroLatencyTraceReplyInsideSendTraceIsNeverMissedWithoutExtraBuffer() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 0)
        val tag = 99L
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            traceHashWidth = TraceHashWidth.ONE_BYTE,
            events = events,
            sendTrace = { sentTag, _, _ ->
                assertEquals(1, events.subscriptionCount.value)
                events.emit(
                    TraceObservation.Data(
                        TraceInfo(
                            tag = sentTag,
                            authCode = 0,
                            flags = 0,
                            pathLength = 2,
                            path = listOf(
                                TraceNode(hashBytes = byteArrayOf(0x01).toImmutableBytes(), snr = 6.5),
                                TraceNode(hashBytes = null, snr = 4.0),
                            ),
                        ),
                    ),
                )
                TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 2_000L }, randomTag = { tag }),
        )
        val success = assertIs<ContactPingResult.Success>(result)
        assertEquals(6.5, success.snrThere)
        assertEquals(4.0, success.snrBack)
    }

    @Test
    fun sanitizedTimeoutScalesTheHintThenClamps() {
        assertEquals(5_000L, sanitizedZeroHopTimeoutMs(0))
        assertEquals(1_000L, sanitizedZeroHopTimeoutMs(500))
        assertEquals(1_200L, sanitizedZeroHopTimeoutMs(1_000))
        assertEquals(12_000L, sanitizedZeroHopTimeoutMs(10_000))
        assertEquals(28_800L, sanitizedZeroHopTimeoutMs(24_000))
        assertEquals(30_000L, sanitizedZeroHopTimeoutMs(60_000))
    }

    @Test
    fun aCancelledSendPropagates() = runTest {
        val cancelled = assertFailsWith<CancellationException> {
            zeroHopPing(
                publicKey = ByteArray(32) { 0xEE.toByte() },
                traceHashWidth = TraceHashWidth.ONE_BYTE,
                events = MutableSharedFlow(),
                sendTrace = { _, _, _ -> throw CancellationException("superseded") },
                clock = ZeroHopPingClock(nowMs = { 0L }, randomTag = { 1L }),
            )
        }
        assertEquals("superseded", cancelled.message)
    }

    @Test
    fun aHeardStampExceptionStillSucceeds() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val result = zeroHopPing(
            publicKey = ByteArray(32) { 0xAB.toByte() },
            traceHashWidth = TraceHashWidth.ONE_BYTE,
            events = events,
            sendTrace = { sentTag, _, _ ->
                events.tryEmit(oneHopTraceReply(sentTag))
                TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 5_000)
            },
            clock = ZeroHopPingClock(nowMs = { 1_000L }, randomTag = { 42L }, onHeard = { error("stamp failed") }),
        )
        assertIs<ContactPingResult.Success>(result)
    }

    @Test
    fun aCancelledHeardStampPropagates() = runTest {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        val cancelled = assertFailsWith<CancellationException> {
            zeroHopPing(
                publicKey = ByteArray(32) { 0xAB.toByte() },
                traceHashWidth = TraceHashWidth.ONE_BYTE,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(oneHopTraceReply(sentTag))
                    TraceSentInfo(expectedAck = ByteArray(4).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                clock = ZeroHopPingClock(
                    nowMs = { 1_000L },
                    randomTag = { 42L },
                    onHeard = { throw CancellationException("superseded") },
                ),
            )
        }
        assertEquals("superseded", cancelled.message)
    }

    private fun oneHopTraceReply(tag: Long): TraceObservation = TraceObservation.Data(
        TraceInfo(
            tag = tag,
            authCode = 0,
            flags = 0,
            pathLength = 1,
            path = listOf(TraceNode(hashBytes = byteArrayOf(0x01).toImmutableBytes(), snr = 1.0)),
        ),
    )
}
