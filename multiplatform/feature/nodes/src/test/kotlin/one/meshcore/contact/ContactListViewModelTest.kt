package one.meshcore.contact

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ui.ContactListScreenViewModel
import one.meshcore.contact.ui.bindListInvalidations
import one.meshcore.contact.ui.bindServiceEvents
import one.meshcore.contact.ui.deleteContact
import one.meshcore.contact.ui.refresh
import one.meshcore.contact.ui.toggleBlocked
import one.meshcore.contact.ui.toggleFavorite
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.DEFAULT_TEST_RADIO_ID
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val NODE_LIST_REFERENCE_SECONDS = 1_700_000_000L
private const val CMD_UPDATE_CONTACT = 0x09
private const val CMD_REMOVE_CONTACT = 0x0F
private const val WAIT_TIMEOUT_MS = 5_000L

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListViewModelTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun loadPopulatesContactsAndMarksLoaded() = runBlocking {
        withContactRuntime(chat(0x01, "Alice"), chat(0x02, "Bob")) { runtime, service ->
            val vm = viewModel(service)
            vm.load()
            val state = vm.listState.value
            assertEquals(2, state.contacts.size)
            assertTrue(state.hasLoadedOnce)
            assertFalse(state.isLoading)
            assertNull(state.error)
            assertEquals(2, runtime.contactStore.fetchContacts(radio).size)
        }
    }

    @Test
    fun persistFaultClearsSpinnerAndSurfacesMappedError() = runBlocking {
        TestRustRuntime("mc1-list-fault-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid) = error("db locked")
            }
            val vm = viewModel(
                ContactService(store, now = { 0L }, engine = runtime.host),
                ListOptions(errorText = { "list fail" }),
            )

            vm.load()

            val state = vm.listState.value
            assertTrue(state.hasLoadedOnce)
            assertFalse(state.isLoading)
            val error = assertIs<ContactListError.ServiceMessage>(state.error)
            assertEquals("list fail", error.message)
        }
    }

    @Test
    fun loadWhenDisconnectedMarksLoadedSoEmptyStateShowsNotSpinner() = runTest {
        val vm = viewModel(service = null)
        vm.load()
        val state = vm.listState.value
        assertTrue(state.hasLoadedOnce)
        assertTrue(state.contacts.isEmpty())
        assertFalse(state.isLoading)
    }

    @Test
    fun loadWhenRadioGoesAwayClearsPreviousContacts() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { _, service ->
            var radioPresent = true
            val vm = ContactListScreenViewModel(
                contactServiceProvider = { service.takeIf { radioPresent } },
                radioIdProvider = { radio.takeIf { radioPresent } },
                errorText = { LOCALIZED_ERROR },
            )
            vm.load()
            assertEquals(1, vm.listState.value.contacts.size)

            radioPresent = false
            vm.load()
            assertTrue(vm.listState.value.contacts.isEmpty())
            assertTrue(vm.listState.value.hasLoadedOnce)
            assertTrue(vm.listState.value.inboundHopByKey.isEmpty())
            assertTrue(vm.listState.value.deletingIds.isEmpty())
            assertTrue(vm.listState.value.pendingRemovalIds.isEmpty())
        }
    }

    @Test
    fun bindServiceEventsReloadsOnContactEvent() = runBlocking {
        val alice = chat(0x01, "Alice")
        val bob = chat(0x02, "Bob")
        withContactRuntime(alice, bob) { runtime, service ->
            val vm = viewModel(service)
            try {
                vm.load()
                assertEquals(2, vm.listState.value.contacts.size)

                vm.bindServiceEvents()
                runtime.seedContacts(chat(0x2F, "AutoAdded"))
                service.removeLocalContact(bob.id, bob.publicKey)
                withTimeout(WAIT_TIMEOUT_MS) {
                    vm.listState.first { state -> state.contacts.any { it.name == "AutoAdded" } }
                }

                assertEquals(setOf("Alice", "AutoAdded"), vm.listState.value.contacts.map { it.name }.toSet())
            } finally {
                vm.close()
            }
        }
    }

    @Test
    fun closeStopsServiceEventReloads() = runBlocking {
        val alice = chat(0x01, "Alice")
        val bob = chat(0x02, "Bob")
        withContactRuntime(alice, bob) { runtime, service ->
            val vm = viewModel(service)
            vm.load()
            vm.bindServiceEvents()

            vm.close()
            runtime.seedContacts(chat(0x2F, "AutoAdded"))
            service.removeLocalContact(bob.id, bob.publicKey)

            assertEquals(setOf("Alice", "Bob"), vm.listState.value.contacts.map { it.name }.toSet())
        }
    }

    @Test
    fun bindListInvalidationsReloadsAfterAnAppSideContactAdd() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { runtime, service ->
            val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val vm = viewModel(service, ListOptions(listInvalidations = invalidations))
            try {
                vm.load()
                assertEquals(1, vm.listState.value.contacts.size)

                vm.bindListInvalidations()
                runtime.seedContacts(chat(0x02, "Bob"))
                assertEquals(1, vm.listState.value.contacts.size)

                invalidations.emit(Unit)
                withTimeout(WAIT_TIMEOUT_MS) {
                    vm.listState.first { it.contacts.size == 2 }
                }
                assertTrue(vm.listState.value.contacts.any { it.name == "Bob" })
            } finally {
                vm.close()
            }
        }
    }

    @Test
    fun bindListInvalidationsMovesTheCollectorToTheReplacementFlow() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { runtime, service ->
            val original = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val replacement = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val vm = viewModel(service, ListOptions(listInvalidations = original))
            try {
                vm.load()
                vm.bindListInvalidations()
                vm.bindListInvalidations(replacement)
                runtime.seedContacts(chat(0x02, "Bob"))

                original.emit(Unit)
                assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })

                replacement.emit(Unit)
                withTimeout(WAIT_TIMEOUT_MS) {
                    vm.listState.first { it.contacts.size == 2 }
                }
                assertEquals(listOf("Alice", "Bob"), vm.listState.value.contacts.map { it.name }.sorted())
            } finally {
                vm.close()
            }
        }
    }

    @Test
    fun closeStopsListInvalidationReloadsAndPreventsLaterBinding() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { runtime, service ->
            val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val vm = viewModel(service, ListOptions(listInvalidations = invalidations))
            vm.load()
            vm.bindListInvalidations()
            vm.close()

            vm.bindServiceEvents()
            vm.bindListInvalidations()
            runtime.seedContacts(chat(0x02, "Bob"))
            invalidations.emit(Unit)

            assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
        }
    }

    @Test
    fun searchFiltersAcrossTypesIgnoringSegment() = runBlocking {
        val repeater = testContactDto(
            id = Uuid.random(),
            radioID = radio,
            publicKey = ByteArray(32) { 0x02 },
            name = "Bob",
            typeRawValue = ContactType.REPEATER.raw,
        )
        withContactRuntime(chat(0x01, "Alice"), repeater) { _, service ->
            val vm = viewModel(service)
            vm.load()
            assertEquals(2, vm.listState.value.contacts.size)
            vm.setSearchText("bob")
            assertEquals(
                listOf("Bob"),
                vm.filteredContacts(vm.listState.value, referenceSeconds = NODE_LIST_REFERENCE_SECONDS).map { it.name },
            )
            assertTrue(vm.listState.value.isSearching)
        }
    }

    @Test
    fun favoritesAutoSelectedOnlyOnFirstLoadWhenFavoritesExist() = runBlocking {
        withContactRuntime(chat(0x01, "Fav", isFavorite = true)) { _, service ->
            val autoVm = viewModel(service)
            autoVm.load()
            assertEquals(NodeSegment.FAVORITES, autoVm.listState.value.segment)

            val manualVm = viewModel(service)
            manualVm.setSegment(NodeSegment.CONTACTS)
            manualVm.load()
            assertEquals(NodeSegment.CONTACTS, manualVm.listState.value.segment)
        }
        withContactRuntime(chat(0x01, "Plain")) { _, service ->
            val vm = viewModel(service)
            vm.load()
            assertEquals(NodeSegment.CONTACTS, vm.listState.value.segment)
        }
    }

    @Test
    fun filterSortAndAlertRestoreAndOverridePreferenceDefault() = runTest {
        val handle = SavedStateHandle()
        val initialStore = InMemoryPreferencesStore(
            mapOf(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.NAME.raw),
        )
        val firstVm = ContactListScreenViewModel(
            savedStateHandle = handle,
            sortOrderStore = initialStore,
        )
        firstVm.setSearchText("beacon")
        firstVm.setSegment(NodeSegment.REPEATERS)
        firstVm.setSortOrder(NodeSortOrder.HOPS)
        firstVm.setShowLocationDeniedAlert(true)

        val freshDefaultStore = InMemoryPreferencesStore(
            mapOf(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.LAST_HEARD.raw),
        )
        val restoredVm = ContactListScreenViewModel(
            savedStateHandle = handle,
            sortOrderStore = freshDefaultStore,
        )

        assertEquals("beacon", restoredVm.listState.value.searchText)
        assertEquals(NodeSegment.REPEATERS, restoredVm.listState.value.segment)
        assertEquals(NodeSortOrder.HOPS, restoredVm.listState.value.sortOrder)
        assertTrue(restoredVm.showLocationDeniedAlert.value)
    }

    @Test
    fun radioIdSwitchClearsStaleContactsAndPreservesFirstLoadFavorites() = runTest {
        val radioA = Uuid.normalized("00000000-0000-0000-0000-0000000000A1")
        val radioB = Uuid.normalized("00000000-0000-0000-0000-0000000000B2")
        var currentRadio: Uuid? = radioA
        val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val flows = mapOf(
            radioA to MutableStateFlow(listOf(testContactDto(radioID = radioA, name = "Alpha"))),
            radioB to MutableStateFlow(listOf(testContactDto(radioID = radioB, name = "Beta", isFavorite = true))),
        )
        TestRustRuntime("mc1-contact-radio-switch-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override fun observeContacts(radioID: Uuid): Flow<List<ContactDto>> = flows.getValue(radioID)
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = flows.getValue(radioID).value
            }
            val vm = ContactListScreenViewModel(
                radioIdProvider = { currentRadio },
                contactStoreProvider = { store },
                listInvalidations = invalidations,
            )
            val sub = backgroundScope.launch { vm.listState.collect {} }
            runCurrent()
            assertEquals(listOf("Alpha"), vm.listState.value.contacts.map { it.name })
            assertEquals(NodeSegment.CONTACTS, vm.listState.value.segment)

            currentRadio = radioB
            invalidations.tryEmit(Unit)
            runCurrent()
            assertEquals(listOf("Beta"), vm.listState.value.contacts.map { it.name })
            assertEquals(NodeSegment.FAVORITES, vm.listState.value.segment)
            sub.cancel()
            vm.close()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListActionsTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun toggleFavoriteWritesDeviceFlagAndUpdatesState() = runBlocking {
        val contact = chat(0x01, "Alice", isFavorite = false)
        withConnectedContactRuntime(listOf(contact)) { _, link, service ->
            val vm = viewModel(service)
            vm.load()

            vm.toggleFavorite(vm.listState.value.contacts.first())

            assertTrue(link.sentFrames.any { it.firstOrNull()?.toInt()?.and(0xFF) == CMD_UPDATE_CONTACT })
            assertTrue(vm.listState.value.contacts.first().isFavorite)
            assertNull(vm.listState.value.togglingFavoriteId)
        }
    }

    @Test
    fun toggleFavoriteTransportFaultSurfacesAnErrorAndClearsTheSpinner() = runBlocking {
        val contact = chat(0x01, "Alice", isFavorite = false)
        withConnectedContactRuntime(
            contacts = listOf(contact),
            interceptor = { cmd, _ ->
                if (cmd == CMD_UPDATE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x05)) else null
            },
        ) { _, _, service ->
            val vm = viewModel(service)
            vm.load()

            vm.toggleFavorite(vm.listState.value.contacts.first())

            assertFalse(vm.listState.value.contacts.first().isFavorite)
            assertNull(vm.listState.value.togglingFavoriteId)
            assertIs<ContactListError.ServiceMessage>(vm.listState.value.error)
        }
    }

    @Test
    fun toggleBlockedUpdatesLocalPreference() = runBlocking {
        withConnectedContactRuntime(listOf(chat(0x01, "Alice", isBlocked = false))) { _, _, service ->
            val vm = viewModel(service)
            vm.load()

            vm.toggleBlocked(vm.listState.value.contacts.first())

            assertTrue(vm.listState.value.contacts.first().isBlocked)
        }
    }

    @Test
    fun deleteContactRemovesFromDeviceAndHidesRow() = runBlocking {
        val contact = chat(0x01, "Alice")
        withConnectedContactRuntime(listOf(contact)) { _, link, service ->
            val vm = viewModel(service)
            vm.load()

            vm.deleteContact(vm.listState.value.contacts.first())

            assertTrue(link.sentFrames.any { it.firstOrNull()?.toInt()?.and(0xFF) == CMD_REMOVE_CONTACT })
            assertTrue(contact.id in vm.listState.value.pendingRemovalIds)
            assertTrue(
                vm.filteredContacts(vm.listState.value, referenceSeconds = NODE_LIST_REFERENCE_SECONDS).isEmpty(),
            )
            assertTrue(contact.id !in vm.listState.value.deletingIds)
        }
    }

    @Test
    fun deleteWhileDisconnectedSurfacesConnectError() = runTest {
        val vm = viewModel(service = null)
        vm.deleteContact(chat(0x01, "Ghost"))
        assertIs<ContactListError.ConnectToDelete>(vm.listState.value.error)
    }

    @Test
    fun offlineMutationsDoNotReachTheRadioOrStore() = runBlocking {
        val contact = chat(0x01, "Alice", isFavorite = false, isBlocked = false)
        withConnectedContactRuntime(listOf(contact)) { runtime, link, service ->
            val vm = viewModel(service, ListOptions(isConnected = false))
            vm.load()

            vm.toggleFavorite(vm.listState.value.contacts.first())
            vm.toggleBlocked(vm.listState.value.contacts.first())
            assertFalse(vm.listState.value.contacts.first().isFavorite)
            assertFalse(vm.listState.value.contacts.first().isBlocked)
            assertFalse(runtime.contactStore.fetchContact(contact.id)!!.isBlocked)
            assertNull(vm.listState.value.togglingFavoriteId)
            assertNull(vm.listState.value.error)

            vm.deleteContact(vm.listState.value.contacts.first())
            assertIs<ContactListError.ConnectToDelete>(vm.listState.value.error)
            assertTrue(link.sentFrames.none { it.firstOrNull()?.toInt()?.and(0xFF) == CMD_UPDATE_CONTACT })
            assertTrue(link.sentFrames.none { it.firstOrNull()?.toInt()?.and(0xFF) == CMD_REMOVE_CONTACT })
            assertTrue(contact.id !in vm.listState.value.pendingRemovalIds)
        }
    }

    @Test
    fun deleteClearsOrphanedLocalRowWhenContactMissingFromStoreLookup() = runBlocking {
        val contact = chat(0x01, "Alice")
        TestRustRuntime("mc1-list-orphan-").use { runtime ->
            runtime.seedContacts(contact)
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = null
            }
            val vm = viewModel(ContactService(store, now = { 0L }, engine = runtime.host))
            vm.load()

            vm.deleteContact(vm.listState.value.contacts.first())

            assertTrue(contact.id in vm.listState.value.pendingRemovalIds)
            assertNull(runtime.contactStore.fetchContact(contact.id))
            assertNull(vm.listState.value.error)
        }
    }

    @Test
    fun refreshBlockedWhenRadioNotReady() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { _, service ->
            val vm = viewModel(service, ListOptions(isReady = false))
            vm.refresh()
            assertIs<ContactListError.CannotRefresh>(vm.listState.value.error)
        }
    }

    @Test
    fun refreshSyncsFromDeviceAndReloads() = runBlocking {
        val syncedA = chat(0x01, "Synced")
        val syncedB = chat(0x02, "AlsoSynced")
        withConnectedContactRuntime(listOf(syncedA, syncedB)) { _, _, service ->
            val vm = viewModel(service, ListOptions(isReady = true))

            vm.refresh()

            assertEquals(setOf("Synced", "AlsoSynced"), vm.listState.value.contacts.mapTo(mutableSetOf()) { it.name })
            assertFalse(vm.listState.value.isSyncing)
        }
    }

    @Test
    fun sortOrderPersistsAndRestoresFromPreferenceStore() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val prefs = InMemoryPreferencesStore()
        val first = viewModel(service = null, ListOptions(sortOrderStore = prefs))
        first.setSortOrder(NodeSortOrder.DISTANCE)
        runCurrent()

        assertEquals(NodeSortOrder.DISTANCE, first.listState.value.sortOrder)
        assertEquals(NodeSortOrder.DISTANCE.raw, prefs.snapshot()[NodeSortOrder.SORT_ORDER_PREFERENCE_KEY])

        val restored = viewModel(service = null, ListOptions(sortOrderStore = prefs))
        runCurrent()
        assertEquals(NodeSortOrder.DISTANCE, restored.listState.value.sortOrder)
    }

    @Test
    fun localFiltersAndSortKeepRadioQuiet() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val prefs = InMemoryPreferencesStore()
        var serviceReads = 0
        val vm = ContactListScreenViewModel(
            contactServiceProvider = {
                serviceReads += 1
                error("contact service")
            },
            radioIdProvider = { error("radio") },
            isConnectedProvider = { false },
            isReadyProvider = { false },
            userLocationProvider = { null },
            inboundHops = { emptyMap() },
            sortOrderStore = prefs,
            listInvalidations = emptyFlow(),
            errorText = { LOCALIZED_ERROR },
        )
        runCurrent()
        vm.setSearchText("")
        vm.setSearchText("bob")
        vm.setSegment(NodeSegment.CONTACTS)
        vm.setSegment(NodeSegment.REPEATERS)
        vm.setSortOrder(NodeSortOrder.LAST_HEARD)
        vm.setSortOrder(NodeSortOrder.NAME)
        runCurrent()

        assertEquals(0, serviceReads)
        assertEquals("bob", vm.listState.value.searchText)
        assertEquals(NodeSegment.REPEATERS, vm.listState.value.segment)
        assertEquals(NodeSortOrder.NAME, vm.listState.value.sortOrder)
        assertEquals(mapOf(NodeSortOrder.SORT_ORDER_PREFERENCE_KEY to NodeSortOrder.NAME.raw), prefs.snapshot())
    }

    @Test
    fun emptyStateDerivedWhenSegmentHasNoMatches() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { _, service ->
            val vm = viewModel(service)
            vm.load()
            vm.setSegment(NodeSegment.REPEATERS)
            assertTrue(
                vm.filteredContacts(vm.listState.value, referenceSeconds = NODE_LIST_REFERENCE_SECONDS).isEmpty(),
            )
            assertTrue(vm.listState.value.hasLoadedOnce)
            assertFalse(vm.listState.value.isSearching)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListRowFaultTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun callersDeadlineDoesNotBecomeADeleteError() {
        val contact = chat(0x01, "Alice")
        runBlocking {
            withConnectedContactRuntime(
                contacts = listOf(contact),
                interceptor = { cmd, _ -> if (cmd == CMD_REMOVE_CONTACT) emptyList() else null },
            ) { _, _, service ->
                val vm = viewModel(service)
                vm.load()
                val loaded = vm.listState.value.contacts.first()

                withTimeoutOrNull(100L) { vm.deleteContact(loaded) }

                assertNull(vm.listState.value.error)
                assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
                assertTrue(loaded.id !in vm.listState.value.deletingIds)
            }
        }
    }

    @Test
    fun aDeleteThatNeverAcksIsATimeoutAndKeepsTheRow() {
        val contact = chat(0x01, "Alice")
        runBlocking {
            withConnectedContactRuntime(
                contacts = listOf(contact),
                interceptor = { cmd, _ -> if (cmd == CMD_REMOVE_CONTACT) emptyList() else null },
            ) { _, _, service ->
                val vm = viewModel(service)
                vm.load()
                val loaded = vm.listState.value.contacts.first()

                runTest {
                    vm.deleteContact(loaded)
                }

                assertIs<ContactListError.RemoveTimedOut>(vm.listState.value.error)
                assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
                assertTrue(loaded.id !in vm.listState.value.deletingIds)
                assertTrue(loaded.id !in vm.listState.value.pendingRemovalIds)
            }
        }
    }

    @Test
    fun aCancelledDeletePropagatesAndKeepsTheRow() = runBlocking {
        val contact = chat(0x01, "Alice")
        val entered = CompletableDeferred<Unit>()
        withConnectedContactRuntime(
            contacts = listOf(contact),
            interceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) {
                    entered.complete(Unit)
                    emptyList()
                } else {
                    null
                }
            },
        ) { _, _, service ->
            val vm = viewModel(service)
            vm.load()
            val loaded = vm.listState.value.contacts.first()
            var thrown: Throwable? = null
            val job = launch {
                try {
                    vm.deleteContact(loaded)
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            withTimeout(WAIT_TIMEOUT_MS) { entered.await() }
            job.cancel(CancellationException("superseded"))
            job.join()

            assertIs<CancellationException>(thrown)
            assertNull(vm.listState.value.error)
            assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
            assertTrue(loaded.id !in vm.listState.value.deletingIds)
            assertTrue(loaded.id !in vm.listState.value.pendingRemovalIds)
        }
    }

    @Test
    fun aDeleteFailureSurfacesAServiceMessageAndKeepsTheRow() = runBlocking {
        val contact = chat(0x01, "Alice")
        withConnectedContactRuntime(
            contacts = listOf(contact),
            interceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x05)) else null
            },
        ) { _, _, service ->
            val vm = viewModel(service)
            vm.load()

            vm.deleteContact(vm.listState.value.contacts.first())

            assertIs<ContactListError.ServiceMessage>(vm.listState.value.error)
            assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
            assertTrue(contact.id !in vm.listState.value.deletingIds)
        }
    }

    @Test
    fun aCancelledFavoritePropagatesAndClearsTheSpinner() = runBlocking {
        val contact = chat(0x01, "Alice", isFavorite = false)
        val entered = CompletableDeferred<Unit>()
        withConnectedContactRuntime(
            contacts = listOf(contact),
            interceptor = { cmd, _ ->
                if (cmd == CMD_UPDATE_CONTACT) {
                    entered.complete(Unit)
                    emptyList()
                } else {
                    null
                }
            },
        ) { _, _, service ->
            val vm = viewModel(service)
            vm.load()
            val loaded = vm.listState.value.contacts.first()
            var thrown: Throwable? = null
            val job = launch {
                try {
                    vm.toggleFavorite(loaded)
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            withTimeout(WAIT_TIMEOUT_MS) { entered.await() }
            job.cancel(CancellationException("superseded"))
            job.join()

            assertIs<CancellationException>(thrown)
            assertNull(vm.listState.value.togglingFavoriteId)
            assertNull(vm.listState.value.error)
            assertFalse(vm.listState.value.contacts.first().isFavorite)
        }
    }

    @Test
    fun anOrphanedDeleteFailureSurfacesAServiceMessageAndKeepsTheRow() = runBlocking {
        val contact = chat(0x01, "Alice")
        TestRustRuntime("mc1-orphan-err-").use { runtime ->
            runtime.seedContacts(contact)
            val failing = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = null
                override suspend fun deleteContact(id: Uuid) = error("db locked")
            }
            val vm = viewModel(ContactService(failing, now = { 0L }, engine = runtime.host))
            vm.load()

            vm.deleteContact(vm.listState.value.contacts.first())

            assertIs<ContactListError.ServiceMessage>(vm.listState.value.error)
            assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
            assertTrue(contact.id !in vm.listState.value.pendingRemovalIds)
            assertTrue(contact.id !in vm.listState.value.deletingIds)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ContactListLoadFaultTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aCancelledContactReadPropagatesAndClearsTheSpinner() = runBlocking {
        TestRustRuntime("mc1-load-cancel-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): Nothing = throw CancellationException("superseded")
            }
            val vm = viewModel(ContactService(store, now = { 0L }, engine = runtime.host))

            val cancelled = assertFailsWith<CancellationException> { vm.load() }

            assertEquals("superseded", cancelled.message)
            assertNull(vm.listState.value.error)
            assertFalse(vm.listState.value.isLoading)
            assertFalse(vm.listState.value.hasLoadedOnce)
        }
    }

    @Test
    fun aHopReadExceptionStillShowsTheContacts() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { _, service ->
            val vm = viewModel(service, ListOptions(inboundHopsBlock = { error("hops") }))

            vm.load()

            assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
            assertTrue(vm.listState.value.inboundHopByKey.isEmpty())
            assertNull(vm.listState.value.error)
            assertFalse(vm.listState.value.isLoading)
            assertTrue(vm.listState.value.hasLoadedOnce)
        }
    }

    @Test
    fun aCancelledHopReadPropagatesAndClearsTheSpinner() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { _, service ->
            val vm = viewModel(service, ListOptions(inboundHopsBlock = { throw CancellationException("superseded") }))

            val cancelled = assertFailsWith<CancellationException> { vm.load() }

            assertEquals("superseded", cancelled.message)
            assertNull(vm.listState.value.error)
            assertFalse(vm.listState.value.isLoading)
            assertTrue(vm.listState.value.contacts.isEmpty())
        }
    }

    @Test
    fun aRefreshExceptionReportsAServiceMessageAndClearsTheSpinner() = runBlocking {
        TestRustRuntime("mc1-refresh-err-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> = error("radio down")
            }
            val vm = viewModel(ContactService(store, now = { 0L }, engine = runtime.host), ListOptions(isReady = true))

            vm.refresh()

            assertIs<ContactListError.ServiceMessage>(vm.listState.value.error)
            assertFalse(vm.listState.value.isSyncing)
        }
    }

    @Test
    fun aCancelledRefreshPropagatesAndClearsTheSpinner() = runBlocking {
        withConnectedContactRuntime(emptyList()) { runtime, _, _ ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): Nothing = throw CancellationException("superseded")
            }
            val vm = viewModel(ContactService(store, now = { 0L }, engine = runtime.host), ListOptions(isReady = true))

            val cancelled = assertFailsWith<CancellationException> { vm.refresh() }

            assertEquals("superseded", cancelled.message)
            assertNull(vm.listState.value.error)
            assertFalse(vm.listState.value.isSyncing)
        }
    }

    @Test
    fun aContactReadExceptionStillReloadsTheNextInvalidation() = runBlocking {
        TestRustRuntime("mc1-inval-read-err-").use { runtime ->
            runtime.seedContacts(chat(0x01, "Alice"))
            var fetches = 0
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
                    fetches += 1
                    if (fetches == 2) error("db locked")
                    return runtime.contactStore.fetchContacts(radioID)
                }
            }
            val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
            val vm = viewModel(
                ContactService(store, now = { 0L }, engine = runtime.host),
                ListOptions(listInvalidations = invalidations),
            )
            try {
                vm.load()
                vm.bindListInvalidations()
                runtime.seedContacts(chat(0x02, "Bob"))

                invalidations.emit(Unit)
                invalidations.emit(Unit)
                withTimeout(WAIT_TIMEOUT_MS) {
                    vm.listState.first { it.contacts.size == 2 }
                }

                assertEquals(3, fetches)
                assertNull(vm.listState.value.error)
                assertEquals(listOf("Alice", "Bob"), vm.listState.value.contacts.map { it.name }.sorted())
                assertFalse(vm.listState.value.isLoading)
            } finally {
                vm.close()
            }
        }
    }

    @Test
    fun anInvalidationExceptionStillReloadsTheNextChange() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { runtime, service ->
            val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
            var reads = 0
            val vm = viewModel(
                service,
                ListOptions(
                    listInvalidations = invalidations,
                    radioIdOverride = {
                        reads += 1
                        if (reads == 2) error("room")
                        radio
                    },
                ),
            )
            try {
                vm.load()
                vm.bindListInvalidations()
                runtime.seedContacts(chat(0x02, "Bob"))

                invalidations.emit(Unit)
                invalidations.emit(Unit)
                withTimeout(WAIT_TIMEOUT_MS) {
                    vm.listState.first { it.contacts.size == 2 }
                }

                assertTrue(reads >= 3)
                assertEquals(listOf("Alice", "Bob"), vm.listState.value.contacts.map { it.name }.sorted())
                assertNull(vm.listState.value.error)
            } finally {
                vm.close()
            }
        }
    }

    @Test
    fun aCancelledInvalidationStopsLaterReloads() = runBlocking {
        withContactRuntime(chat(0x01, "Alice")) { runtime, service ->
            val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
            var reads = 0
            val vm = viewModel(
                service,
                ListOptions(
                    listInvalidations = invalidations,
                    radioIdOverride = {
                        reads += 1
                        if (reads == 2) throw CancellationException("superseded")
                        radio
                    },
                ),
            )
            try {
                vm.load()
                vm.bindListInvalidations()
                runtime.seedContacts(chat(0x02, "Bob"))

                invalidations.emit(Unit)
                invalidations.emit(Unit)

                assertEquals(2, reads)
                assertEquals(listOf("Alice"), vm.listState.value.contacts.map { it.name })
            } finally {
                vm.close()
            }
        }
    }
}

