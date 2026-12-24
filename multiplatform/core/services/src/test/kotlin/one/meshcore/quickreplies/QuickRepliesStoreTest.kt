package one.meshcore.quickreplies

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.backupUserDefaultsDto
import one.meshcore.backup.restoreInto
import one.meshcore.backup.toFfi
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class QuickRepliesStoreTest {
    @Test
    fun freshInstallServesDefaultsWithoutWritingPreferences() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = QuickRepliesStore(prefs, backgroundScope)
        runCurrent()

        val state = store.state.value
        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES, state.templates)
        assertEquals(QuickReplyPathFormat.DEFAULT, state.pathFormat)
        assertTrue(state.pathFormat.uppercaseHex)
        assertEquals(3, state.messageReplyTemplates.size)
        assertEquals(listOf("test"), state.standaloneTemplates.map { it.plainText })
        assertTrue(state.standaloneTokens.isEmpty())
        assertNull(prefs.getString(PersistenceKeys.QUICK_REPLIES_PREFERENCES))
    }

    @Test
    fun mutationsPersistAndSurviveReinitialization() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = QuickRepliesStore(prefs, backgroundScope)
        runCurrent()

        val customReply = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.MESSAGE_REPLY,
            segments = listOf(QuickReplySegment.Text("copy "), QuickReplySegment.Token(QuickReplyToken.SNR)),
        )
        val plainReply = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.MESSAGE_REPLY,
            segments = listOf(QuickReplySegment.Text("roger")),
        )
        val customStandalone = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = listOf(QuickReplySegment.Text("net check "), QuickReplySegment.Token(QuickReplyToken.TIME)),
        )
        store.add(customReply)
        store.add(plainReply)
        store.add(customStandalone)
        store.updatePathFormat {
            it.copy(separator = QuickReplyPathSeparator.ARROW, uppercaseHex = false)
        }
        runCurrent()

        val current = store.state.value
        assertTrue(customReply in current.messageReplyTemplates)
        assertTrue(plainReply in current.messageReplyTemplates)
        assertFalse(plainReply in current.standaloneTemplates)
        assertTrue(customStandalone in current.standaloneTemplates)
        assertTrue(QuickReplyToken.TIME in current.standaloneTokens)

        val reloaded = QuickRepliesStore(prefs, backgroundScope)
        runCurrent()
        assertEquals(current.templates, reloaded.state.value.templates)
        assertEquals(QuickReplyPathSeparator.ARROW, reloaded.state.value.pathFormat.separator)
        assertFalse(reloaded.state.value.pathFormat.uppercaseHex)
        assertTrue(plainReply in reloaded.state.value.messageReplyTemplates)
        assertTrue(customStandalone in reloaded.state.value.standaloneTemplates)
        assertTrue(QuickReplyToken.TIME in reloaded.state.value.standaloneTokens)
    }

    @Test
    fun restoreDefaultsPersistsExplicitDefaultsAndResistsBackupOverwrite() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = QuickRepliesStore(prefs, backgroundScope)
        runCurrent()

        store.add(QuickReplyTemplate(segments = listOf(QuickReplySegment.Text("custom"))))
        store.restoreDefaults()
        runCurrent()

        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES, store.state.value.templates)
        assertEquals(QuickReplyPathFormat.DEFAULT, store.state.value.pathFormat)
        assertNotNull(prefs.getString(PersistenceKeys.QUICK_REPLIES_PREFERENCES))

        val backup = backupUserDefaultsDto(
            quickRepliesPreferences = QuickRepliesPreferences(
                templates = listOf(QuickReplyTemplate(segments = listOf(QuickReplySegment.Text("stale")))),
                pathFormat = QuickReplyPathFormat(
                    separator = QuickReplyPathSeparator.SPACE,
                    uppercaseHex = false,
                    zeroHopStyle = QuickReplyZeroHopStyle.ZERO_HOP,
                ),
            ).toFfi(),
        )
        val written = backup.restoreInto(prefs) {}
        runCurrent()

        assertFalse(PersistenceKeys.QUICK_REPLIES_PREFERENCES in written)
        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES, store.state.value.templates)
        assertEquals(QuickReplyPathFormat.DEFAULT, store.state.value.pathFormat)
    }

    @Test
    fun unmodifiedAckSignalTemplateIsMigratedWhileEditedCopyIsKept() = runTest {
        val legacyFormat = QuickReplyPathFormat(
            separator = QuickReplyPathSeparator.SPACE,
            uppercaseHex = false,
            zeroHopStyle = QuickReplyZeroHopStyle.ZERO_HOP,
        )
        val legacy = QuickReplyTemplate(
            id = QuickRepliesPreferences.ACK_SIGNAL_TEMPLATE_ID,
            kind = QuickReplyTemplateKind.MESSAGE_REPLY,
            segments = QuickRepliesPreferences.LEGACY_ACK_SIGNAL_SEGMENTS,
        )
        val legacyTemplates = QuickRepliesPreferences.DEFAULT_TEMPLATES.toMutableList()
        legacyTemplates[1] = legacy
        val legacyPrefs = QuickRepliesPreferences(templates = legacyTemplates, pathFormat = legacyFormat)

        val prefs = InMemoryPreferencesStore(
            mapOf(PersistenceKeys.QUICK_REPLIES_PREFERENCES to legacyPrefs.encodeJson()),
        )
        val store = QuickRepliesStore(prefs, backgroundScope)
        runCurrent()

        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES, store.state.value.templates)
        assertEquals(legacyFormat, store.state.value.pathFormat)
        val savedRaw = prefs.getString(PersistenceKeys.QUICK_REPLIES_PREFERENCES)
        assertNotNull(savedRaw)
        val savedDecoded = QuickRepliesPreferences.decodeJson(savedRaw)
        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES, savedDecoded.templates)
        assertEquals(legacyFormat, savedDecoded.pathFormat)

        val edited = QuickReplyTemplate(
            id = legacy.id,
            kind = QuickReplyTemplateKind.MESSAGE_REPLY,
            segments = listOf(
                QuickReplySegment.Text("ack "),
                QuickReplySegment.Token(QuickReplyToken.PATH),
                QuickReplySegment.Text(" now"),
            ),
        )
        val editedTemplates = QuickRepliesPreferences.DEFAULT_TEMPLATES.toMutableList()
        editedTemplates[1] = edited
        val editedFormat = QuickReplyPathFormat(
            separator = QuickReplyPathSeparator.ARROW,
            uppercaseHex = false,
            zeroHopStyle = QuickReplyZeroHopStyle.DIRECT,
        )
        val editedPrefs = QuickRepliesPreferences(templates = editedTemplates, pathFormat = editedFormat)
        prefs.putString(PersistenceKeys.QUICK_REPLIES_PREFERENCES, editedPrefs.encodeJson())
        runCurrent()

        assertEquals(editedTemplates, store.state.value.templates)
        assertEquals(editedFormat, store.state.value.pathFormat)
    }

    @Test
    fun reorderingWithinMessageRepliesPreservesStandaloneOrder() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = QuickRepliesStore(prefs, backgroundScope)
        runCurrent()
        val initialStandalone = store.state.value.standaloneTemplates

        store.move(fromIndex = 0, toIndex = 2, kind = QuickReplyTemplateKind.MESSAGE_REPLY)
        runCurrent()

        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES[1], store.state.value.messageReplyTemplates.first())
        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES[0], store.state.value.messageReplyTemplates.last())
        assertEquals(initialStandalone, store.state.value.standaloneTemplates)
    }
}
