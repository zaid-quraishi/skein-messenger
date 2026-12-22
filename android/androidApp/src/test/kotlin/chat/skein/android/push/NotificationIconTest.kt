package chat.skein.android.push

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Every posted notification carries Skein's own mark, never the stock chat bubble. */
class NotificationIconTest {

    @Test
    fun `AndroidNotifier posts with the Skein mark, not the stock bubble`() {
        assertUsesSkeinIcon(pushSourceFile("AndroidNotifier.kt"))
    }

    @Test
    fun `SkeinMessagingService posts with the Skein mark, not the stock bubble`() {
        assertUsesSkeinIcon(pushSourceFile("SkeinMessagingService.kt"))
    }

    private fun assertUsesSkeinIcon(file: File) {
        val text = file.readText()
        assertFalse(
            "${file.name} must not post with the platform's template icon (android.R.drawable.stat_notify_chat)",
            text.contains("android.R.drawable.stat_notify_chat"),
        )
        assertTrue(
            "${file.name} must post with Skein's own mark (R.drawable.ic_notification)",
            text.contains("R.drawable.ic_notification"),
        )
    }

    /**
     * `chat/skein/android/push/<name>`, found from the test's working directory.
     *
     * Gradle runs a module's tests from the module directory (`android/androidApp`), and the
     * walk upwards is what keeps this honest if that ever changes — an unfound file fails
     * loudly rather than passing an assertion nobody ran (the same reasoning as `shared`'s
     * `composeResourcesDir`).
     */
    private fun pushSourceFile(name: String): File {
        val relative = "src/main/kotlin/chat/skein/android/push/$name"
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(4) {
            val here = dir ?: return@repeat
            File(here, relative).takeIf { it.isFile }?.let { return it }
            File(here, "androidApp/$relative").takeIf { it.isFile }?.let { return it }
            dir = here.parentFile
        }
        error("could not find $relative from ${System.getProperty("user.dir")}")
    }
}
