package one.meshcore.meshseq

import uniffi.mc1_ffi.FfiCancelToken
import uniffi.mc1_ffi.MeshSeqPreparedPlan
import uniffi.mc1_ffi.MeshSeqSynthHandle
import uniffi.mc1_ffi.prepareMeshSeqPlan
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

object MeshSeqSynth {
    const val DEFAULT_SAMPLE_RATE: Int = 44_100
    const val DEFAULT_MAX_LOOP_DURATION_SECONDS: Double = 300.0

    class Plan internal constructor(private val inner: MeshSeqPreparedPlan) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        val isPlayable: Boolean
            get() = inner.isPlayable()

        val passDurationSeconds: Double
            get() = inner.passDurationSeconds()

        fun createStream(
            sampleRate: Double = DEFAULT_SAMPLE_RATE.toDouble(),
            looping: Boolean = false,
            startTimeSeconds: Double = 0.0,
            maxOutputSeconds: Double? = null,
        ): Stream = Stream(
            inner.createStream(
                sampleRate = sampleRate,
                looping = looping,
                startTimeSeconds = startTimeSeconds,
                maxOutputSeconds = maxOutputSeconds,
            ),
        )

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                inner.close()
            }
        }
    }

    class Stream internal constructor(private val handle: MeshSeqSynthHandle) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        val isFinished: Boolean
            get() = handle.isFinished()

        fun renderChunkF32Le(frameCount: Int, looping: Boolean): ByteArray? {
            if (frameCount <= 0) return null
            return handle.renderChunkF32Le(frameCount = frameCount.toUInt(), looping = looping)
        }

        fun renderChunkInto(destination: FloatArray, frameCount: Int = destination.size, looping: Boolean): Int {
            val count = minOf(frameCount, destination.size)
            val bytes = renderChunkF32Le(frameCount = count, looping = looping) ?: return 0
            return unpackSamplesF32Le(bytes = bytes, destination = destination)
        }

        fun renderChunk(frameCount: Int, looping: Boolean): FloatArray? {
            val bytes = renderChunkF32Le(frameCount = frameCount, looping = looping) ?: return null
            val sampleCount = bytes.size / Float.SIZE_BYTES
            val output = FloatArray(sampleCount)
            unpackSamplesF32Le(bytes = bytes, destination = output)
            return output
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                handle.close()
            }
        }
    }

    fun prepare(canonicalText: String, cancel: FfiCancelToken? = null): Plan? {
        val plan = prepareMeshSeqPlan(canonicalText = canonicalText, cancel = cancel) ?: return null
        return Plan(plan)
    }

    fun unpackSamplesF32Le(bytes: ByteArray, destination: FloatArray): Int {
        val sampleCount = minOf(bytes.size / Float.SIZE_BYTES, destination.size)
        if (sampleCount <= 0) return 0
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(destination, 0, sampleCount)
        return sampleCount
    }
}
