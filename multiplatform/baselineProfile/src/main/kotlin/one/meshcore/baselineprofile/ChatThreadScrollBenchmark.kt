package one.meshcore.baselineprofile

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatThreadScrollBenchmark {
    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun scrollChatsAndThreadFrameTiming() {
        benchmarkRule.measureRepeated(
            packageName = BenchmarkUiNavigation.targetAppId(),
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(),
            iterations = BenchmarkUiNavigation.BENCHMARK_ITERATIONS,
            startupMode = StartupMode.WARM,
            setupBlock = {
                with(BenchmarkUiNavigation) { prepareTabForBenchmark(BenchmarkUiNavigation.TAB_CHATS) }
            },
        ) {
            BenchmarkUiNavigation.scrollContainer(device, BenchmarkUiNavigation.CONVERSATION_LIST_TAG)
            val threadList = device.wait(
                Until.findObject(By.res(BenchmarkUiNavigation.CHAT_THREAD_LIST_TAG)),
                BenchmarkUiNavigation.STEP_TIMEOUT_MS,
            )
            if (threadList != null) {
                BenchmarkUiNavigation.scrollContainer(device, BenchmarkUiNavigation.CHAT_THREAD_LIST_TAG)
            }
        }
    }
}
