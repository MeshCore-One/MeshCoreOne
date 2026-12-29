package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DraftStoreTest {
    private val radio = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val contact = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
    private val channel1 = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
    private val channel2 = Uuid.normalized("C0000000-0000-0000-0000-000000000002")
    private val channel3 = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
    private val channel4 = Uuid.normalized("C0000000-0000-0000-0000-000000000004")

    private fun dm(r: Uuid = radio, c: Uuid = contact) = ChatConversationID.dm(r, c)

    private fun channel(r: Uuid = radio, id: Uuid = channel1) = ChatConversationID.channel(r, id)

    @Test
    fun persistFaultKeepsTheInMemoryDraft() = runTest {
        val warnings = mutableListOf<String>()
        val prefs = failingPrefs { error("datastore down") }
        val store = DraftStore.create(prefs, warnings::add)
        val id = dm()

        store.setDraft("hello", id)

        assertEquals("hello", store.draft(id))
        assertEquals(listOf("Draft persist failed: datastore down"), warnings)
        assertNull(DraftStore.create(prefs).draft(id))
    }

    @Test
    fun aCancelledPersistPropagates() = runTest {
        val cancelled = CancellationException("stopped")
        val warnings = mutableListOf<String>()
        val store = DraftStore.create(failingPrefs { throw cancelled }, warnings::add)
        val thrown = assertFailsWith<CancellationException> {
            store.setDraft("hello", dm())
        }
        assertSame(cancelled, thrown)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun setDraftDraftClearRoundTrip() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val id = dm()

        assertNull(store.draft(id))

        store.setDraft("hello", id)
        assertEquals("hello", store.draft(id))

        store.clearDraft(id)
        assertNull(store.draft(id))
    }

    @Test
    fun draftSurvivesANewStoreOnTheSamePrefs() = runTest {
        val prefs = InMemoryPreferencesStore()
        val id = dm()

        DraftStore.create(prefs).setDraft("persisted", id)

        assertEquals("persisted", DraftStore.create(prefs).draft(id))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun loadingReturnsBeforeDiskAndDraftReadsAwaitTheSharedLoad() = runTest {
        val backing = InMemoryPreferencesStore()
        val id = dm()
        DraftStore.create(backing).setDraft("persisted", id)
        val readStarted = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        val gated = object : PreferencesStore by backing {
            override suspend fun getString(key: String): String? {
                readStarted.complete(Unit)
                releaseRead.await()
                return backing.getString(key)
            }
        }

        val store = DraftStore.loading(gated, backgroundScope)
        runCurrent()
        assertTrue(readStarted.isCompleted)
        val read = async { store.draft(id) }
        runCurrent()
        assertFalse(read.isCompleted)

        releaseRead.complete(Unit)
        assertEquals("persisted", read.await())
    }

    @Test
    fun whitespaceOnlyInputRemovesTheEntry() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val id = dm()

        store.setDraft("real", id)
        assertEquals("real", store.draft(id))

        store.setDraft("   \n\t ", id)
        assertNull(store.draft(id))
    }

    @Test
    fun nonEmptyDraftWithTrailingNewlineIsStoredVerbatim() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val id = dm()

        store.setDraft("hi\n", id)
        assertEquals("hi\n", store.draft(id))
    }

    @Test
    fun draftToApplyReturnsTheDraftWhenTheFieldIsEmpty() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val id = dm()
        store.setDraft("saved", id)

        assertEquals("saved", store.draftToApply(currentText = "", id = id))
    }

    @Test
    fun draftToApplyReturnsNullWhenTheFieldHasText() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val id = dm()
        store.setDraft("saved", id)

        assertNull(store.draftToApply(currentText = "typing", id = id))
    }

    @Test
    fun draftToApplyReturnsNullWhenNoDraftExists() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())

        assertNull(store.draftToApply(currentText = "", id = dm()))
    }

    @Test
    fun dmAndChannelDraftsAtMatchingIdentifiersDoNotCollide() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val dmID = dm()
        val channelID = channel(id = contact)

        store.setDraft("dm-text", dmID)
        store.setDraft("channel-text", channelID)

        assertEquals("dm-text", store.draft(dmID))
        assertEquals("channel-text", store.draft(channelID))
    }

    @Test
    fun sameChannelIdOnDifferentRadiosIsIsolated() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val radioA = Uuid.normalized("00000000-0000-0000-0000-00000000000A")
        val radioB = Uuid.normalized("00000000-0000-0000-0000-00000000000B")

        store.setDraft("a", channel(radioA, channel1))
        store.setDraft("b", channel(radioB, channel1))

        assertEquals("a", store.draft(channel(radioA, channel1)))
        assertEquals("b", store.draft(channel(radioB, channel1)))
    }

    @Test
    fun clearDraftPersistsTheDeletionAcrossAFreshStore() = runTest {
        val prefs = InMemoryPreferencesStore()
        val id = dm()

        val first = DraftStore.create(prefs)
        first.setDraft("persisted", id)
        first.clearDraft(id)

        assertNull(DraftStore.create(prefs).draft(id))
    }

    @Test
    fun whitespaceClearPersistsTheDeletionAcrossAFreshStore() = runTest {
        val prefs = InMemoryPreferencesStore()
        val id = dm()

        val first = DraftStore.create(prefs)
        first.setDraft("persisted", id)
        first.setDraft("   \n ", id)

        assertNull(DraftStore.create(prefs).draft(id))
    }

    @Test
    fun clearDraftOnANeverSetIdIsANoOp() = runTest {
        val prefs = InMemoryPreferencesStore()
        val id = channel(id = channel4)

        val store = DraftStore.create(prefs)
        store.clearDraft(id)
        assertNull(store.draft(id))

        assertNull(DraftStore.create(prefs).draft(id))
    }

    @Test
    fun clearChannelDraftsClearsTheGivenChannelsAndPersists() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = DraftStore.create(prefs)

        store.setDraft("one", channel(id = channel1))
        store.setDraft("two", channel(id = channel2))
        store.setDraft("keep", channel(id = channel3))

        store.clearChannelDrafts(radioID = radio, channelIDs = setOf(channel1, channel2))

        assertNull(store.draft(channel(id = channel1)))
        assertNull(store.draft(channel(id = channel2)))
        assertEquals("keep", store.draft(channel(id = channel3)))

        val reloaded = DraftStore.create(prefs)
        assertNull(reloaded.draft(channel(id = channel1)))
        assertEquals("keep", reloaded.draft(channel(id = channel3)))
    }

    @Test
    fun clearChannelDraftsAcrossRadiosLeavesDmDraftsIntact() = runTest {
        val store = DraftStore.create(InMemoryPreferencesStore())
        val radioA = Uuid.normalized("00000000-0000-0000-0000-00000000000A")
        val radioB = Uuid.normalized("00000000-0000-0000-0000-00000000000B")

        store.setDraft("a1", channel(radioA, channel1))
        store.setDraft("b1", channel(radioB, channel1))
        store.setDraft("dm", dm(radioA, contact))

        store.clearChannelDrafts(channelsByRadio = mapOf(radioA to setOf(channel1), radioB to setOf(channel1)))

        assertNull(store.draft(channel(radioA, channel1)))
        assertNull(store.draft(channel(radioB, channel1)))
        assertEquals("dm", store.draft(dm(radioA, contact)))
    }

    @Test
    fun transientGetStringFailureDuringLoadingLogsWarningAndKeepsStoreUsable() = runTest {
        val warnings = mutableListOf<String>()
        val backing = InMemoryPreferencesStore()
        var failReads = true
        val flaky = object : PreferencesStore by backing {
            override suspend fun getString(key: String): String? {
                if (failReads) error("read failed")
                return backing.getString(key)
            }
        }
        val store = DraftStore.loading(flaky, backgroundScope, warnings::add)
        val id = dm()

        assertNull(store.draft(id))
        assertEquals(listOf("Draft load failed: read failed"), warnings)

        failReads = false
        store.setDraft("recovered", id)
        assertEquals("recovered", store.draft(id))
    }

    private fun failingPrefs(fail: () -> Nothing): PreferencesStore =
        object : PreferencesStore by InMemoryPreferencesStore() {
            override suspend fun putString(key: String, value: String) {
                fail()
            }
        }
}
