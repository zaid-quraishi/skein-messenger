package chat.skein.net

import chat.skein.ClientLog
import chat.skein.data.SessionStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.io.IOException

/**
 * Where the client points. `baseUrl` carries scheme + host + port; every path in [SkeinApi] is
 * appended below `/api/v1`.
 */
data class SkeinEndpoints(
    val baseUrl: String = "http://10.0.2.2:8000",
    val wsScheme: String = "ws",
    val wsHost: String = "10.0.2.2",
    val wsPort: Int = 8080,
    val appKey: String = "skein",
) {
    val apiBase: String get() = "${baseUrl.trimEnd('/')}/api/v1"

    /**
     * The privacy policy, which the sign-in screen's one line and the chat list's policy notice
     * both link to.
     */
    fun privacyUrl(lang: String): String = "${baseUrl.trimEnd('/')}/privacy?lang=$lang"

    /**
     * The socket's origin, ready for a path to be appended.
     *
     * A property rather than the interpolation it replaces, for one reason: [wsHost] is a BARE
     * host, and an IPv6 literal spelled bare does not survive concatenation.
     */
    val socketOrigin: String get() = "$wsScheme://${bracketIfIpv6(wsHost)}:$wsPort"
}

/**
 * `[::1]` in a URL, `::1` everywhere else. Idempotent: a host that already carries brackets is
 * left alone, because a deployment may advertise either spelling.
 */
private fun bracketIfIpv6(host: String): String = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

/**
 * The compiled-in socket endpoint, overlaid with whatever `GET /config` advertised.
 *
 * This is the function that makes `ConfigController`'s stated purpose — "so the WebSocket
 * endpoint can move without a client release" — true of this client. Until it existed the four
 * socket fields on [RuntimeConfig] were declared flat against a nested payload, decoded to
 * null, and were read by nothing; `BuildConfigDefaults` was the only source of the endpoint, so
 * the endpoint could not in fact move. `web/src/protocol/socket.ts` resolves the same four
 * values from the same block, which is the agreement the two clients are supposed to have.
 */
fun SkeinEndpoints.withSocketFrom(config: RuntimeConfig?): SkeinEndpoints {
    val ws = config?.ws ?: return this
    val scheme = normaliseWsScheme(ws.scheme)
    val host = reachableHost(ws.host)
    val port = ws.port?.takeIf { it in 1..65_535 }
    val key = ws.key?.takeIf { it.isNotBlank() }
    // Named rather than written inline as one four-clause `if`, which detekt's ComplexCondition
    // refuses at exactly that width. The four smart-cast through it all the same.
    val usable = scheme != null && host != null && port != null && key != null
    if (!usable) {
        // The field NAMES only. Which ones a deployment failed to set is the whole of what
        // makes this line actionable; the values themselves are the server's business.
        ClientLog.sink("SkeinSocket", "config ws block unusable (${unusableFields(scheme, host, port, key)}); keeping built-in endpoint")
        return this
    }
    return copy(wsScheme = scheme, wsHost = host, wsPort = port, appKey = key)
}

/**
 * Every field that could not be used, in resolution order, as one comma-separated list. All of
 * them and not the first: an operator who has misconfigured two of these should learn both
 * from one line rather than one per redeploy.
 */
private fun unusableFields(scheme: String?, host: String?, port: Int?, key: String?): String = listOfNotNull(
    "scheme".takeIf { scheme == null },
    "host".takeIf { host == null },
    "port".takeIf { port == null },
    "key".takeIf { key == null },
).joinToString(",")

/**
 * `ws`/`wss` are what the socket URL needs; `http`/`https` are what a Reverb deployment tends
 * to put in `SKEIN_WS_SCHEME`, and the server forwards the value unnormalised. Both spellings
 * map, anything else answers null so the caller keeps its default rather than building a URL
 * out of a scheme no WebSocket client will accept.
 */
private fun normaliseWsScheme(scheme: String?): String? = when (scheme?.trim()?.lowercase()) {
    "ws", "http" -> "ws"
    "wss", "https" -> "wss"
    else -> null
}

/**
 * The advertised host, or — when it names the server itself rather than a route to it — the
 * host this client reached the API on. Null when there is nothing usable to answer with, which
 * the caller reads as "this block cannot be used".
 */
private fun SkeinEndpoints.reachableHost(advertised: String?): String? {
    val host = advertised?.trim()?.takeIf { it.isNotBlank() } ?: return null
    return if (namesTheAdvertiser(host)) hostOf(baseUrl) else host
}

/**
 * Whether an advertised host names the server rather than a route to it, and so has to be
 * rewritten to the one the API was reached on.
 */
private fun namesTheAdvertiser(host: String): Boolean {
    val bare = host.trim('[', ']').lowercase()
    return bare == "localhost" || bare == "::1" || bare == "::" || bare == "0.0.0.0" || bare.startsWith("127.")
}

/**
 * The host out of `scheme://host:port/path`, brackets stripped from an IPv6 literal — see
 * [SkeinEndpoints.socketOrigin], which is where they go back on. Hand-rolled rather than
 * pulled from Ktor's `Url`, which would throw on the malformed input this has to answer null
 * for.
 */
private fun hostOf(url: String): String? {
    val authority = url.substringAfter("://", url)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    val host = if (authority.startsWith("[")) {
        authority.substringAfter('[').substringBefore(']')
    } else {
        authority.substringBefore(':')
    }
    return host.takeIf { it.isNotBlank() }
}

