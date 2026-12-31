package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.pathedit.PathEditFixtures
import one.meshcore.pathedit.PickerNode
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import one.meshcore.tools.ui.canSaveTracePath
import one.meshcore.trace.InMemorySavedTracePathStore
import one.meshcore.trace.SavedTracePathStore
import one.meshcore.trace.TraceHashModeError
import one.meshcore.trace.TraceHashWidth
import one.meshcore.trace.TracePathBuilder
import one.meshcore.trace.TraceResult
import one.meshcore.trace.buildTraceResultHops
import one.meshcore.trace.findMatchingSavedPath
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TracePathViewModelTest {
    @Test
    fun hidingKeepsTheRunAndPathAndCompletionIsConsumedOnce() = runTest {
        val response = CompletableDeferred<TraceResult>()
        var calls = 0
        val model = model { _, _, _ ->
            calls++
            response.await()
        }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setVisible(true)
        model.run()
        runCurrent()
        model.setVisible(false)
        assertTrue(model.state.value.isRunning)
        assertEquals(1, calls)
        response.complete(success())
        runCurrent()
        assertFalse(model.state.value.isRunning)
        assertFalse(model.consumeStoredResult())
        model.setVisible(true)
        assertTrue(model.consumeStoredResult())
        assertFalse(model.consumeStoredResult())
        assertEquals(1, model.builder.outboundPath.size)
    }

    @Test
    fun aCompletedBatchMemberIsSavedBeforeTheNextMemberCanBeCancelled() = runTest {
        val store = InMemorySavedTracePathStore()
        val saved = store.createSavedTracePath(RADIO, "Saved", PATH, HASH_SIZE, null)
        val second = CompletableDeferred<TraceResult>()
        var calls = 0
        val model = model(store) { _, _, _ -> if (++calls == 1) success() else second.await() }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.reloadSaved()
        model.setBatchEnabled(true)
        model.run()
        runCurrent()
        assertEquals(1, store.fetchSavedTracePath(saved.id)?.runs?.size)
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, calls)
        model.cancelRun()
        runCurrent()
        assertEquals(1, store.fetchSavedTracePath(saved.id)?.runs?.size)
        assertEquals(1, model.state.value.batchResults.size)
        assertFalse(model.state.value.isRunning)
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun firstBatchSuccessCanPresentAndLaterFailureDoesNotReplaceIt() = runTest {
        val second = CompletableDeferred<TraceResult>()
        var calls = 0
        val model = model { _, _, _ -> if (++calls == 1) success() else second.await() }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setBatchEnabled(true)
        model.setVisible(true)
        model.run()
        runCurrent()
        assertTrue(model.state.value.isRunning)
        assertTrue(model.consumeStoredResult())
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        second.complete(TraceResult.failure("No response", PATH, HASH_SIZE))
        runCurrent()
        assertTrue(model.state.value.result?.success == true)
        assertEquals(2, model.state.value.batchResults.size)
        assertFalse(model.consumeStoredResult())
        model.cancelRun()
    }

    @Test
    fun hiddenSheetDisposalKeepsBatchButVisibleDismissalCancelsIt() = runTest {
        var calls = 0
        val model = model { _, _, _ ->
            calls++
            success()
        }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setVisible(true)
        model.setBatchEnabled(true)
        model.run()
        runCurrent()
        assertTrue(model.consumeStoredResult())
        model.setVisible(false)
        model.dismissResult()
        assertTrue(model.state.value.isRunning)
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, calls)
        model.setVisible(true)
        assertTrue(model.consumeStoredResult())
        model.dismissResult()
        runCurrent()
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, calls)
        assertFalse(model.state.value.isRunning)
    }

    @Test
    fun retiredNonCooperativeResponseCannotPublishOrFinishAReplacementRun() = runTest {
        val old = CompletableDeferred<TraceResult>()
        val replacement = CompletableDeferred<TraceResult>()
        var calls = 0
        val model = model { _, _, _ ->
            if (++calls == 1) withContext(NonCancellable) { old.await() } else replacement.await()
        }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.run()
        runCurrent()
        model.reset()
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.run()
        runCurrent()
        old.complete(success())
        runCurrent()
        assertTrue(model.state.value.isRunning)
        assertNull(model.state.value.result)
        replacement.complete(success())
        runCurrent()
        assertFalse(model.state.value.isRunning)
        assertEquals(1, model.state.value.batchResults.size)
    }

    @Test
    fun addRepeaterClearsError() = runTest {
        val model = model { _, _, _ -> success() }
        model.setError("Test error")
        assertEquals("Test error", model.state.value.errorMessage)
        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Tower")))
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun removeRepeaterClearsError() = runTest {
        val model = model { _, _, _ -> success() }
        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Tower")))
        model.setError("Test error")
        assertEquals("Test error", model.state.value.errorMessage)
        model.builder.removeHop(0)
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun moveRepeaterClearsError() = runTest {
        val model = model { _, _, _ -> success() }
        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Tower")))
        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Ridge")))
        model.setError("Test error")
        assertEquals("Test error", model.state.value.errorMessage)
        model.builder.moveHop(0, 2)
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun errorAutoClearsAfterDelay() = runTest {
        val model = model { _, _, _ -> success() }
        model.setVisible(true)
        model.setError("Test error")
        assertEquals("Test error", model.state.value.errorMessage)
        advanceTimeBy(ERROR_DELAY_MS)
        runCurrent()
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun clearErrorCancelsPendingAutoClear() = runTest {
        val model = model { _, _, _ -> success() }
        model.setError("Test error")
        assertEquals("Test error", model.state.value.errorMessage)
        model.setError(null)
        advanceTimeBy(ERROR_DELAY_MS)
        runCurrent()
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun newSetErrorCancelsPreviousAutoClearTimer() = runTest {
        val model = model { _, _, _ -> success() }
        model.setVisible(true)
        model.setError("First error")
        assertEquals("First error", model.state.value.errorMessage)
        val firstJob = assertNotNull(model.errorJob)
        advanceTimeBy(ERROR_DELAY_MS / 2)
        runCurrent()
        assertEquals("First error", model.state.value.errorMessage)
        model.setError("Second error")
        assertTrue(firstJob.isCancelled)
        assertEquals("Second error", model.state.value.errorMessage)
        advanceTimeBy(ERROR_DELAY_MS / 2)
        runCurrent()
        assertEquals("Second error", model.state.value.errorMessage)
        advanceTimeBy(ERROR_DELAY_MS / 2)
        runCurrent()
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun hidingStopsErrorExpiryAndReopeningDoesNotRearmIt() = runTest {
        val model = model { _, _, _ -> success() }
        model.setVisible(true)
        model.setError("Visible")
        advanceTimeBy(ERROR_DELAY_MS / 2)
        model.setVisible(false)
        advanceTimeBy(ERROR_DELAY_MS)
        runCurrent()
        assertEquals("Visible", model.state.value.errorMessage)
        model.setVisible(true)
        advanceTimeBy(ERROR_DELAY_MS)
        runCurrent()
        assertEquals("Visible", model.state.value.errorMessage)
        model.setError("New")
        advanceTimeBy(ERROR_DELAY_MS)
        runCurrent()
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun hiddenErrorMessageStaysUntilClearError() = runTest {
        val model = model { _, _, _ -> success() }
        model.setVisible(false)
        model.setError("radio silent")
        assertEquals("radio silent", model.state.value.errorMessage)
        assertNull(model.errorJob)
        advanceTimeBy(ERROR_DELAY_MS * 2)
        runCurrent()
        assertEquals("radio silent", model.state.value.errorMessage)
        model.setVisible(true)
        assertEquals("radio silent", model.state.value.errorMessage)
        model.setError(null)
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun hidingCancelsAClearThatWasArmedWhileVisible() = runTest {
        val model = model { _, _, _ -> success() }
        model.setVisible(true)
        model.setError("radio silent")
        assertEquals("radio silent", model.state.value.errorMessage)
        assertNotNull(model.errorJob)
        model.setVisible(false)
        assertNull(model.errorJob)
        advanceTimeBy(ERROR_DELAY_MS * 2)
        runCurrent()
        assertEquals("radio silent", model.state.value.errorMessage)
    }

    @Test
    fun hiddenResultSheetDismissDoesNotCancelTheBatch() = runTest {
        val second = CompletableDeferred<TraceResult>()
        var calls = 0
        val model = model { _, _, _ ->
            calls += 1
            if (calls == 1) success() else second.await()
        }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setVisible(true)
        model.setBatchEnabled(true)
        model.run()
        runCurrent()
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, calls)
        assertTrue(model.state.value.isRunning)
        model.setVisible(false)
        model.dismissResult()
        runCurrent()
        assertTrue(model.state.value.isRunning)
        assertEquals(2, calls)
        model.setVisible(true)
        assertTrue(model.consumeStoredResult())
        assertFalse(model.consumeStoredResult())
        assertTrue(model.state.value.isRunning)
    }

    @Test
    fun visibleResultSheetDismissCancelsTheRemainder() = runTest {
        val second = CompletableDeferred<TraceResult>()
        var calls = 0
        val model = model { _, _, _ ->
            calls += 1
            if (calls == 1) success() else second.await()
        }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setVisible(true)
        model.setBatchEnabled(true)
        model.run()
        runCurrent()
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, calls)
        assertTrue(model.consumeStoredResult())
        model.dismissResult()
        runCurrent()
        assertFalse(model.state.value.isRunning)
        assertFalse(model.consumeStoredResult())
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun resetDropsRadioOwnedStateAndKeepsUserOptions() = runTest {
        val model = model { _, _, _ -> success() }
        model.setAutoReturn(false)
        model.setBatchEnabled(true)
        model.setBatchCount(5)
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setError("Old")
        model.reset()
        assertFalse(model.state.value.autoReturn)
        assertTrue(model.state.value.batchEnabled)
        assertEquals(5, model.state.value.batchCount)
        assertTrue(model.builder.outboundPath.isEmpty())
        assertNull(model.state.value.errorMessage)
    }

    @Test
    fun successfulTraceSetsAResultId() = runTest {
        val model = model { _, _, _ -> success() }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        assertNull(model.state.value.successId)
        model.run()
        runCurrent()
        assertEquals(true, model.state.value.result?.success)
        assertNotNull(model.state.value.successId)
    }

    @Test
    fun aSecondSuccessfulTraceChangesTheResultId() = runTest {
        val model = model { _, _, _ -> success() }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.run()
        runCurrent()
        val first = model.state.value.successId
        assertNotNull(first)
        model.run()
        runCurrent()
        val second = model.state.value.successId
        assertNotNull(second)
        assertTrue(first != second)
        assertEquals(true, model.state.value.result?.success)
    }

    @Test
    fun successiveBatchSuccessesUpdateTheResultWithoutAnotherPresentation() = runTest {
        var duration = 0
        val model = model { _, _, _ -> success().copy(durationMs = ++duration) }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setVisible(true)
        model.setBatchEnabled(true)
        model.run()
        runCurrent()
        assertTrue(model.consumeStoredResult())
        val id = model.state.value.successId
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        assertEquals(2, model.state.value.result?.durationMs)
        assertEquals(id, model.state.value.successId)
        assertFalse(model.consumeStoredResult())
        model.cancelRun()
    }

    @Test
    fun outgoingMountCannotHideItsReplacement() = runTest {
        val model = model { _, _, _ -> success() }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        val old = model.attach()
        model.attach()
        model.detach(old, showingResult = true)
        model.run()
        runCurrent()
        assertTrue(model.consumeStoredResult())
    }

    @Test
    fun capturedBatchProgressControlsPresentationAndDismissalAfterAnOptionChange() = runTest {
        val second = CompletableDeferred<TraceResult>()
        var calls = 0
        var cancelled = false
        val model = model { _, _, _ ->
            if (++calls == 1) {
                success()
            } else {
                try {
                    second.await()
                } catch (error: CancellationException) {
                    cancelled = true
                    throw error
                }
            }
        }
        model.builder.loadSavedPath(PATH, HASH_SIZE)
        model.setVisible(true)
        model.setBatchEnabled(true)
        model.run()
        runCurrent()
        model.setBatchEnabled(false)
        assertTrue(model.consumeStoredResult())
        advanceTimeBy(INTER_TRACE_BUFFER_MS)
        runCurrent()
        model.dismissResult()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(model.state.value.isRunning)
        assertEquals(2, calls)
    }

    @Test
    fun loadSavedPathKeepsAnAsymmetricLoopAndTurnsAutoReturnOff() = runTest {
        val model = model { _, _, _ -> success() }
        model.setAutoReturn(true)
        model.loadSavedPath(byteArrayOf(0x0A, 0x0B, 0x0C, 0x0A), HASH_SIZE)

        assertEquals(listOf("0A", "0B", "0C", "0A"), model.builder.outboundPath.map { it.hashHex })
        assertFalse(model.state.value.autoReturn)
        assertContentEquals(
            byteArrayOf(0x0A, 0x0B, 0x0C, 0x0A),
            model.builder.fullPathBytes(model.state.value.autoReturn),
        )
    }

    @Test
    fun loadSavedPathRestoresAMirroredPathAndTurnsAutoReturnOn() = runTest {
        val model = model { _, _, _ -> success() }
        model.setAutoReturn(false)
        model.loadSavedPath(byteArrayOf(0x0A, 0x0B, 0x0A), HASH_SIZE, isAutoReturn = true)

        assertEquals(listOf("0A", "0B"), model.builder.outboundPath.map { it.hashHex })
        assertTrue(model.state.value.autoReturn)
        assertContentEquals(
            byteArrayOf(0x0A, 0x0B, 0x0A),
            model.builder.fullPathBytes(model.state.value.autoReturn),
        )
    }

    @Test
    fun loadSavedPathKeepsSymmetricPathWhenAutoReturnIsFalse() = runTest {
        val model = model { _, _, _ -> success() }
        model.setAutoReturn(true)
        model.loadSavedPath(byteArrayOf(0x0A, 0x0B, 0x0A), HASH_SIZE, isAutoReturn = false)

        assertEquals(listOf("0A", "0B", "0A"), model.builder.outboundPath.map { it.hashHex })
        assertFalse(model.state.value.autoReturn)
        assertContentEquals(
            byteArrayOf(0x0A, 0x0B, 0x0A),
            model.builder.fullPathBytes(model.state.value.autoReturn),
        )
    }

    @Test
    fun loadSavedPathKeepsAnOddPathThatIsNotAMirror() = runTest {
        val model = model { _, _, _ -> success() }
        model.setAutoReturn(true)
        model.loadSavedPath(byteArrayOf(0x11, 0x22, 0x33), HASH_SIZE)

        assertEquals(listOf("11", "22", "33"), model.builder.outboundPath.map { it.hashHex })
        assertFalse(model.state.value.autoReturn)
    }

    @Test
    fun loadSavedPathUsesStoredTwoByteHashSize() = runTest {
        val model = model { _, _, _ -> success() }
        assertEquals(HASH_SIZE, model.builder.hashSize)
        model.setAutoReturn(true)
        model.loadSavedPath(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
            TWO_BYTE_HASH_SIZE,
        )
        val hops = model.builder.outboundPath
        assertEquals(2, hops.size)
        assertContentEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), hops[0].hashBytes)
        assertContentEquals(byteArrayOf(0xCC.toByte(), 0xDD.toByte()), hops[1].hashBytes)
        assertEquals(HASH_SIZE, model.builder.hashSize)
        assertFalse(model.state.value.autoReturn)
    }

    @Test
    fun fullPathStringChunksByStoredTwoByteHashSize() = runTest {
        val model = model { _, _, _ -> success() }
        assertEquals(HASH_SIZE, model.builder.hashSize)
        model.loadSavedPath(
            byteArrayOf(
                0xAA.toByte(),
                0xBB.toByte(),
                0xCC.toByte(),
                0xDD.toByte(),
                0xAA.toByte(),
                0xBB.toByte(),
            ),
            TWO_BYTE_HASH_SIZE,
        )
        assertEquals(HASH_SIZE, model.builder.hashSize)
        val parts = model.builder.fullPathString(model.state.value.autoReturn).split(",")
        assertEquals(listOf("AABB", "CCDD", "AABB"), parts)
    }

    @Test
    fun loadSavedPathUsesStoredOneByteHashSize() = runTest {
        val model = model { _, _, _ -> success() }
        assertEquals(HASH_SIZE, model.builder.hashSize)
        model.setAutoReturn(true)
        model.loadSavedPath(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()),
            HASH_SIZE,
        )
        val hops = model.builder.outboundPath
        assertEquals(3, hops.size)
        assertContentEquals(byteArrayOf(0xAA.toByte()), hops[0].hashBytes)
        assertContentEquals(byteArrayOf(0xBB.toByte()), hops[1].hashBytes)
        assertContentEquals(byteArrayOf(0xCC.toByte()), hops[2].hashBytes)
        assertEquals(HASH_SIZE, model.builder.hashSize)
        assertFalse(model.state.value.autoReturn)
    }

    @Test
    fun loadSavedPathKeepsOneHopAndTurnsAutoReturnOn() = runTest {
        val model = model { _, _, _ -> success() }
        model.setAutoReturn(false)
        model.loadSavedPath(byteArrayOf(0x11), HASH_SIZE, isAutoReturn = true)

        assertEquals(listOf("11"), model.builder.outboundPath.map { it.hashHex })
        assertTrue(model.state.value.autoReturn)
    }

    @Test
    fun loadSavedPathLeavesAutoReturnAloneWhenTheBytesAreEmpty() = runTest {
        val model = model { _, _, _ -> success() }
        model.setAutoReturn(false)
        model.loadSavedPath(ByteArray(0), HASH_SIZE)
        assertTrue(model.builder.outboundPath.isEmpty())
        assertFalse(model.state.value.autoReturn)

        model.setAutoReturn(true)
        model.loadSavedPath(ByteArray(0), HASH_SIZE)
        assertTrue(model.state.value.autoReturn)
    }

    private fun TestScope.model(
        store: InMemorySavedTracePathStore? = null,
        runner: suspend (ByteArray, Int, Int) -> TraceResult,
    ): TracePathViewModel = TracePathViewModel(
        backgroundScope,
        TracePathViewModel.Dependencies(
            runner = { runner },
            builder = TracePathBuilder.Dependencies(contactService = { null }, radioId = { RADIO }),
            deviceHashMode = { null },
            deviceLocation = { null },
            savedPathStore = store,
            messages = { TracePathViewModel.Messages("Empty", "Failed", "%d failed", "Load failed") },
        ),
    )

    @Test
    fun freshTraceLeavesBatchOffAtThreeWithNoResults() = runTest {
        val model = model { _, _, _ -> success() }
        val state = model.state.value

        assertFalse(state.batchEnabled)
        assertEquals(FRESH_BATCH_COUNT, state.batchCount)
        assertNull(state.batchProgress)
        assertTrue(state.batchResults.isEmpty())
        assertFalse(state.isRunning)
        assertFalse(model.isBatchInProgress())
        assertFalse(model.isBatchComplete())
    }

    @Test
    fun batchLifecycleCompletesClearsAndTurnsOffViaObservableActions() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val model = model { path, hashSize, _ ->
            calls++
            if (calls == 2) gate.await()
            TraceResult(emptyList(), calls * 10, true, null, path, hashSize)
        }
        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Tower")))
        model.setBatchEnabled(true)
        model.setBatchCount(FRESH_BATCH_COUNT)

        model.run()
        runCurrent()
        assertTrue(model.state.value.isRunning)
        assertTrue(model.isBatchInProgress())
        assertFalse(model.isBatchComplete())
        assertEquals(1, model.state.value.batchResults.size)

        gate.complete(Unit)
        advanceTimeBy(INTER_TRACE_BUFFER_MS * FRESH_BATCH_COUNT)
        runCurrent()
        assertFalse(model.state.value.isRunning)
        assertFalse(model.isBatchInProgress())
        assertTrue(model.isBatchComplete())
        assertEquals(FRESH_BATCH_COUNT, model.state.value.batchResults.size)
        val storedResult = assertNotNull(model.state.value.result)

        model.clearBatchState()
        assertTrue(model.state.value.batchEnabled)
        assertNull(model.state.value.batchProgress)
        assertTrue(model.state.value.batchResults.isEmpty())
        assertSame(storedResult, model.state.value.result)

        model.run()
        advanceTimeBy(INTER_TRACE_BUFFER_MS * FRESH_BATCH_COUNT)
        runCurrent()
        assertEquals(FRESH_BATCH_COUNT, model.state.value.batchResults.size)
        model.setBatchEnabled(false)
        assertFalse(model.state.value.batchEnabled)
        assertNull(model.state.value.batchProgress)
        assertTrue(model.state.value.batchResults.isEmpty())
        assertFalse(model.isBatchComplete())
    }

    @Test
    fun cancelRunStopsInProgressBatchWhileKeepingCompletedResults() = runTest {
        val holdThird = CompletableDeferred<Unit>()
        var calls = 0
        val model = model { path, hashSize, _ ->
            calls++
            if (calls == 3) holdThird.await()
            TraceResult(emptyList(), calls * 100, true, null, path, hashSize)
        }
        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Tower")))
        model.setBatchEnabled(true)
        model.setBatchCount(CANCELLED_BATCH_COUNT)

        model.run()
        advanceTimeBy(4_000L)
        runCurrent()
        assertTrue(model.state.value.isRunning)
        assertTrue(model.isBatchInProgress())
        assertEquals(2, model.state.value.batchResults.size)

        model.cancelRun()
        val state = model.state.value
        assertFalse(state.isRunning)
        assertFalse(model.isBatchInProgress())
        assertTrue(state.batchEnabled)
        assertNull(state.batchProgress)
        assertEquals(listOf(100, 200), state.batchResults.map { it.durationMs })

        model.builder.clearPath()
        model.run()
        assertTrue(model.state.value.batchResults.isEmpty())
        assertNull(model.state.value.batchProgress)
        assertFalse(model.state.value.isRunning)
    }

    @Test
    fun addingARepeaterLeavesTheLoadedSavedPathUnmatched() = runTest {
        val store = InMemorySavedTracePathStore()
        val saved = store.createSavedTracePath(RADIO, "Tower", PATH, HASH_SIZE, null)
        val model = model(store) { _, _, _ -> success() }
        model.reloadSaved()
        model.loadSavedPath(PATH, HASH_SIZE)
        val before = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertEquals(
            saved.id,
            findMatchingSavedPath(model.state.value.savedPaths, RADIO, before, TraceHashWidth.ONE_BYTE)?.id,
        )

        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Tower")))

        val after = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertFalse(before.contentEquals(after))
        assertNull(findMatchingSavedPath(model.state.value.savedPaths, RADIO, after, TraceHashWidth.ONE_BYTE))
        assertEquals(saved.id, model.state.value.savedPaths.single().id)
    }

    @Test
    fun `adding repeater code A3 leaves the loaded saved path unmatched`() = runBlocking {
        val alpha = PathEditFixtures.contact(
            name = "Alpha",
            publicKey = PathEditFixtures.key(0xA3),
            radioID = RADIO,
            id = PathEditFixtures.uuid(223),
        )
        val store = InMemorySavedTracePathStore()
        val saved = store.createSavedTracePath(RADIO, "Tower", PATH, HASH_SIZE, null)
        withContactModel(listOf(alpha), store = store) { model ->
            model.builder.load()
            model.reloadSaved()
            model.loadSavedPath(PATH, HASH_SIZE)
            val before = model.builder.fullPathBytes(model.state.value.autoReturn)
            assertEquals(
                saved.id,
                findMatchingSavedPath(model.state.value.savedPaths, RADIO, before, TraceHashWidth.ONE_BYTE)?.id,
            )

            val added = model.builder.addCodes("A3")

            val after = model.builder.fullPathBytes(model.state.value.autoReturn)
            assertEquals(listOf("A3"), added.added)
            assertFalse(before.contentEquals(after))
            assertNull(findMatchingSavedPath(model.state.value.savedPaths, RADIO, after, TraceHashWidth.ONE_BYTE))
            assertEquals(saved.id, model.state.value.savedPaths.single().id)
        }
    }

    @Test
    fun removingARepeaterLeavesTheLoadedSavedPathUnmatched() = runTest {
        val store = InMemorySavedTracePathStore()
        val saved = store.createSavedTracePath(RADIO, "Tower", PATH, HASH_SIZE, null)
        val model = model(store) { _, _, _ -> success() }
        model.reloadSaved()
        model.loadSavedPath(PATH, HASH_SIZE)
        val before = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertEquals(
            saved.id,
            findMatchingSavedPath(model.state.value.savedPaths, RADIO, before, TraceHashWidth.ONE_BYTE)?.id,
        )

        model.builder.removeHop(0)

        val after = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertTrue(model.builder.outboundPath.isEmpty())
        assertFalse(before.contentEquals(after))
        assertNull(findMatchingSavedPath(model.state.value.savedPaths, RADIO, after, TraceHashWidth.ONE_BYTE))
        assertEquals(saved.id, model.state.value.savedPaths.single().id)
    }

    @Test
    fun movingARepeaterLeavesTheLoadedSavedPathUnmatched() = runTest {
        val twoHops = byteArrayOf(0x11, 0x22)
        val store = InMemorySavedTracePathStore()
        val saved = store.createSavedTracePath(RADIO, "Tower", twoHops, HASH_SIZE, null)
        val model = model(store) { _, _, _ -> success() }
        model.reloadSaved()
        model.loadSavedPath(twoHops, HASH_SIZE)
        val before = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertEquals(
            saved.id,
            findMatchingSavedPath(model.state.value.savedPaths, RADIO, before, TraceHashWidth.ONE_BYTE)?.id,
        )
        assertEquals(listOf("11", "22"), model.builder.outboundPath.map { it.hashHex })

        model.builder.moveHop(0, 2)

        val after = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertEquals(listOf("22", "11"), model.builder.outboundPath.map { it.hashHex })
        assertFalse(before.contentEquals(after))
        assertNull(findMatchingSavedPath(model.state.value.savedPaths, RADIO, after, TraceHashWidth.ONE_BYTE))
        assertEquals(saved.id, model.state.value.savedPaths.single().id)
    }

    @Test
    fun addingADifferentRepeaterLeavesSaveOff() = runTest {
        val model = model { path, hashSize, _ -> TraceResult(emptyList(), 10, true, null, path, hashSize) }
        val first = PathEditFixtures.contact(name = "First", publicKey = PathEditFixtures.key(0xAA))
        model.builder.appendHop(PickerNode.Contact(first))
        model.run()
        runCurrent()
        val traced = assertNotNull(model.state.value.result).tracedPathBytes

        val different = PathEditFixtures.contact(name = "Different", publicKey = PathEditFixtures.key(0xBB))
        model.builder.appendHop(PickerNode.Contact(different))
        val current = model.builder.fullPathBytes(model.state.value.autoReturn)
        val kept = assertNotNull(model.state.value.result)
        assertContentEquals(traced, kept.tracedPathBytes)
        assertFalse(current.contentEquals(traced))
        assertFalse(
            canSaveTracePath(
                current,
                kept,
                model.state.value.batchResults,
                model.state.value.batchEnabled,
                model.state.value.savedPaths,
            ),
        )
    }

    @Test
    fun anUnchangedRepeaterPathLeavesSaveOn() = runTest {
        val model = model { path, hashSize, _ -> TraceResult(emptyList(), 10, true, null, path, hashSize) }
        model.builder.appendHop(PickerNode.Contact(PathEditFixtures.contact(name = "Repeater")))
        model.run()
        runCurrent()
        val current = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertTrue(current.isNotEmpty())
        assertEquals(0xAA.toByte(), current.first())
        assertContentEquals(current, model.state.value.result?.tracedPathBytes)
        assertTrue(
            canSaveTracePath(
                current,
                model.state.value.result,
                model.state.value.batchResults,
                model.state.value.batchEnabled,
                model.state.value.savedPaths,
            ),
        )
    }

    @Test
    fun `colliding prefix resolves to Flint Hill KC3ELT`() = runBlocking {
        val flint = PathEditFixtures.contact(
            name = "Flint Hill - KC3ELT",
            publicKey = PathEditFixtures.key(0x3F),
            radioID = RADIO,
            id = PathEditFixtures.uuid(224),
        ).copy(lastAdvertTimestamp = FLINT_HILL_ADVERT)
        val other = PathEditFixtures.contact(
            name = "Other Tower",
            publicKey = PathEditFixtures.key(0x3F, 0x01),
            radioID = RADIO,
            id = PathEditFixtures.uuid(225),
        ).copy(lastAdvertTimestamp = OTHER_TOWER_ADVERT)
        val hash = byteArrayOf(0x3F.toByte())
        withContactModel(
            contacts = listOf(flint, other),
            deviceHashMode = 0,
            runner = { _, _, _ ->
                TraceResult(
                    buildTraceResultHops(
                        listOf(
                            TraceNode(hashBytes = hash.toImmutableBytes(), snr = 5.0),
                            TraceNode(hashBytes = null, snr = 3.0),
                        ),
                        "Radio",
                    ),
                    TRACE_DURATION_MS,
                    true,
                    null,
                    hash,
                    HASH_SIZE,
                )
            },
        ) { model ->
            model.builder.load()
            model.builder.appendHop(PickerNode.Contact(flint))
            model.run()
            withTimeout(WAIT_TIMEOUT_MS) { model.state.first { it.result != null } }

            val repeater = model.state.value.result?.hops?.getOrNull(1)
            assertNotNull(repeater)
            val repeaterHash = repeater.hashBytes
            assertNotNull(repeaterHash)
            assertContentEquals(hash, repeaterHash)
            assertEquals("Flint Hill - KC3ELT", repeater.resolvedName)
        }
    }

    @Test
    fun `selected repeater stores its full public key`() = runTest {
        val key = PathEditFixtures.key(0x3F)
        val contact = PathEditFixtures.contact(
            name = "Tower",
            publicKey = key,
            radioID = RADIO,
            id = PathEditFixtures.uuid(226),
        )
        val model = model { _, _, _ -> success() }
        model.builder.appendHop(PickerNode.Contact(contact))

        assertEquals(1, model.builder.outboundPath.size)
        val hop = model.builder.outboundPath.single()
        val storedKey = hop.publicKey
        assertNotNull(storedKey)
        assertEquals(PathEditFixtures.PUBLIC_KEY_LENGTH, storedKey.size)
        assertContentEquals(key, storedKey)
        assertContentEquals(byteArrayOf(0x3F.toByte()), hop.hashBytes)
    }

    @Test
    fun `stored key resolves the trace hop to Near Tower`() = runBlocking {
        val near = PathEditFixtures.contact(
            name = "Near Tower",
            publicKey = PathEditFixtures.key(0x3F, 0x01),
            radioID = RADIO,
            id = PathEditFixtures.uuid(227),
        ).copy(
            lastAdvertTimestamp = NEAR_TOWER_ADVERT,
            latitude = NEAR_TOWER_LATITUDE,
            longitude = NEAR_TOWER_LONGITUDE,
        )
        val far = PathEditFixtures.contact(
            name = "Far Tower",
            publicKey = PathEditFixtures.key(0x3F, 0x02),
            radioID = RADIO,
            id = PathEditFixtures.uuid(228),
        ).copy(
            lastAdvertTimestamp = FAR_TOWER_ADVERT,
            latitude = FAR_TOWER_LATITUDE,
            longitude = FAR_TOWER_LONGITUDE,
        )
        val hash = byteArrayOf(0x3F.toByte())
        withContactModel(
            contacts = listOf(near, far),
            deviceHashMode = 0,
            runner = { _, _, _ ->
                TraceResult(
                    buildTraceResultHops(
                        listOf(
                            TraceNode(hashBytes = hash.toImmutableBytes(), snr = 5.0),
                            TraceNode(hashBytes = null, snr = 3.0),
                        ),
                        "Radio",
                    ),
                    TRACE_DURATION_MS,
                    true,
                    null,
                    hash,
                    HASH_SIZE,
                )
            },
        ) { model ->
            model.builder.load()
            model.builder.appendHop(PickerNode.Contact(near))
            model.run()
            withTimeout(WAIT_TIMEOUT_MS) { model.state.first { it.result != null } }

            val repeater = model.state.value.result?.hops?.getOrNull(1)
            assertNotNull(repeater)
            val repeaterHash = repeater.hashBytes
            assertNotNull(repeaterHash)
            assertContentEquals(hash, repeaterHash)
            assertEquals("Near Tower", repeater.resolvedName)
        }
    }

    @Test
    fun `empty outbound path falls back to Test Tower`() = runBlocking {
        val tower = PathEditFixtures.contact(
            name = "Test Tower",
            publicKey = PathEditFixtures.key(0xAB),
            radioID = RADIO,
            id = PathEditFixtures.uuid(229),
        )
        withContactModel(listOf(tower), deviceHashMode = 0) { model ->
            model.builder.load()
            assertTrue(model.builder.outboundPath.isEmpty())
            val hash = byteArrayOf(0xAB.toByte())
            val raw = TraceResult(
                buildTraceResultHops(
                    listOf(
                        TraceNode(hashBytes = hash.toImmutableBytes(), snr = 5.0),
                        TraceNode(hashBytes = null, snr = 3.0),
                    ),
                    "Radio",
                ),
                TRACE_DURATION_MS,
                true,
                null,
                hash,
                HASH_SIZE,
            )
            val nodes = model.builder.state.value
            val resolved = resolveTraceHops(
                raw,
                model.builder.outboundPath,
                nodes.allContacts,
                nodes.discoveredNodes,
                null,
            )

            val repeater = resolved.hops.getOrNull(1)
            assertNotNull(repeater)
            val repeaterHash = repeater.hashBytes
            assertNotNull(repeaterHash)
            assertContentEquals(hash, repeaterHash)
            assertEquals("Test Tower", repeater.resolvedName)
        }
    }

    @Test
    fun `loaded repeater and room stay in their own lists and appear in available nodes`() = runBlocking {
        val repeater = PathEditFixtures.contact(
            name = "Repeater",
            publicKey = PathEditFixtures.key(0xA1),
            radioID = RADIO,
            id = PathEditFixtures.uuid(230),
        )
        val room = PathEditFixtures.contact(
            name = "Room",
            publicKey = PathEditFixtures.key(0xB2),
            type = ContactType.ROOM,
            radioID = RADIO,
            id = PathEditFixtures.uuid(231),
        )
        withContactModel(listOf(repeater, room), deviceHashMode = 0) { model ->
            model.builder.load()

            val repeaters = model.builder.state.value.availableRepeaters
            val rooms = model.builder.state.value.availableRooms
            assertEquals(1, repeaters.size)
            assertEquals("Repeater", repeaters.single().name)
            assertEquals(1, rooms.size)
            assertEquals("Room", rooms.single().name)

            val nodes = model.builder.availableNodes
            assertEquals(2, nodes.size)
            assertTrue(nodes.any { it.name == "Repeater" })
            assertTrue(nodes.any { it.name == "Room" })
        }
    }

    @Test
    fun `room contact named Room Server is added as a hop`() = runTest {
        val room = PathEditFixtures.contact(
            name = "Room Server",
            publicKey = PathEditFixtures.key(0xB2),
            type = ContactType.ROOM,
            radioID = RADIO,
            id = PathEditFixtures.uuid(232),
        )
        val model = model { _, _, _ -> success() }
        model.builder.appendHop(PickerNode.Contact(room))

        assertEquals(1, model.builder.outboundPath.size)
        val hop = model.builder.outboundPath.single()
        assertEquals("Room Server", hop.resolvedName)
        assertContentEquals(byteArrayOf(0xB2.toByte()), hop.hashBytes)
    }

    @Test
    fun `code B2 adds the loaded room named Room Server`() = runBlocking {
        val room = PathEditFixtures.contact(
            name = "Room Server",
            publicKey = PathEditFixtures.key(0xB2),
            type = ContactType.ROOM,
            radioID = RADIO,
            id = PathEditFixtures.uuid(233),
        )
        withContactModel(listOf(room), deviceHashMode = 0) { model ->
            model.builder.load()

            val added = model.builder.addCodes("B2")

            assertEquals(listOf("B2"), added.added)
            assertEquals(emptyList(), added.notFound)
            assertEquals(1, model.builder.outboundPath.size)
            assertEquals("Room Server", model.builder.outboundPath.single().resolvedName)
        }
    }

    @Test
    fun `trace hash mode rebuilds the hop from the public key prefix`() = runTest {
        val contact = PathEditFixtures.contact(
            name = "Test Repeater",
            publicKey = PathEditFixtures.key(0xAB),
            radioID = RADIO,
            id = PathEditFixtures.uuid(234),
        )
        val model = model { _, _, _ -> success() }
        model.builder.appendHop(PickerNode.Contact(contact))
        val oneByte = byteArrayOf(0xAB.toByte())

        assertEquals(ONE_BYTE_TRACE_MODE, model.builder.effectiveTraceMode)
        assertEquals(HASH_SIZE, model.builder.hashSize)
        assertContentEquals(oneByte, model.builder.outboundPath.single().hashBytes)

        model.builder.setTraceHashMode(TWO_BYTE_TRACE_MODE)
        assertEquals(TWO_BYTE_TRACE_MODE, model.builder.effectiveTraceMode)
        assertEquals(TWO_BYTE_HASH_SIZE, model.builder.hashSize)
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0), model.builder.outboundPath.single().hashBytes)

        model.builder.setTraceHashMode(FOUR_BYTE_TRACE_MODE)
        assertEquals(FOUR_BYTE_HASH_SIZE, model.builder.hashSize)
        assertEquals(FOUR_BYTE_HASH_SIZE, model.builder.outboundPath.single().hashBytes.size)
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0, 0, 0),
            model.builder.outboundPath.single().hashBytes,
        )

        model.builder.setTraceHashMode(ONE_BYTE_TRACE_MODE)
        assertEquals(HASH_SIZE, model.builder.hashSize)
        assertContentEquals(oneByte, model.builder.outboundPath.single().hashBytes)
    }

    @Test
    fun `full path width tracks the active hash mode`() = runTest {
        val contact = PathEditFixtures.contact(
            name = "Test Repeater",
            publicKey = PathEditFixtures.key(0xAB),
            radioID = RADIO,
            id = PathEditFixtures.uuid(235),
        )
        val model = model { _, _, _ -> success() }
        model.builder.appendHop(PickerNode.Contact(contact))
        model.builder.appendHop(PickerNode.Contact(contact))
        val oneByteHop = byteArrayOf(0xAB.toByte())

        assertEquals(TWO_OUTBOUND_HOPS, model.builder.outboundPath.size)
        assertTrue(model.state.value.autoReturn)
        assertEquals(
            TWO_HOP_AUTO_RETURN_COUNT * HASH_SIZE,
            model.builder.fullPathBytes(model.state.value.autoReturn).size,
        )
        assertContentEquals(
            oneByteHop + oneByteHop + oneByteHop,
            model.builder.fullPathBytes(model.state.value.autoReturn),
        )

        model.builder.setTraceHashMode(TWO_BYTE_TRACE_MODE)
        val twoByteHop = byteArrayOf(0xAB.toByte(), 0)
        assertEquals(
            TWO_HOP_AUTO_RETURN_COUNT * TWO_BYTE_HASH_SIZE,
            model.builder.fullPathBytes(model.state.value.autoReturn).size,
        )
        assertContentEquals(
            twoByteHop + twoByteHop + twoByteHop,
            model.builder.fullPathBytes(model.state.value.autoReturn),
        )

        model.builder.setTraceHashMode(FOUR_BYTE_TRACE_MODE)
        val fourByteHop = byteArrayOf(0xAB.toByte(), 0, 0, 0)
        assertEquals(
            TWO_HOP_AUTO_RETURN_COUNT * FOUR_BYTE_HASH_SIZE,
            model.builder.fullPathBytes(model.state.value.autoReturn).size,
        )
        assertContentEquals(
            fourByteHop + fourByteHop + fourByteHop,
            model.builder.fullPathBytes(model.state.value.autoReturn),
        )
    }

    @Test
    fun `hash mode change clears the stale result and saved path`() = runTest {
        val store = InMemorySavedTracePathStore()
        val saved = store.createSavedTracePath(RADIO, "Test Path", PATH, HASH_SIZE, null)
        val model = model(store) { _, _, _ -> success() }
        model.reloadSaved()
        val contact = PathEditFixtures.contact(
            name = "Test Repeater",
            publicKey = PathEditFixtures.key(0xAB),
            radioID = RADIO,
            id = PathEditFixtures.uuid(236),
        )
        model.builder.appendHop(PickerNode.Contact(contact))
        model.run()
        runCurrent()
        model.setError(STALE_TRACE_ERROR)
        val stale = assertNotNull(model.state.value.result)

        assertEquals(
            saved.id,
            findMatchingSavedPath(
                model.state.value.savedPaths,
                RADIO,
                stale.tracedPathBytes,
                TraceHashWidth.ONE_BYTE,
            )?.id,
        )
        assertEquals(STALE_TRACE_ERROR, model.state.value.errorMessage)

        model.builder.setTraceHashMode(FOUR_BYTE_TRACE_MODE)

        assertEquals(FOUR_BYTE_HASH_SIZE, model.builder.hashSize)
        assertNull(model.state.value.result)
        assertNull(model.state.value.errorMessage)
        assertEquals(saved.id, model.state.value.savedPaths.single().id)
        assertNull(
            model.state.value.result?.takeIf { it.success }?.let { result ->
                findMatchingSavedPath(
                    model.state.value.savedPaths,
                    RADIO,
                    result.tracedPathBytes,
                    TraceHashWidth.FOUR_BYTE,
                )
            },
        )
    }

    @Test
    fun pastingTheActiveWidthLeavesTheSavedPathInPlace() = runTest {
        val store = InMemorySavedTracePathStore()
        val saved = store.createSavedTracePath(
            RADIO,
            "Test Path",
            PATH,
            TraceHashWidth.TWO_BYTE,
            isAutoReturn = false,
            initialRun = null,
        )
        val model = TracePathViewModel(
            backgroundScope,
            TracePathViewModel.Dependencies(
                runner = { { _, _, _ -> success() } },
                builder = TracePathBuilder.Dependencies(
                    contactService = { null },
                    radioId = { RADIO },
                    supportsHashSizeOverride = { true },
                ),
                deviceHashMode = { null },
                deviceLocation = { null },
                savedPathStore = store,
                messages = { TracePathViewModel.Messages("Empty", "Failed", "%d failed", "Load failed") },
            ),
        )
        val contact = PathEditFixtures.contact(
            name = "Test Repeater",
            publicKey = PathEditFixtures.key(0xAB),
            radioID = RADIO,
            id = PathEditFixtures.uuid(238),
        )
        model.builder.appendHop(PickerNode.Contact(contact))
        model.builder.setTraceHashMode(TWO_BYTE_TRACE_MODE)
        model.reloadSaved()
        model.run()
        runCurrent()
        val stale = assertNotNull(model.state.value.result)

        assertEquals(TWO_BYTE_HASH_SIZE, model.builder.hashSize)
        assertEquals(TWO_BYTE_TRACE_MODE, model.builder.effectiveTraceMode)
        assertEquals(
            saved.id,
            findMatchingSavedPath(
                model.state.value.savedPaths,
                RADIO,
                stale.tracedPathBytes,
                TraceHashWidth.TWO_BYTE,
            )?.id,
        )

        model.builder.adoptHashSize("1A2B,3C4D")

        assertEquals(TWO_BYTE_TRACE_MODE, model.builder.effectiveTraceMode)
        assertEquals(TWO_BYTE_HASH_SIZE, model.builder.hashSize)
        val kept = assertNotNull(model.state.value.result)
        val linked = findMatchingSavedPath(
            model.state.value.savedPaths,
            RADIO,
            kept.tracedPathBytes,
            TraceHashWidth.TWO_BYTE,
        )
        assertEquals(saved.id, linked?.id)
    }

    @Test
    fun `widening refuses an unresolved key-less hop without zero padding`() = runTest {
        val model = model { _, _, _ -> success() }
        model.loadSavedPath(byteArrayOf(0x01, 0x02, 0x01), HASH_SIZE, isAutoReturn = true)
        val outbound = model.builder.outboundPath

        assertEquals(TWO_OUTBOUND_HOPS, outbound.size)
        assertTrue(outbound.all { it.publicKey == null })
        assertTrue(model.state.value.autoReturn)

        assertFalse(model.builder.setTraceHashMode(FOUR_BYTE_TRACE_MODE))

        assertEquals(TraceHashModeError.UNRESOLVED_HOP, model.builder.hashModeError.value)
        assertEquals(HASH_SIZE, model.builder.hashSize)
        val unchanged = model.builder.outboundPath
        assertTrue(unchanged.all { it.hashBytes.size == HASH_SIZE })
        assertContentEquals(byteArrayOf(0x01), unchanged[0].hashBytes)
        assertContentEquals(byteArrayOf(0x02), unchanged[1].hashBytes)
        val wire = model.builder.fullPathBytes(model.state.value.autoReturn)
        assertEquals(TWO_HOP_AUTO_RETURN_COUNT * HASH_SIZE, wire.size)
        assertContentEquals(byteArrayOf(0x01, 0x02, 0x01), wire)
    }

    @Test
    fun `clearPath resets the per-trace hash mode override`() = runTest {
        val contact = PathEditFixtures.contact(
            name = "Test Repeater",
            publicKey = PathEditFixtures.key(0xAB),
            radioID = RADIO,
            id = PathEditFixtures.uuid(237),
        )
        val model = model { _, _, _ -> success() }
        model.builder.appendHop(PickerNode.Contact(contact))
        model.builder.setTraceHashMode(FOUR_BYTE_TRACE_MODE)

        assertEquals(1, model.builder.outboundPath.size)
        assertEquals(FOUR_BYTE_TRACE_MODE, model.builder.effectiveTraceMode)

        model.clearPath()

        assertEquals(ONE_BYTE_TRACE_MODE, model.builder.effectiveTraceMode)
        assertTrue(model.builder.outboundPath.isEmpty())
    }

    @Test
    fun `loadSavedPath sets no override when the radio cannot honor it`() = runTest {
        val model = model { _, _, _ -> success() }
        model.loadSavedPath(byteArrayOf(0x01, 0x02, 0x01), HASH_SIZE, isAutoReturn = true)

        assertEquals(TWO_OUTBOUND_HOPS, model.builder.outboundPath.size)
        assertNull(model.builder.traceHashMode.value)
        assertEquals(ONE_BYTE_TRACE_MODE, model.builder.effectiveTraceMode)
    }

    private suspend fun withContactModel(
        contacts: List<ContactDto>,
        store: SavedTracePathStore? = null,
        deviceHashMode: Int? = null,
        runner: suspend (ByteArray, Int, Int) -> TraceResult = { _, _, _ -> success() },
        block: suspend (TracePathViewModel) -> Unit,
    ) {
        val modelScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            TestRustRuntime("mc1-trace-contacts-").use { runtime ->
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = RADIO)),
                    contacts = contacts,
                )
                val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
                val model = TracePathViewModel(
                    modelScope,
                    TracePathViewModel.Dependencies(
                        runner = { runner },
                        builder = TracePathBuilder.Dependencies(
                            contactService = { service },
                            radioId = { RADIO },
                        ),
                        deviceHashMode = { deviceHashMode },
                        deviceLocation = { null },
                        savedPathStore = store,
                        messages = { TracePathViewModel.Messages("Empty", "Failed", "%d failed", "Load failed") },
                    ),
                )
                block(model)
            }
        } finally {
            modelScope.cancel()
        }
    }

    private fun success() = TraceResult(emptyList(), 10, true, null, PATH, HASH_SIZE)

    private companion object {
        const val WAIT_TIMEOUT_MS = 5_000L
        val RADIO = Uuid("00000000-0000-0000-0000-000000000001")
        val PATH = byteArrayOf(0x11)
        const val HASH_SIZE = 1
        const val TWO_BYTE_HASH_SIZE = 2
        const val FOUR_BYTE_HASH_SIZE = 4
        const val ONE_BYTE_TRACE_MODE = 0
        const val TWO_BYTE_TRACE_MODE = 1
        const val FOUR_BYTE_TRACE_MODE = 2
        const val TWO_OUTBOUND_HOPS = 2
        const val TWO_HOP_AUTO_RETURN_COUNT = 3
        const val STALE_TRACE_ERROR = "Trace failed"
        const val FRESH_BATCH_COUNT = 3
        const val CANCELLED_BATCH_COUNT = 5
        const val ERROR_DELAY_MS = 4_000L
        const val FLINT_HILL_ADVERT = 10L
        const val OTHER_TOWER_ADVERT = 50L
        const val TRACE_DURATION_MS = 10
        const val NEAR_TOWER_ADVERT = 100L
        const val FAR_TOWER_ADVERT = 200L
        const val NEAR_TOWER_LATITUDE = 37.0
        const val NEAR_TOWER_LONGITUDE = -122.0
        const val FAR_TOWER_LATITUDE = 38.0
        const val FAR_TOWER_LONGITUDE = -123.0
    }
}
