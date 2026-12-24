package one.meshcore.chat.mcoimg

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import one.meshcore.core.resources.R
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageCodecException
import one.meshcore.mcoimg.MCOImageRaster
import one.meshcore.mcoimg.MCOImageV3Codec
import one.meshcore.mcoimg.MCOImageV4Codec
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

@Immutable
data class PixelPaintDraftState(
    val pixels: List<Int> = List(PixelPaintDraft.CELL_COUNT) { PixelPaintDraft.BACKGROUND },
    val selectedColor: Int = PixelPaintDraft.INITIAL_BRUSH,
    val tool: PixelPaintTool = PixelPaintTool.BRUSH,
    val undoStack: List<List<Int>> = emptyList(),
    val redoStack: List<List<Int>> = emptyList(),
    val paintedCellRevision: Int = 0,
    val encodedByteCount: Int? = null,
    val isSubmitting: Boolean = false,
    val isAdmitting: Boolean = false,
    val errorTitle: String? = null,
    val errorMessage: String? = null,
) {
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val isBlank: Boolean get() = pixels.all { it == PixelPaintDraft.BACKGROUND }
    val image: MCOImageRaster
        get() = MCOImageRaster(
            width = PixelPaintDraft.SIDE,
            height = PixelPaintDraft.SIDE,
            profile = PixelPaintDraft.PROFILE,
            pixels = pixels,
        )

    fun isOverBudget(transport: PixelPaintTransport): Boolean =
        encodedByteCount?.let { it > transport.byteLimit } == true
}

data class PixelPaintErrorMessages(
    val unableToSendTitle: String = "",
    val unableToSendMessage: String = "",
    val encodingFailedTitle: String = "",
    val encodingFailed: String = "",
    val tooLargeTitle: String = "",
    val tooLargeDirect: (bytes: Int, limit: Int) -> String = { bytes, limit -> "$bytes/$limit" },
    val tooLargeChannel: (bytes: Int, limit: Int) -> String = { bytes, limit -> "$bytes/$limit" },
)

class PixelPaintDraft {
    private val mutableState = MutableStateFlow(PixelPaintDraftState())
    val state: StateFlow<PixelPaintDraftState> = mutableState.asStateFlow()

    internal var previousCell: Pair<Int, Int>? = null
    internal var strokeStart: List<Int>? = null
    private var submissionGeneration: Long = 0L
    private var submissionJob: Job? = null

    data class Attempt(val snapshot: MCOImageRaster, val generation: Long)

    private sealed interface SubmissionResult {
        data object Admitted : SubmissionResult
        data object Rejected : SubmissionResult
        data object Retired : SubmissionResult
        data class Failed(val title: String, val message: String) : SubmissionResult
    }

    internal fun current(): PixelPaintDraftState = mutableState.value

    internal fun updateState(transform: (PixelPaintDraftState) -> PixelPaintDraftState) {
        mutableState.update(transform)
    }

    fun remove() {
        submissionGeneration += 1L
        submissionJob?.cancel()
        submissionJob = null
        resetPixels()
        mutableState.update {
            it.copy(
                isSubmitting = false,
                isAdmitting = false,
                errorTitle = null,
                errorMessage = null,
            )
        }
    }

    fun clearError() {
        mutableState.update { it.copy(errorTitle = null, errorMessage = null) }
    }

    fun begin(isReady: () -> Boolean): Attempt? {
        val snapshot = current()
        if (snapshot.isSubmitting || !isReady()) return null
        mutableState.update {
            it.copy(
                isSubmitting = true,
                isAdmitting = false,
                errorTitle = null,
                errorMessage = null,
            )
        }
        return Attempt(snapshot = snapshot.image, generation = submissionGeneration)
    }

    fun track(job: Job) {
        submissionJob = job
    }

