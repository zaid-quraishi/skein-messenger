package chat.skein.data

import chat.skein.data.SearchRepository.Companion.IDLE_MS
import chat.skein.data.SearchRepository.Companion.consultations
import chat.skein.search.SearchQuery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The input policy: local on every keystroke, the server on 300 ms of idle or an explicit
 * submit, a two-character minimum, and repeated consultations of an unchanged query collapsed
 * to one.
 *
 * Asserted against `SearchRepository.consultations` — the pure operator that is the schedule —
 * on `runTest`'s virtual clock.
 */
class SearchPolicyTest {

    private fun q(vararg terms: String) = SearchQuery(terms = terms.toList())

    private fun intent(vararg terms: String, submit: Boolean = false) = SearchIntent(q(*terms), submit)

    /** Collects the consultation schedule off a hot input, as the ViewModel's StateFlow is. */
    private fun kotlinx.coroutines.test.TestScope.schedule(intents: MutableStateFlow<SearchIntent>): List<SearchQuery> {
        val asked = mutableListOf<SearchQuery>()
        backgroundScope.launch { consultations(intents).collect { asked += it } }
        return asked
    }

    @Test
    fun aBurstOfKeystrokesIsOneConsultation() = runTest {
        val intents = MutableStateFlow(intent("c"))
        val asked = schedule(intents)

        listOf("ch", "che", "chee", "chees", "cheese").forEach {
            intents.value = intent(it)
            advanceTimeBy(IDLE_MS / 2)
        }
        assertEquals(emptyList(), asked, "no keystroke may consult the server")

        advanceTimeBy(SETTLE)
        assertEquals(listOf(q("cheese")), asked, "the whole burst settles into exactly one consultation")
    }

    @Test
    fun aSubmitSkipsTheWait() = runTest {
        val intents = MutableStateFlow(intent("cheese", submit = true))
        val asked = schedule(intents)

        advanceTimeBy(IDLE_MS / 4)
        assertEquals(listOf(q("cheese")), asked, "a submit must not wait out the idle window")
    }

    @Test
    fun aSubmitDuringTheWaitBringsItForwardRatherThanAddingASecond() = runTest {
        val intents = MutableStateFlow(intent("cheese"))
        val asked = schedule(intents)

        advanceTimeBy(IDLE_MS / 4)
        intents.value = intent("cheese", submit = true)
        advanceTimeBy(1)
        assertEquals(listOf(q("cheese")), asked, "brought forward")

        advanceTimeBy(SETTLE)
        assertEquals(listOf(q("cheese")), asked, "and the cancelled wait must not fire behind it")
    }

    @Test
    fun repeatedSubmitsOfAnUnchangedQueryCollapse() = runTest {
        val intents = MutableStateFlow(intent("cheese"))
        val asked = schedule(intents)

        advanceTimeBy(SETTLE)
        assertEquals(listOf(q("cheese")), asked, "the idle consultation")

        repeat(3) {
            intents.value = intent("cheese", submit = true)
            advanceTimeBy(SETTLE)
        }
        assertEquals(listOf(q("cheese")), asked, "submitting a query already consulted must not ask again")
    }

    @Test
    fun aChangedQueryIsConsultedAgain() = runTest {
        val intents = MutableStateFlow(intent("cheese"))
        val asked = schedule(intents)

        advanceTimeBy(SETTLE)
        intents.value = intent("cheddar")
        advanceTimeBy(SETTLE)
        assertEquals(listOf(q("cheese"), q("cheddar")), asked, "the collapse is per query, not a one-shot latch")
    }

    @Test
    fun aOneCharacterQueryIsNeverConsultedEvenOnSubmit() = runTest {
        val intents = MutableStateFlow(intent("c", submit = true))
        val asked = schedule(intents)

        advanceTimeBy(SETTLE)
        assertEquals(emptyList(), asked, "a one-character prefix matches a large fraction of the corpus")
    }

    /**
     * An ineligible query must not occupy the `distinctUntilChanged` slot — otherwise typing
     * `c` then deleting back to `c` would suppress a later eligible query, and worse, the
     * eligibility filter sitting *before* the dedupe would let `c` swallow `cheese`.
     */
    @Test
    fun anIneligibleQueryDoesNotSuppressTheNextEligibleOne() = runTest {
        val intents = MutableStateFlow(intent("c"))
        val asked = schedule(intents)

        advanceTimeBy(SETTLE)
        intents.value = intent("cheese")
        advanceTimeBy(SETTLE)
        assertEquals(listOf(q("cheese")), asked)
    }

    /**
     * `in:work has:link` — the server answers a term-less query 422; a correct client never
     * gets there.
     */
    @Test
    fun anOperatorOnlyQueryIsNeverConsulted() = runTest {
        val intents = MutableStateFlow(SearchIntent(SearchQuery(conversationId = "91", hasLink = true), submit = true))
        val asked = schedule(intents)

        advanceTimeBy(SETTLE)
        assertEquals(emptyList(), asked)
    }

    private companion object {
        /** Comfortably past [IDLE_MS], so a settled burst has certainly fired. */
        const val SETTLE = 2_000L
    }
}
