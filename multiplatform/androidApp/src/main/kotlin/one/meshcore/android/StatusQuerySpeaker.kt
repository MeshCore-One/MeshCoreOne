package one.meshcore.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.concurrent.atomic.AtomicBoolean

// Process-scoped and main-looper serialized so speak() and idle shutdown() cannot race.
internal object StatusQuerySpeaker {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready: Boolean = false
    private var pendingFinish: (() -> Unit)? = null
    private val idleShutdownRunnable = Runnable { shutdownOnMain() }

    fun speak(context: Context, text: String, onDone: () -> Unit) {
        val finished = AtomicBoolean(false)
        val finish = { if (finished.compareAndSet(false, true)) onDone() }
        val appContext = context.applicationContext
        runOnMain {
            cancelIdleShutdownOnMain()
            val existing = engine
            if (existing != null && ready) {
                existing.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
                scheduleIdleShutdownOnMain()
                finish()
                return@runOnMain
            }
            if (existing != null) {
                shutdownOnMain()
            }
            pendingFinish = finish
            var created: TextToSpeech? = null
            var initCallbackFired = false
            var initSucceeded = false
            val instance = TextToSpeech(appContext) { status ->
                runOnMain {
                    val target = created
                    if (target == null) {
                        initCallbackFired = true
                        initSucceeded = status == TextToSpeech.SUCCESS
                        return@runOnMain
                    }
                    if (engine !== target) {
                        finish()
                        return@runOnMain
                    }
                    handleInitResultOnMain(target, status == TextToSpeech.SUCCESS, text, finish)
                }
            }
            created = instance
            engine = instance
            if (initCallbackFired) {
                handleInitResultOnMain(instance, initSucceeded, text, finish)
            }
        }
    }

    private fun handleInitResultOnMain(target: TextToSpeech, succeeded: Boolean, text: String, finish: () -> Unit) {
        if (pendingFinish === finish) pendingFinish = null
        if (succeeded && engine === target) {
            ready = true
            target.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
            scheduleIdleShutdownOnMain()
        } else {
            shutdownOnMain()
        }
        finish()
    }

    private fun shutdownOnMain() {
        cancelIdleShutdownOnMain()
        val current = engine
        engine = null
        ready = false
        val finish = pendingFinish
        pendingFinish = null
        current?.shutdown()
        finish?.invoke()
    }

    private fun cancelIdleShutdownOnMain() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
    }

    private fun scheduleIdleShutdownOnMain() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
        mainHandler.postDelayed(idleShutdownRunnable, IDLE_SHUTDOWN_DELAY_MS)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private const val UTTERANCE_ID = "status-query"
    internal const val IDLE_SHUTDOWN_DELAY_MS = 30_000L
}
