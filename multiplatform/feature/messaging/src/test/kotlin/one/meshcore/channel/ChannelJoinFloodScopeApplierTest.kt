package one.meshcore.channel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ChannelDto
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.PersistentLogger
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testMessageDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChannelFloodScopeDeviceInputsTest {
    @Test
    fun fromDevicePassesThroughRegionsAndDefaultName() {
        val inputs = ChannelFloodScopeDeviceInputs.fromDevice(
            knownRegions = listOf("EU868", "US915"),
            defaultFloodScopeName = "EU868",
            firmwareVersion = 12,
        )
        assertEquals(listOf("EU868", "US915"), inputs.knownRegions)
        assertEquals("EU868", inputs.defaultFloodScopeName)
    }

    @Test
    fun fromDeviceNullsBecomeEmptyRegionsAndNullDefault() {
        val inputs = ChannelFloodScopeDeviceInputs.fromDevice(
            knownRegions = null,
            defaultFloodScopeName = null,
            firmwareVersion = null,
        )
        assertEquals(emptyList(), inputs.knownRegions)
        assertNull(inputs.defaultFloodScopeName)
        assertFalse(inputs.supportsUnscopedFloodSend)
    }

    @Test
    fun supportsUnscopedFloodSendGatesOnFirmwareVersion() {
        assertTrue(
            ChannelFloodScopeDeviceInputs.fromDevice(null, null, firmwareVersion = 12).supportsUnscopedFloodSend,
        )
        assertFalse(
            ChannelFloodScopeDeviceInputs.fromDevice(null, null, firmwareVersion = 11).supportsUnscopedFloodSend,
        )
    }
}

class ChannelFloodScopePickerTest {
    @Test
    fun a_device_default_adds_a_use_default_row_and_all_regions_writes_all_regions() {
        val items = ChannelFloodScopePicker.items(
            selected = ChannelFloodScope.Inherit,
            deviceDefaultFloodScopeName = "US",
            knownRegions = listOf("US", "EU"),
        )
        assertEquals(RegionLabelKind.UseDefault("US"), items[0].labelKind)
        assertEquals(ChannelFloodScope.Inherit, items[0].scope)
        assertTrue(items[0].isSelected)

        assertEquals(RegionLabelKind.AllRegions, items[1].labelKind)
        assertEquals(ChannelFloodScope.AllRegions, items[1].scope)

        assertEquals(ChannelFloodScope.Region("EU"), items[2].scope)
        assertEquals(ChannelFloodScope.Region("US"), items[3].scope)
    }

    @Test
    fun regions_are_name_sorted_within_each_group() {
        val items = ChannelFloodScopePicker.items(
            selected = ChannelFloodScope.Inherit,
            deviceDefaultFloodScopeName = null,
            knownRegions = listOf("Zulu", "alpha", "Mike", "\$zeta", "\$ops"),
        )

        assertEquals(
            listOf(
                RegionLabelKind.AllRegions,
                RegionLabelKind.Named("Mike"),
                RegionLabelKind.Named("Zulu"),
                RegionLabelKind.Named("alpha"),
                RegionLabelKind.Named("\$ops"),
                RegionLabelKind.Named("\$zeta"),
            ),
            items.map { it.labelKind },
        )
    }

    @Test
    fun private_regions_follow_the_public_ones_and_cannot_be_picked() {
        val items = ChannelFloodScopePicker.items(
            selected = ChannelFloodScope.Inherit,
            deviceDefaultFloodScopeName = null,
            knownRegions = listOf("\$ops", "EU"),
        )

        assertEquals(ChannelFloodScope.Region("EU"), items[1].scope)
        assertEquals(RegionLabelKind.Named("\$ops"), items[2].labelKind)
        assertNull(items[2].scope)
    }

    @Test
    fun without_a_default_all_regions_collapses_to_inherit_and_there_is_no_use_default_row() {
        val items = ChannelFloodScopePicker.items(
            selected = ChannelFloodScope.Inherit,
            deviceDefaultFloodScopeName = "",
            knownRegions = emptyList(),
        )
        assertEquals(RegionLabelKind.AllRegions, items.single().labelKind)
        assertEquals(ChannelFloodScope.Inherit, items.single().scope)
        assertTrue(items.single().isSelected)
    }

