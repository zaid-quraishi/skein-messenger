package chat.skein.platform

import kotlin.test.Test
import kotlin.test.assertEquals

class ForegroundConversationHolderTest {

    @Test
    fun `a superseded token's leave does not clear a later entry for the same conversation`() {
        val holder = ForegroundConversationHolder()

        val t1 = holder.enter("A")
        val t2 = holder.enter("A")
        holder.leave(t1)

        assertEquals(
            "A",
            holder.value,
            "t1's leave raced behind t2's enter (the NavHost re-entrant-cid case) and must not " +
                "clear the marker t2 still owns",
        )

        holder.leave(t2)
        assertEquals(null, holder.value, "the true owner's leave still clears it")
    }
}
