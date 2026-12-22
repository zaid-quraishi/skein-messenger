package chat.skein.net

import chat.skein.ClientLog
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SkeinEndpoints.withSocketFrom] — the resolver that turns `GET /config`'s `ws` block into the
 * endpoint `SkeinSocket` dials, and the reason the route's promise that "the WebSocket endpoint
 * can move without a client release" is now true of this client rather than only of the web
 * one.
 */
class SocketEndpointFromConfigTest {

    private val builtIn = SkeinEndpoints()

    private val lines = mutableListOf<String>()

    @BeforeTest
    fun install() {
        lines.clear()
        ClientLog.sink = { _, line -> lines += line }
    }

    @AfterTest
    fun uninstall() {
        ClientLog.sink = { _, _ -> }
    }

    private fun resolve(payload: String, endpoints: SkeinEndpoints = builtIn) =
        endpoints.withSocketFrom(SkeinJson.decodeFromString(RuntimeConfig.serializer(), payload))

    /**
     * A COMPLETE `ws` block, which is what every case below that is not about incompleteness
     * has to send. The overlay is all-or-nothing, so a payload that quietly omits a field
     * exercises the refusal path instead of the path its test is named for — this helper is
     * what stops a scheme case from silently becoming a fourth copy of the refusal case.
     */
    private fun wsBlock(host: String, key: String = "live-key", port: Int = 443, scheme: String = "wss") =
        """{"ws":{"key":"$key","host":"$host","port":$port,"scheme":"$scheme"}}"""

    /**
     * The local server advertises `127.0.0.1`, which names the EMULATOR when an emulator reads
     * it. Consuming it verbatim would have swapped a working socket for one that can never
     * connect, so it resolves to the host the API was reached on — and the key, port and
     * scheme come from the payload, which is the point of reading it at all.
     *
     * The KEY is what proves the block was consumed here: `10.0.2.2`, `8080` and `ws` are all
     * compiled-in values too, and only `skein-local-key` could not have come from
     * [SkeinEndpoints]'s defaults. The rewrite is proved separately, further down.
     */
    @Test
    fun `the local server's own payload resolves to an endpoint the emulator can dial`() {
        val resolved = resolve(LOCAL_SERVER_BODY)

        assertEquals(
            SkeinEndpoints(wsScheme = "ws", wsHost = "10.0.2.2", wsPort = 8080, appKey = "skein-local-key"),
            resolved,
        )
    }

    /**
     * A deployed endpoint is a deliberate statement about a reachable address, so nothing is
     * rewritten — this is the case the whole route exists for, moving the socket host without
     * a client release.
     */
    @Test
    fun `a public host is taken exactly as advertised`() {
        val resolved = resolve(
            """{"ws":{"key":"live-key","host":"ws.skein.example","port":443,"scheme":"https"}}""",
        )

        assertEquals(SkeinEndpoints(wsScheme = "wss", wsHost = "ws.skein.example", wsPort = 443, appKey = "live-key"), resolved)
    }

    /**
     * `SKEIN_WS_SCHEME` reaches the client unnormalised, so both spellings of each scheme have
     * to land on the one a WebSocket URL accepts.
     */
    @Test
    fun `both spellings of each scheme normalise`() {
        assertEquals("ws", resolve(wsBlock("ws.skein.example", scheme = "http")).wsScheme)
        assertEquals("ws", resolve(wsBlock("ws.skein.example", scheme = "ws")).wsScheme)
        assertEquals("wss", resolve(wsBlock("ws.skein.example", scheme = "https")).wsScheme)
        assertEquals("wss", resolve(wsBlock("ws.skein.example", scheme = "WSS")).wsScheme)
    }

    @Test
    fun `a server that sends no socket block changes nothing`() {
        assertEquals(builtIn, resolve("""{"protocol_version":1}"""))
        assertEquals(builtIn, builtIn.withSocketFrom(null))
    }

    /** The block is taken whole, and this is the deployment that makes that matter. */
    @Test
    fun `a blank host beside a deployed port and scheme is refused whole`() {
        val resolved = resolve("""{"ws":{"key":"live-key","host":"","port":443,"scheme":"https"}}""")

        assertEquals(builtIn, resolved)
    }

    /**
     * The same rule where the consequence is terminal rather than retried. `reverb.client.key`
     * has no default, so an unset `REVERB_APP_KEY` serialises to null — and a compiled-in key
     * kept beside an advertised host dials a real deployment with a development credential.
     * Reverb answers that with a close code in `SkeinSocket`'s `FATAL_RANGE`, which sets
     * `wanted = false` and ends the reconnect loop for the life of the process: the one wrong
     * endpoint in this file that no later attempt can recover from.
     */
    @Test
    fun `an advertised host with no key is refused rather than paired with the compiled-in key`() {
        val resolved = resolve("""{"ws":{"key":null,"host":"ws.skein.example","port":443,"scheme":"wss"}}""")

        assertEquals(builtIn, resolved)
    }

    /**
     * Values that decode but cannot be dialled: a blank key would build `/app/` and a port of
     * 0 is not a port. Nonsense is refused at the same door an absent field is, and refusing
     * one field refuses the block.
     */
    @Test
    fun `unusable values are refused rather than dialled`() {
        assertEquals(builtIn, resolve("""{"ws":{"key":"  ","host":"  ","port":0,"scheme":"gopher"}}"""))
        assertEquals(builtIn, resolve(wsBlock("ws.skein.example", port = 0)))
        assertEquals(builtIn, resolve(wsBlock("ws.skein.example", scheme = "gopher")))
        assertEquals(builtIn, resolve(wsBlock("ws.skein.example", key = "   ")))
    }