class UnreachableHostException(host: String, port: Int) : IOException(unreachableMessage(host, port))

/**
 * OkHttp's wording on Android for a host the device cannot reach: DNS failing for a name, the
 * connect failing for an address literal (the emulator's `10.0.2.2`).
 */
private fun unreachableMessage(host: String, port: Int): String = if (host.isAddressLiteral()) {
    "Failed to connect to /$host:$port"
} else {
    "Unable to resolve host \"$host\": No address associated with hostname"
}

private fun String.isAddressLiteral(): Boolean = isNotEmpty() && all(::isAddressChar)

private fun isAddressChar(c: Char): Boolean = c.isDigit() || c == '.' || c == ':'

/**
 * The one guard for the whole server-backed surface class while a decoy session is open — a
 * request interceptor on this client rather than a check inside [SkeinApi], because Coil loads
 * avatars through this same client (`skeinImageLoader`) and the socket's `/broadcasting/auth`
 * rides it too. Nothing that holds the bearer token can go round a guard that lives here.
 *
 * `onRequest` (not [defaultRequest], which runs before the call site's own `url`/`method` are
 * applied and so cannot see what is actually being asked for) sees the fully-built request —
 * the one thing every `SkeinApi` call site and Coil's own request share.
 */
private fun decoyGuard(session: SessionStore, isDecoy: () -> Boolean, ownAvatarUrl: suspend () -> String?) =
    createClientPlugin("DecoyGuard") {
        onRequest { request, _ ->
            if (!isDecoy()) return@onRequest
            if (isAdmittedUnderDecoy(request, session)) return@onRequest
            if (request.method == HttpMethod.Get && request.url.buildString() == ownAvatarUrl()) return@onRequest
            throw UnreachableHostException(request.url.host, request.url.port)
        }
    }

/** See [decoyGuard]'s own docblock for why each of these three, and only these three. */
private fun isAdmittedUnderDecoy(request: io.ktor.client.request.HttpRequestBuilder, session: SessionStore): Boolean {
    val path = request.url.build().encodedPath
    return when {
        request.method == HttpMethod.Get && path.endsWith("/config") -> true

        path.endsWith("/auth/start") || path.endsWith("/auth/verify") || path.endsWith("/auth/profile") -> true

        request.method == HttpMethod.Delete && path.contains("/devices/") &&
            path.substringAfterLast('/') == session.peek()?.deviceId -> true

        else -> false
    }
}

/** Attaches the session's bearer token, and only to the API's own origin. */
private fun bearerToApiOrigin(session: SessionStore, apiBaseUrl: String) = createClientPlugin("BearerToApiOrigin") {
    val api = Url(apiBaseUrl)
    onRequest { request, _ ->
        val url = request.url.build()
        val sameOrigin = url.protocol == api.protocol &&
            url.host.equals(api.host, ignoreCase = true) &&
            url.port == api.port
        if (!sameOrigin || request.headers.contains(HttpHeaders.Authorization)) return@onRequest
        session.peek()?.token?.let { request.headers.append(HttpHeaders.Authorization, "Bearer $it") }
    }
}

/**
 * One configured client for the whole app.
 *
 * The response validator turns a non-2xx into a [SkeinApiException] carrying the decoded error
 * envelope, rather than an opaque `ClientRequestException` whose body has already been
 * consumed — the outbox's whole terminal/transient branch depends on seeing `code`.
 */
fun buildHttpClient(
    engine: HttpClientEngine,
    session: SessionStore,
    isDecoy: () -> Boolean = { false },
    ownAvatarUrl: suspend () -> String? = { null },
    apiBaseUrl: String = SkeinEndpoints().baseUrl,
): HttpClient = HttpClient(engine) {
    expectSuccess = false

    install(ContentNegotiation) { json(SkeinJson) }
    install(WebSockets)
    install(HttpTimeout) {
        requestTimeoutMillis = 30_000
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 30_000
    }
    install(decoyGuard(session, isDecoy, ownAvatarUrl))
    install(bearerToApiOrigin(session, apiBaseUrl))

    defaultRequest {
        /*
         * This applies to every request on this client, including the one multipart upload. A
         * multipart body that inherits `application/json` arrives with no boundary, so PHP
         * populates neither `$_POST` nor `$_FILES` and the server's validation reports a
         * missing file for a file that was sent.
         */
        contentType(ContentType.Application.Json)
        headers.append(HttpHeaders.Accept, ContentType.Application.Json.toString())
        // The bearer token is NOT added here: `defaultRequest` cannot see the request's host,
        // and adding it here sent it to every host. [bearerToApiOrigin] does it.
    }

    HttpResponseValidator {
        validateResponse { response ->
            val status = response.status.value
            if (status in 200..299) return@validateResponse

            /*
             * 101 Switching Protocols is the WebSocket handshake SUCCEEDING, and this validator
             * runs on the same client the socket uses. Treating anything outside 2xx as a
             * failure turned every successful upgrade into `SkeinApiException: HTTP 101
             * invalid_request`, which the reconnect loop then retried forever.
             */
            if (status == 101) return@validateResponse
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            throw SkeinApiException(
                status,
                ApiError.fromBody(status, text, response.headers[HttpHeaders.RetryAfter]?.toIntOrNull()),
            )
        }
    }
}
