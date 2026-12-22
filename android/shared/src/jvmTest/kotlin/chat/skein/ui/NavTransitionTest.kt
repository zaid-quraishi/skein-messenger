package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class NavTransitionTest {

    @Test
    fun `a push slides the new screen in from the side and settles in 250ms`() = runComposeUiTest {
        lateinit var nav: NavHostController
        setContent {
            Box(Modifier.size(400.dp, 600.dp)) {
                nav = rememberNavController()
                NavHost(
                    navController = nav,
                    startDestination = "a",
                    enterTransition = { navEnter() },
                    exitTransition = { navExit() },
                    popEnterTransition = { navPopEnter() },
                    popExitTransition = { navPopExit() },
                ) {
                    composable("a") { Box(Modifier.fillMaxSize().testTag("a")) { Text("A") } }
                    composable("b") { Box(Modifier.fillMaxSize().testTag("b")) { Text("B") } }
                }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        runOnIdle { nav.navigate("b") }
        mainClock.advanceTimeBy(NavMotion.DURATION_MS / 3L)

        val sliding = onNodeWithTag("b").getUnclippedBoundsInRoot().left
        assertTrue(sliding.value > 0f, "a third of the way in, B is still to the side: left = $sliding")

        mainClock.advanceTimeBy(NavMotion.DURATION_MS.toLong())
        assertEquals(0f, onNodeWithTag("b").getUnclippedBoundsInRoot().left.value, "settled after 250ms")
        mainClock.autoAdvance = true
    }

    @Test
    fun `the 700ms fade is gone from the app`() {
        val app = File(sourceRoot(), "chat/skein/ui/SkeinApp.kt").readText()
        assertFalse(app.contains("NAV_FADE_MS"), "SkeinApp still names the old fade")
        assertTrue(app.contains("navEnter()"), "the NavHost uses the shared-axis motion")
    }

    private fun sourceRoot(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val here = dir ?: return@repeat
            File(here, "src/commonMain/kotlin").takeIf { it.isDirectory }?.let { return it }
            File(here, "shared/src/commonMain/kotlin").takeIf { it.isDirectory }?.let { return it }
            dir = here.parentFile
        }
        error("could not find shared/src/commonMain/kotlin")
    }
}
