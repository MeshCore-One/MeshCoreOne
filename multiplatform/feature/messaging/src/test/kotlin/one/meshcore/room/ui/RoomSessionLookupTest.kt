package one.meshcore.room.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.room.roomContact
import one.meshcore.room.roomSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class RoomSessionLookupTest {
    @Test
    fun incomingLeadsWithAuthor() {
        assertEquals(
            "Alice: hello",
            roomMessageAccessibilityLabel(author = "Alice", outgoing = false, body = "hello", status = null),
        )
    }

    @Test
    fun incomingWithoutAuthorIsJustTheBody() {
        assertEquals(
            "hello",
            roomMessageAccessibilityLabel(author = "", outgoing = false, body = "hello", status = null),
        )
    }

    @Test
    fun outgoingAppendsDeliveryStatus() {
        assertEquals(
            "hello, Delivered",
            roomMessageAccessibilityLabel(
                author = "",
                outgoing = true,
                body = "hello",
                status = "Delivered",
            ),
        )
    }

    @Test
    fun showingTranslationReplacesTheSpokenBody() {
        assertEquals(
            "Alice: Translated: Hello everyone",
            roomMessageAccessibilityLabel(
                author = "Alice",
                outgoing = false,
                body = "Translated: Hello everyone",
                status = null,
            ),
        )
    }

    @Test
    fun aPersistFaultOnRoomAuthLandsNull() = runTest {
        assertNull(
            loadRoomAuthContact(
                fetchSession = { error("db locked") },
                fetchContact = { roomContact() },
            ),
        )
        val session = roomSession()
        assertNull(
            loadRoomAuthContact(
                fetchSession = { session },
                fetchContact = { error("db locked") },
            ),
        )
        assertNull(
            loadRoomAuthContact(
                fetchSession = { null },
                fetchContact = { roomContact() },
            ),
        )
    }

    @Test
    fun aSuccessfulRoomAuthReturnsTheContact() = runTest {
        val session = roomSession()
        val expected = roomContact()
        val contact = loadRoomAuthContact(
            fetchSession = { session },
            fetchContact = { current ->
                assertEquals(session.id, current.id)
                expected
            },
        )
        assertSame(expected, contact)
    }

    @Test
    fun aCancelledRoomAuthPropagates() = runTest {
        val cancelled = CancellationException("superseded")
        assertSame(
            cancelled,
            assertFailsWith<CancellationException> {
                loadRoomAuthContact(
                    fetchSession = { throw cancelled },
                    fetchContact = { roomContact() },
                )
            },
        )
    }

    @Test
    fun connectedSessionLookupReturnsRowSwallowsFaultsAndPropagatesCancellation() = runTest {
        val session = roomSession()
        assertSame(session, loadConnectedSession { session })
        assertNull(loadConnectedSession { error("db locked") })
        val cancelled = CancellationException("superseded")
        assertSame(
            cancelled,
            assertFailsWith<CancellationException> { loadConnectedSession { throw cancelled } },
        )
    }
}
