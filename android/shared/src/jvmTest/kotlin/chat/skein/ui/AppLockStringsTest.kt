package chat.skein.ui

import chat.skein.resources.Res
import chat.skein.resources.app_lock_mismatch
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLockStringsTest {

    @Test
    fun `every agreed key exists in both locales it was split across`() {
        val agreed = agreedKeys()
        assertTrue(agreed.size >= 40, "the fixture itself should name roughly 42 keys, found ${agreed.size}")

        val sharedEn = keysIn(File(composeResourcesDir(), "values/strings.xml"))
        val sharedHi = keysIn(File(composeResourcesDir(), "values-hi/strings.xml"))
        val appEn = keysIn(File(androidAppResDir(), "values/strings.xml"))
        val appHi = keysIn(File(androidAppResDir(), "values-hi/strings.xml"))

        val missingEn = agreed - (sharedEn + appEn)
        val missingHi = agreed - (sharedHi + appHi)

        assertTrue(missingEn.isEmpty(), "agreed keys missing from the English resources: $missingEn")
        assertTrue(missingHi.isEmpty(), "agreed keys missing from the Hindi resources: $missingHi")
    }

    @Test
    fun `no app-lock string says passcode, names the decoy, or names duress`() {
        val offences = allAppLockValues().flatMap { (locale, key, value) ->
            val lower = value.lowercase()
            BANNED.filter { lower.contains(it) }.map { "$locale/$key contains \"$it\": $value" }
        }

        assertTrue(offences.isEmpty(), offences.joinToString("\n"))
    }

    @Test
    fun `no app-lock string is a bare unqualified PIN`() {
        val bare = allAppLockValues().filter { (_, _, value) -> value.trim().equals("PIN", ignoreCase = true) }
        assertTrue(bare.isEmpty(), "a bare \"PIN\" is ambiguous with the Two-step PIN: $bare")
    }

    /**
     * No app-lock key is one of the Two-step PIN's own keys, and the app-lock screen's own
     * Kotlin never reaches for one of those keys either — the second half is what actually
     * proves "never reused", since two DIFFERENT keys could still be given identical strings
     * by hand; this instead proves the SOURCE that renders the app-lock page never names a
     * Two-step PIN resource at all.
     */
    @Test
    fun `no app-lock key collides with a Two-step PIN key, and the app-lock screen never renders one`() {
        val agreed = agreedKeys()
        val twoStepKeys = setOf(
            "section_two_step_pin", "two_step_pin_title", "two_step_pin_note",
            "two_step_on", "two_step_off", "auth_pin_locked", "auth_pin_notice", "auth_pin_wrong",
            "label_six_digit_pin", "label_pin", "action_set_pin", "action_change_pin", "action_turn_off_pin",
        )
        assertTrue(
            (agreed intersect twoStepKeys).isEmpty(),
            "an app-lock key reused a Two-step PIN key: ${agreed intersect twoStepKeys}",
        )

        val screensSource = File(sourceRoot(), "chat/skein/ui/Screens.kt").readText()
        val afterStart = screensSource.substringAfter("fun AppLockScreen(")
        val nextFunAt = afterStart.indexOf("\nfun ").let { if (it < 0) afterStart.length else it }
        val appLockScreenBody = afterStart.substring(0, nextFunAt)
        twoStepKeys.forEach {
            assertFalse(
                appLockScreenBody.contains("Res.string.$it"),
                "AppLockScreen renders the Two-step PIN's own $it, and the two must never be mixed",
            )
        }
    }

    @Test
    fun `a mismatched confirmation says so, and only once both entries are complete`() {
        val en = keysIn(File(composeResourcesDir(), "values/strings.xml"))
        val hi = keysIn(File(composeResourcesDir(), "values-hi/strings.xml"))
        listOf("app_lock_mismatch", "app_lock_changed", "app_lock_locked_seconds", "app_lock_locked_minutes").forEach { key ->
            assertTrue(key in en && key in hi, "$key must exist in values/ and values-hi/")
        }

        assertEquals(Res.string.app_lock_mismatch, appLockNewPinError("123456", "123465"))
        assertEquals(null, appLockNewPinError("123456", "123456"), "equal: no error")
        assertEquals(null, appLockNewPinError("123456", "1234"), "still typing: no error")
        assertEquals(null, appLockNewPinError("1234", "1234"), "incomplete: no error")
    }

    // --- helpers -----------------------------------------------------------------------

    private data class Value(val locale: String, val key: String, val value: String)

    private fun allAppLockValues(): List<Value> {
        val agreed = agreedKeys()
        val files = listOf(
            "shared/values" to File(composeResourcesDir(), "values/strings.xml"),
            "shared/values-hi" to File(composeResourcesDir(), "values-hi/strings.xml"),
            "androidApp/values" to File(androidAppResDir(), "values/strings.xml"),
            "androidApp/values-hi" to File(androidAppResDir(), "values-hi/strings.xml"),
        )
        return files.flatMap { (locale, file) ->
            val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            // A `<plurals>` element's text is every quantity's wording, so each one is
            // checked.
            listOf("string", "plurals").flatMap { tag ->
                val nodes = document.getElementsByTagName(tag)
                (0 until nodes.length).mapNotNull { i ->
                    val element = nodes.item(i) as Element
                    val name = element.getAttribute("name")
                    if (name in agreed) Value(locale, name, element.textContent) else null
                }
            }
        }
    }

    private fun keysIn(file: File): Set<String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        return listOf("string", "plurals").flatMap { tag ->
            val nodes = document.getElementsByTagName(tag)
            (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("name") }
        }.toSet()
    }

    private fun agreedKeys(): Set<String> {
        val text = File(fixturesDir(), "strings-en.xml").readText()
        return Regex("""name="([a-z_0-9]+)"""").findAll(text).map { it.groupValues[1] }.toSet()
    }

    private fun fixturesDir(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val here = dir ?: return@repeat
            File(here, "tests/fixtures/app-lock").takeIf { it.isDirectory }?.let { return it }
            dir = here.parentFile
        }
        error("could not find tests/fixtures/app-lock from ${System.getProperty("user.dir")}")
    }

    private fun androidAppResDir(): File {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(6) {
            val here = dir ?: return@repeat
            File(here, "androidApp/src/main/res").takeIf { it.isDirectory }?.let { return it }
            dir = here.parentFile
        }
        error("could not find androidApp/src/main/res from ${System.getProperty("user.dir")}")
    }

    private fun sourceRoot(): File = File(composeResourcesDir().parentFile, "kotlin")

    private companion object {
        val BANNED = listOf("passcode", "decoy", "duress")
    }
}
