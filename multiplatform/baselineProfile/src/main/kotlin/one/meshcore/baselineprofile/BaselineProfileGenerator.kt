package one.meshcore.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generateStartupProfile() {
        rule.collect(
            packageName = targetAppId(),
            includeInStartupProfile = true,
        ) {
            pressHome()
            startActivityAndWait()
            BenchmarkUiNavigation.waitForInitialRoot(device)
        }
    }

    @Test
    fun generateBaselineProfile() {
        rule.collect(
            packageName = targetAppId(),
            includeInStartupProfile = false,
        ) {
            pressHome()
            startActivityAndWait()
            BenchmarkUiNavigation.waitForInitialRoot(device)
            BenchmarkUiNavigation.advancePastOnboardingIfShown(device, seedDemoFixtures = true)
            for (tabTag in BenchmarkUiNavigation.PRIMARY_TAB_TAGS) {
                BenchmarkUiNavigation.clickSafely(device, By.res(tabTag), BenchmarkUiNavigation.STEP_TIMEOUT_MS)
                device.waitForIdle()
            }
            BenchmarkUiNavigation.clickSafely(device, By.res(TAB_CHATS), BenchmarkUiNavigation.STEP_TIMEOUT_MS)
            BenchmarkUiNavigation.scrollSafely(
                device = device,
                selector = By.res(BenchmarkUiNavigation.CONVERSATION_LIST_TAG),
                direction = Direction.DOWN,
                percent = BenchmarkUiNavigation.SCROLL_PERCENT,
            )
            device.waitForIdle()
            BenchmarkUiNavigation.clickFirstClickableChildSafely(
                device = device,
                parentSelector = By.res(BenchmarkUiNavigation.CONVERSATION_LIST_TAG),
            )
            device.waitForIdle()
            BenchmarkUiNavigation.scrollSafely(
                device = device,
                selector = By.res(BenchmarkUiNavigation.CHAT_THREAD_LIST_TAG),
                direction = Direction.UP,
                percent = BenchmarkUiNavigation.SCROLL_PERCENT,
            )
            device.waitForIdle()
        }
    }

    internal companion object {
        const val TAB_CHATS = BenchmarkUiNavigation.TAB_CHATS
        const val ONBOARDING_ROOT = BenchmarkUiNavigation.ONBOARDING_ROOT
        const val ONBOARDING_GET_STARTED_TAG = BenchmarkUiNavigation.ONBOARDING_GET_STARTED_TAG

        fun targetAppId(): String = BenchmarkUiNavigation.targetAppId()
    }
}
