package chat.skein.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test

/**
 * Exercises exactly the two things that matter for perceived speed: cold start, and a
 * chat-list scroll.
 */
class StartupBaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    /*
     * `chat.skein.app` is :androidApp's applicationId, not its namespace
     * (`chat.skein.android`) and not the shared package prefix (`chat.skein`) — Macrobenchmark
     * resolves this through the package manager, so anything else fails with "Unable to find
     * target package". The `androidx.baselineprofile` plugin publishes the target's real
     * applicationId as an instrumentation argument, which also survives any variant-level
     * suffix; the literal is only the fallback for running this class outside the plugin's own
     * tasks.
     */
    @Test
    fun coldStartAndChatListScroll() = rule.collect(packageName = targetPackageName()) {
        pressHome()
        startActivityAndWait()

        // The chat list paints from SQLite; there is no loading state that waits on a socket,
        // a sync, or an auth check.
        device.wait(Until.hasObject(By.scrollable(true)), SCROLL_WAIT_MS)
        device.findObject(By.scrollable(true))?.let { list ->
            list.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
            repeat(SCROLLS) {
                list.scroll(Direction.DOWN, 1f)
                device.waitForIdle()
            }
        }
    }

    private fun targetPackageName(): String =
        InstrumentationRegistry.getArguments().getString(TARGET_PACKAGE_ARG) ?: DEFAULT_TARGET_PACKAGE

    private companion object {
        const val TARGET_PACKAGE_ARG = "androidx.benchmark.targetPackageName"
        const val DEFAULT_TARGET_PACKAGE = "chat.skein.app"
        const val SCROLL_WAIT_MS = 5_000L
        const val GESTURE_MARGIN_DIVISOR = 5
        const val SCROLLS = 3
    }
}
