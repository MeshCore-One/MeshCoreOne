package one.meshcore.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StartupBenchmarks {
    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startupNone() = startup(CompilationMode.None())

    @Test
    fun startupBaselineProfile() = startup(CompilationMode.Partial(BaselineProfileMode.Require))

    private fun startup(compilationMode: CompilationMode) {
        benchmarkRule.measureRepeated(
            packageName = BaselineProfileGenerator.targetAppId(),
            metrics = listOf(StartupTimingMetric()),
            compilationMode = compilationMode,
            startupMode = StartupMode.COLD,
            iterations = ITERATIONS,
        ) {
            pressHome()
            startActivityAndWait()
            val tabChats = By.res(BaselineProfileGenerator.TAB_CHATS)
            val onboarding = By.res(BaselineProfileGenerator.ONBOARDING_ROOT)
            val ready = device.wait(Until.hasObject(tabChats), WAIT_TIMEOUT_MS) ||
                device.wait(Until.hasObject(onboarding), WAIT_TIMEOUT_MS)
            if (!ready) {
                device.wait(
                    Until.hasObject(By.res(BaselineProfileGenerator.ONBOARDING_GET_STARTED_TAG)),
                    WAIT_TIMEOUT_MS,
                )
            }
        }
    }

    private companion object {
        const val ITERATIONS = 5
        const val WAIT_TIMEOUT_MS = 5_000L
    }
}