    @Suppress("LongParameterList")
    suspend fun run(
        attempt: Attempt,
        transport: PixelPaintTransport,
        senderName: () -> String,
        isReady: () -> Boolean,
        onSend: suspend (String) -> Boolean,
        onWillSend: () -> Unit,
        onAdmitted: () -> Unit,
        messages: PixelPaintErrorMessages = PixelPaintErrorMessages(),
        encode: suspend (MCOImageRaster, PixelPaintTransport) -> String = ::encodePixelDrawing,
    ) {
        if (!isCurrent(attempt.generation)) return
        val result = outcome(
            snapshot = attempt.snapshot,
            transport = transport,
            generation = attempt.generation,
            senderName = senderName,
            isReady = isReady,
            onSend = onSend,
            onWillSend = onWillSend,
            messages = messages,
            encode = encode,
        )
        settle(result, generation = attempt.generation, messages = messages, onAdmitted = onAdmitted)
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught", "ReturnCount")
    private suspend fun outcome(
        snapshot: MCOImageRaster,
        transport: PixelPaintTransport,
        generation: Long,
        senderName: () -> String,
        isReady: () -> Boolean,
        onSend: suspend (String) -> Boolean,
        onWillSend: () -> Unit,
        messages: PixelPaintErrorMessages,
        encode: suspend (MCOImageRaster, PixelPaintTransport) -> String,
    ): SubmissionResult {
        val text = try {
            encode(snapshot, transport)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return failedOrRetired(generation, messages.encodingFailedTitle, messages.encodingFailed)
        }
        if (!isCurrent(generation)) return SubmissionResult.Retired
        if (!isReady()) return SubmissionResult.Failed(messages.unableToSendTitle, messages.unableToSendMessage)
        val bytes = try {
            transport.encodedByteCount(text = text, senderName = senderName())
        } catch (_: MCOImageCodecException) {
            return failedOrRetired(generation, messages.encodingFailedTitle, messages.encodingFailed)
        }
        if (!isCurrent(generation)) return SubmissionResult.Retired
        val limit = transport.byteLimit
        if (bytes > limit) {
            val detail = if (transport.isChannel) {
                messages.tooLargeChannel(bytes, limit)
            } else {
                messages.tooLargeDirect(bytes, limit)
            }
            return SubmissionResult.Failed(messages.tooLargeTitle, detail)
        }
        mutableState.update { it.copy(isAdmitting = true) }
        onWillSend()
        val accepted = onSend(text)
        if (!isCurrent(generation)) return SubmissionResult.Retired
        return if (accepted) SubmissionResult.Admitted else SubmissionResult.Rejected
    }

    private suspend fun isCurrent(generation: Long): Boolean {
        currentCoroutineContext().ensureActive()
        return submissionGeneration == generation
    }

    private suspend fun failedOrRetired(generation: Long, title: String, message: String): SubmissionResult =
        if (isCurrent(generation)) {
            SubmissionResult.Failed(title, message)
        } else {
            SubmissionResult.Retired
        }

    private suspend fun settle(
        result: SubmissionResult,
        generation: Long,
        messages: PixelPaintErrorMessages,
        onAdmitted: () -> Unit,
    ) {
        if (!isCurrent(generation)) return
        when (result) {
            SubmissionResult.Admitted -> {
                remove()
                onAdmitted()
            }

            SubmissionResult.Rejected -> {
                mutableState.update {
                    it.copy(
                        errorTitle = messages.unableToSendTitle,
                        errorMessage = messages.unableToSendMessage,
                        isSubmitting = false,
                        isAdmitting = false,
                    )
                }
            }

            is SubmissionResult.Failed -> {
                mutableState.update {
                    it.copy(
                        errorTitle = result.title,
                        errorMessage = result.message,
                        isSubmitting = false,
                        isAdmitting = false,
                    )
                }
            }

            SubmissionResult.Retired -> Unit
        }
    }

    companion object {
        const val SIDE = 16
        const val CELL_COUNT = SIDE * SIDE
        const val PROFILE = 2
        const val BACKGROUND = 0
        const val INITIAL_BRUSH = 2
        const val HISTORY_LIMIT = 100
        private val COLOR_NAME_RES = intArrayOf(
            R.string.chats_mcoimg_color_name_white,
            R.string.chats_mcoimg_color_name_gray,
            R.string.chats_mcoimg_color_name_black,
            R.string.chats_mcoimg_color_name_red,
            R.string.chats_mcoimg_color_name_yellow,
            R.string.chats_mcoimg_color_name_green,
            R.string.chats_mcoimg_color_name_blue,
            R.string.chats_mcoimg_color_name_purple,
        )

        @StringRes
        fun colorNameRes(index: Int): Int? = COLOR_NAME_RES.getOrNull(index)
    }
}

private const val BYTE_SPACE = 256
private const val BYTE_MASK = 0xFF

suspend fun encodePixelDrawing(
    image: MCOImageRaster,
    transport: PixelPaintTransport,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    randomNonce: () -> Int = { Random.nextInt(BYTE_SPACE) },
): String = withContext(dispatcher) {
    val body = MCOImageV3Codec.encode(image, nonce = randomNonce() and BYTE_MASK)
    val payload = if (transport == PixelPaintTransport.CHANNEL_DATA) {
        val wrapped = MCOImageV4Codec.wrappingV3Body(body)
        ByteArray(1 + wrapped.size).apply {
            this[0] = MCOImageCodec.V4_SUBTYPE.toByte()
            wrapped.copyInto(this, destinationOffset = 1)
        }
    } else {
        ByteArray(1 + body.size).apply {
            this[0] = MCOImageCodec.V3_SUBTYPE.toByte()
            body.copyInto(this, destinationOffset = 1)
        }
    }
    MCOImageCodec.text(fromAppPayload = payload)
}

private val NEIGHBOR_OFFSETS = listOf(
    0 to -1,
    0 to 1,
    -1 to 0,
    1 to 0,
)

private fun isInsideCanvas(x: Int, y: Int): Boolean =
    x in 0 until PixelPaintDraft.SIDE && y in 0 until PixelPaintDraft.SIDE

private fun blankCanvas(): List<Int> = List(PixelPaintDraft.CELL_COUNT) { PixelPaintDraft.BACKGROUND }

fun PixelPaintDraft.selectTool(tool: PixelPaintTool) {
    if (current().isSubmitting) return
    updateState { it.copy(tool = tool) }
}

fun PixelPaintDraft.selectColor(index: Int) {
    if (current().isSubmitting) return
    updateState {
        it.copy(
            selectedColor = index,
            tool = if (it.tool == PixelPaintTool.ERASER) PixelPaintTool.BRUSH else it.tool,
        )
    }
}

fun PixelPaintDraft.paint(x: Int, y: Int) {
    val snapshot = current()
    if (snapshot.isSubmitting) return
    if (!isInsideCanvas(x, y)) {
        previousCell = null
        return
    }
    if (strokeStart == null) strokeStart = snapshot.pixels
    val color = if (snapshot.tool == PixelPaintTool.ERASER) PixelPaintDraft.BACKGROUND else snapshot.selectedColor
    val start = previousCell ?: (x to y)
    val steps = max(abs(x - start.first), abs(y - start.second))
    val nextPixels = snapshot.pixels.toMutableList()
    var changed = false
    for (step in 0..steps) {
        val fraction = if (steps == 0) 0.0 else step.toDouble() / steps.toDouble()
        val column = start.first + ((x - start.first) * fraction).roundToInt()
        val row = start.second + ((y - start.second) * fraction).roundToInt()
        val index = row * PixelPaintDraft.SIDE + column
        if (nextPixels[index] != color) {
            nextPixels[index] = color
            changed = true
        }
    }
    previousCell = x to y
    if (changed) {
        updateState {
            it.copy(
                pixels = nextPixels,
                paintedCellRevision = it.paintedCellRevision + 1,
            )
        }
    }
}

fun PixelPaintDraft.endStroke() {
    val start = strokeStart
    val snapshot = current()
    if (start != null && start != snapshot.pixels) {
        updateState { state ->
            state.copy(
                undoStack = appendHistory(state.undoStack, start),
                redoStack = emptyList(),
            )
        }
    }
    previousCell = null
    strokeStart = null
}

fun PixelPaintDraft.fill(x: Int, y: Int) {
    if (current().isSubmitting || !isInsideCanvas(x, y)) return
    endStroke()
    val snapshot = current()
    val target = snapshot.pixels[y * PixelPaintDraft.SIDE + x]
    val replacement = snapshot.selectedColor
    if (target == replacement) return
    val filled = floodFillPixels(snapshot.pixels, x = x, y = y, target = target, replacement = replacement)
    updateState {
        it.copy(
            undoStack = appendHistory(it.undoStack, snapshot.pixels),
            redoStack = emptyList(),
            pixels = filled,
        )
    }
}

fun PixelPaintDraft.undo() {
    if (current().isSubmitting) return
    endStroke()
    updateState { state ->
        val previous = state.undoStack.lastOrNull() ?: return@updateState state
        state.copy(
            undoStack = state.undoStack.dropLast(1),
            redoStack = state.redoStack + listOf(state.pixels),
            pixels = previous,
        )
    }
}

fun PixelPaintDraft.redo() {
    if (current().isSubmitting) return
    endStroke()
    updateState { state ->
        val next = state.redoStack.lastOrNull() ?: return@updateState state
        state.copy(
            undoStack = state.undoStack + listOf(state.pixels),
            redoStack = state.redoStack.dropLast(1),
            pixels = next,
        )
    }
}

fun PixelPaintDraft.clear() {
    if (current().isSubmitting) return
    endStroke()
    val snapshot = current()
    if (snapshot.isBlank) return
    updateState { state ->
        state.copy(
            undoStack = appendHistory(state.undoStack, snapshot.pixels),
            redoStack = emptyList(),
            pixels = blankCanvas(),
        )
    }
}

fun PixelPaintDraft.resetPixels() {
    previousCell = null
    strokeStart = null
    updateState { state ->
        state.copy(
            pixels = blankCanvas(),
            undoStack = emptyList(),
            redoStack = emptyList(),
            tool = PixelPaintTool.BRUSH,
            encodedByteCount = null,
        )
    }
}

suspend fun PixelPaintDraft.measure(
    transport: PixelPaintTransport,
    senderName: String,
    encode: suspend (MCOImageRaster, PixelPaintTransport) -> String = ::encodePixelDrawing,
) {
    val snapshot = current()
    val measuredPixels = snapshot.pixels
    val count = try {
        val text = encode(snapshot.image, transport)
        transport.encodedByteCount(text = text, senderName = senderName)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: MCOImageCodecException) {
        null
    }
    currentCoroutineContext().ensureActive()
    if (current().pixels == measuredPixels) {
        updateState { it.copy(encodedByteCount = count) }
    }
}

private fun floodFillPixels(source: List<Int>, x: Int, y: Int, target: Int, replacement: Int): List<Int> {
    val filled = source.toMutableList()
    val pending = ArrayDeque<Pair<Int, Int>>()
    pending.addLast(x to y)
    while (pending.isNotEmpty()) {
        val (column, row) = pending.removeLast()
        val index = row * PixelPaintDraft.SIDE + column
        if (filled[index] != target) continue
        filled[index] = replacement
        for ((dx, dy) in NEIGHBOR_OFFSETS) {
            val nextX = column + dx
            val nextY = row + dy
            if (isInsideCanvas(nextX, nextY)) {
                pending.addLast(nextX to nextY)
            }
        }
    }
    return filled
}

private fun appendHistory(stack: List<List<Int>>, previous: List<Int>): List<List<Int>> {
    val appended = stack + listOf(previous)
    val overflow = appended.size - PixelPaintDraft.HISTORY_LIMIT
    return if (overflow > 0) appended.drop(overflow) else appended
}
