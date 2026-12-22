package chat.skein.macrobenchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@LargeTest
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun coldStartToChatList() = measure(airplaneMode = false)

    @Test
    fun coldStartToChatListOffline() = measure(airplaneMode = true)

    private fun measure(airplaneMode: Boolean) {
        val device = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation

        if (airplaneMode) {
            // `cmd connectivity airplane-mode` is the only clean non-root path. `settings put
            // global airplane_mode_on 1` flips the persisted setting without changing radio
            // state, and the AIRPLANE_MODE broadcast is protected and throws from the shell.
            device.executeShellCommand("cmd connectivity airplane-mode enable").close()
            Thread.sleep(AIRPLANE_SETTLE_MS)
        }

        try {
            benchmarkRule.measureRepeated(
                packageName = targetPackageName(),
                metrics = listOf(StartupTimingMetric()),
                iterations = ITERATIONS,
                startupMode = StartupMode.COLD,
                // Matches Play's baseline-profile reality. Not Full(): nobody ships a fully
                // AOT-compiled app, so gating on one would be measuring a build that does not
                // exist.
                compilationMode = CompilationMode.Partial(),
            ) {
                pressHome()
                startActivityAndWait()
                // The chat list paints from SQLite with no loading gate. reportFullyDrawn()
                // has already fired by the time the list is scrollable; this is the belt to
                // that braces, and it fails the iteration rather than silently measuring a
                // blank screen.
                assertTrue(
                    "the chat list never became scrollable -- the fixture may not be pushed",
                    this.device.wait(Until.hasObject(By.scrollable(true)), SCROLL_WAIT_MS),
                )
            }
        } finally {
            if (airplaneMode) {
                device.executeShellCommand("cmd connectivity airplane-mode disable").close()
            }
        }
    }

    /*
     * The plugin publishes the real target as an instrumentation arg; the literal is only the
     * fallback.
     */
    private fun targetPackageName(): String =
        androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString(TARGET_PACKAGE_ARG) ?: DEFAULT_TARGET_PACKAGE

    private companion object {
        const val TARGET_PACKAGE_ARG = "androidx.benchmark.targetPackageName"
        const val DEFAULT_TARGET_PACKAGE = "chat.skein.app"
        const val ITERATIONS = 10
        const val SCROLL_WAIT_MS = 5_000L
        const val AIRPLANE_SETTLE_MS = 3_000L
    }
}
