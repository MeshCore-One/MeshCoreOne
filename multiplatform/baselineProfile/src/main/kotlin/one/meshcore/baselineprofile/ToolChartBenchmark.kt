package one.meshcore.baselineprofile

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ToolChartBenchmark {
    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun toolsSurfaceScrollFrameTiming() {
        benchmarkRule.measureRepeated(
            packageName = BenchmarkUiNavigation.targetAppId(),
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(),
            iterations = BenchmarkUiNavigation.BENCHMARK_ITERATIONS,
            startupMode = StartupMode.WARM,
            setupBlock = {
                with(BenchmarkUiNavigation) { prepareTabForBenchmark(BenchmarkUiNavigation.TAB_TOOLS) }
            },
        ) {
            BenchmarkUiNavigation.scrollContainer(device)
        }
    }
}
