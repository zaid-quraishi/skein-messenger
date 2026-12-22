package chat.skein.ui

import chat.skein.net.REPORT_REASONS
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The report sheet's two rules, as values — [RequestAffordancesTest]'s construction and for
 * its reason: this project has no Compose UI rig, so what is fenced is what the composable
 * renders from.
 *
 * Both rules here exist because the two clients answered one gesture differently, which is the
 * class of defect a single product cannot afford and which no test on either side alone would
 * ever catch. The browser is the one that was right in both cases; these two assertions are
 * the phone agreeing with it.
 */
class ReportSheetStateTest {

    /** Nothing is filed under a reason nobody chose. */
    @Test
    fun `the Report button is dead until a reason is chosen`() {
        assertFalse(reportSubmittable(reason = null, busy = false), "nothing is filed under a reason nobody chose")
        assertTrue(reportSubmittable(reason = "harassment", busy = false), "and live once one is")
        assertFalse(reportSubmittable(reason = "harassment", busy = true), "a report is filed once, by a person")
    }

    /**
     * The closed set is unchanged by any of this — the VALUES are the server's own words, and
     * a reason added here without the server's `reports_reason_check` knowing it is a 422.
     */
    @Test
    fun `the closed set is the servers three words`() {
        assertEquals(listOf("spam", "harassment", "other"), REPORT_REASONS)
    }

    /** The reference number reaches the reporter, in both locales. */
    @Test
    fun `report_filed carries the id placeholder in every locale`() {
        listOf("values", "values-hi").forEach { locale ->
            val line = File(composeResourcesDir(), "$locale/strings.xml").readLines()
                .firstOrNull { it.contains("name=\"report_filed\"") }
                ?: error("$locale/strings.xml has no report_filed at all")
            assertTrue(
                line.contains("%1\$s"),
                "$locale must print the report id — got: ${line.trim()}",
            )
        }
    }
}
