package chat.skein.sync

import kotlin.test.Test
import kotlin.test.assertEquals

class WakeRouteTest {

    @Test
    fun `a read wake routes to Read and never to the message path`() {
        assertEquals(WakeRoute.Read("91"), WakeRoute.of(mapOf("t" to "r", "read_cid" to "91")))
        assertEquals(WakeRoute.Ignore, WakeRoute.of(mapOf("t" to "r")), "a read wake with no id does nothing")
        assertEquals(
            WakeRoute.Read("91"),
            WakeRoute.of(mapOf("t" to "r", "read_cid" to "91", "cid" to "91")),
            "even a read wake that also carried cid never takes the message path",
        )
    }

    @Test
    fun `a message wake routes to Message, with or without its type marker`() {
        assertEquals(WakeRoute.Message("91"), WakeRoute.of(mapOf("t" to "m", "cid" to "91")))
        assertEquals(WakeRoute.Message("91"), WakeRoute.of(mapOf("cid" to "91")), "an older server sent no t")
    }

    @Test
    fun `a link wake routes to Link`() {
        assertEquals(WakeRoute.Link, WakeRoute.of(mapOf("t" to "l")))
    }

    @Test
    fun `anything else is ignored`() {
        assertEquals(WakeRoute.Ignore, WakeRoute.of(emptyMap()))
        assertEquals(WakeRoute.Ignore, WakeRoute.of(mapOf("t" to "m")), "a message wake with no id")
        assertEquals(WakeRoute.Ignore, WakeRoute.of(mapOf("t" to "x", "cid" to "91")), "an unknown type is not a message")
    }
}
