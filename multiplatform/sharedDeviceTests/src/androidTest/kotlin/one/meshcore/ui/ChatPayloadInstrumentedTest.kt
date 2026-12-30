package one.meshcore.ui

import android.content.Context
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.computeWindowSizeClass
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatCoordinatorRegistry
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.DraftStore
import one.meshcore.chat.ui.ChatThreadLiveStores
import one.meshcore.chat.ui.ChatThreadScreenViewModel
import one.meshcore.chat.ui.ConversationListRoot
import one.meshcore.chat.ui.ConversationListScreenViewModel
import one.meshcore.chat.ui.KeyboardRoomStore
import one.meshcore.chat.ui.TimestampFormatting
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactService
import one.meshcore.contact.displayName
import one.meshcore.contact.ui.ContactClipboardFixtures
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.ChatRoute
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.backStackOf
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToRoom
import one.meshcore.navigation.reconcileSelectedChatRoute
import one.meshcore.navigation.setSidebarWide
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.room.ui.RoomConversationViewModel
import one.meshcore.room.ui.RoomDetailPane
import one.meshcore.room.ui.RoomDetailScreenViewModel
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.reflect.KClass

@RunWith(AndroidJUnit4::class)
class ChatPayloadInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val navigation = NavigationCoordinator(scope)
    private val connection = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Ready("radio"))
    private val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var chatFixture: PayloadChatFixture? = null
    private var mounts = 0

    @After
    fun tearDown() {
        compose.runOnUiThread {
            WindowInsetsControllerCompat(compose.activity.window, compose.activity.window.decorView)
                .hide(WindowInsetsCompat.Type.ime())
        }
        scope.cancel()
        chatFixture?.close()
    }

    @Test
    fun compactDirectRenameKeepsItsMountedHeaderAndDraft() = verifyDirect(wide = false)

    @Test
    fun wideDirectRenameKeepsItsMountedHeaderAndDraft() = verifyDirect(wide = true)

    @Test
    fun compactRoomRefreshKeepsDraftThenStagesAuthOnDisconnect() = verifyRoom(wide = false)

    @Test
    fun wideRoomRefreshKeepsDraftThenStagesAuthOnDisconnect() = verifyRoom(wide = true)

    @Test
    fun sameOwnerMissKeepsTheMountedDirectUntilAFreshPayloadResolves() =
        verifyDirect(wide = false, transientMiss = true)

    @Test
    fun replacementBinderDropsCachedDirectWhileItsLookupIsPending() = verifyDirect(wide = false, replaceOwner = true)

    @Test
    fun foreignRadioRoomLookupCannotMountTheRoom() {
        val base = KeyboardRoomStore()
        val expectedRadio = Uuid.random()
        var reads = 0
        val foreignStore = object : ConversationListStore by base {
            override suspend fun fetchRoomMemberships(radioID: Uuid): List<RoomMembershipDto> {
                reads += 1
                return listOf(base.session)
            }
        }
        val roomFactory = object : RoomDetailScreenViewModel.Factory {
            override fun create(sessionId: String, savedStateHandle: SavedStateHandle): RoomDetailScreenViewModel =
                RoomDetailScreenViewModel(
                    sessionId = sessionId,
                    savedStateHandle = savedStateHandle,
                    radioIdProvider = { expectedRadio },
                    conversationListStoreProvider = { foreignStore },
                )
        }
        val roomConversationFactory = RoomConversationViewModel.Factory { session, _ ->
            RoomConversationViewModel(
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { null },
                    loadFailedMessage = { "" },
                    sendFailedMessage = { "" },
                ),
            )
        }
        compose.setContent {
            TestMetroHost(
                manualFactories = mapOf(
                    RoomDetailScreenViewModel.Factory::class to { roomFactory },
                    RoomConversationViewModel.Factory::class to { roomConversationFactory },
                ),
            ) {
                TimestampFormatting {
                    MaterialTheme {
                        RoomDetailPane(
                            sessionId = base.session.id.value,
                            onBack = {},
                        )
                    }
                }
            }
        }
        compose.waitUntil(LOAD_TIMEOUT_MS) { reads > 0 }
        compose.waitForIdle()
        compose.onAllNodesWithText(base.session.name).assertCountEquals(0)
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    private fun verifyDirect(wide: Boolean, transientMiss: Boolean = false, replaceOwner: Boolean = false) {
        val fixture = PayloadChatFixture(InstrumentationRegistry.getInstrumentation().targetContext, scope)
        chatFixture = fixture
        compose.runOnUiThread {
            navigation.navigateToChat(fixture.contact.id, displayTitle = fixture.contact.name)
        }
        val pending = coordinatorChatScroll(navigation)
        val listFactory = ConversationListScreenViewModel.Factory { savedStateHandle ->
            ConversationListScreenViewModel(
                savedStateHandle = savedStateHandle,
                store = { fixture.listStore },
                radioId = { fixture.radioID },
                connectionState = connection,
                selectedRouteFlow = navigation.chatsSelectedRoute,
                listInvalidations = invalidations,
                observeLiveUpdates = true,
            )
        }
        val threadFactory = object : ChatThreadScreenViewModel.Factory {
            override fun create(route: ChatRoute, savedStateHandle: SavedStateHandle): ChatThreadScreenViewModel =
                ChatThreadScreenViewModel(
                    route = route,
                    savedStateHandle = savedStateHandle,
                    resolveDestination = fixture::resolveDestination,
                    liveStores = fixture.liveStores,
                    connectionState = connection,
                    dataRestoredGeneration = fixture.dataRestoredGeneration,
                    teardownScope = scope,
                )
        }
        showShell(
            wide = wide,
            assistedFactories = mapOf(ConversationListScreenViewModel::class to { listFactory }),
            manualFactories = mapOf(ChatThreadScreenViewModel.Factory::class to { threadFactory }),
            list = {
                ConversationListRoot(
                    onConversationTap = {},
                    onSnapshotRefreshed = { rows, ids ->
                        navigation.reconcileSelectedChatRoute(ids) { it.refreshedPayload(rows) }
                    },
                )
            },
        ) { route ->
            ChatDetailPane(route, pending, onBack = {})
        }
        compose.waitUntil(LOAD_TIMEOUT_MS) {
            mounts == 1 &&
                fixture.successfulLookups > 0 &&
                (!wide || invalidations.subscriptionCount.value == 1)
        }
        header(PayloadChatFixture.ORIGINAL)
        compose.onNode(hasSetTextAction() and detailDescendant()).performTextReplacement(DRAFT)
        if (replaceOwner) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.resolveOverride = {
                started.complete(Unit)
                release.await()
                null
            }
            compose.runOnIdle { fixture.dataRestoredGeneration.value += 1 }
            compose.waitUntil(LOAD_TIMEOUT_MS) { started.isCompleted }
            compose.onAllNodesWithText(DRAFT).assertCountEquals(0)
            release.complete(Unit)
            compose.waitForIdle()
            return
        }
        val refresh: () -> Unit = if (wide) {
            { invalidate() }
        } else {
            {
                val rows = runBlocking {
                    fixture.listStore.fetchConversationContacts(fixture.radioID).map { Conversation.Direct(it) }
                }
                compose.runOnIdle {
                    navigation.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(rows) }
                }
                compose.waitForIdle()
            }
        }
        fixture.missNextLookup = transientMiss
        fixture.rename(UPDATED)
        refresh()
        compose.waitUntil(LOAD_TIMEOUT_MS) { navigation.chatsSelectedRoute.value?.displayTitle == UPDATED }
        if (transientMiss) {
            header(PayloadChatFixture.ORIGINAL)
            compose.onAllNodesWithText(DRAFT).filterToOne(detailDescendant()).assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, mounts) }
            fixture.rename(RECOVERED)
            refresh()
            header(RECOVERED)
        } else {
            header(UPDATED)
        }
        compose.onAllNodesWithText(DRAFT).filterToOne(detailDescendant()).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, mounts)
            assertEquals(1, navigation.backStackOf(AppTab.CHATS).size)
            assertTrue(navigation.modalStack.value.isEmpty())
        }
    }

    private fun verifyRoom(wide: Boolean) {
        val store = KeyboardRoomStore()
        compose.runOnUiThread { navigation.navigateToRoom(store.session.id.value, displayTitle = store.session.name) }
        val listFactory = ConversationListScreenViewModel.Factory { savedStateHandle ->
            ConversationListScreenViewModel(
                savedStateHandle = savedStateHandle,
                store = { store },
                radioId = { store.session.radioID },
                connectionState = connection,
                selectedRouteFlow = navigation.chatsSelectedRoute,
                listInvalidations = invalidations,
                observeLiveUpdates = true,
            )
        }
        val roomFactory = object : RoomDetailScreenViewModel.Factory {
            override fun create(sessionId: String, savedStateHandle: SavedStateHandle): RoomDetailScreenViewModel =
                RoomDetailScreenViewModel(
                    sessionId = sessionId,
                    savedStateHandle = savedStateHandle,
                    radioIdProvider = { store.session.radioID },
                    conversationListStoreProvider = { store },
                    connectionState = connection,
                )
        }
        val roomConversationFactory = RoomConversationViewModel.Factory { session, _ ->
            RoomConversationViewModel(
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { null },
                    servicesChanged = connection,
                    loadFailedMessage = { "" },
                    sendFailedMessage = { "" },
                    isRadioReady = { connection.value.isReady },
                ),
            )
        }
        showShell(
            wide = wide,
            assistedFactories = mapOf(ConversationListScreenViewModel::class to { listFactory }),
            manualFactories = mapOf(
                RoomDetailScreenViewModel.Factory::class to { roomFactory },
                RoomConversationViewModel.Factory::class to { roomConversationFactory },
            ),
            list = {
                ConversationListRoot(
                    onConversationTap = {},
                    onSnapshotRefreshed = { rows, ids ->
                        navigation.reconcileSelectedChatRoute(ids) { it.refreshedPayload(rows) }
                    },
                )
            },
        ) { route ->
            val room = route as ChatRoute.Room
            RoomDetailPane(
                sessionId = room.sessionId,
                displayTitle = room.displayTitle,
                onBack = {},
            )
        }
        compose.waitUntil(LOAD_TIMEOUT_MS) { mounts == 1 && (!wide || invalidations.subscriptionCount.value == 1) }
        val refresh: () -> Unit = if (wide) {
            { invalidate() }
        } else {
            {
                val rows =
                    runBlocking { store.fetchRoomMemberships(store.session.radioID).map { Conversation.Room(it) } }
                compose.runOnIdle {
                    navigation.reconcileSelectedChatRoute(emptySet()) { it.refreshedPayload(rows) }
                }
                compose.waitForIdle()
            }
        }
        header(store.session.name)
        compose.onNode(hasSetTextAction() and detailDescendant()).performTextReplacement(DRAFT)
        compose.runOnIdle { store.session = store.session.copy(name = UPDATED) }
        refresh()
        header(UPDATED)
        compose.onAllNodesWithText(DRAFT).filterToOne(detailDescendant()).assertIsDisplayed()
        if (!wide) capturePayloadFrame("payload-room-refreshed.png")
        compose.runOnIdle { assertEquals(1, mounts) }
        compose.runOnIdle { store.session = store.session.copy(isConnected = false) }
        refresh()
        compose.waitUntil(LOAD_TIMEOUT_MS) {
            one.meshcore.navigation.ShellOverlayRoute.RoomAuth(store.session.id.value) in navigation.modalStack.value
        }
        compose.runOnIdle {
            assertNull(navigation.chatsSelectedRoute.value)
            assertTrue(navigation.backStackOf(AppTab.CHATS).isEmpty())
        }
    }

    private fun invalidate() {
        compose.runOnIdle { assertTrue(invalidations.tryEmit(Unit)) }
        compose.waitForIdle()
    }

    private fun header(text: String) {
        try {
            compose.waitUntil(LOAD_TIMEOUT_MS) {
                val title = compose.onAllNodesWithText(text).filter(detailDescendant())
                    .fetchSemanticsNodes().minByOrNull { it.boundsInRoot.top }
                title != null &&
                    try {
                        compose.onNode(SemanticsMatcher("top-bar title") { it.id == title.id }).assertIsDisplayed()
                        true
                    } catch (_: AssertionError) {
                        false
                    }
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            capturePayloadFrame("payload-header-failure.png")
            throw failure
        }
        val headerId = compose.onAllNodesWithText(text).filter(detailDescendant())
            .fetchSemanticsNodes().minBy { it.boundsInRoot.top }.id
        compose.onNode(SemanticsMatcher("top-bar title") { it.id == headerId }).assertIsDisplayed()
    }

    private fun detailDescendant() = hasAnyAncestor(hasTestTag(DETAIL))

    private fun showShell(
        wide: Boolean,
        assistedFactories: Map<KClass<out ViewModel>, () -> ViewModelAssistedFactory> = emptyMap(),
        manualFactories: Map<
            KClass<out ManualViewModelAssistedFactory>,
            () -> ManualViewModelAssistedFactory,
            > = emptyMap(),
        list: @Composable () -> Unit,
        detail: @Composable (ChatRoute) -> Unit,
    ) {
        compose.runOnUiThread {
            compose.activity.enableEdgeToEdge()
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            navigation.setSidebarWide(wide)
        }
        compose.setContent {
            TestMetroHost(
                assistedFactories = assistedFactories,
                manualFactories = manualFactories,
            ) {
                TimestampFormatting {
                    MaterialTheme {
                        val content: @Composable (ChatRoute) -> Unit = { route ->
                            Box(Modifier.fillMaxSize().testTag(DETAIL)) {
                                DisposableEffect(Unit) {
                                    mounts += 1
                                    onDispose {}
                                }
                                detail(route)
                            }
                        }
                        if (wide) {
                            val density = LocalDensity.current
                            CompositionLocalProvider(
                                LocalDensity provides Density(density.density * WIDE_DENSITY_SCALE, density.fontScale),
                            ) {
                                AppShell(
                                    coordinator = navigation,
                                    unreadCount = 0,
                                    windowAdaptiveInfo = WindowAdaptiveInfo(
                                        windowSizeClass = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(
                                            widthDp = WIDE_WIDTH_DP,
                                            heightDp = WIDE_HEIGHT_DP,
                                        ),
                                        windowPosture = Posture(),
                                    ),
                                    chatsContent = list,
                                    chatDetailContent = content,
                                )
                            }
                        } else {
                            AppShell(navigation, unreadCount = 0, chatsContent = list, chatDetailContent = content)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val WIDE_DENSITY_SCALE = 0.5f
        const val WIDE_WIDTH_DP = 1_000f
        const val WIDE_HEIGHT_DP = 900f
        const val LOAD_TIMEOUT_MS = 5_000L
        const val DETAIL = "payload-detail"
        const val DRAFT = "kept payload draft"
        const val UPDATED = "Updated payload title"
        const val RECOVERED = "Recovered payload title"
    }
}

internal class PayloadChatFixture(
    @Suppress("UnusedPrivateProperty") private val context: Context,
    scope: CoroutineScope,
) {
    val radioID = Uuid.random()
    private val runtime = TestRustRuntime(prefix = "mc1-payload-chat-")
    private val contacts = runtime.contactStore
    var contact = testContactDto(
        radioID = radioID,
        publicKey = ByteArray(PUBLIC_KEY_LENGTH) { 0x11 },
        name = ORIGINAL,
        typeRawValue = ContactType.CHAT.raw,
        lastMessageDate = LAST_MESSAGE_DATE,
    )
        private set

    init {
        runBlocking {
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID)),
                contacts = listOf(contact),
            )
        }
    }

    val listStore: ConversationListStore = RustConversationListStore(runtime.hostProvider)
    private val threadStore = RustChatThreadStore({ radioID }, runtime.hostProvider)
    private val registry = ChatCoordinatorRegistry(threadStore, scope)
    private val drafts = runBlocking { DraftStore.create(InMemoryPreferencesStore()) }
    private val draftEditors = ChatDraftEditors(drafts, scope)

    val liveStores = ChatThreadLiveStores(
        registry = { registry },
        store = { threadStore },
        draftEditors = { draftEditors },
    )
    val dataRestoredGeneration = MutableStateFlow(0)
    var resolveOverride: (suspend (ChatRoute) -> ChatDestination?)? = null
    var missNextLookup = false
    var successfulLookups = 0
        private set

    suspend fun resolveDestination(route: ChatRoute): ChatDestination? {
        resolveOverride?.let { return it(route) }
        return if (missNextLookup) {
            missNextLookup = false
            null
        } else {
            val live = contacts.fetchContact(contact.id)
            live?.let {
                successfulLookups += 1
                ChatDestination(ChatConversationID.dm(radioID, it.id), it.displayName, it)
            }
        }
    }

    fun rename(name: String) = runBlocking {
        contacts.updateContactLocalFields(
            contact.id,
            ContactLocalFieldsPatch(nickname = one.meshcore.contact.FieldPatch.Set(name)),
        )
        contact = requireNotNull(contacts.fetchContact(contact.id))
    }

    fun close() = runtime.close()

    companion object {
        const val ORIGINAL = "Payload contact"
        private const val PUBLIC_KEY_LENGTH = 32
        private const val LAST_MESSAGE_DATE = 1.0
    }
}

internal class NodeRemovalFixture(@Suppress("UnusedPrivateProperty") private val context: Context) {
    val contact = ContactClipboardFixtures.contact.copy(radioID = Uuid.random(), name = NAME)
    private val runtime = TestRustRuntime(prefix = "mc1-node-removal-")
    val store = runtime.contactStore
    val service = ContactService(
        store,
        now = { 0L },
        engine = runtime.host,
    )
    val contactService: () -> ContactService? = { service }
    val currentRadioId: () -> Uuid? = { contact.radioID }
    val connectionState = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Ready("radio"))

    init {
        runBlocking {
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = contact.radioID)),
                contacts = listOf(contact),
            )
        }
    }

    fun close() = runtime.close()

    companion object {
        const val NAME = "Selected removal contact"
    }
}

private const val CAPTURE_PNG_QUALITY = 100

internal fun capturePayloadFrame(name: String) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
    val file = File(instrumentation.targetContext.cacheDir, name)
    FileOutputStream(file).use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, CAPTURE_PNG_QUALITY, it)) }
    bitmap.recycle()
}
