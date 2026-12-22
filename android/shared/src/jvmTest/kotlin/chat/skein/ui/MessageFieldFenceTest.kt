package chat.skein.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessageFieldFenceTest {

    @Test
    fun `the composer, the preview, the edit bar and the thread type only into MessageField`() {
        assertEquals(emptyList(), (SURFACES + HOSTS).flatMap { offenders(source(it), it) })
        SURFACES.forEach { assertTrue(body(source(it), it).contains("MessageField("), "$it types into a MessageField") }
    }

    private fun source(surface: String): String =
        File(sourceRoot(), "chat/skein/ui/${requireNotNull(FILES[surface]) { "no file for $surface" }}").readText().replace("\r\n", "\n")

    /**
     * The receiver is attached on [chat.skein.platform.MediaPlatform.receivesContent], false
     * on the desktop JVM; Android must say true, or every message field refuses Gboard again.
     */
    @Test
    fun `Android declares that its message fields receive content`() {
        val android = File(sourceRoot(), "../../../../androidApp/src/main/kotlin/chat/skein/android/media/AndroidMediaPlatform.kt")
        assertTrue(android.readText().contains("override val receivesContent: Boolean = true"))
    }

    @Test
    fun `the fence can fail`() {
        val old = """
            |private fun EditBar(target: Bubble, vm: ConversationViewModel) {
            |    SkeinField(text, { text = it }, "edit")
            |}
            |private fun Other() {
            |    BasicTextField(value = "", onValueChange = {})
            |}
        """.trimMargin()
        assertEquals(listOf("EditBar: SkeinField("), offenders(old, "EditBar"), "a raw field in a surface is caught, one outside it is not")
    }

    private fun offenders(source: String, surface: String): List<String> =
        RAW.filter { body(source, surface).contains(it) }.map { "$surface: $it" }

    /** From `fun <surface>(` to the first line that closes a top-level declaration. */
    private fun body(source: String, surface: String): String {
        val start = source.indexOf("fun $surface(")
        assertTrue(start >= 0, "found $surface")
        val end = source.indexOf("\n}\n", start).let { if (it < 0) source.length else it }
        return source.substring(start, end)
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

    private companion object {
        val SURFACES = listOf("FieldRow", "PreviewCaption", "ThreadComposer")

        val HOSTS = listOf("ThreadScreen", "ComposerBar", "ComposerPill", "MediaPreview", "MediaSheetContent")
        val RAW = listOf("BasicTextField(", "SkeinField(")

        val FILES = mapOf(
            "ComposerBar" to "Composer.kt",
            "ComposerPill" to "Composer.kt",
            "FieldRow" to "Composer.kt",
            "MediaSheetContent" to "Composer.kt",
            "MediaPreview" to "MediaPreview.kt",
            "PreviewCaption" to "MediaPreview.kt",
            "ThreadComposer" to "ThreadScreen.kt",
            "ThreadScreen" to "ThreadScreen.kt",
        )
    }
}
