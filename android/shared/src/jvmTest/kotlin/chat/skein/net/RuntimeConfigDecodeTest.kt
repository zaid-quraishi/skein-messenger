package chat.skein.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `GET /config`'s consumed fields, decoded from literal JSON shaped exactly as
 * `ConfigController` emits it.
 */
class RuntimeConfigDecodeTest {

    @Test
    fun `web_url decodes from the payload the server emits`() {
        val config = SkeinJson.decodeFromString(RuntimeConfig.serializer(), SERVER_SHAPE)

        assertEquals("https://skein.example", config.webUrl)
    }

    /**
     * The regression fence for the mismatch this class was named after: four flat fields
     * against a nested payload decoded to four nulls and raised nothing. Asserting on the
     * values rather than on non-nullness, because null was exactly what the broken model
     * returned.
     */
    @Test
    fun `the nested socket block decodes from the payload the server emits`() {
        val ws = SkeinJson.decodeFromString(RuntimeConfig.serializer(), SERVER_SHAPE).ws

        assertEquals("skein-local-key", ws?.key)
        assertEquals("ws.skein.example", ws?.host)
        assertEquals(443, ws?.port)
        assertEquals("https", ws?.scheme)
    }

    @Test
    fun `an older server's payload decodes with a null origin`() {
        val config = SkeinJson.decodeFromString(RuntimeConfig.serializer(), """{"protocol_version":1}""")

        assertNull(config.webUrl)
    }

    /**
     * The same additive rule again, for the block that can STOP AN APP WORKING.
     *
     * Every other null on this payload costs a feature. This one is the difference between an
     * install that keeps running and one that refuses to, so the proof that an older server
     * decodes to null is the proof that deploying this client against a server predating it
     * does not brick every handset. `AppUpdateTest` carries the other half: a null decides
     * nothing.
     */
    @Test
    fun `an older server's payload decodes with no update policy`() {
        val config = SkeinJson.decodeFromString(RuntimeConfig.serializer(), """{"protocol_version":1}""")

        assertNull(config.update)
    }

    @Test
    fun `the update block decodes field by field`() {
        val android = SkeinJson.decodeFromString(RuntimeConfig.serializer(), SERVER_SHAPE).update?.android

        assertEquals(12L, android?.minBuild)
        assertEquals(14L, android?.latestBuild)
        assertEquals("https://skein.example/skein.apk", android?.downloadUrl)
    }

    /**
     * A deployment that states a floor but no download URL still decodes, and the screen that
     * renders it has to work without one — which is the case `AppUpdateTest` pins.
     */
    @Test
    fun `a policy with only a floor decodes, leaving the url null`() {
        val payload = """{"protocol_version":1,"update":{"android":{"min_build":9}}}"""
        val android = SkeinJson.decodeFromString(RuntimeConfig.serializer(), payload).update?.android

        assertEquals(9L, android?.minBuild)
        assertNull(android?.latestBuild)
        assertNull(android?.downloadUrl)
    }

    /**
     * The same additive rule one level down: a payload with no `ws` block at all decodes, and
     * the resolver reads the null as "keep the compiled-in endpoint".
     */
    @Test
    fun `a payload with no socket block decodes to a null block`() {
        val config = SkeinJson.decodeFromString(RuntimeConfig.serializer(), """{"protocol_version":1}""")

        assertNull(config.ws)
    }

    private companion object {
        /**
         * `ConfigController::__invoke`, trimmed of the limits it also carries. The socket
         * block is a DEPLOYED-looking one rather than the local `127.0.0.1:8080` — the point
         * of this fixture is that the four values arrive at all, and distinct values prove
         * that field by field. [SocketEndpointFromConfigTest] carries the literal local
         * payload instead.
         */
        val SERVER_SHAPE = """
            {
              "protocol_version": 1,
              "web_url": "https://skein.example",
              "ws": {"key": "skein-local-key", "host": "ws.skein.example", "port": 443, "scheme": "https"},
              "limits": {"body_max_codepoints": 4096},
              "update": {"android": {"min_build": 12, "latest_build": 14, "download_url": "https://skein.example/skein.apk"}}
            }
        """.trimIndent()
    }
}
