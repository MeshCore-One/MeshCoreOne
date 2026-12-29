package one.meshcore.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.mcoimg.MCOImageChannelDraft
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.meshseq.ChannelRichDraft
import one.meshcore.meshseq.MeshSeqChannelDraft
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ComposerViewModelTest {
    private val radio = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val contact = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
    private val id = ChatConversationID.dm(radio, contact)

    private fun TestScope.composer(draftStore: DraftStore, maxBytes: Int = MAX, onSend: (String) -> Unit = {}) =
        ComposerViewModel(backgroundScope, ChatDraftEditors(draftStore, backgroundScope).editor(id), maxBytes, onSend)

    @Test
    fun requestFocusIncrementsAfterTheSheetDismissalDelay() = runTest {
        val vm = composer(DraftStore.create(InMemoryPreferencesStore()))
        assertEquals(0, vm.state.value.focusRequest)
        vm.requestFocus()
        assertEquals(0, vm.state.value.focusRequest)
        advanceTimeBy(ChatConstants.MESSAGE_ACTIONS_DISMISSAL_MS)
        runCurrent()
        assertEquals(1, vm.state.value.focusRequest)
    }

    @Test
    fun requestFocusNowIncrementsImmediately() = runTest {
        val vm = composer(DraftStore.create(InMemoryPreferencesStore()))
        vm.requestFocusNow()
        assertEquals(1, vm.state.value.focusRequest)
    }

    @Test
    fun closeCancelsPresentationWorkAndRetainsTheEditorDraft() = runTest {
        val drafts = DraftStore.create(InMemoryPreferencesStore())
        val sent = mutableListOf<String>()
        val vm = composer(drafts, onSend = sent::add)
        vm.setText("pending")
        vm.requestFocus()

        vm.close()
        advanceTimeBy(ComposerViewModel.DRAFT_SAVE_DEBOUNCE_MS + 1)
        runCurrent()
        vm.setText("late")
        vm.requestFocusNow()

        assertFalse(vm.send(isReady = true))
        assertEquals("pending", vm.state.value.text)
        assertEquals(0, vm.state.value.focusRequest)
        assertEquals("pending", drafts.draft(id))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun composerDraftAndBudgetControlsKeepRadioQuiet() = runTest {
        var wireCalls = 0
        val prefs = InMemoryPreferencesStore()
        val draftStore = DraftStore.create(prefs)
        val vm = composer(draftStore) { wireCalls += 1 }
        vm.updateMaxBytes(MAX)
        vm.setText("")
        vm.setText("unsaved")
        vm.flushDraft()
        vm.restoreDraft(quickReply = "On my way")
        advanceUntilIdle()

        assertEquals(0, wireCalls)
        assertEquals("On my way", vm.state.value.text)
        assertEquals("unsaved", draftStore.draft(id))
    }

    @Test
    fun insertSharedAppendsToLiveTextAndFocusesWithoutSending() = runTest {
        var sends = 0
        val vm = composer(DraftStore.create(InMemoryPreferencesStore()), onSend = { sends += 1 })
        vm.setText("hello")
        vm.setText("hello there")
        vm.insertShared("https://maps")
        assertEquals("hello there https://maps", vm.state.value.text)
        assertEquals(1, vm.state.value.focusRequest)
        assertEquals(0, sends)
    }

    @Test
    fun sendFiresTrimmedTextAndClearsTheField() = runTest {
        val sent = mutableListOf<String>()
        val vm = composer(DraftStore.create(InMemoryPreferencesStore())) { sent.add(it) }

        vm.setText("  hello world  ")
        assertTrue(vm.send(isReady = true))

        assertEquals(listOf("hello world"), sent)
        assertEquals("", vm.state.value.text)
    }

    @Test
    fun sendIsGatedByReadyEmptyAndOverLimit() = runTest {
        val sent = mutableListOf<String>()
        val vm = composer(DraftStore.create(InMemoryPreferencesStore()), maxBytes = 4) { sent.add(it) }

        vm.setText("hi")
        assertFalse(vm.send(isReady = false))

        vm.setText("   ")
        assertFalse(vm.send(isReady = true))

        vm.setText("😀😀")
        assertFalse(vm.send(isReady = true))

        assertTrue(sent.isEmpty())
    }

    @Test
    fun updateMaxBytesTightensTheLiveBudget() = runTest {
        val vm = composer(DraftStore.create(InMemoryPreferencesStore()), maxBytes = 20)
        vm.setText("hello")
        assertFalse(vm.state.value.isOverLimit)

        vm.updateMaxBytes(3)

        assertEquals(3, vm.state.value.maxBytes)
        assertTrue(vm.state.value.isOverLimit)
    }

    @Test
    fun cooldownBlocksSendForOneSecond() = runTest {
        val sent = mutableListOf<String>()
        val vm = composer(DraftStore.create(InMemoryPreferencesStore())) { sent.add(it) }

        vm.setText("first")
        assertTrue(vm.send(isReady = true))
        assertTrue(vm.state.value.isCoolingDown)

        vm.setText("second")
        assertFalse(vm.send(isReady = true))

        advanceTimeBy(ComposerViewModel.SEND_COOLDOWN_MS + 1)
        runCurrent()
        assertFalse(vm.state.value.isCoolingDown)
        assertTrue(vm.state.value.canSend(isReady = true))
        assertTrue(vm.send(isReady = true))

        assertEquals(listOf("first", "second"), sent)
    }

    @Test
    fun draftPersistsOnlyAfterTheDebounceWindow() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        val vm = composer(draftStore)

        vm.setText("draft text")
        assertNull(draftStore.draft(id))

        advanceTimeBy(ComposerViewModel.DRAFT_SAVE_DEBOUNCE_MS - 1)
        runCurrent()
        assertNull(draftStore.draft(id))

        advanceTimeBy(2)
        runCurrent()
        assertEquals("draft text", draftStore.draft(id))
    }

    @Test
    fun aSecondEditCancelsThePriorPendingDraftWrite() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        val vm = composer(draftStore)

        vm.setText("first")
        advanceTimeBy(200)
        runCurrent()
        vm.setText("second")

        advanceTimeBy(400)
        runCurrent()
        assertNull(draftStore.draft(id))

        advanceTimeBy(200)
        runCurrent()
        assertEquals("second", draftStore.draft(id))
    }

    @Test
    fun flushPersistsTheCurrentDraftImmediately() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        val vm = composer(draftStore)

        vm.setText("unsaved")
        vm.flushDraft()

        assertEquals("unsaved", draftStore.draft(id))
    }

    @Test
    fun sendClearsThePersistedDraft() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        val vm = composer(draftStore)

        vm.setText("hello")
        advanceTimeBy(ComposerViewModel.DRAFT_SAVE_DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("hello", draftStore.draft(id))

        vm.send(isReady = true)
        runCurrent()
        advanceUntilIdle()
        assertNull(draftStore.draft(id))
    }

    @Test
    fun restoreQuickReplyWinsOverTheDiskDraft() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        draftStore.setDraft("disk", id)
        val vm = composer(draftStore)

        vm.restoreDraft(quickReply = "reply")

        assertEquals("reply", vm.state.value.text)
    }

    @Test
    fun restoreAppliesTheDiskDraftWhenTheFieldIsEmpty() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        draftStore.setDraft("disk", id)
        val vm = composer(draftStore)

        vm.restoreDraft(quickReply = null)

        assertEquals("disk", vm.state.value.text)
    }

    @Test
    fun restoreLeavesInProgressTextAlone() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        draftStore.setDraft("disk", id)
        val vm = composer(draftStore)

        vm.setText("typing")
        vm.restoreDraft(quickReply = null)

        assertEquals("typing", vm.state.value.text)
    }

    @Test
    fun channelComposerEvaluatesRichDraftsAndUpdatesBudgetFlagsOffThread() = runTest {
        val channelId = ChatConversationID.channel(radio, Uuid.normalized("C0000000-0000-0000-0000-000000000001"))
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sent = mutableListOf<String>()
        val vm = ComposerViewModel(
            scope = this,
            draftEditor = ChatDraftEditors(draftStore, backgroundScope).editor(channelId),
            maxBytes = 120,
            onSend = sent::add,
            isChannel = true,
            senderNameByteCount = 5,
            supportsChannelData = true,
            computeDispatcher = dispatcher,
        )
        try {
            val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
            val im4 = MCOImageCodec.encodeRaster(
                image = (MCOImageCodec.content("im3:g/5WjAL`NA") as one.meshcore.mcoimg.MCOImageContent.Raster).image,
                transport = one.meshcore.mcoimg.MCOImageRasterTransport.CHANNEL_DATA,
                nonce = 0,
            ).text

            vm.setText(ringtone)
            advanceUntilIdle()
            assertTrue(vm.channelRichDraft.value is ChannelRichDraft.MeshSeq)
            assertTrue(vm.state.value.suppressCharacterCount)
            assertEquals(true, vm.state.value.externalBudgetCanSend)
            assertTrue(vm.state.value.canSend(isReady = true))

            vm.setText(im4)
            vm.updateChannelBudget(maxBytes = 120, senderNameByteCount = 5, supportsChannelData = false)
            advanceUntilIdle()
            val mcoDraft = (vm.channelRichDraft.value as? ChannelRichDraft.McoImage)?.draft
            assertTrue(mcoDraft is MCOImageChannelDraft.RequiresChannelDataFirmware)
            assertFalse(vm.state.value.canSend(isReady = true))

            vm.setText("plain")
            advanceUntilIdle()
            assertNull(vm.channelRichDraft.value)
            assertFalse(vm.state.value.suppressCharacterCount)
            assertNull(vm.state.value.externalBudgetCanSend)
            assertTrue(vm.send(isReady = true))
            assertEquals(listOf("plain"), sent)
        } finally {
            vm.close()
        }
    }

    @Test
    fun dmComposerUsesUnicastMeshSeqBudgetOverRawByteCount() = runTest {
        val draftStore = DraftStore.create(InMemoryPreferencesStore())
        val dispatcher = StandardTestDispatcher(testScheduler)
        val vm = ComposerViewModel(
            scope = this,
            draftEditor = ChatDraftEditors(draftStore, backgroundScope).editor(id),
            maxBytes = 27,
            onSend = {},
            isChannel = false,
            computeDispatcher = dispatcher,
        )
        try {
            val padded = "\uFEFF  sq1:#fKAyc7W0pXd1Em&+\"uJPY\"  "
            assertTrue(padded.encodeToByteArray().size > 27)

            vm.setText(padded)
            advanceUntilIdle()
            assertNull(vm.channelRichDraft.value)
            assertEquals(true, vm.state.value.externalBudgetCanSend)
            assertTrue(vm.state.value.suppressCharacterCount)
            assertTrue(vm.state.value.canSend(isReady = true))

            vm.updateMaxBytes(10)
            advanceUntilIdle()
            assertEquals(false, vm.state.value.externalBudgetCanSend)
            assertFalse(vm.state.value.canSend(isReady = true))

            assertTrue(MeshSeqChannelDraft.Oversized(10, 5).isOverLimit)
        } finally {
            vm.close()
        }
    }

    private companion object {
        const val MAX = 150
    }
}