    @Test
    fun the_current_label_names_the_scope_in_force() {
        assertNull(
            ChannelFloodScopePicker.currentLabel(
                selected = ChannelFloodScope.Inherit,
                deviceDefaultFloodScopeName = null,
                knownRegions = emptyList(),
            ),
        )
        assertEquals(
            RegionLabelKind.UseDefault("US"),
            ChannelFloodScopePicker.currentLabel(
                selected = ChannelFloodScope.Inherit,
                deviceDefaultFloodScopeName = "US",
                knownRegions = listOf("US"),
            ),
        )
        assertEquals(
            RegionLabelKind.AllRegions,
            ChannelFloodScopePicker.currentLabel(
                selected = ChannelFloodScope.Inherit,
                deviceDefaultFloodScopeName = "",
                knownRegions = listOf("US"),
            ),
        )
        assertEquals(
            RegionLabelKind.Named("EU"),
            ChannelFloodScopePicker.currentLabel(
                selected = ChannelFloodScope.Region("EU"),
                deviceDefaultFloodScopeName = "US",
                knownRegions = listOf("US", "EU"),
            ),
        )
    }
}

class ChannelFloodScopeResolverTest {
    @Test
    fun inheritWithDeviceDefaultResolvesToRegionOfDefault() {
        val resolved = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.Inherit,
            deviceDefaultFloodScopeName = "Germany",
            supportsUnscopedFloodSend = true,
        )
        assertEquals(ResolvedFloodScope.Scope(FloodScope.Region("Germany")), resolved)
    }

    @Test
    fun inheritWithNoDeviceDefaultResolvesToDisabled() {
        val resolved = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.Inherit,
            deviceDefaultFloodScopeName = null,
            supportsUnscopedFloodSend = true,
        )
        assertEquals(ResolvedFloodScope.Scope(FloodScope.Disabled), resolved)
    }

    @Test
    fun inheritWithEmptyDefaultTreatsItAsNoDefault() {
        val resolved = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.Inherit,
            deviceDefaultFloodScopeName = "",
            supportsUnscopedFloodSend = true,
        )
        assertEquals(ResolvedFloodScope.Scope(FloodScope.Disabled), resolved)
    }

    @Test
    fun allRegionsOnV12PlusResolvesToUnscoped() {
        val withDefault = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.AllRegions,
            deviceDefaultFloodScopeName = "Germany",
            supportsUnscopedFloodSend = true,
        )
        val withoutDefault = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.AllRegions,
            deviceDefaultFloodScopeName = null,
            supportsUnscopedFloodSend = true,
        )
        assertEquals(ResolvedFloodScope.Unscoped, withDefault)
        assertEquals(ResolvedFloodScope.Unscoped, withoutDefault)
    }

    @Test
    fun allRegionsOnOlderFirmwareFallsBackToDisabled() {
        val withDefault = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.AllRegions,
            deviceDefaultFloodScopeName = "Germany",
            supportsUnscopedFloodSend = false,
        )
        val withoutDefault = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.AllRegions,
            deviceDefaultFloodScopeName = null,
            supportsUnscopedFloodSend = false,
        )
        assertEquals(ResolvedFloodScope.Scope(FloodScope.Disabled), withDefault)
        assertEquals(ResolvedFloodScope.Scope(FloodScope.Disabled), withoutDefault)
    }

    @Test
    fun regionResolvesToThatRegionRegardlessOfDefaultOrCapability() {
        val withDefault = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.Region("France"),
            deviceDefaultFloodScopeName = "Germany",
            supportsUnscopedFloodSend = true,
        )
        val withoutCapability = ChannelFloodScopeResolver.resolve(
            channelFloodScope = ChannelFloodScope.Region("France"),
            deviceDefaultFloodScopeName = null,
            supportsUnscopedFloodSend = false,
        )
        assertEquals(ResolvedFloodScope.Scope(FloodScope.Region("France")), withDefault)
        assertEquals(ResolvedFloodScope.Scope(FloodScope.Region("France")), withoutCapability)
    }
}

class ChannelInfoControllerTest {
    private val radioId = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val channel: ChannelDto = testChannelDto(
        id = Uuid.random(),
        radioID = radioId,
        slotIndex = 2,
        name = "Ops",
        notificationLevel = NotificationLevel.ALL,
        isPinned = false,
    )

    private class Recorder {
        val notificationLevels = mutableListOf<NotificationLevel>()
        val pins = mutableListOf<Boolean>()
        val floodScopes = mutableListOf<ChannelFloodScope>()
        val clearedNotifications = mutableListOf<Uuid>()
        var failFloodScope = false
    }

    private fun controller(
        targetChannel: ChannelDto = channel,
        service: ChannelService? = null,
        activeRadioId: Uuid? = radioId,
        recorder: Recorder,
        isRadioReady: () -> Boolean = { true },
    ) = ChannelInfoController(
        targetChannel,
        ChannelInfoController.Dependencies(
            channelService = { service },
            radioId = { activeRadioId },
            persistNotificationLevel = { _, level -> recorder.notificationLevels += level },
            persistPinned = { _, fav -> recorder.pins += fav },
            persistFloodScope = { _, scope ->
                if (recorder.failFloodScope) error("persist failed")
                recorder.floodScopes += scope
            },
            clearChannelNotifications = { channelID, _ -> recorder.clearedNotifications += channelID },
            isRadioReady = isRadioReady,
        ),
    )