private val radio = DEFAULT_TEST_RADIO_ID

private fun chat(keyByte: Int, name: String, isFavorite: Boolean = false, isBlocked: Boolean = false) = testContactDto(
    id = Uuid.random(),
    radioID = radio,
    publicKey = ByteArray(32) { keyByte.toByte() },
    name = name,
    typeRawValue = ContactType.CHAT.raw,
    flags = if (isFavorite) 0x01 else 0x00,
    isFavorite = isFavorite,
    isBlocked = isBlocked,
)

private suspend fun TestRustRuntime.seedContacts(vararg contacts: ContactDto) {
    seedBackup(
        devices = listOf(testDeviceDto(radioID = radio)),
        contacts = contacts.toList(),
    )
}

private suspend fun withContactRuntime(
    vararg contacts: ContactDto,
    block: suspend (TestRustRuntime, ContactService) -> Unit,
) {
    TestRustRuntime("mc1-contact-list-").use { runtime ->
        if (contacts.isNotEmpty()) runtime.seedContacts(*contacts)
        val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
        block(runtime, service)
    }
}

private suspend fun withConnectedContactRuntime(
    contacts: List<ContactDto>,
    interceptor: (suspend (cmd: Int, frame: ByteArray) -> List<ByteArray>?)? = null,
    block: suspend (TestRustRuntime, TestMeshLink, ContactService) -> Unit,
) {
    val radioPk = ByteArray(32) { 0x55 }
    val device = testDeviceDto(radioID = radio, publicKey = radioPk, nodeName = "TestRadio")
    TestRustRuntime(prefix = "mc1-contact-connected-", initialDevices = listOf(device)).use { runtime ->
        if (contacts.isNotEmpty()) {
            runtime.seedBackup(devices = listOf(device), contacts = contacts)
        }
        val link = TestMeshLink(publicKey = radioPk, initialContacts = contacts).apply {
            commandInterceptor = interceptor
        }
        runtime.connectLink(link)
        val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
        block(runtime, link, service)
    }
}

private data class ListOptions(
    val isReady: Boolean = true,
    val isConnected: Boolean? = null,
    val inboundHops: Map<String, Int> = emptyMap(),
    val inboundHopsBlock: (suspend (Uuid) -> Map<String, Int>)? = null,
    val radioIdOverride: (() -> Uuid?)? = null,
    val sortOrderStore: InMemoryPreferencesStore? = null,
    val listInvalidations: Flow<Unit> = emptyFlow(),
    val errorText: (Throwable) -> String = { LOCALIZED_ERROR },
)

private fun viewModel(service: ContactService?, options: ListOptions = ListOptions()): ContactListScreenViewModel {
    val connected = options.isConnected ?: (service != null)
    return ContactListScreenViewModel(
        contactServiceProvider = { service },
        radioIdProvider = { options.radioIdOverride?.invoke() ?: if (service == null) null else radio },
        isConnectedProvider = { connected },
        isReadyProvider = { options.isReady },
        inboundHops = options.inboundHopsBlock ?: { options.inboundHops },
        sortOrderStore = options.sortOrderStore,
        listInvalidations = options.listInvalidations,
        errorText = options.errorText,
    )
}

private const val LOCALIZED_ERROR = "Localized error"
