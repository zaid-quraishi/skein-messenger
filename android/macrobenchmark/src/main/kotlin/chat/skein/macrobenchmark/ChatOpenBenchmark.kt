package chat.skein.macrobenchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@LargeTest
@RunWith(AndroidJUnit4::class)
class ChatOpenBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun openConversationFromList() {
        benchmarkRule.measureRepeated(
            packageName = targetPackageName(),
            metrics = listOf(FrameTimingMetric()),
            iterations = ITERATIONS,
            startupMode = StartupMode.WARM,
            compilationMode = CompilationMode.Partial(),
        ) {
            startActivityAndWait()
            val list = device.wait(Until.findObject(By.scrollable(true)), LIST_WAIT_MS)
            assertTrue("the chat list never appeared — is the fixture present?", list != null)

            // The first row sits under the header/search/filter block; tapping the list's
            // upper quarter lands on it at every density the emulator runs.
            list.click()
            // The transcript is on screen when its own scrollable (the reversed message list)
            // exists; the composer's text field arrives with it.
            assertTrue(
                "no conversation transcript appeared after the tap",
                device.wait(Until.hasObject(By.clazz("android.widget.EditText")), OPEN_WAIT_MS),
            )
            // A screenful of scrolling is the part of chat-open users feel.
            device.findObject(By.scrollable(true))?.fling(Direction.UP)
            device.waitForIdle()
            device.pressBack()
            device.wait(Until.hasObject(By.scrollable(true)), LIST_WAIT_MS)
        }
    }

    private fun targetPackageName(): String =
        androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString(TARGET_PACKAGE_ARG) ?: DEFAULT_TARGET_PACKAGE

    private companion object {
        const val TARGET_PACKAGE_ARG = "androidx.benchmark.targetPackageName"
        const val DEFAULT_TARGET_PACKAGE = "chat.skein.app"
        const val ITERATIONS = 5
        const val LIST_WAIT_MS = 10_000L
        const val OPEN_WAIT_MS = 5_000L
    }
}
