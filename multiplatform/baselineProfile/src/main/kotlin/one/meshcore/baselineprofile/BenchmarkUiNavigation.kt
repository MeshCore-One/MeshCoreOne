package one.meshcore.baselineprofile

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until

internal object BenchmarkUiNavigation {
    const val ARG_TARGET_APP_ID = "targetAppId"
    const val DEFAULT_APP_ID = "one.meshcore.app"
    const val TAB_CHATS = "tab_chats"
    const val TAB_NODES = "tab_nodes"
    const val TAB_TOOLS = "tab_tools"
    const val CONVERSATION_LIST_TAG = "conversation_list"
    const val CHAT_THREAD_LIST_TAG = "chat-thread-list"
    const val ONBOARDING_ROOT = "onboarding_root"
    const val ONBOARDING_GET_STARTED_TAG = "onboarding_get_started"
    const val ONBOARDING_PERMISSIONS_CONTINUE_TAG = "onboarding_permissions_continue"
    const val ONBOARDING_PAIR_TITLE_TAG = "onboarding_pair_title"
    const val ONBOARDING_NO_DEVICE_TAG = "onboarding_no_device_yet"
    const val ONBOARDING_NO_DEVICE_CONFIRM_TAG = "onboarding_no_device_confirm"
    const val DEMO_UNLOCK_TAP_COUNT = 3
    const val PERMISSION_ALLOW_BUTTON = "com.android.permissioncontroller:id/permission_allow_button"
    const val PERMISSION_ALLOW_FOREGROUND_BUTTON =
        "com.android.permissioncontroller:id/permission_allow_foreground_only_button"
    const val MAX_PERMISSION_DIALOGS = 3
    const val CLICK_RETRIES = 3
    const val SCROLL_PERCENT = 0.6f
    const val INITIAL_ROOT_TIMEOUT_MS = 5_000L
    const val ONBOARDING_CHECK_TIMEOUT_MS = 3_000L
    const val PERMISSION_TIMEOUT_MS = 1_500L
    const val STEP_TIMEOUT_MS = 3_000L
    const val BENCHMARK_ITERATIONS = 5
    val PRIMARY_TAB_TAGS = listOf("tab_chats", "tab_nodes", "tab_map", "tab_tools", "tab_settings")

    fun targetAppId(): String = InstrumentationRegistry.getArguments().getString(ARG_TARGET_APP_ID) ?: DEFAULT_APP_ID

    fun waitForInitialRoot(device: UiDevice) {
        device.wait(Until.hasObject(By.res(TAB_CHATS)), INITIAL_ROOT_TIMEOUT_MS) ||
            device.wait(Until.hasObject(By.res(ONBOARDING_ROOT)), ONBOARDING_CHECK_TIMEOUT_MS)
    }

    fun advancePastOnboardingIfShown(device: UiDevice, seedDemoFixtures: Boolean = false) {
        if (clickSafely(device, By.res(ONBOARDING_GET_STARTED_TAG), ONBOARDING_CHECK_TIMEOUT_MS)) {
            device.waitForIdle()
            clickSafely(device, By.res(ONBOARDING_PERMISSIONS_CONTINUE_TAG), STEP_TIMEOUT_MS)
            repeat(MAX_PERMISSION_DIALOGS) {
                val clicked = clickSafely(device, By.res(PERMISSION_ALLOW_BUTTON), PERMISSION_TIMEOUT_MS) ||
                    clickSafely(device, By.res(PERMISSION_ALLOW_FOREGROUND_BUTTON), PERMISSION_TIMEOUT_MS)
                if (!clicked) return@repeat
                device.waitForIdle()
            }
            if (seedDemoFixtures) {
                repeat(DEMO_UNLOCK_TAP_COUNT) {
                    clickSafely(device, By.res(ONBOARDING_PAIR_TITLE_TAG), STEP_TIMEOUT_MS)
                }
                device.waitForIdle()
                device.wait(Until.findObject(By.clickable(true).text("OK")), PERMISSION_TIMEOUT_MS)?.click()
                device.waitForIdle()
            }
            clickSafely(device, By.res(ONBOARDING_NO_DEVICE_TAG), STEP_TIMEOUT_MS)
            clickSafely(device, By.res(ONBOARDING_NO_DEVICE_CONFIRM_TAG), STEP_TIMEOUT_MS)
            device.waitForIdle()
        }
    }

    fun clickSafely(device: UiDevice, selector: BySelector, timeoutMs: Long): Boolean {
        repeat(CLICK_RETRIES) {
            val obj = device.wait(Until.findObject(selector), timeoutMs) ?: return false
            try {
                obj.click()
                return true
            } catch (_: StaleObjectException) {
                device.waitForIdle()
            }
        }
        return false
    }

    fun scrollSafely(
        device: UiDevice,
        selector: BySelector,
        direction: Direction,
        percent: Float,
        timeoutMs: Long = STEP_TIMEOUT_MS,
    ): Boolean {
        repeat(CLICK_RETRIES) {
            val obj = device.wait(Until.findObject(selector), timeoutMs) ?: return false
            try {
                obj.scroll(direction, percent)
                return true
            } catch (_: StaleObjectException) {
                device.waitForIdle()
            }
        }
        return false
    }

    fun clickFirstClickableChildSafely(
        device: UiDevice,
        parentSelector: BySelector,
        timeoutMs: Long = STEP_TIMEOUT_MS,
    ): Boolean {
        repeat(CLICK_RETRIES) {
            val parent = device.wait(Until.findObject(parentSelector), timeoutMs) ?: return false
            try {
                val child = parent.children.firstOrNull { it.isClickable } ?: return false
                child.click()
                return true
            } catch (_: StaleObjectException) {
                device.waitForIdle()
            }
        }
        return false
    }

    fun MacrobenchmarkScope.prepareTabForBenchmark(tabTag: String) {
        pressHome()
        startActivityAndWait()
        waitForInitialRoot(device)
        advancePastOnboardingIfShown(device)
        clickSafely(device, By.res(tabTag), STEP_TIMEOUT_MS)
        device.waitForIdle()
    }

    fun scrollContainer(device: UiDevice, preferredTag: String? = null) {
        val target = preferredTag?.let { device.wait(Until.findObject(By.res(it)), STEP_TIMEOUT_MS) }
            ?: device.wait(Until.findObject(By.scrollable(true)), STEP_TIMEOUT_MS)
        if (target != null) {
            target.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
            target.scroll(Direction.DOWN, SCROLL_PERCENT)
            target.scroll(Direction.UP, SCROLL_PERCENT)
            device.waitForIdle()
        }
    }

    private const val GESTURE_MARGIN_DIVISOR = 6
}