    @Test
    fun delete_clears_the_slot_on_the_radio_and_reports_completion() = runBlocking {
        val pk = ByteArray(32) { 0x71 }
        val link = TestMeshLink(
            publicKey = pk,
            initialChannels = mapOf(
                0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
                2 to ("Ops" to ByteArray(16) { 0x22 }),
            ),
        )
        TestRustRuntime("mc1-ch-info-del-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = radioId, publicKey = pk)))
            val activeRadio = runtime.connectLink(link)
            val store = RustConversationListStore(runtime.hostProvider)
            val service = ChannelService(runtime.host, store)
            val syncedChannel = checkNotNull(service.getChannelBySlot(activeRadio, 2))
            val recorder = Recorder()
            val controller = controller(
                targetChannel = syncedChannel,
                service = service,
                activeRadioId = activeRadio,
                recorder = recorder,
            )

            var deleted = false
            controller.delete { deleted = true }

            assertTrue(deleted)
            val clearFrame = link.sentFrames.last { it.size == 50 && (it[0].toInt() and 0xFF) == CMD_SET_CHANNEL }
            assertEquals(2, clearFrame[1].toInt() and 0xFF)
            assertTrue(clearFrame.copyOfRange(2, 50).all { it == 0.toByte() })
            assertEquals(listOf(syncedChannel.id), recorder.clearedNotifications)
        }
    }

    @Test
    fun clear_messages_deletes_the_slots_messages_and_reports_completion() = runBlocking {
        val pk = ByteArray(32) { 0x72 }
        TestRustRuntime("mc1-ch-info-clr-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = pk)),
                channels = listOf(channel),
                messages = listOf(
                    testMessageDto(
                        radioID = radioId,
                        channelID = channel.id,
                        status = one.meshcore.model.MessageStatus.CHANNEL_SENT,
                        text = "msg",
                    ),
                ),
            )
            val store = RustConversationListStore(runtime.hostProvider)
            val service = ChannelService(runtime.host, store)
            val recorder = Recorder()
            val controller = controller(service = service, activeRadioId = radioId, recorder = recorder)

            var cleared = false
            controller.clearMessages { cleared = true }

            assertTrue(cleared)
            assertTrue(
                RustChatThreadStore({ radioId }, runtime.hostProvider)
                    .fetchChannelMessages(radioId, channel.id, 10, 0).isEmpty(),
            )
            assertEquals(listOf(channel.id), recorder.clearedNotifications)
        }
    }

    @Test
    fun clearAndDeleteWhileDisconnectedKeepRadioQuiet() = runTest {
        var calls = 0
        val controller = ChannelInfoController(
            channel,
            ChannelInfoController.Dependencies(
                channelService = { null },
                radioId = { null },
                persistNotificationLevel = { _, _ -> error("notification".also { calls += 1 }) },
                persistPinned = { _, _ -> error("pinned".also { calls += 1 }) },
                persistFloodScope = { _, _ -> error("flood".also { calls += 1 }) },
                clearChannelNotifications = { _, _ -> error("notifications".also { calls += 1 }) },
                isRadioReady = { error("ready".also { calls += 1 }) },
            ),
        )
        var completed = false
        controller.clearMessages { completed = true }
        assertEquals(ChannelActionError.NoDeviceConnected, controller.state.value.error)
        controller.delete { completed = true }
        assertEquals(ChannelActionError.NoDeviceConnected, controller.state.value.error)
        assertFalse(completed)
        assertEquals(0, calls)
    }

    @Test
    fun notification_level_and_pinned_write_through_optimistically() = runTest {
        val recorder = Recorder()
        val controller = controller(recorder = recorder)

        controller.setNotificationLevel(NotificationLevel.MUTED)
        assertEquals(NotificationLevel.MUTED, controller.state.value.notificationLevel)
        assertEquals(listOf(NotificationLevel.MUTED), recorder.notificationLevels)

        controller.setPinned(true)
        assertTrue(controller.state.value.isPinned)
        assertEquals(listOf(true), recorder.pins)
    }

    @Test
    fun pinWritesWhileDisconnectedAndNotificationDoesNot() = runTest {
        val recorder = Recorder()
        val controller = controller(recorder = recorder, isRadioReady = { false })

        controller.setNotificationLevel(NotificationLevel.MUTED)
        controller.setPinned(true)

        assertEquals(NotificationLevel.ALL, controller.state.value.notificationLevel)
        assertTrue(controller.state.value.isPinned)
        assertTrue(recorder.notificationLevels.isEmpty())
        assertEquals(listOf(true), recorder.pins)
    }

    @Test
    fun a_failed_flood_scope_write_rolls_the_selection_back() = runTest {
        val recorder = Recorder().apply { failFloodScope = true }
        val controller = controller(recorder = recorder)

        controller.selectFloodScope(ChannelFloodScope.AllRegions)

        assertEquals(ChannelFloodScope.Inherit, controller.state.value.floodScope)
        assertFalse(recorder.floodScopes.contains(ChannelFloodScope.AllRegions))
    }

    private companion object {
        const val CMD_SET_CHANNEL = 0x20
    }
}

