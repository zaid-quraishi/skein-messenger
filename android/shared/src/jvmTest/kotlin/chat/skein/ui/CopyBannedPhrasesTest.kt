package chat.skein.ui

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Quiet is fine; untrue is not. */
class CopyBannedPhrasesTest {

    @Test
    fun `none of the consent-related keys claim encryption, privacy, secrecy or an inability to read`() {
        val offences = LOCALES.flatMap { locale ->
            KEYS.mapNotNull { key ->
                val value = stringValue(locale, key).lowercase()
                val hit = BANNED.firstOrNull { value.contains(it) }
                hit?.let { "$locale/$key contains \"$it\": $value" }
            }
        }

        assertTrue(
            offences.isEmpty(),
            "the app moved the words off-screen, not the claims into the app; detail lives on " +
                "the privacy policy page alone:\n" + offences.joinToString("\n"),
        )
    }

    @Test
    fun `the Privacy Policy row's description does not repeat its title, and Hindi names the document one way`() {
        val english = stringValue("values", "settings_desc_disclosure").lowercase()
        assertFalse(english.contains("privacy policy"), "the description repeats the row's title: $english")

        val hindi = stringValue("values-hi", "settings_desc_disclosure")
        assertFalse(hindi.contains("प्राइवेसी पॉलिसी"), "the description repeats the row's title: $hindi")
        val secondName = File(composeResourcesDir(), "values-hi/strings.xml").readText().contains("गोपनीयता नीति")
        assertFalse(secondName, "values-hi names the privacy policy \"गोपनीयता नीति\" somewhere; the app says प्राइवेसी पॉलिसी")
    }

    @Test
    fun `Hindi names notifications one way`() {
        val strays = File(composeResourcesDir(), "values-hi/strings.xml").readLines().filter { it.contains("सूचना") }
        assertEquals(emptyList(), strays, "values-hi says सूचना where the app says नोटिफ़िकेशन")
    }

    @Test
    fun `privacy_policy_lang names the language of its own locale`() {
        assertEquals("en", stringValue("values", "privacy_policy_lang"))
        assertEquals("hi", stringValue("values-hi", "privacy_policy_lang"))
    }

    private fun stringValue(locale: String, name: String): String {
        val file = File(composeResourcesDir(), "$locale/strings.xml")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = document.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            if (element.getAttribute("name") == name) return element.textContent
        }
        error("$locale/strings.xml has no <string name=\"$name\">")
    }

    private companion object {
        val LOCALES = listOf("values", "values-hi")
        val KEYS = listOf("auth_policy_line", "privacy_policy", "policy_updated", "policy_notice_dismiss", "settings_desc_disclosure")

        val BANNED = listOf(
            "encrypt",
            "end-to-end",
            "end to end",
            "private",
            "secure",
            "cannot read",
            "can't read",
        )
    }
}
