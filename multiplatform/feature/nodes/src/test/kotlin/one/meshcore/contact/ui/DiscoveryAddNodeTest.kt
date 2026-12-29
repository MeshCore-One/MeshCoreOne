package one.meshcore.contact.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import one.meshcore.chat.ui.TimestampFormatting
import one.meshcore.contact.AddContactError
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactPingResult
import one.meshcore.contact.ContactProtocolErrorCode
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceCollaborators
import one.meshcore.contact.ContactSyncCoordinator
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.removeLocalContact
import one.meshcore.contact.toContactFrame
import one.meshcore.core.resources.R
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ContactRef
import one.meshcore.navigation.NavKey
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.DEFAULT_TEST_RADIO_ID
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testDiscoveredNodeDto
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class ContactDetailReloadFavoriteTest {
    @Test
    fun contactRowOmitsBlockAndDeleteForVirtualLocalCliAndKeepsThemForNormalContact() = runComposeUiTest {
        val virtualCli = testContactDto(
            id = Uuid.normalized("C0000000-0000-0000-0000-0000000000B1"),
            radioID = DEFAULT_TEST_RADIO_ID,
            publicKey = ByteArray(32) { 0xB1.toByte() },
            name = "Local CLI",
            isVirtualLocalCli = true,
        )
        val normal = testContactDto(
            id = Uuid.normalized("C0000000-0000-0000-0000-0000000000B2"),
            radioID = DEFAULT_TEST_RADIO_ID,
            publicKey = ByteArray(32) { 0xB2.toByte() },
            name = "Alice",
        )
        lateinit var sendLabel: String
        lateinit var blockLabel: String
        lateinit var deleteLabel: String
        setContent {
            MaterialTheme {
                sendLabel = stringResource(R.string.contacts_detail_send_message)
                blockLabel = stringResource(R.string.contacts_action_block)
                deleteLabel = stringResource(R.string.contacts_common_delete)
                androidx.compose.foundation.layout.Column {
                    ContactRow(
                        contact = virtualCli,
                        showTypeLabel = false,
                        hashSize = 1,
                        isReady = true,
                        isTogglingFavorite = false,
                        isDeletePending = false,
                        inboundHopCount = null,
                        nowSeconds = 1_000L,
                        onTap = {},
                        onToggleFavorite = {},
                        onToggleBlocked = {},
                        onDelete = {},
                        onSendMessage = {},
                    )
                    ContactRow(
                        contact = normal,
                        showTypeLabel = false,
                        hashSize = 1,
                        isReady = true,
                        isTogglingFavorite = false,
                        isDeletePending = false,
                        inboundHopCount = null,
                        nowSeconds = 1_000L,
                        onTap = {},
                        onToggleFavorite = {},
                        onToggleBlocked = {},
                        onDelete = {},
                        onSendMessage = {},
                    )
                }
            }
        }
        val virtualLabels = onNodeWithText("Local CLI", useUnmergedTree = false)
            .fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }
        val normalLabels = onNodeWithText("Alice", useUnmergedTree = false)
            .fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

        assertTrue(sendLabel in normalLabels)
        assertTrue(blockLabel in normalLabels)
        assertTrue(deleteLabel in normalLabels)
        assertTrue(sendLabel in virtualLabels)
        assertTrue(blockLabel !in virtualLabels)
        assertTrue(deleteLabel !in virtualLabels)
    }

    @Test
    fun openDetailAdoptsAReloadedFavourite() = runComposeUiTest {
        val open = OpenContactDetail()
        try {
            var favoriteLabel = ""
            setContent {
                favoriteLabel = stringResource(R.string.contacts_detail_favorite)
                OpenContactDetailHost(open)
            }
            waitUntil(timeoutMillis = WAIT_MILLIS) { favoriteIs(favoriteLabel, on = false) }
            val selectedContact = open.navigation.selectedContact.value
            val stack = open.navigation.backStacks.value[AppTab.NODES]
            open.reload(favorite = true)
            waitUntil(timeoutMillis = WAIT_MILLIS) { favoriteIs(favoriteLabel, on = true) }
            open.reload(favorite = false)
            waitUntil(timeoutMillis = WAIT_MILLIS) { favoriteIs(favoriteLabel, on = false) }
            assertEquals(selectedContact, open.navigation.selectedContact.value)
            assertEquals(stack, open.navigation.backStacks.value[AppTab.NODES])
            assertEquals(listOf(NavKey.ContactDetail(ContactRef.ById(open.contactUuid))), stack)
        } finally {
            open.close()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class ContactDetailAccessibilityTest {
    @get:org.junit.Rule
    val composeRule = createComposeRule()

    @Test
    fun contactDetailPassesAtfAccessibilityChecks() {
        composeRule.enableAccessibilityChecks()
        val open = OpenContactDetail()
        try {
            var favoriteLabel = ""
            composeRule.setContent {
                favoriteLabel = stringResource(R.string.contacts_detail_favorite)
                OpenContactDetailHost(open)
            }
            composeRule.waitUntil(timeoutMillis = WAIT_MILLIS) {
                composeRule.onAllNodesWithText(favoriteLabel, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onRoot().tryPerformAccessibilityChecks()
        } finally {
            open.close()
        }
    }
}

private class OpenContactDetail {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val runtime = TestRustRuntime("mc1-open-detail-")
    private val invalidations = MutableSharedFlow<Unit>(
        extraBufferCapacity = INVALIDATION_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val sync = object : ContactSyncCoordinator {
        override suspend fun notifyContactsChanged() {
            invalidations.tryEmit(Unit)
        }
        override suspend fun notifyConversationsChanged() = Unit
    }
    private val service = ContactService(
        store = runtime.contactStore,
        now = { 0L },
        engine = runtime.host,
        collaborators = ContactServiceCollaborators(syncCoordinator = sync),
    )
    val navigation = NavigationCoordinator(scope)
    val contactUuid = Uuid.random()
    val contactId: String = contactUuid.value

    init {
        runBlocking {
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = DEFAULT_TEST_RADIO_ID)),
                contacts = listOf(
                    testContactDto(
                        id = contactUuid,
                        radioID = DEFAULT_TEST_RADIO_ID,
                        publicKey = ByteArray(32) { KEY_BYTE.toByte() },
                        name = CONTACT_NAME,
                    ),
                ),
            )
        }
        navigation.navigateToContactDetail(contactUuid)
    }

    fun reload(favorite: Boolean) {
        runBlocking {
            runtime.contactStore.updateContactLocalFields(
                contactUuid,
                ContactLocalFieldsPatch(isFavorite = favorite),
            )
            sync.notifyContactsChanged()
        }
    }

    fun close() {
        scope.cancel()
        runtime.close()
    }

    @Composable
    fun Screen() {
        val selectedContact by navigation.selectedContact.collectAsStateWithLifecycle()
        val contactId = selectedContact?.idOrNull?.value ?: return
        val factory = remember {
            object : ContactDetailScreenViewModel.Factory {
                override fun create(
                    contactId: String,
                    savedStateHandle: SavedStateHandle,
                ): ContactDetailScreenViewModel = ContactDetailScreenViewModel(
                    contactId = contactId,
                    savedStateHandle = savedStateHandle,
                    contactService = { service },
                    radioIdProvider = { DEFAULT_TEST_RADIO_ID },
                    listInvalidations = invalidations,
                )
            }
        }
        TestMetroHost(
            manualFactories = mapOf(ContactDetailScreenViewModel.Factory::class to { factory }),
        ) {
            ContactDetailScreen(
                contactId = contactId,
                onBack = {},
                onSendMessage = {},
                onEditPath = {},
                onShare = {},
                modifier = Modifier.size(WINDOW_WIDTH, WINDOW_HEIGHT),
            )
        }
    }

    private companion object {
        const val KEY_BYTE = 0x42
        const val CONTACT_NAME = "Alex"
        const val INVALIDATION_BUFFER = 1
        val WINDOW_WIDTH = 400.dp
        val WINDOW_HEIGHT = 800.dp
    }
}

@Composable
private fun OpenContactDetailHost(open: OpenContactDetail) {
    val lifecycleOwner = remember { TestLifecycleOwner() }
    val navigationOwner = rememberNavigationEventDispatcherOwner()
    CompositionLocalProvider(
        LocalLifecycleOwner provides lifecycleOwner,
        LocalNavigationEventDispatcherOwner provides navigationOwner,
    ) {
        TimestampFormatting {
            MaterialTheme {
                open.Screen()
            }
        }
    }
}

private fun SemanticsNodeInteractionsProvider.favoriteIs(label: String, on: Boolean): Boolean {
    val nodes = onAllNodesWithText(label).fetchSemanticsNodes()
    val state = nodes.firstOrNull()?.config?.getOrNull(SemanticsProperties.ToggleableState) ?: return false
    val expected = if (on) ToggleableState.On else ToggleableState.Off
    return state == expected
}

private const val WAIT_MILLIS = 10_000L

class ContactDetailScreenViewModelTest {
    @Test
    fun hoistedTransientUiStateUpdatesAndResetsOnlyOnRadioSwitch() {
        val radioA = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val radioB = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
        val viewModel = ContactDetailScreenViewModel(
            contactId = "C0000000-0000-0000-0000-000000000003",
            savedStateHandle = SavedStateHandle(),
            contactService = { null },
            radioIdProvider = { radioA },
        )

        viewModel.setPinging(true)
        viewModel.setPingResult(ContactPingResult.NoResponse)
        viewModel.setPathBusy(true)
        viewModel.setShareAdvertBusy(true)
        viewModel.setShareAdvertSuccess(true)
        viewModel.setClearingMessages(true)
        viewModel.setSavingNickname(true)
        viewModel.setSavingAvatar(true)

        viewModel.syncRadio(radioA)
        val retained = viewModel.uiState.value
        assertTrue(retained.isPinging)
        assertEquals(ContactPingResult.NoResponse, retained.pingResult)
        assertTrue(retained.pathBusy)
        assertTrue(retained.shareAdvertBusy)
        assertTrue(retained.shareAdvertSuccess)
        assertTrue(retained.isClearingMessages)
        assertTrue(retained.isSavingNickname)
        assertTrue(retained.isSavingAvatar)

        viewModel.syncRadio(radioB)
        val reset = viewModel.uiState.value
        assertFalse(reset.isPinging)
        assertNull(reset.pingResult)
        assertFalse(reset.pathBusy)
        assertFalse(reset.shareAdvertBusy)
        assertFalse(reset.shareAdvertSuccess)
        assertFalse(reset.isClearingMessages)
        assertFalse(reset.isSavingNickname)
        assertFalse(reset.isSavingAvatar)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun removesWatchlistRepeaterOfflineThroughContactStoreWithoutContactService() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            runBlocking {
                val radioA = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
                val seeded = testContactDto(
                    id = Uuid.normalized("C0000000-0000-0000-0000-000000000004"),
                    radioID = radioA,
                    publicKey = ByteArray(32) { 0x42 },
                    name = "HillsideRepeater",
                    typeRawValue = ContactType.REPEATER.raw,
                    isMyNode = true,
                )
                TestRustRuntime("mc1-offline-watchlist-").use { runtime ->
                    runtime.seedBackup(
                        devices = listOf(testDeviceDto(radioID = radioA)),
                        contacts = listOf(seeded),
                    )
                    val store = runtime.contactStore
                    val viewModel = ContactDetailScreenViewModel(
                        contactId = seeded.id.value,
                        savedStateHandle = SavedStateHandle(),
                        contactService = { null },
                        radioIdProvider = { radioA },
                        computeDispatcher = Dispatchers.Unconfined,
                        contactStoreProvider = { store },
                    )

                    viewModel.reload(store)
                    val loaded = viewModel.uiState.value.contact
                    assertNotNull(loaded)
                    assertTrue(loaded.isMyNode)

                    viewModel.toggleWatchlist(
                        contact = loaded,
                        errors = ContactDetailErrors(
                            servicesUnavailable = "unavailable",
                            errorOccurred = "error",
                            shareUnavailable = "share",
                            avatarInvalidImage = "invalid",
                            contactErrorText = { it.message ?: "err" },
                        ),
                    )
                    withTimeout(WAIT_MILLIS) {
                        viewModel.uiState.first { it.contact?.isMyNode == false }
                    }

                    assertEquals(false, store.fetchContact(seeded.id)?.isMyNode)
                    assertEquals(false, viewModel.uiState.value.contact?.isMyNode)
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryAddNodeTest {
    private val radio = DEFAULT_TEST_RADIO_ID

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aFullDeviceTableSurfacesTheLocalizableErrorCarryingTheCap() = runBlocking {
        val radioPk = ByteArray(32) { 0x55 }
        val node = DiscoveredNodeRecord(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { 0x42 },
            name = "Rpt",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 1,
        )
        TestRustRuntime(
            prefix = "mc1-disc-full-",
            initialDevices = listOf(testDeviceDto(radioID = radio, publicKey = radioPk)),
        ).use { runtime ->
            val link = TestMeshLink(publicKey = radioPk).apply {
                commandInterceptor = { cmd, _ ->
                    if (cmd == CMD_UPDATE_CONTACT) {
                        listOf(byteArrayOf(TestMeshLink.RESP_ERR, ContactProtocolErrorCode.TABLE_FULL.toByte()))
                    } else {
                        null
                    }
                }
            }
            val radioId = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
            val viewModel = DiscoveryViewModel(
                storeProvider = { runtime.discoveredNodeStore },
                contactServiceProvider = { service },
                radioIdProvider = { radioId },
                isRadioConnectedProvider = { true },
                maxContactsProvider = { 200 },
            )

            viewModel.addNode(node.copy(radioID = radioId))

            val error = assertIs<AddContactError.NodeListFull>(viewModel.state.value.addError)
            assertEquals(200, error.maxContacts)

            viewModel.clearError()
            assertNull(viewModel.state.value.addError)
        }
    }

    @Test
    fun addWhileDisconnectedDoesNotReachTheRadio() = runBlocking {
        val radioPk = ByteArray(32) { 0x55 }
        val node = DiscoveredNodeRecord(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { 0x42 },
            name = "Rpt",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 1,
        )
        TestRustRuntime(
            prefix = "mc1-disc-offline-",
            initialDevices = listOf(testDeviceDto(radioID = radio, publicKey = radioPk)),
        ).use { runtime ->
            val link = TestMeshLink(publicKey = radioPk)
            val radioId = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
            val viewModel = DiscoveryViewModel(
                storeProvider = { runtime.discoveredNodeStore },
                contactServiceProvider = { service },
                radioIdProvider = { radioId },
                isRadioConnectedProvider = { false },
            )

            viewModel.addNode(node.copy(radioID = radioId))

            assertTrue(link.sentFrames.none { it.firstOrNull()?.toInt()?.and(0xFF) == CMD_UPDATE_CONTACT })
            assertNull(viewModel.state.value.addError)
            assertNull(viewModel.state.value.addingNodeId)
        }
    }

    @Test
    fun bindServiceEventsRefreshesAddedBadgesOnReloadEvent() = runBlocking {
        val autoKey = ByteArray(32) { 0x2F }
        val removed = testContactDto(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { 0x30 },
            name = "Removed",
        )
        TestRustRuntime("mc1-disc-events-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radio)),
                contacts = listOf(removed),
            )
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
            val viewModel = DiscoveryViewModel(
                storeProvider = { runtime.discoveredNodeStore },
                contactServiceProvider = { service },
                radioIdProvider = { radio },
                isRadioConnectedProvider = { true },
            )
            try {
                viewModel.load()
                assertFalse(autoKey.toUppercaseHex() in viewModel.state.value.addedPublicKeyHexes)

                viewModel.bindServiceEvents()
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = radio)),
                    contacts = listOf(
                        testContactDto(radioID = radio, publicKey = autoKey, name = "AutoAdded"),
                    ),
                )
                service.removeLocalContact(removed.id, removed.publicKey)
                withTimeout(WAIT_MILLIS) {
                    viewModel.state.first { autoKey.toUppercaseHex() in it.addedPublicKeyHexes }
                }

                assertTrue(autoKey.toUppercaseHex() in viewModel.state.value.addedPublicKeyHexes)
            } finally {
                viewModel.close()
            }
        }
    }

    @Test
    fun toContactFrameUsesFloodAndPreservesZeroAdvertTime() {
        val node = DiscoveredNodeRecord(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { 0x42 },
            name = "Rpt",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 1_700_000_900,
        )
        val frame = node.toContactFrame(nowEpochSeconds = 1000)
        assertEquals("Rpt", frame.name)
        assertEquals(ContactType.REPEATER, frame.type)
        assertEquals(CONTACT_FLOOD_PATH_SENTINEL, frame.outPathLength)
        assertEquals(0, frame.lastAdvertTimestamp)
        assertEquals(1000, frame.lastModified)
        assertTrue(frame.publicKey.contentEquals(node.publicKey))
    }

    @Test
    fun toContactFrameKeepsFirmwareAdvertTimeCustomTypeAndPath() {
        val publicKey = ByteArray(32) { 0xEE.toByte() }
        val outPath = byteArrayOf(0x01, 0x02, 0x03)
        val customTypeRaw = 0x7F
        val node = DiscoveredNodeRecord(
            id = Uuid.random(),
            radioID = radio,
            publicKey = publicKey,
            name = "FrameNode",
            typeRawValue = customTypeRaw,
            lastHeardEpochSeconds = 1_700_000_900,
            lastAdvertTimestamp = 1_700_000_123,
            latitude = 38.0,
            longitude = -122.0,
            outPathLength = 3,
            outPath = outPath,
        )
        val frame = node.toContactFrame(nowEpochSeconds = 99)
        assertTrue(frame.publicKey.contentEquals(publicKey))
        assertEquals(ContactType.CHAT, frame.type)
        assertEquals(customTypeRaw, frame.typeRawValue)
        assertEquals(0, frame.flags)
        assertEquals(3, frame.outPathLength)
        assertTrue(frame.outPath.contentEquals(outPath))
        assertEquals("FrameNode", frame.name)
        assertEquals(1_700_000_123, frame.lastAdvertTimestamp)
        assertEquals(38.0, frame.latitude)
        assertEquals(-122.0, frame.longitude)
        assertEquals(99, frame.lastModified)
    }

    private companion object {
        const val CMD_UPDATE_CONTACT = 0x09
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoveryOfflineStateTest {
    private val radio = DEFAULT_TEST_RADIO_ID

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun loadingWithoutARadioMarksTheListLoaded() = runBlocking {
        TestRustRuntime("mc1-disc-offline-load-").use { runtime ->
            val vm = DiscoveryViewModel(
                storeProvider = { runtime.discoveredNodeStore },
                radioIdProvider = { null },
            )

            vm.load()

            assertTrue(vm.state.value.hasLoadedOnce, "disconnected load must settle the list")
            assertEquals(emptyList(), vm.state.value.nodes)
            assertEquals(DiscoveryListPhase.EMPTY, discoveryListPhase(vm.state.value, filteredCount = 0))
        }
    }

    @Test
    fun loadingWithoutARadioClearsPreviouslyLoadedRows() = runBlocking {
        TestRustRuntime("mc1-disc-offline-clear-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radio)),
                discoveredNodes = listOf(
                    testDiscoveredNodeDto(
                        radioID = radio,
                        publicKey = ByteArray(32) { 0x01 },
                        name = "Alpha",
                        lastHeard = 1.0,
                    ),
                ),
            )
            var currentRadio: Uuid? = radio
            val vm = DiscoveryViewModel(
                storeProvider = { runtime.discoveredNodeStore },
                radioIdProvider = { currentRadio },
            )
            vm.load()
            assertEquals(1, vm.state.value.nodes.size)

            currentRadio = null
            vm.load()

            assertTrue(vm.state.value.hasLoadedOnce)
            assertEquals(emptyList(), vm.state.value.nodes)
        }
    }

    @Test
    fun discoveryListPhaseDistinguishesLoadingEmptySearchEmptyAndRows() {
        val sample = DiscoveredNodeRecord(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { 0x01 },
            name = "Alpha",
            typeRawValue = ContactType.CHAT.raw,
            lastHeardEpochSeconds = 1,
        )
        assertEquals(
            DiscoveryListPhase.LOADING,
            discoveryListPhase(DiscoveryState(hasLoadedOnce = false), filteredCount = 0),
        )
        assertEquals(
            DiscoveryListPhase.EMPTY,
            discoveryListPhase(DiscoveryState(nodes = listOf(sample), hasLoadedOnce = true), filteredCount = 0),
        )
        assertEquals(
            DiscoveryListPhase.SEARCH_EMPTY,
            discoveryListPhase(
                DiscoveryState(nodes = listOf(sample), hasLoadedOnce = true, searchText = "zulu"),
                filteredCount = 0,
            ),
        )
        assertEquals(
            DiscoveryListPhase.ROWS,
            discoveryListPhase(DiscoveryState(nodes = listOf(sample), hasLoadedOnce = true), filteredCount = 1),
        )
    }
}

class QrCodeEncoderTest {
    private val goldenUri = ContactService.exportContactURI(
        name = "Alice",
        publicKey = ByteArray(PUBLIC_KEY_BYTES) { (it + 1).toByte() },
        type = ContactType.CHAT,
    )

    @Test
    fun encodesAContactUriIntoAValidQrGrid() {
        val matrix = assertNotNull(QrCodeEncoder(goldenUri, QrCorrectionLevel.M))

        assertTrue(matrix.size in MIN_QR_SIDE..MAX_QR_SIDE, "unexpected QR side ${matrix.size}")
        assertEquals(0, (matrix.size - MIN_QR_SIDE) % QR_VERSION_STEP, "side is not a valid QR version")
    }

    @Test
    fun placesTheThreeFinderPatternsInTheCorners() {
        val matrix = assertNotNull(QrCodeEncoder(goldenUri, QrCorrectionLevel.M))
        val last = matrix.size - 1

        assertFinder(matrix, originX = 0, originY = 0)
        assertFinder(matrix, originX = matrix.size - FINDER_SIDE, originY = 0)
        assertFinder(matrix, originX = 0, originY = matrix.size - FINDER_SIDE)

        assertTrue(matrix.isDark(last, 0) || matrix.isDark(0, last))
    }

    @Test
    fun encodingIsDeterministic() {
        val first = assertNotNull(QrCodeEncoder(goldenUri, QrCorrectionLevel.M))
        val second = assertNotNull(QrCodeEncoder(goldenUri, QrCorrectionLevel.M))

        assertEquals(first.size, second.size)
        for (y in 0 until first.size) {
            for (x in 0 until first.size) {
                assertEquals(first.isDark(x, y), second.isDark(x, y), "cell ($x,$y) differs")
            }
        }
    }

    private fun assertFinder(matrix: QrMatrix, originX: Int, originY: Int) {
        assertTrue(matrix.isDark(originX, originY), "finder outer corner not dark")
        assertTrue(matrix.isDark(originX + FINDER_SIDE - 1, originY), "finder top-right not dark")
        assertTrue(matrix.isDark(originX, originY + FINDER_SIDE - 1), "finder bottom-left not dark")
        assertFalse(matrix.isDark(originX + 1, originY + 1), "finder separator not light")
        assertTrue(matrix.isDark(originX + 3, originY + 3), "finder core not dark")
    }

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
        const val MIN_QR_SIDE = 21
        const val MAX_QR_SIDE = 177
        const val QR_VERSION_STEP = 4
        const val FINDER_SIDE = 7
    }
}