class ChannelJoinFloodScopeApplierTest {
    private val channel = testChannelDto(
        id = Uuid.random(),
        radioID = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"),
        slotIndex = 1,
        name = "Ops",
    )

    @Test
    fun preferred_flood_scope_maps_a_non_empty_region_to_region_and_ignores_empty() {
        assertEquals(ChannelFloodScope.Region("emea"), ChannelJoinFloodScopeApplier.preferredFloodScope("emea"))
        assertNull(ChannelJoinFloodScopeApplier.preferredFloodScope(""))
        assertNull(ChannelJoinFloodScopeApplier.preferredFloodScope(null))
    }

    @Test
    fun preferred_flood_scope_ignores_a_whitespace_only_region() {
        assertNull(ChannelJoinFloodScopeApplier.preferredFloodScope("  "))
    }

    @Test
    fun preferred_flood_scope_trims_a_padded_region_name() {
        assertEquals(
            ChannelFloodScope.Region("testregion"),
            ChannelJoinFloodScopeApplier.preferredFloodScope("  testregion  "),
        )
    }

    @Test
    fun applies_the_region_and_returns_the_updated_channel() = runTest {
        var written: Pair<Uuid, ChannelFloodScope>? = null
        val result = ChannelJoinFloodScopeApplier.applyIfNeeded(channel, "emea") { id, scope -> written = id to scope }

        assertEquals(channel.id to ChannelFloodScope.Region("emea"), written)
        assertEquals(ChannelFloodScope.Region("emea"), result.floodScope)
    }

    @Test
    fun a_missing_region_writes_nothing_and_returns_the_channel_unchanged() = runTest {
        var called = false
        val result = ChannelJoinFloodScopeApplier.applyIfNeeded(channel, null) { _, _ -> called = true }

        assertTrue(!called)
        assertEquals(ChannelFloodScope.Inherit, result.floodScope)
    }

    @Test
    fun a_failed_write_is_swallowed_and_the_channel_is_returned_unchanged() = runTest {
        val result = ChannelJoinFloodScopeApplier.applyIfNeeded(channel, "emea") { _, _ ->
            error("persist failed")
        }

        assertEquals(ChannelFloodScope.Inherit, result.floodScope)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun a_failed_write_records_the_ios_persist_dump() = runTest(UnconfinedTestDispatcher()) {
        val recorded = mutableListOf<DebugLogEntryDto>()
        val result = ChannelJoinFloodScopeApplier.applyIfNeeded(
            channel,
            "emea",
            PersistentLogger(
                scope = this,
                category = "ChannelJoinFloodScopeApplier",
                record = { recorded += it },
            ),
        ) { _, _ -> error("persist failed") }

        assertEquals(ChannelFloodScope.Inherit, result.floodScope)
        val line = recorded.single { it.message.contains(FAILED_PERSIST_CHANNEL_FLOOD_AFTER_JOIN) }
        assertEquals(DebugLogLevel.ERROR, line.level)
        assertTrue(line.message.contains("persist failed"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun a_cancelled_write_propagates_without_a_persist_dump() = runTest(UnconfinedTestDispatcher()) {
        val recorded = mutableListOf<DebugLogEntryDto>()
        val cancelled = CancellationException("left")
        val thrown = assertFailsWith<CancellationException> {
            ChannelJoinFloodScopeApplier.applyIfNeeded(
                channel,
                "emea",
                persistLogger(recorded),
            ) { _, _ -> throw cancelled }
        }

        assertSame(cancelled, thrown)
        assertEquals(emptyList(), recorded)
    }

    private fun TestScope.persistLogger(recorded: MutableList<DebugLogEntryDto>): PersistentLogger = PersistentLogger(
        scope = this,
        category = "ChannelJoinFloodScopeApplier",
        record = { recorded += it },
    )
}
