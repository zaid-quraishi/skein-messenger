package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.data.Presence
import chat.skein.sync.TypingSignal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PresencePresentationTest {

    private val dm = ConversationUi(isGroup = false, peerAbout = "Weaving since 2019")
    private val group = ConversationUi(isGroup = true, memberCount = 5)
    private val zone = TimeZone.currentSystemDefault()
    private val now = LocalDateTime(2026, 9, 23, 12, 0).toInstant(zone).toEpochMilliseconds()

    private val screens = TestScreens()
    private val harness = ChatScreenHarness()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    // --- the precedence ----------------------------------------------------------------------

    @Test
    fun `connection, then typing, then presence, then members or about`() {
        assertEquals(
            HeaderLine.Connection(ConnectionTitle.Waiting),
            headerLine(dm.copy(typingUserIds = listOf("p")), Presence.Online, ConnectionTitle.Waiting),
        )
        assertEquals(
            HeaderLine.Typing(emptyList()),
            headerLine(dm.copy(typingUserIds = listOf("p")), Presence.Online, null),
            "a DM names nobody",
        )
        assertEquals(HeaderLine.Online, headerLine(dm, Presence.Online, null))
        assertEquals(HeaderLine.LastSeen(now - MINUTE), headerLine(dm, Presence.LastSeen(now - MINUTE), null))
        assertEquals(HeaderLine.About("Weaving since 2019"), headerLine(dm, Presence.Unavailable, null))
        assertEquals(
            HeaderLine.None,
            headerLine(dm.copy(peerAbout = null), Presence.Unavailable, null),
            "hidden presence falls through to nothing",
        )
        assertEquals(HeaderLine.Members(5), headerLine(group, Presence.Online, null), "a group has no presence of any kind")
    }

    @Test
    fun `a group names who is typing`() {
        val one = group.copy(typingUserIds = listOf("priya"), typingNames = listOf("Priya"))
        assertEquals(HeaderLine.Typing(listOf("Priya")), headerLine(one, Presence.Unavailable, null))
        val two = group.copy(typingUserIds = listOf("priya", "kabir"), typingNames = listOf("Priya", "Kabir"))
        assertEquals(HeaderLine.Typing(listOf("Priya", "Kabir")), headerLine(two, Presence.Unavailable, null))
    }

    @Test
    fun `an instant this device cannot render says nothing`() {
        assertEquals(HeaderLine.About("Weaving since 2019"), headerLine(dm, Presence.LastSeen(0), null))
    }

    // --- the words ---------------------------------------------------------------------------

    @Test
    fun `English`() = runComposeUiTest {
        val lines = words(
            Locale.ENGLISH,
            HeaderLine.Typing(emptyList()) to false,
            HeaderLine.Typing(listOf("Priya")) to true,
            HeaderLine.Typing(listOf("Priya", "Kabir")) to true,
            HeaderLine.Typing(listOf("Priya", "Kabir", "Ananya")) to true,
            HeaderLine.Online to false,
            HeaderLine.LastSeen(at(2026, 9, 23, 0, 28)) to false,
            HeaderLine.LastSeen(at(2026, 9, 22, 21, 10)) to false,
            HeaderLine.LastSeen(at(2026, 9, 20, 9, 0)) to false,
            HeaderLine.LastSeen(at(2025, 9, 20, 9, 0)) to false,
            HeaderLine.Members(1) to true,
            HeaderLine.Members(500) to true,
            HeaderLine.Connection(ConnectionTitle.Waiting) to false,
            HeaderLine.Connection(ConnectionTitle.Connecting) to false,
        )
        assertEquals(
            listOf(
                "typing…",
                "Priya is typing…",
                "Priya and Kabir are typing…",
                "3 people are typing…",
                "online",
                "last seen today at 00:28",
                "last seen yesterday at 21:10",
                "last seen 20 September",
                "last seen 20 September 2025",
                "1 member",
                "500 members",
                "Waiting for network…",
                "Connecting…",
            ),
            lines,
        )
        assertTrue(lines.none { it.count { c -> c == ':' } > 1 }, "no seconds anywhere")
    }

    @Test
    fun `Hindi`() = runComposeUiTest {
        val lines = words(
            Locale.forLanguageTag("hi"),
            HeaderLine.LastSeen(at(2026, 9, 23, 0, 28)) to false,
            HeaderLine.Typing(listOf("प्रिया")) to true,
            HeaderLine.Online to false,
        )
        assertEquals(listOf("आज 00:28 बजे देखा गया", "प्रिया टाइप कर रहे हैं…", "ऑनलाइन"), lines)
    }

    // --- typing, per person ------------------------------------------------------------------

    @Test
    fun `names are the display name's first word`() {
        assertEquals("Priya", firstName("Priya Sharma"))
        assertEquals("प्रिया", firstName("प्रिया शर्मा"))
        assertEquals("Kabir", firstName("  Kabir  "))
    }

    @Test
    fun `each typing person expires on their own`() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        try {
            val c = harness.container(listOf(wire(1)))
            val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
            withContext(Dispatchers.Default) {
                val collector = launch { vm.state.collect { } }
                try {
                    withTimeout(5_000) { while (vm.state.value.loading) delay(20) }
                    val clock = c.platform.clock.nowMillis()
                    // Priya's frame has 300ms of life left; Kabir's is fresh.
                    c.typing.emit(TypingSignal(HARNESS_CID, "priya", on = true, at = clock - (TYPING_TIMEOUT_MS - 300)))
                    c.typing.emit(TypingSignal(HARNESS_CID, "kabir", on = true, at = clock))
                    withTimeout(2_000) { while (vm.state.value.typingUserIds != listOf("priya", "kabir")) delay(10) }
                    withTimeout(3_000) { while (vm.state.value.typingUserIds != listOf("kabir")) delay(10) }
                } finally {
                    collector.cancel()
                }
            }
        } finally {
            screens.closeAll() // before resetMain: the ViewModel's scope ends on Main
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `a typing refresh from the same person does not rebuild the rows`() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        try {
            val c = harness.container(listOf(wire(1)))
            val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
            withContext(Dispatchers.Default) {
                val collector = launch { vm.state.collect { } }
                try {
                    withTimeout(5_000) { while (vm.state.value.loading || vm.state.value.rows.isEmpty()) delay(20) }
                    val clock = c.platform.clock.nowMillis()
                    c.typing.emit(TypingSignal(HARNESS_CID, "priya", on = true, at = clock))
                    withTimeout(2_000) { while (vm.state.value.typingUserIds != listOf("priya")) delay(10) }
                    delay(300)
                    val runs = transcriptRowsRuns
                    c.typing.emit(TypingSignal(HARNESS_CID, "priya", on = true, at = clock + 6_000))
                    delay(500)
                    assertEquals(listOf("priya"), vm.state.value.typingUserIds)
                    // The state conflates an equal value, so the waste is the work, not a new
                    // instance.
                    assertEquals(runs, transcriptRowsRuns, "the rows are not rebuilt")
                } finally {
                    collector.cancel()
                }
            }
        } finally {
            screens.closeAll()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `two people typing keep the order they started in through their refreshes`() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        try {
            val c = harness.container(listOf(wire(1)))
            val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
            withContext(Dispatchers.Default) {
                val collector = launch { vm.state.collect { } }
                try {
                    withTimeout(5_000) { while (vm.state.value.loading || vm.state.value.rows.isEmpty()) delay(20) }
                    val clock = c.platform.clock.nowMillis()
                    c.typing.emit(TypingSignal(HARNESS_CID, "priya", on = true, at = clock))
                    c.typing.emit(TypingSignal(HARNESS_CID, "kabir", on = true, at = clock + 3_000))
                    withTimeout(2_000) { while (vm.state.value.typingUserIds != listOf("priya", "kabir")) delay(10) }
                    delay(300)
                    val runs = transcriptRowsRuns
                    c.typing.emit(TypingSignal(HARNESS_CID, "priya", on = true, at = clock + 6_000))
                    delay(500)
                    assertEquals(listOf("priya", "kabir"), vm.state.value.typingUserIds, "after Priya's refresh")
                    c.typing.emit(TypingSignal(HARNESS_CID, "kabir", on = true, at = clock + 9_000))
                    delay(500)
                    assertEquals(listOf("priya", "kabir"), vm.state.value.typingUserIds, "after Kabir's")
                    assertEquals(runs, transcriptRowsRuns, "and the rows are not rebuilt")
                } finally {
                    collector.cancel()
                }
            }
        } finally {
            screens.closeAll()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `an unrecognised wire state degrades to unavailable rather than to an error`() {
        assertEquals(Presence.Online, Presence.fromWire("online", null))
        assertEquals(Presence.Unavailable, Presence.fromWire("unavailable", null))
        assertEquals(Presence.LastSeen(1_786_545_180_000L), Presence.fromWire("last_seen", "2026-08-12T14:33:00.000Z"))
        assertEquals(
            Presence.Unavailable,
            Presence.fromWire("last_seen", null),
            "a last-seen with no instant is not one this device can render",
        )
        assertEquals(
            Presence.Unavailable,
            Presence.fromWire("away", null),
            "a fourth state minted later must show nothing, not crash a header",
        )
        assertEquals(Presence.Unavailable, Presence.fromWire(null, null), "and so must a failed or 404 read")
    }

    @Test
    fun `a typing signal expires on its own timeout with no further frame`() {
        assertEquals(TYPING_TIMEOUT_MS, typingRemainingMs(at = now, now = now))
        assertTrue(typingRemainingMs(at = now - TYPING_TIMEOUT_MS, now = now) <= 0)
        assertTrue(typingRemainingMs(at = now - TYPING_TIMEOUT_MS - MINUTE, now = now) <= 0)
    }

    @Test
    fun `the remaining life is measured from the stamp rather than from arrival`() {
        assertEquals(TYPING_TIMEOUT_MS - 5_000L, typingRemainingMs(at = now - 5_000L, now = now))
    }

    @Test
    fun `the refresh interval is inside the typing limiter's per-user ceiling and under the receiver's timeout`() {
        val postsPerMinute = MINUTE / TYPING_REFRESH_MS
        assertEquals(10L, postsPerMinute)
        assertTrue(postsPerMinute <= TYPING_LIMIT_PER_MINUTE)
        assertEquals(3L, TYPING_LIMIT_PER_MINUTE / postsPerMinute)
        assertTrue(TYPING_REFRESH_MS < TYPING_TIMEOUT_MS)
        assertTrue(TYPING_TIMEOUT_MS >= 2 * TYPING_REFRESH_MS)
    }

    private fun androidx.compose.ui.test.ComposeUiTest.words(locale: Locale, vararg lines: Pair<HeaderLine, Boolean>): List<String> {
        val previous = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            val out = mutableListOf<String>()
            setContent {
                out.clear()
                lines.forEach { (line, isGroup) -> out += headerLineText(line, isGroup, now, zone) }
            }
            waitForIdle()
            return out.toList()
        } finally {
            Locale.setDefault(previous)
        }
    }

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime(year, month, day, hour, minute).toInstant(zone).toEpochMilliseconds()

    private companion object {
        const val MINUTE = 60_000L

        /**
         * `AppServiceProvider.php`'s `t:` registration, restated here as the number this
         * client's interval is checked against.
         */
        const val TYPING_LIMIT_PER_MINUTE = 30L
    }
}
