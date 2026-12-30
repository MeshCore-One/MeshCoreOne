package one.meshcore.trace

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.UserLocation
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.PathEditFixtures
import one.meshcore.pathedit.PickerNode
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TracePathBuilderTest {
    private val radio = PathEditFixtures.uuid(100)
    private val repeaterA = PathEditFixtures.contact(
        name = "Alpha",
        publicKey = PathEditFixtures.key(0x11, 0x22, 0x33, 0x44, 0x55),
        radioID = radio,
        id = PathEditFixtures.uuid(201),
    )
    private val repeaterB = PathEditFixtures.contact(
        name = "Bravo",
        publicKey = PathEditFixtures.key(0x66, 0x77, 0x88, 0x99, 0xAA),
        radioID = radio,
        id = PathEditFixtures.uuid(202),
    )

    private suspend inline fun TestScope.withContactService(
        contacts: List<ContactDto> = listOf(repeaterA, repeaterB),
        block: suspend (ContactService) -> Unit,
    ) {
        TestRustRuntime("mc1-trace-bldr-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radio, publicKey = ByteArray(32) { 0x01 })),
                contacts = contacts,
            )
            block(ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host))
        }
    }

    private data class BuilderOptions(
        val supportsOverride: Boolean = true,
        val discovered: List<DiscoveredNode> = emptyList(),
        val recents: RecentHopsStore? = null,
        val userLocation: UserLocation? = null,
    )

    private fun TestScope.builder(
        service: ContactService?,
        devicePathHashMode: Int? = null,
        options: BuilderOptions = BuilderOptions(),
    ) = TracePathBuilder(
        scope = backgroundScope,
        dependencies = TracePathBuilder.Dependencies(
            contactService = { service },
            radioId = { radio },
            devicePathHashMode = { devicePathHashMode },
            supportsHashSizeOverride = { options.supportsOverride },
            discoveredNodes = { options.discovered },
            userLocation = { options.userLocation },
        ),
        recents = options.recents,
    )

    private fun TestScope.quietTrace(supportsOverride: Boolean = false): QuietTrace {
        val reads = QuietTraceReads()
        val builder = TracePathBuilder(
            scope = backgroundScope,
            dependencies = TracePathBuilder.Dependencies(
                contactService = {
                    reads.serviceReads += 1
                    null
                },
                radioId = {
                    reads.radioReads += 1
                    null
                },
                devicePathHashMode = {
                    reads.modeReads += 1
                    null
                },
                supportsHashSizeOverride = {
                    reads.overrideReads += 1
                    supportsOverride
                },
                discoveredNodes = {
                    reads.discoveredReads += 1
                    emptyList()
                },
                userLocation = {
                    reads.locationReads += 1
                    null
                },
            ),
        )
        return QuietTrace(builder, reads)
    }

    @Test
    fun emptyPathDraftAndOverrideChangesDoNotReadRadioOrDiscovery() = runTest {
        val quiet = quietTrace()
        val builder = quiet.builder

        builder.setTraceHashMode(0)
        assertEquals(0, builder.traceHashMode.value)
        builder.adoptHashSize("1122,6677")
        runCurrent()
        assertEquals(0, builder.traceHashMode.value)
        builder.clearPath()
        assertNull(builder.traceHashMode.value)
        builder.removeHop(0)
        assertTrue(builder.outboundPath.isEmpty())
        assertEquals(listOf(0, 0, 0, 1, 0, 0), quiet.reads.snapshot())

        val quietWithOverride = quietTrace(supportsOverride = true)
        quietWithOverride.builder.adoptHashSize("")
        runCurrent()
        assertNull(quietWithOverride.builder.traceHashMode.value)
        assertEquals(listOf(0, 0, 0, 1, 0, 0), quietWithOverride.reads.snapshot())
    }

    @Test
    fun hopWidthFollowsRadioModeOverrideAndFallback() = runTest {
        withContactService { service ->
            val mode1 = builder(service, devicePathHashMode = 1)
            mode1.load()
            mode1.appendHop(PickerNode.Contact(repeaterA))
            assertEquals(2, mode1.hashSize, "a mode-1 radio traces with 2-byte hop hashes")
            assertEquals(1, mode1.effectiveTraceMode)
            assertContentEquals(byteArrayOf(0x11, 0x22), mode1.outboundPath.single().hashBytes)

            val mode2 = builder(service, devicePathHashMode = 2)
            mode2.load()
            mode2.appendHop(PickerNode.Contact(repeaterA))
            assertEquals(1, mode2.hashSize, "3-byte routing mode 2 falls back to 1-byte trace, not 4-byte")
            assertEquals(0, mode2.effectiveTraceMode)
            assertEquals(TraceHashWidth.ONE_BYTE, mode2.effectiveTraceHashWidth)
            assertContentEquals(byteArrayOf(0x11), mode2.outboundPath.single().hashBytes)
            assertContentEquals(byteArrayOf(0x11), mode2.fullPathBytes(autoReturnPath = false))

            mode2.setTraceHashMode(2)
            assertEquals(4, mode2.hashSize)
            assertEquals(TraceHashWidth.FOUR_BYTE, mode2.effectiveTraceHashWidth)
            assertContentEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), mode2.outboundPath.single().hashBytes)
            mode2.clearPath()
            assertTrue(mode2.outboundPath.isEmpty())
            assertNull(mode2.traceHashMode.value)
            assertEquals(0, mode2.effectiveTraceMode)

            val unknown = builder(service, devicePathHashMode = null)
            unknown.load()
            unknown.appendHop(PickerNode.Contact(repeaterA))
            assertEquals(1, unknown.hashSize)
            assertNull(unknown.traceHashMode.value)
        }
    }

    @Test
    fun autoReturnReorderRemoveAndRecentsWork() = runTest {
        withContactService { service ->
            val recents = RecentHopsStore(InMemoryPreferencesStore())
            val discovered = PathEditFixtures.discovered()
            val builder = builder(
                service,
                devicePathHashMode = 0,
                options = BuilderOptions(discovered = listOf(discovered), recents = recents),
            )
            builder.load()
            assertEquals(2, builder.state.value.availableRepeaters.size)
            assertEquals(listOf(discovered), builder.state.value.discoveredNodes)
            assertNull(builder.hopLimit, "trace paths are uncapped")

            builder.appendHop(PickerNode.Contact(repeaterA))
            builder.appendHop(PickerNode.Contact(repeaterB))
            runCurrent()
            assertTrue(builder.state.value.recentPublicKeys.any { it.contentEquals(repeaterA.publicKey) })
            assertContentEquals(byteArrayOf(0x11, 0x66, 0x11), builder.fullPathBytes(autoReturnPath = true))
            assertEquals("11,66", builder.fullPathString(autoReturnPath = false))
            assertEquals("11,66,11", builder.fullPathString(autoReturnPath = true))

            builder.moveHop(0, 2)
            assertEquals(listOf("Bravo", "Alpha"), builder.outboundPath.map { it.resolvedName })
            builder.removeHop(0)
            assertEquals(listOf("Alpha"), builder.outboundPath.map { it.resolvedName })
            builder.removeHop(5)
            assertEquals(1, builder.outboundPath.size, "an out-of-range remove is a no-op")
        }
    }

    @Test
    fun pastedAndSavedWidthsAdoptWhenSupportedAndIgnoreWhenUnsupported() = runTest {
        withContactService { service ->
            val builder = builder(service, devicePathHashMode = 0)
            builder.load()
            builder.adoptHashSize("1122,6677")
            val result = builder.addCodes("1122,6677")
            assertEquals(2, builder.hashSize)
            assertEquals(listOf("1122", "6677"), result.added)
            assertEquals(listOf("Alpha", "Bravo"), builder.outboundPath.map { it.resolvedName })

            builder.adoptHashSize("1A,2B")
            assertEquals(0, builder.effectiveTraceMode)
            assertEquals(1, builder.hashSize)
            assertContentEquals(byteArrayOf(0x11), builder.outboundPath.first().hashBytes)

            val savedBuilder = builder(service, devicePathHashMode = 0)
            savedBuilder.load()
            savedBuilder.loadSavedPath(
                byteArrayOf(0x11, 0x22, 0x66, 0x77, 0x11, 0x22),
                savedHashSize = 2,
                isAutoReturn = true,
            )
            assertEquals(2, savedBuilder.hashSize)
            assertEquals(listOf("Alpha", "Bravo"), savedBuilder.outboundPath.map { it.resolvedName })

            val unsupported = builder(
                service,
                devicePathHashMode = 0,
                options = BuilderOptions(supportsOverride = false),
            )
            unsupported.load()
            unsupported.adoptHashSize("1122,6677")
            assertEquals(1, unsupported.hashSize)
            unsupported.loadSavedPath(byteArrayOf(0x11, 0x22, 0x66, 0x77, 0x11, 0x22), savedHashSize = 2)
            assertNull(unsupported.traceHashMode.value)
            assertEquals(1, unsupported.hashSize)
        }
    }

    @Test
    fun mixedWidthPasteLeavesTheActiveHashSizeUnchanged() = runTest {
        val builder = builder(null, devicePathHashMode = 0)
        builder.setTraceHashMode(1)
        builder.adoptHashSize("1A,2B3C")
        assertEquals(1, builder.effectiveTraceMode)
        assertEquals(2, builder.hashSize)
        assertEquals(1, builder.traceHashMode.value)
    }

    @Test
    fun collidingSavedOrPastedHopPicksTheNearestNode() = runTest {
        val far = PathEditFixtures.contact(
            name = "Far",
            publicKey = PathEditFixtures.key(0x11, 0xAA),
            radioID = radio,
            id = PathEditFixtures.uuid(301),
        ).copy(latitude = 40.0, longitude = -122.0, lastAdvertTimestamp = 900)
        val near = PathEditFixtures.contact(
            name = "Near",
            publicKey = PathEditFixtures.key(0x11, 0xBB),
            radioID = radio,
            id = PathEditFixtures.uuid(302),
        ).copy(latitude = 37.1, longitude = -122.0, lastAdvertTimestamp = 10)
        withContactService(listOf(far, near)) { service ->
            val opts = BuilderOptions(userLocation = UserLocation(latitude = 37.0, longitude = -122.0))

            val savedBuilder = builder(service, devicePathHashMode = 0, options = opts)
            savedBuilder.load()
            savedBuilder.loadSavedPath(byteArrayOf(0x11), savedHashSize = 1)
            assertEquals(listOf("Near"), savedBuilder.outboundPath.map { it.resolvedName })

            val pastedBuilder = builder(service, devicePathHashMode = 0, options = opts)
            pastedBuilder.load()
            pastedBuilder.addCodes("11")
            assertEquals(listOf("Near"), pastedBuilder.outboundPath.map { it.resolvedName })
        }
    }

    @Test
    fun addCodesClassifiesAddedDuplicatesNotFoundInvalidAndEmptyInputs() = runTest {
        val alpha = PathEditFixtures.contact(
            name = "Alpha",
            publicKey = PathEditFixtures.key(0xA3),
            radioID = radio,
            id = PathEditFixtures.uuid(211),
        )
        val bravo = PathEditFixtures.contact(
            name = "Bravo",
            publicKey = PathEditFixtures.key(0xB7),
            radioID = radio,
            id = PathEditFixtures.uuid(212),
        )
        withContactService(listOf(alpha, bravo)) { service ->
            val builder = builder(service, devicePathHashMode = 0)
            builder.load()

            assertEquals(emptyList(), builder.addCodes("").added)
            assertEquals(emptyList(), builder.addCodes("   ,  , ").added)
            assertTrue(builder.outboundPath.isEmpty())

            val first = builder.addCodes("a3, A3, B7")
            assertFalse(first.hasErrors)
            assertEquals(listOf("A3", "B7"), first.added)
            assertContentEquals(byteArrayOf(0xA3.toByte()), builder.outboundPath[0].hashBytes)
            assertContentEquals(byteArrayOf(0xB7.toByte()), builder.outboundPath[1].hashBytes)

            val mixed = builder.addCodes("ZZ, 123, X, 11, FF, A3")
            assertTrue(mixed.hasErrors)
            assertEquals(emptyList(), mixed.added)
            assertEquals(listOf("ZZ", "123", "X"), mixed.invalidFormat)
            assertEquals(listOf("11", "FF"), mixed.notFound)
            assertEquals(listOf("A3"), mixed.alreadyInPath)
        }
    }

    @Test
    fun wideningRefusesUnresolvedKeyLessHopsAndResolvesUniqueDirectoryMatches() = runTest {
        withContactService { service ->
            val unresolvableBuilder = builder(service, devicePathHashMode = 0)
            unresolvableBuilder.load()
            unresolvableBuilder.loadSavedPath(byteArrayOf(0xFE.toByte()), savedHashSize = 1)
            assertNull(unresolvableBuilder.outboundPath.single().publicKey)
            assertContentEquals(byteArrayOf(0xFE.toByte()), unresolvableBuilder.outboundPath.single().hashBytes)

            assertFalse(unresolvableBuilder.setTraceHashWidth(TraceHashWidth.TWO_BYTE))
            assertEquals(TraceHashModeError.UNRESOLVED_HOP, unresolvableBuilder.hashModeError.value)
            assertEquals(TraceHashWidth.ONE_BYTE, unresolvableBuilder.effectiveTraceHashWidth)
            assertEquals(0, unresolvableBuilder.traceHashMode.value)
            assertContentEquals(byteArrayOf(0xFE.toByte()), unresolvableBuilder.outboundPath.single().hashBytes)

            assertFalse(unresolvableBuilder.setTraceHashWidth(TraceHashWidth.FOUR_BYTE))
            assertFalse(unresolvableBuilder.setTraceHashWidth(TraceHashWidth.EIGHT_BYTE))
            assertEquals(TraceHashModeError.UNRESOLVED_HOP, unresolvableBuilder.hashModeError.value)
            assertContentEquals(byteArrayOf(0xFE.toByte()), unresolvableBuilder.outboundPath.single().hashBytes)

            assertTrue(unresolvableBuilder.setTraceHashWidth(TraceHashWidth.ONE_BYTE))
            assertNull(unresolvableBuilder.hashModeError.value)

            val knownKeyBuilder = builder(service, devicePathHashMode = 0)
            knownKeyBuilder.load()
            knownKeyBuilder.appendHop(PickerNode.Contact(repeaterA))
            assertTrue(knownKeyBuilder.setTraceHashWidth(TraceHashWidth.FOUR_BYTE))
            assertNull(knownKeyBuilder.hashModeError.value)
            assertEquals(TraceHashWidth.FOUR_BYTE, knownKeyBuilder.effectiveTraceHashWidth)
            assertContentEquals(
                byteArrayOf(0x11, 0x22, 0x33, 0x44),
                knownKeyBuilder.outboundPath.single().hashBytes,
            )

            val directoryBuilder = builder(service, devicePathHashMode = 0)
            directoryBuilder.loadSavedPath(byteArrayOf(0x11), savedHashSize = 1)
            assertNull(directoryBuilder.outboundPath.single().publicKey)
            directoryBuilder.load()
            assertTrue(directoryBuilder.setTraceHashWidth(TraceHashWidth.TWO_BYTE))
            assertNull(directoryBuilder.hashModeError.value)
            assertEquals(TraceHashWidth.TWO_BYTE, directoryBuilder.effectiveTraceHashWidth)
            assertContentEquals(repeaterA.publicKey, directoryBuilder.outboundPath.single().publicKey)
            assertContentEquals(
                byteArrayOf(0x11, 0x22),
                directoryBuilder.outboundPath.single().hashBytes,
            )
            assertNull(widenedHashBytes(byteArrayOf(0x11), 2))
            assertContentEquals(byteArrayOf(0x11, 0x22), widenedHashBytes(byteArrayOf(0x11, 0x22, 0x33), 2))
        }
    }

    @Test
    fun wideningRefusesAmbiguousKeyLessHopAndAllowsShrinkingKeyLessHop() = runTest {
        val dupA = PathEditFixtures.contact(
            name = "DupA",
            publicKey = PathEditFixtures.key(0x55, 0x01),
            radioID = radio,
            id = PathEditFixtures.uuid(311),
        )
        val dupB = PathEditFixtures.contact(
            name = "DupB",
            publicKey = PathEditFixtures.key(0x55, 0x02),
            radioID = radio,
            id = PathEditFixtures.uuid(312),
        )
        withContactService(listOf(dupA, dupB)) { service ->
            val ambiguousBuilder = builder(service, devicePathHashMode = 0)
            ambiguousBuilder.loadSavedPath(byteArrayOf(0x55), savedHashSize = 1)
            ambiguousBuilder.load()
            assertFalse(ambiguousBuilder.setTraceHashWidth(TraceHashWidth.TWO_BYTE))
            assertEquals(TraceHashModeError.UNRESOLVED_HOP, ambiguousBuilder.hashModeError.value)
            assertEquals(TraceHashWidth.ONE_BYTE, ambiguousBuilder.effectiveTraceHashWidth)
            assertContentEquals(byteArrayOf(0x55), ambiguousBuilder.outboundPath.single().hashBytes)

            val shrinkBuilder = builder(service, devicePathHashMode = 0)
            shrinkBuilder.loadSavedPath(byteArrayOf(0xFE.toByte(), 0xEF.toByte()), savedHashSize = 2)
            assertNull(shrinkBuilder.outboundPath.single().publicKey)
            assertTrue(shrinkBuilder.setTraceHashWidth(TraceHashWidth.ONE_BYTE))
            assertNull(shrinkBuilder.hashModeError.value)
            assertContentEquals(byteArrayOf(0xFE.toByte()), shrinkBuilder.outboundPath.single().hashBytes)
        }
    }

    @Test
    fun adoptHashSizeReportsFailureForUnresolvedHopAndSuccessWhenWidening() = runTest {
        withContactService { service ->
            val unresolvable = builder(service, devicePathHashMode = 0)
            unresolvable.load()
            unresolvable.loadSavedPath(byteArrayOf(0xFE.toByte()), savedHashSize = 1)
            assertFalse(unresolvable.adoptHashSize("1122,3344"))
            assertEquals(1, unresolvable.hashSize)
            assertEquals(TraceHashModeError.UNRESOLVED_HOP, unresolvable.hashModeError.value)

            val resolvable = builder(service, devicePathHashMode = 0)
            resolvable.load()
            resolvable.appendHop(PickerNode.Contact(repeaterA))
            assertTrue(resolvable.adoptHashSize("1122,3344"))
            assertEquals(2, resolvable.hashSize)
            assertNull(resolvable.hashModeError.value)

            assertTrue(resolvable.adoptHashSize("1122334455667788,66778899AABBCCDD"))
            assertEquals(8, resolvable.hashSize)
            assertNull(resolvable.hashModeError.value)
        }
    }
}

private class QuietTrace(val builder: TracePathBuilder, val reads: QuietTraceReads)

private class QuietTraceReads {
    var serviceReads = 0
    var radioReads = 0
    var modeReads = 0
    var overrideReads = 0
    var discoveredReads = 0
    var locationReads = 0

    fun snapshot(): List<Int> = listOf(
        serviceReads,
        radioReads,
        modeReads,
        overrideReads,
        discoveredReads,
        locationReads,
    )
}