    /**
     * A refusal has to be visible. Falling silently back to the compiled-in endpoint is
     * exactly the kind of thing nobody notices until the socket host moves and half the fleet
     * stays where it was, so the line names the fields that could not be used — and only their
     * names, because which ones a deployment failed to set is the whole of what makes it
     * actionable.
     */
    @Test
    fun `a refused block says which fields were unusable`() {
        resolve("""{"ws":{"host":"ws.skein.example","port":443}}""")

        val line = lines.singleOrNull() ?: error("expected exactly one line, got $lines")
        assertTrue("scheme" in line, "the missing scheme must be named: $line")
        assertTrue("key" in line, "the missing key must be named: $line")
        assertTrue("host" !in line, "host and port were usable and must not be blamed: $line")
    }

    /**
     * Nothing is logged when there is nothing to report, so the line above stays worth
     * reading. A server with no block at all is the ordinary case, not a misconfiguration.
     */
    @Test
    fun `a usable block and an absent block are both silent`() {
        resolve(LOCAL_SERVER_BODY)
        resolve("""{"protocol_version":1}""")

        assertTrue(lines.isEmpty(), "only a refusal is worth a line: $lines")
    }

    /**
     * Every shape of host that names the server rather than a route to it means the same thing,
     * and all of them resolve the same way. Two of these are not loopback at all — `0.0.0.0`
     * and `::` are wildcard bind addresses, and `server/.env.example` really does set
     * `REVERB_SERVER_HOST=0.0.0.0` — which is why the predicate is named for the rule rather
     * than for the address family.
     *
     * Asserted against [REMOTE] and not the emulator defaults, because only there is
     * `api.skein.test` a string that neither the advertisement nor the compiled-in endpoint
     * could have supplied.
     */
    @Test
    fun `every host that names the server itself resolves to the host the API was reached on`() {
        for (host in listOf("127.0.0.1", "127.0.1.1", "localhost", "LOCALHOST", "0.0.0.0", "::", "::1", "[::1]")) {
            assertEquals("api.skein.test", resolve(wsBlock(host), REMOTE).wsHost, "advertised host $host")
        }
    }

    /**
     * `adb reverse` maps device-localhost to the workstation, so a physical handset's
     * `BASE_URL` is itself loopback — and substituting it is still right, because the rule is
     * "the host this client reached the API on" and not "an address that looks routable".
     *
     * The advertised spelling is deliberately NOT the one in the base URL. With `127.0.0.1` on
     * both sides — which is what the development server actually sends — the assertion passes
     * whether the advertisement is rewritten or taken verbatim, and deleting the rewrite
     * branch entirely would still pass it.
     */
    @Test
    fun `a device on adb reverse resolves an advertised localhost to its own forwarded host`() {
        val phone = SkeinEndpoints(baseUrl = "http://127.0.0.1:8000")

        assertEquals("127.0.0.1", resolve(wsBlock("localhost"), phone).wsHost)
    }

    /**
     * The bracket rule, which is why [SkeinEndpoints.socketOrigin] exists at all. `hostOf`
     * strips the brackets off `http://[::1]:8000` and a bare advertised `::1` never carried
     * any, so what the resolver stores is a host and not yet a URL authority.
     */
    @Test
    fun `an IPv6 host is re-bracketed on its way into a URL`() {
        val ipv6 = SkeinEndpoints(baseUrl = "http://[::1]:8000")
        val rewritten = resolve(wsBlock("127.0.0.1", port = 8080, scheme = "ws"), ipv6)

        assertEquals("::1", rewritten.wsHost, "the stored host stays bare and comparable")
        assertEquals("ws://[::1]:8080", rewritten.socketOrigin)
        // An advertised literal reaches the same place without being rewritten first, in
        // either spelling a deployment might use.
        assertEquals("wss://[2001:db8::1]:443", resolve(wsBlock("2001:db8::1")).socketOrigin)
        assertEquals("wss://[2001:db8::1]:443", resolve(wsBlock("[2001:db8::1]")).socketOrigin)
    }

    private companion object {
        const val LOCAL_SERVER_BODY =
            """{"protocol_version":1,"web_url":"http:\/\/localhost","ws":{"key":"skein-local-key",""" +
                """"host":"127.0.0.1","port":8080,"scheme":"ws"},"limits":{"body_max_codepoints":4096,""" +
                """"sync_limit_max":200,"sync_max_cursors":500,"heartbeat_interval":60,""" +
                """"image_max_bytes":10485760,"image_max_edge":2048,"thumb_max_edge":512}}"""

        /**
         * A build pointed at a real deployment: three hosts, all different. `api.skein.test`
         * is the only one an advertised-loopback rewrite can produce, so an assertion on it
         * cannot be satisfied by keeping the compiled-in host or by taking the advertisement
         * verbatim.
         */
        val REMOTE = SkeinEndpoints(
            baseUrl = "https://api.skein.test",
            wsScheme = "wss",
            wsHost = "socket.skein.test",
            wsPort = 443,
            appKey = "built-in-key",
        )
    }
}
