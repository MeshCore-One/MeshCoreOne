package one.meshcore.rust

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.AppBackupError
import one.meshcore.connection.WifiSettingsSupport
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.contact.events
import one.meshcore.contact.updateContactAvatar
import one.meshcore.di.ListInvalidationBus
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.NotificationCoordinatorEdges
import one.meshcore.notification.UnreadCounts
import one.meshcore.remotenode.RemoteNodeEvent
import one.meshcore.remotenode.startSessionKeepAlive
import one.meshcore.rust.backup.toBackupError
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiChannelId
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rustffi.PublicKey
import one.meshcore.settings.RadioWifiState
import one.meshcore.settings.RadioWifiStateStore
import one.meshcore.settings.SettingsServiceError
import one.meshcore.settings.toSettingsServiceError
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.CoordinateField
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.IdentityReceiptFailure
import uniffi.mc1_app.OpError
import uniffi.mc1_app.PushEvent
import uniffi.mc1_app.RadioField
import uniffi.mc1_app.SyncPhaseStatus
import uniffi.mc1_app.SyncResult
import uniffi.mc1_ffi.FfiConversationTarget
import uniffi.mc1_ffi.FfiDeadlineUpdate
import uniffi.mc1_ffi.FfiEventBatch
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiScopedInvalidation
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RustHostServicesLifecycleTest {
    @Test
    fun offlineMutationsBeforeConnectAndAfterDisconnectNotifyBusAndBadgeOncePerEpoch() = runTest {
        TestRustRuntime("mc1-host-offline-").use { rt ->
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val bus = ListInvalidationBus()
            val badgeQueries = AtomicInteger(0)
            val notifications = NotificationCoordinator(
                poster = null,
                activeConversation = ActiveConversationState(),
                scope = serviceScope,
                now = { 1_700_000_000.0 },
                edges = NotificationCoordinatorEdges(
                    unreadCounts = {
                        badgeQueries.incrementAndGet()
                        UnreadCounts.Zero
                    },
                ),
            )
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
                notificationCoordinator = notifications,
                listInvalidationBus = bus,
            )
            val conversationInvalidations = AtomicInteger(0)
            val busJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                bus.conversationInvalidations.collect { conversationInvalidations.incrementAndGet() }
            }
            try {
                suspend fun waitUntil(predicate: () -> Boolean) = withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        while (!predicate()) delay(5)
                    }
                }

                val radioId = Uuid.random()
                val channelId = Uuid.random()
                rt.host.runBlockingWrite {
                    it.clearConversation(
                        radioId.toFfiRadioId(),
                        FfiConversationTarget.Channel(channelId.toFfiChannelId()),
                        rt.host.currentClock(),
                    )
                }
                waitUntil { conversationInvalidations.get() >= 1 && badgeQueries.get() >= 1 }
                val invBeforeConnect = conversationInvalidations.get()
                val badgesBeforeConnect = badgeQueries.get()
                assertEquals(1, invBeforeConnect)
                assertEquals(1, badgesBeforeConnect)

                services.activateSession(
                    ConnectedRadioIdentity(
                        radioId = radioId,
                        selfPublicKey = ByteArray(32) { 0x11 },
                        selfNodeName = "HostNode",
                    ),
                )
                services.deactivateSession()

                rt.host.runBlockingWrite {
                    it.clearConversation(
                        radioId.toFfiRadioId(),
                        FfiConversationTarget.Channel(channelId.toFfiChannelId()),
                        rt.host.currentClock(),
                    )
                }
                waitUntil {
                    conversationInvalidations.get() > invBeforeConnect &&
                        badgeQueries.get() > badgesBeforeConnect
                }
                assertEquals(invBeforeConnect + 1, conversationInvalidations.get())
                assertEquals(badgesBeforeConnect + 1, badgeQueries.get())
            } finally {
                busJob.cancel()
                services.close()
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun reconnectKeepsRxLogAndContactEventCollectorsAliveWithoutResubscription() = runTest {
        TestRustRuntime("mc1-host-reconnect-").use { rt ->
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
            )
            val rxEvents = mutableListOf<String>()
            val contactEvents = mutableListOf<ContactServiceEvent>()
            var rxCompleted = false
            var contactCompleted = false
            val rxAfterReconnect = CompletableDeferred<Unit>()
            val contactAfterReconnect = CompletableDeferred<Unit>()

            val rxJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                services.rxLogEvents.collect {
                    rxEvents += it.packetHash
                    if (rxEvents.size >= 2) rxAfterReconnect.complete(Unit)
                }
                rxCompleted = true
            }
            val contactJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                services.contactService.events().collect {
                    contactEvents += it
                    if (contactEvents.size >= 2) contactAfterReconnect.complete(Unit)
                }
                contactCompleted = true
            }
            try {
                val link = TestMeshLink(publicKey = ByteArray(32) { 0x44 }, nodeName = "ReconnectRadio")
                val radioId = rt.connectLink(link)
                val gen = checkNotNull(rt.host.connectionState.value.generationOrNull)
                val identity = ConnectedRadioIdentity(
                    radioId = radioId,
                    selfPublicKey = ByteArray(32) { 0x44 },
                    selfNodeName = "ReconnectRadio",
                )
                services.activateSession(identity)

                val frame1 = byteArrayOf(0x88.toByte(), 24, (-70).toByte(), 0x15, 0, 0x01, 0x02, 0x03, 0x04)
                rt.host.runBlockingWrite { it.inboundFrame(gen, frame1, rt.host.currentClock()) }
                services.contactService.eventsFlow.emit(ContactServiceEvent.NodeDeleted)
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        while (rxEvents.isEmpty() || contactEvents.isEmpty()) delay(5)
                    }
                }

                services.deactivateSession()
                services.activateSession(identity)

                val frame2 = byteArrayOf(0x88.toByte(), 24, (-70).toByte(), 0x15, 0, 0x05, 0x06, 0x07, 0x08)
                rt.host.runBlockingWrite { it.inboundFrame(gen, frame2, rt.host.currentClock()) }
                services.contactService.eventsFlow.emit(ContactServiceEvent.NodeDeleted)

                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        rxAfterReconnect.await()
                        contactAfterReconnect.await()
                    }
                }
                assertTrue(!rxCompleted, "rxLogEvents collector must remain alive across reconnect")
                assertTrue(!contactCompleted, "contactService.events() collector must remain alive across reconnect")
            } finally {
                rxJob.cancel()
                contactJob.cancel()
                services.close()
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun ffiExceptionDirectMappingPreservesDetailsAndRestrictsSettingsServiceError() {
        val invalidArg = FfiException.InvalidArgument("bad frequency 123").toMeshBridgeException()
        assertEquals(BridgeErrorCode.INVALID_INPUT, invalidArg.code)
        assertEquals("bad frequency 123", invalidArg.detail)

        val invalidState = FfiException.InvalidState("radio not synced").toMeshBridgeException()
        assertEquals(BridgeErrorCode.INVALID_RESPONSE, invalidState.code)
        assertEquals("radio not synced", invalidState.detail)

        val tooLong = FfiException.MessageTooLong(max = 165u, actual = 180u).toMeshBridgeException()
        assertEquals(BridgeErrorCode.DATA_TOO_LARGE, tooLong.code)
        assertEquals(165, tooLong.dataTooLargeMax)
        assertEquals(180, tooLong.dataTooLargeActual)

        assertEquals(
            BridgeErrorCode.FEATURE_DISABLED,
            FfiException.ChannelDataUnsupported().toMeshBridgeException().code,
        )
        assertEquals(
            BridgeErrorCode.SIGNING_FAILED,
            FfiException.Crypto("bad key").toMeshBridgeException().code,
        )
        assertEquals(
            BridgeErrorCode.SESSION_NOT_STARTED,
            FfiException.Session("missing session").toMeshBridgeException().code,
        )
        assertEquals(
            BridgeErrorCode.TRANSPORT_SEND_FAILED,
            FfiException.Io("broken pipe").toMeshBridgeException().code,
        )

        val diskFull = FfiException.DiskFull().toMeshBridgeException()
        assertEquals(BridgeErrorCode.COMMAND_FAILED, diskFull.code)
        assertEquals("Disk full", diskFull.detail)

        val radioConnected = FfiException.RadioConnected().toMeshBridgeException()
        assertEquals(BridgeErrorCode.COMMAND_FAILED, radioConnected.code)
        assertTrue(radioConnected.detail.isNotBlank())

        assertIs<AppBackupError.DiskFull>(FfiException.DiskFull().toBackupError())

        val genericLocked = FfiException.DeviceLocked().toException()
        assertIs<MeshBridgeException>(genericLocked)
        assertEquals(BridgeErrorCode.DEVICE_LOCKED, genericLocked.code)

        assertIs<SettingsServiceError.DeviceLocked>(FfiException.DeviceLocked().toSettingsServiceError())

        val allVariants = listOf(
            FfiException.InvalidArgument("bad arg"),
            FfiException.InvalidState("bad state"),
            FfiException.MessageTooLong(max = 165u, actual = 180u),
            FfiException.ChannelDataUnsupported(),
            FfiException.NotConnected(),
            FfiException.RadioConnected(),
            FfiException.DeviceLocked(),
            FfiException.Closed(),
            FfiException.Cancelled(),
            FfiException.NotFound("missing row"),
            FfiException.Storage("sqlite busy"),
            FfiException.DiskFull(),
            FfiException.BackgroundDrainTimeout(activeReaders = 3u),
            FfiException.UnsupportedSchemaVersion(found = 9, maxSupported = 7),
            FfiException.RadioErasePending(),
            FfiException.Crypto("bad key"),
            FfiException.BackupFileTooLarge(actualBytes = 60uL, maxBytes = 50uL),
            FfiException.BackupDecompressedTooLarge(maxBytes = 512uL),
            FfiException.BackupUnsupportedVersion(found = 4L, maxSupported = 2L),
            FfiException.BackupCorruptedManifest(),
            FfiException.BackupInvalidFile("corrupt header"),
            FfiException.Backup("export failed"),
            FfiException.Session("missing session"),
            FfiException.Keygen("max attempts"),
            FfiException.KeygenInvalidPrefix("invalid hex prefix"),
            FfiException.KeygenReservedPrefix("reserved prefix 00"),
            FfiException.Io("broken pipe"),
            FfiException.Op(OpError.Timeout),
        )
        val reflectionMarkers = listOf(
            "detail=",
            "activeReaders=",
            "actualBytes=",
            "maxBytes=",
            "found=",
            "maxSupported=",
            "error=",
            "FfiException",
        )
        for (variant in allVariants) {
            val detail = variant.toMeshBridgeException().detail
            assertTrue(detail.isNotBlank(), "detail must not be blank for ${variant::class.simpleName}")
            for (marker in reflectionMarkers) {
                assertFalse(
                    detail.contains(marker),
                    "detail leaked reflection marker '$marker' for ${variant::class.simpleName}: $detail",
                )
            }
        }

        assertIs<AppBackupError.DeviceLocked>(FfiException.DeviceLocked().toBackupError())
        assertIs<AppBackupError.RadioErasePending>(FfiException.RadioErasePending().toBackupError())
        val backupDetail = assertIs<IllegalStateException>(FfiException.Backup("io boom").toBackupError())
        assertEquals("io boom", backupDetail.message)
        val storageFallback = assertIs<IllegalStateException>(FfiException.Storage("sqlite locked").toBackupError())
        assertEquals("sqlite locked", storageFallback.message)
        val drainFallback = assertIs<IllegalStateException>(
            FfiException.BackgroundDrainTimeout(activeReaders = 2u).toBackupError(),
        )
        assertEquals(
            FfiException.BackgroundDrainTimeout(activeReaders = 2u).toMeshBridgeException().detail,
            drainFallback.message,
        )
    }

    @Test
    fun deactivateSessionAndCloseClearRadioWifiStateStoreSession() = runTest {
        TestRustRuntime("mc1-host-wifi-clear-").use { rt ->
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val wifiStore = RadioWifiStateStore()
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
                radioWifiStateStore = wifiStore,
            )
            val radioId = Uuid.random()
            val identity = ConnectedRadioIdentity(
                radioId = radioId,
                selfPublicKey = ByteArray(32) { 0x22 },
                selfNodeName = "WifiResetRadio",
            )

            fun seedWifiSession() {
                assertTrue(wifiStore.adopt(radioId))
                wifiStore.readPending = true
                wifiStore.statusConfirmed = true
                wifiStore.networkConfirmed = true
                wifiStore.credentialsConfirmed = true
                wifiStore.editorCredentialsLoaded = true
                wifiStore.loadedSsid = "Field"
                wifiStore.loadedPassword = "secret"
                wifiStore.onEngineRadioWifiChanged(radioId, rebootPending = true)
                wifiStore.mutableState.value = RadioWifiState(
                    support = WifiSettingsSupport.SUPPORTED,
                    statusConnected = true,
                    ipAddress = "192.0.2.8",
                    networkName = "Field",
                    wifiEnabled = true,
                    rebootPending = true,
                )
            }

            fun assertWifiSessionCleared() {
                assertNull(wifiStore.adoptedRadioId)
                assertFalse(wifiStore.isConfirmedFor(radioId))
                assertFalse(wifiStore.readPending)
                assertFalse(wifiStore.statusConfirmed)
                assertFalse(wifiStore.networkConfirmed)
                assertFalse(wifiStore.credentialsConfirmed)
                assertFalse(wifiStore.editorCredentialsLoaded)
                assertEquals("", wifiStore.loadedSsid)
                assertEquals("", wifiStore.loadedPassword)
                assertEquals(RadioWifiState(), wifiStore.state.value)
                val facts = wifiStore.linkFacts(radioId, isReady = true)
                assertEquals(WifiSettingsSupport.UNKNOWN, facts.support)
                assertFalse(facts.associated)
                assertNull(facts.ipAddress)
                assertFalse(facts.isCurrent(radioId))
                assertTrue(wifiStore.isEngineRebootPending(radioId))
            }

            try {
                services.activateSession(identity)
                seedWifiSession()
                val seededFacts = wifiStore.linkFacts(radioId, isReady = true)
                assertTrue(wifiStore.isConfirmedFor(radioId))
                assertEquals(WifiSettingsSupport.SUPPORTED, seededFacts.support)
                assertTrue(seededFacts.associated)
                assertEquals("192.0.2.8", seededFacts.ipAddress)

                services.deactivateSession()
                assertWifiSessionCleared()

                services.activateSession(identity)
                seedWifiSession()
                assertTrue(wifiStore.isConfirmedFor(radioId))
            } finally {
                services.close()
                serviceScope.cancel()
            }
            assertWifiSessionCleared()
        }
    }

    @Test
    fun dirtyEpochJobSurvivesTransientFfiExceptionAndContinuesRefreshing() = runTest {
        TestRustRuntime("mc1-host-dirty-survive-").use { rt ->
            val uncaughtErrors = mutableListOf<Throwable>()
            val serviceScope = CoroutineScope(
                SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                    synchronized(uncaughtErrors) { uncaughtErrors += error }
                },
            )
            val bus = ListInvalidationBus()
            val badgeAttempts = AtomicInteger(0)
            val badgeSuccesses = AtomicInteger(0)
            val notifications = NotificationCoordinator(
                poster = null,
                activeConversation = ActiveConversationState(),
                scope = serviceScope,
                now = { 1_700_000_000.0 },
                edges = NotificationCoordinatorEdges(
                    unreadCounts = {
                        if (badgeAttempts.incrementAndGet() == 1) {
                            throw FfiException.DeviceLocked()
                        }
                        badgeSuccesses.incrementAndGet()
                        UnreadCounts.Zero
                    },
                ),
            )
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
                notificationCoordinator = notifications,
                listInvalidationBus = bus,
            )
            val conversationInvalidations = AtomicInteger(0)
            val busJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                bus.conversationInvalidations.collect { conversationInvalidations.incrementAndGet() }
            }
            try {
                suspend fun waitUntil(predicate: () -> Boolean) = withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        while (!predicate()) delay(5)
                    }
                }
                val radioId = Uuid.random()
                val channelId = Uuid.random()
                rt.host.runBlockingWrite {
                    it.clearConversation(
                        radioId.toFfiRadioId(),
                        FfiConversationTarget.Channel(channelId.toFfiChannelId()),
                        rt.host.currentClock(),
                    )
                }
                waitUntil { badgeAttempts.get() >= 1 && conversationInvalidations.get() >= 1 }
                assertEquals(0, badgeSuccesses.get(), "Positive witness: first badge update must fail")

                rt.host.runBlockingWrite {
                    it.clearConversation(
                        radioId.toFfiRadioId(),
                        FfiConversationTarget.Channel(channelId.toFfiChannelId()),
                        rt.host.currentClock(),
                    )
                }
                waitUntil { badgeSuccesses.get() >= 1 && conversationInvalidations.get() >= 2 }
                assertEquals(2, badgeAttempts.get())
                assertEquals(1, badgeSuccesses.get())
            } finally {
                busJob.cancel()
                services.close()
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun syncCompletedReadsLiveReadyStateEvenWhenHostConnectedBeforeServicesCreated() = runTest {
        TestRustRuntime("mc1-host-ready-preexisting-").use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x66 }, nodeName = "PreReadyRadio")
            val radioId = rt.connectLink(link)
            assertIs<EngineConnectionState.Ready>(rt.host.connectionState.value)

            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val syncedCount = AtomicInteger(0)
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
                onDeviceSynced = { syncedCount.incrementAndGet() },
            )
            try {
                services.activateSession(
                    ConnectedRadioIdentity(
                        radioId = radioId,
                        selfPublicKey = ByteArray(32) { 0x66 },
                        selfNodeName = "PreReadyRadio",
                    ),
                )
                services.dispatchRustEvent(
                    PushEvent.SyncCompleted(
                        radioId = radioId.toFfiRadioId(),
                        result = SyncResult(
                            contacts = SyncPhaseStatus.CLEAN,
                            channels = SyncPhaseStatus.CLEAN,
                            messages = SyncPhaseStatus.CLEAN,
                            failedChannelIndices = ByteArray(0),
                        ),
                    ),
                )
                assertEquals(1, syncedCount.get())

                rt.host.close()
                assertIs<EngineConnectionState.Disconnected>(rt.host.connectionState.value)
            } finally {
                services.close()
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun opErrorMappingProducesReadableMessagesWithoutKotlinClassLeaks() {
        val allOpErrors = listOf(
            OpError.NotConnected to BridgeErrorCode.NOT_CONNECTED,
            OpError.ConnectionLost to BridgeErrorCode.CONNECTION_LOST,
            OpError.DeviceLocked to BridgeErrorCode.DEVICE_LOCKED,
            OpError.Cancelled to BridgeErrorCode.CANCELLED,
            OpError.Timeout to BridgeErrorCode.TIMEOUT,
            OpError.Busy to BridgeErrorCode.COMMAND_FAILED,
            OpError.InvalidInput to BridgeErrorCode.INVALID_INPUT,
            OpError.InvalidResponse to BridgeErrorCode.INVALID_RESPONSE,
            OpError.ParseError to BridgeErrorCode.PARSE_ERROR,
            OpError.FeatureDisabled to BridgeErrorCode.FEATURE_DISABLED,
            OpError.PowerOffUnsupported to BridgeErrorCode.FEATURE_DISABLED,
            OpError.WriteRejected to BridgeErrorCode.TRANSPORT_SEND_FAILED,
            OpError.WriteFailed to BridgeErrorCode.TRANSPORT_SEND_FAILED,
            OpError.DeviceError(code = 6u) to BridgeErrorCode.DEVICE_ERROR,
            OpError.DataTooLarge(max = 100u, len = 120u) to BridgeErrorCode.DATA_TOO_LARGE,
            OpError.StorageError("disk busy") to BridgeErrorCode.COMMAND_FAILED,
            OpError.SessionNotFound to BridgeErrorCode.SESSION_NOT_STARTED,
            OpError.ContactNotFound to BridgeErrorCode.CONTACT_NOT_FOUND,
            OpError.ChannelNotSlotted to BridgeErrorCode.INVALID_INPUT,
            OpError.PermissionDenied to BridgeErrorCode.COMMAND_FAILED,
            OpError.InvalidPasswordLength to BridgeErrorCode.INVALID_INPUT,
            OpError.PasswordNotFound to BridgeErrorCode.COMMAND_FAILED,
            OpError.MessageTooLong to BridgeErrorCode.DATA_TOO_LARGE,
            OpError.RadioContactsFull to BridgeErrorCode.COMMAND_FAILED,
            OpError.LoginFailed("bad secret") to BridgeErrorCode.COMMAND_FAILED,
            OpError.FloodRouted to BridgeErrorCode.COMMAND_FAILED,
            OpError.Preempted(afterHandOff = true) to BridgeErrorCode.PREEMPTED,
            OpError.InvalidSensorSetting to BridgeErrorCode.INVALID_INPUT,
            OpError.SensorSettingRejected to BridgeErrorCode.COMMAND_FAILED,
            OpError.SensorOutcomeUnknown to BridgeErrorCode.INVALID_RESPONSE,
            OpError.RemoveFromWatchlistBeforeUnfavorite to BridgeErrorCode.INVALID_INPUT,
            OpError.VirtualLocalCliNotAllowed to BridgeErrorCode.INVALID_INPUT,
            OpError.RadioCliRejected("unknown cmd") to BridgeErrorCode.COMMAND_FAILED,
            OpError.InvalidChannelSecret(index = 1u, hexLength = 10u) to BridgeErrorCode.INVALID_INPUT,
            OpError.InvalidContactPublicKey(name = "Alice") to BridgeErrorCode.INVALID_INPUT,
            OpError.InvalidPathHashMode(name = "Bob", mode = 9u) to BridgeErrorCode.INVALID_INPUT,
            OpError.InvalidPrivateKey(hexLength = 12u) to BridgeErrorCode.INVALID_INPUT,
            OpError.InvalidRadioSettings(RadioField.FREQUENCY) to BridgeErrorCode.INVALID_INPUT,
            OpError.NoAvailableChannelSlot(name = "Ops") to BridgeErrorCode.COMMAND_FAILED,
            OpError.InvalidCoordinate(CoordinateField.ContactLatitude("Alice")) to BridgeErrorCode.INVALID_INPUT,
            OpError.InvalidOutPath(name = "Relay") to BridgeErrorCode.INVALID_INPUT,
            OpError.ContactCapacityExceeded(needed = 5u, available = 2u) to BridgeErrorCode.COMMAND_FAILED,
            OpError.IdentityImportFailed(IdentityReceiptFailure.StaleSource) to BridgeErrorCode.COMMAND_FAILED,
        )
        for ((error, expectedCode) in allOpErrors) {
            val mapped = error.toMeshBridgeException()
            assertEquals(expectedCode, mapped.code, "unexpected BridgeErrorCode for ${error::class.simpleName}")
            assertTrue(mapped.detail.isNotBlank(), "detail must not be blank for ${error::class.simpleName}")
            assertFalse(
                mapped.detail.contains("uniffi.mc1_app.OpError$"),
                "detail leaked Kotlin class name for ${error::class.simpleName}: ${mapped.detail}",
            )
            assertFalse(
                mapped.detail.contains("OpError@"),
                "detail leaked object toString for ${error::class.simpleName}: ${mapped.detail}",
            )
        }
        assertEquals("Contact not found", OpError.ContactNotFound.toMeshBridgeException().detail)
        assertEquals("Radio contact table is full", OpError.RadioContactsFull.toMeshBridgeException().detail)
        assertEquals("Password not found", OpError.PasswordNotFound.toMeshBridgeException().detail)
    }

    @Test
    fun roomMembershipRemovedAndDisconnectedUpdateEmitSessionStateAndClearMatchingKeepAlive() = runTest {
        TestRustRuntime("mc1-host-room-cleanup-").use { rt ->
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
            )
            val observed = mutableListOf<RemoteNodeEvent>()
            val collectJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                services.remoteNodeService.events.collect { observed += it }
            }
            try {
                val roomA = Uuid.random()
                val roomB = Uuid.random()
                val unrelated = Uuid.random()

                services.remoteNodeService.startSessionKeepAlive(roomA, ByteArray(32) { 0x0A })
                assertEquals(roomA, services.remoteNodeService.activeKeepAliveSessionId)

                services.dispatchRustEvent(PushEvent.RoomMembershipRemoved(roomA.toFfiBytes()))
                assertNull(services.remoteNodeService.activeKeepAliveSessionId)

                services.remoteNodeService.startSessionKeepAlive(roomB, ByteArray(32) { 0x0B })
                services.dispatchRustEvent(
                    PushEvent.RoomMembershipUpdated(
                        roomMembershipId = unrelated.toFfiBytes(),
                        isConnected = false,
                        permissionLevel = 0u,
                    ),
                )
                assertEquals(roomB, services.remoteNodeService.activeKeepAliveSessionId)

                services.dispatchRustEvent(
                    PushEvent.RoomMembershipUpdated(
                        roomMembershipId = roomB.toFfiBytes(),
                        isConnected = false,
                        permissionLevel = 0u,
                    ),
                )
                assertNull(services.remoteNodeService.activeKeepAliveSessionId)

                assertEquals(
                    listOf<RemoteNodeEvent>(
                        RemoteNodeEvent.SessionStateChanged(roomA, isConnected = false),
                        RemoteNodeEvent.SessionStateChanged(unrelated, isConnected = false),
                        RemoteNodeEvent.SessionStateChanged(roomB, isConnected = false),
                    ),
                    observed,
                )
            } finally {
                collectJob.cancel()
                services.close()
                serviceScope.cancel()
            }
        }
    }

    @Test
    fun contactMutationAndAdvertTriggerSingleDeduplicatedContactUiReload() = runTest {
        val radioId = Uuid.random()
        val contactId = Uuid.random()
        val contactKey = ByteArray(32) { 0x5A }
        TestRustRuntime("mc1-host-contact-reload-dedup-").use { rt ->
            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x11 })),
                contacts = listOf(
                    testContactDto(id = contactId, radioID = radioId, publicKey = contactKey, name = "Alpha"),
                ),
            )
            val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val bus = ListInvalidationBus()
            val services = RustHostServices(
                host = rt.host,
                runtime = HostServicesRuntime(
                    scope = serviceScope,
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
                listInvalidationBus = bus,
            )
            val reloadCount = AtomicInteger(0)
            val reloadJob = serviceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                collectContactUiReloads(services.contactService, bus.contactInvalidations) {
                    reloadCount.incrementAndGet()
                }
            }
            try {
                services.activateSession(
                    ConnectedRadioIdentity(
                        radioId = radioId,
                        selfPublicKey = ByteArray(32) { 0x11 },
                        selfNodeName = "Host",
                    ),
                )
                services.contactService.updateContactAvatar(contactId, byteArrayOf(0x01, 0x02))
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        while (reloadCount.get() < 1) delay(5)
                    }
                    delay(50)
                }
                assertEquals(1, reloadCount.get())

                rt.host.eventObserver.onEvents(
                    FfiEventBatch(
                        transportControl = emptyList(),
                        deadlineUpdate = FfiDeadlineUpdate.Unchanged,
                        events = listOf(
                            PushEvent.ContactAdvertisementApplied(
                                radioId = radioId.toFfiRadioId(),
                                publicKey = PublicKey.fromBytes(contactKey),
                            ),
                        ),
                        rxPulses = emptyList(),
                        rxLogEntries = emptyList(),
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(
                                radioId = radioId.toFfiRadioId(),
                                dirtyScopesBits = DirtyScopeBits.CONTACTS.toUByte(),
                            ),
                        ),
                        changedConversations = emptyList(),
                        changedConversationsOverflowed = false,
                        droppedDirtyScopesBits = 0u,
                    ),
                )
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        while (reloadCount.get() < 2) delay(5)
                    }
                    delay(50)
                }
                assertEquals(2, reloadCount.get())
            } finally {
                reloadJob.cancel()
                services.close()
                serviceScope.cancel()
            }
        }
    }
}
