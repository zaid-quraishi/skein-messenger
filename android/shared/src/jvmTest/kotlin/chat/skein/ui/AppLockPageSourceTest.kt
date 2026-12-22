package chat.skein.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLockPageSourceTest {

    private val screens: String by lazy { File(sourceRoot(), "chat/skein/ui/Screens.kt").readText().replace("\r\n", "\n") }

    /** The App lock page: from its screen to the next page's docblock. */
    private val appLockPage: String by lazy {
        between(screens, "fun AppLockScreen(", "Settings > Chats: the **global** background default")
    }

    private fun function(name: String): String = between(appLockPage, "private fun $name(", "\n}\n")

    @Test
    fun `every PIN field on the App lock page is the masked number-pad field`() {
        assertFalse(appLockPage.contains("SkeinField("), "a plain text field opens a learning QWERTY keyboard and shows the PIN")
        assertTrue(appLockPage.contains("AppLockPinField("))
    }

    @Test
    fun `the fingerprint dialog never says the whole lock turns on or off`() {
        val row = function("AppLockFingerprintRow")
        assertFalse(row.contains("app_lock_turn_off"), "'Turn off app lock' on the fingerprint dialog — and on the decoy's page")
        assertFalse(row.contains("app_lock_turn_on"))
    }

    @Test
    fun `radios and the switch are one TalkBack stop each, with their row`() {
        assertFalse(Regex("""RadioButton\([^)]*onClick = \{""").containsMatchIn(appLockPage), "an unlabelled second stop per option")
        assertFalse(Regex("""Switch\([^)]*onCheckedChange = \{""").containsMatchIn(appLockPage), "an unlabelled 'Switch, off' stop")
    }

    @Test
    fun `the Privacy page names the Two-step PIN, which the App lock page tells the owner it is not`() {
        val row = between(screens, "private fun TwoStepPinRow(", "if (dialog)")
        assertTrue(
            row.contains("Res.string.section_two_step_pin"),
            "the App lock page says 'It is not your Two-step PIN': that row must be findable",
        )
    }

    private fun between(text: String, start: String, end: String): String {
        val from = text.indexOf(start)
        check(from >= 0) { "missing: $start" }
        val to = text.indexOf(end, from + start.length)
        return if (to < 0) text.substring(from) else text.substring(from, to)
    }

    private fun sourceRoot(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val here = dir ?: return@repeat
            File(here, "src/commonMain/kotlin").takeIf { it.isDirectory }?.let { return it }
            File(here, "shared/src/commonMain/kotlin").takeIf { it.isDirectory }?.let { return it }
            dir = here.parentFile
        }
        error("could not find shared/src/commonMain/kotlin from ${System.getProperty("user.dir")}")
    }
}
