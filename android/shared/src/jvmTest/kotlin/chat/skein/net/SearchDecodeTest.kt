package chat.skein.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `/search` wire shape, decoded from literal JSON rather than from a round-tripped Kotlin
 * object.
 *
 * The fixtures are literal for [AttachmentDecodeTest]'s reason: `SkeinJson` sets `explicitNulls
 * = false`, so a property equal to `null` is simply omitted on encode — a fixture built by
 * serialising a [SearchResponse] could never produce the missing-key shapes most of this file
 * exists to prove decode.
 *
 * A wire-model mismatch on this codebase surfaces as silence, not as an error.
 */
class SearchDecodeTest {

    /**
     * The populated page: a wrapped row carrying an attachment and reactions, and a wrapped
     * row carrying neither — the ordinary text row, which is the shape that must keep decoding
     * for the wrapper to be safe at all.
     */
    @Test
    fun `a page decodes both the fully-loaded row and the bare one`() {
        val page = SkeinJson.decodeFromString(SearchResponse.serializer(), POPULATED)

        assertEquals(2, page.results.size, "no row may take its neighbour down with it")
        assertEquals("srv-1", page.nextCursor, "next_cursor is literally the last row's message id")
        assertTrue(page.hasMore)

        val loaded = page.results[0]
        assertEquals("conv1", loaded.cid, "the conversation comes from the WRAPPER — compose() does not emit it")
        assertEquals("srv-2", loaded.message.id)
        assertNull(loaded.message.conversationId, "and the message object itself still does not carry one")
        val attachment = assertNotNull(loaded.message.attachment, "an attachment must survive the wrapper")
        assertEquals("image/jpeg", attachment.mime)
        assertEquals(1_600L, attachment.width)
        val reactions = assertNotNull(loaded.message.reactions, "so must a reactions list")
        assertEquals(listOf("7" to "👍", "8" to "❤️"), reactions.map { it.userId to it.emoji })
        assertEquals("srv-0", loaded.message.parentMessageId, "and a parent edge")

        val bare = page.results[1]
        assertEquals("srv-1", bare.message.id)
        assertNull(bare.message.attachment, "an absent key is null, not a throw")
        assertNull(bare.message.reactions)
        assertNull(bare.message.parentMessageId)
    }

    /**
     * The two empty shapes, which are the ones a client meets constantly and which a defaulted
     * field is the only thing standing behind: no results, and no next page.
     *
     * `results` is defaulted to an empty list and `next_cursor` is nullable, so a response
     * omitting either decodes rather than throwing. That matters more here than it looks: "the
     * search found nothing" is the single most common `/search` response in the product, and a
     * decoder that threw on it would make every unmatched query look like a working search
     * with an empty local half.
     */
    @Test
    fun `an empty result set and a null next_cursor both decode`() {
        val empty = SkeinJson.decodeFromString(SearchResponse.serializer(), """{"results": [], "has_more": false}""")
        assertEquals(emptyList(), empty.results)
        assertNull(empty.nextCursor, "an omitted next_cursor is null — there is no next page")
        assertTrue(!empty.hasMore)

        val explicitNull = SkeinJson.decodeFromString(SearchResponse.serializer(), LAST_PAGE)
        assertEquals(1, explicitNull.results.size)
        assertNull(explicitNull.nextCursor, "a PRESENT null resolves exactly as an absence")
        assertTrue(!explicitNull.hasMore, "the last page says so, and the scroll ends")

        // The whole body absent of every optional key at once — the most defaulted shape the
        // endpoint could legally emit.
        val bare = SkeinJson.decodeFromString(SearchResponse.serializer(), "{}")
        assertEquals(emptyList(), bare.results)
        assertNull(bare.nextCursor)
    }

    /**
     * The wrapper changes nothing about the message.
     *
     * The same message object, byte for byte, appears once inside a `/search` wrapper and once
     * inside a `/sync` batch, and the two must deserialise to the same [WireMessage] — not to
     * an equivalent one, to an equal one. `WireMessage` is a `data class`, so equality here is
     * field-by-field over every property including the attachment and the reaction list.
     */
    @Test
    fun `a search row and a sync row for the same message deserialise to the same WireMessage`() {
        val fromSearch = SkeinJson.decodeFromString(SearchResponse.serializer(), POPULATED).results[0].message

        val envelope = SkeinJson.decodeFromString(Envelope.serializer(), SYNC)
        val fromSync = SkeinJson.decodeFromJsonElement(SyncResponse.serializer(), envelope.d).batches.single().messages.single()

        assertEquals(fromSync, fromSearch, "one decoder, one object — the wrapper is the only difference between the two bodies")
        assertNull(fromSearch.conversationId, "neither carries a conversation id; both take it from their container")
    }

    private companion object {
        /** The message object shared by both fixtures below — identical text in both places. */
        const val MESSAGE = """
            {
              "id": "srv-2",
              "sender_id": "peer",
              "client_id": null,
              "parent_message_id": "srv-0",
              "seq": 2,
              "rev": 12,
              "type": "media",
              "body": "an aubergine gratin",
              "created_at": "2026-08-09T10:00:02.000Z",
              "attachment": {
                "id": "att-1", "kind": "image", "mime": "image/jpeg", "size": 90210,
                "width": 1600, "height": 900, "blurhash": "LEHV6nWB2yk8"
              },
              "reactions": [
                {"user_id": 7, "emoji": "👍"},
                {"user_id": "8", "emoji": "❤️"}
              ]
            }
        """

        val POPULATED = """
            {
              "results": [
                {"cid": "conv1", "message": $MESSAGE},
                {"cid": "conv2", "message": {
                  "id": "srv-1", "sender_id": "peer", "seq": 1, "rev": 11, "type": "text",
                  "body": "an aubergine risotto", "created_at": "2026-08-09T10:00:01.000Z"
                }}
              ],
              "next_cursor": "srv-1",
              "has_more": true
            }
        """.trimIndent()

        val LAST_PAGE = """
            {
              "results": [
                {"cid": "conv1", "message": {
                  "id": "srv-9", "sender_id": "peer", "seq": 9, "rev": 19, "type": "text",
                  "body": "the last one", "created_at": "2026-08-09T10:00:09.000Z"
                }}
              ],
              "next_cursor": null,
              "has_more": false
            }
        """.trimIndent()

        val SYNC = """
            {
              "v": 1,
              "t": "sync.request",
              "d": {
                "server_time": "2026-08-09T10:00:05Z",
                "batches": [
                  {"cid": "conv1", "messages": [$MESSAGE], "last_rev": 12, "last_seq": 2, "has_more": false}
                ]
              }
            }
        """.trimIndent()
    }
}
