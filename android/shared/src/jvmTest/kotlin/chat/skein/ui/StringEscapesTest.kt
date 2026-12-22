package chat.skein.ui

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `composeResources` is not `res/`, and the escaping rules are not the same.
 *
 * The two directories hold files with the same name, the same schema and the same `<string>`
 * elements, and exactly one habit carries between them wrongly. AAPT requires an apostrophe in
 * an Android string resource to be written `\'`; Compose Multiplatform's converter does not,
 * and twenty-three of them here had been written the Android way — 21 occurrences on 18 lines
 * of `values/strings.xml` and 2 on the one line of `values-hi/strings.xml`, so nineteen values
 * in all. Twenty-three is the count of backslashes; nineteen is the count of sentences a user
 * could read.
 */
class StringEscapesTest {

    /**
     * No value may carry an escape the converter will not resolve.
     *
     * Both locales, because a translator working from an Android phrasebook makes this mistake
     * in Hindi as readily as in English — and did, in `presence_visibility_note`, whose quoted
     * "कोई नहीं" arrived with a backslash on each side. A locale-only defect is invisible to
     * everyone except the users who have that locale set.
     */
    @Test
    fun `no string resource uses an escape Compose Resources will not resolve`() {
        val offences = LOCALES.flatMap { locale ->
            convertedValues(locale).mapNotNull { (label, value) ->
                unresolvedEscapes(value).takeIf { it.isNotEmpty() }?.let { escapes ->
                    "$locale/$label uses ${escapes.joinToString()} — got: $value"
                }
            }
        }

        assertTrue(
            offences.isEmpty(),
            "Compose Resources resolves only \\n, \\t, \\uXXXX and \\\\; every other backslash " +
                "reaches the screen as written:\n" + offences.joinToString("\n"),
        )
    }

    @Test
    fun `the requesters pending line reads with a real apostrophe`() {
        assertEquals(
            "They haven't accepted your request yet.",
            convertedValues("values").getValue("request_pending_note"),
        )
    }

    /**
     * Every key exists in every locale, which no part of the build checks.
     *
     * A missing key is not a compile error and not a crash: `Res.string.x` resolves against the
     * generated accessor, which is built from `values` alone, and the runtime falls back to the
     * default locale for anything a translation omits. So a Hindi handset silently reads one
     * English line in the middle of a Hindi screen, and the only way to find out is to set the
     * locale and look at it.
     */
    @Test
    fun `every locale declares exactly the same keys`() {
        val byLocale = LOCALES.associateWith { convertedValues(it).keys }
        val reference = byLocale.getValue(LOCALES.first())

        byLocale.forEach { (locale, keys) ->
            assertEquals(
                emptySet(),
                reference - keys,
                "$locale is missing keys the default locale has, so those lines read in English",
            )
            assertEquals(
                emptySet(),
                keys - reference,
                "$locale declares keys the default locale does not, so nothing can reference them",
            )
        }
    }

    /**
     * A translation carries the same placeholders as the string it translates.
     *
     * [ReportSheetStateTest] exists because a placeholder was lost from one string, and the
     * consequence was a sentence with a hole where a number should be. Across locales the same
     * mistake has a second form, and a worse one: `stringResource(id, arg)` passes its
     * arguments positionally, so a translation that drops its placeholder renders without the
     * value, and one that invents a second placeholder the caller never passes throws
     * `MissingFormatArgumentException` when the screen draws — on that locale alone.
     */
    @Test
    fun `a translation carries the same placeholders as the string it translates`() {
        val reference = convertedValues(LOCALES.first())

        LOCALES.drop(1).forEach { locale ->
            val offences = convertedValues(locale).mapNotNull { (label, value) ->
                val want = placeholders(reference.getValue(label))
                val got = placeholders(value)
                "$locale/$label has ${got.ifEmpty { listOf("none") }} against $want".takeIf { want != got }
            }

            assertTrue(
                offences.isEmpty(),
                "arguments are passed positionally, so a dropped placeholder renders empty and an " +
                    "invented one throws on that locale alone:\n" + offences.joinToString("\n"),
            )
        }
    }

    /**
     * Every format specifier in a value, sorted, so a legitimate reordering is not an offence.
     */
    private fun placeholders(value: String): List<String> = PLACEHOLDER.findAll(value).map { it.value }.sorted().toList()

    private fun unresolvedEscapes(value: String): List<String> {
        val found = mutableListOf<String>()
        var i = 0
        while (i < value.length) {
            if (value[i] != '\\') {
                i++
                continue
            }
            val next = value.getOrNull(i + 1)
            val hex = value.drop(i + 2).take(4)
            when {
                next == null -> {
                    found += "a trailing backslash"
                    i++
                }

                next == '\\' || next == 'n' || next == 't' -> i += 2

                next == 'u' && hex.length == 4 && hex.all { it.digitToIntOrNull(16) != null } -> i += 6

                else -> {
                    found += "\\$next"
                    i += 2
                }
            }
        }
        return found
    }

    /**
     * Every value the converter will base64 into the `.cvr`, keyed so a failure names where it
     * came from: `name` for a `<string>`, `name[0]` for a `<string-array>` item, `name(other)`
     * for a `<plurals>` item.
     *
     * Those keys are unique by construction — an array item is keyed by its position, a plural
     * by its `quantity`, which cannot repeat inside one `<plurals>`.
     */
    private fun convertedValues(locale: String): Map<String, String> {
        val labelled = resourceElements(locale).flatMap { element ->
            val name = element.getAttribute("name")
            when (val type = element.tagName) {
                "string" -> listOf(name to element.textContent)

                "string-array" -> items(element).mapIndexed { i, item -> "$name[$i]" to item.textContent }

                "plurals" -> items(element).map { "$name(${it.getAttribute("quantity")})" to it.textContent }

                else -> error(
                    "$locale/strings.xml holds a <$type>, which this test cannot read. " +
                        "XmlValuesConverterTask escapes string, string-array and plurals; teach " +
                        "this test the fourth type rather than letting it skip one.",
                )
            }
        }
        val values = labelled.toMap()

        assertTrue(values.isNotEmpty(), "$locale/strings.xml parsed to no values at all")
        assertEquals(
            labelled.size,
            values.size,
            "$locale/strings.xml declares the same resource name twice, so one value is unchecked",
        )
        return values
    }

    /**
     * The `item` children `XmlValuesConverterTask` collects, matched on name the way it
     * matches.
     */
    private fun items(parent: Element): List<Element> = elementChildren(parent).filter { it.tagName == "item" }

    /** The `<resources>` children of one locale's file. */
    private fun resourceElements(locale: String): List<Element> {
        val file = File(composeResourcesDir(), "$locale/strings.xml")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        return elementChildren(document.documentElement)
    }

    /**
     * Element children only — a comment, and the whitespace around it, are nodes but not
     * elements.
     */
    private fun elementChildren(parent: Element): List<Element> {
        val nodes = parent.childNodes
        return (0 until nodes.length).map(nodes::item).filterIsInstance<Element>()
    }

    private companion object {
        val LOCALES = listOf("values", "values-hi")

        /**
         * `%s`, `%d` and `%1$s` — the forms `stringResource(id, ...)` substitutes an argument
         * into. The optional `<digits>$` is the positional index, which is what a translation
         * uses when it needs the arguments in a different order from the original.
         */
        val PLACEHOLDER = Regex("%(\\d+\\\$)?[a-zA-Z]")
    }
}
