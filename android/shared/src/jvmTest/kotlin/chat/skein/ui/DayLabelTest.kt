package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class DayLabelTest {

    private val zone = TimeZone.UTC

    /** Wednesday 23 September 2026, noon UTC. */
    private val now = at(2026, 9, 23)

    @Test
    fun `each branch of the pure label`() {
        assertEquals(DayLabel.Today, dayLabelOf(at(2026, 9, 23, 1), now, zone))
        assertEquals(DayLabel.Yesterday, dayLabelOf(at(2026, 9, 22), now, zone))
        assertEquals(DayLabel.Weekday(DayOfWeek.MONDAY), dayLabelOf(at(2026, 9, 21), now, zone))
        assertEquals(DayLabel.Weekday(DayOfWeek.THURSDAY), dayLabelOf(at(2026, 9, 17), now, zone), "six days back is still a weekday")
        assertEquals(DayLabel.DayMonth(16, Month.SEPTEMBER), dayLabelOf(at(2026, 9, 16), now, zone))
        assertEquals(DayLabel.DayMonthYear(23, Month.SEPTEMBER, 2025), dayLabelOf(at(2025, 9, 23), now, zone))
    }

    @Test
    fun `English words`() = runComposeUiTest {
        assertEquals(listOf("Today", "Yesterday", "Monday", "14 September", "23 September 2025"), labels(Locale.ENGLISH))
    }

    @Test
    fun `Hindi words`() = runComposeUiTest {
        val hindi = labels(Locale.forLanguageTag("hi"))
        assertEquals("सोमवार", hindi[2])
        assertEquals("14 सितंबर", hindi[3])
        assertEquals("23 सितंबर 2025", hindi[4])
    }

    private fun androidx.compose.ui.test.ComposeUiTest.labels(locale: Locale): List<String> {
        val previous = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            val out = mutableListOf<String>()
            setContent {
                out.clear()
                listOf(at(2026, 9, 23, 1), at(2026, 9, 22), at(2026, 9, 21), at(2026, 9, 14), at(2025, 9, 23))
                    .forEach { out += dayLabelText(it, now, zone) }
            }
            waitForIdle()
            return out.toList()
        } finally {
            Locale.setDefault(previous)
        }
    }

    private fun at(year: Int, month: Int, day: Int, hour: Int = 12): Long =
        LocalDateTime(year, month, day, hour, 0).toInstant(zone).toEpochMilliseconds()
}
