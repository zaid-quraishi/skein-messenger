package chat.skein.net

import kotlinx.serialization.json.Json

/** Configured once, used everywhere. */
val SkeinJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true

    /*
     * Lenient so a JSON number deserialises into a String id.
     *
     * Every id in this client is modelled as String — the local store keeps them TEXT, and
     * `client_id` is a UUID — but the server's ids are bigint identity columns, so it emits
     * `"id":43`, unquoted. With strict parsing that throws, and the throw lands inside
     * SyncEngine's runCatching: the conversation delta failed on every pass, nothing was ever
     * persisted, and the app re-requested `/conversations` every couple of seconds forever.
     * Nothing logged, and the server was returning a correct payload the whole time.
     */
    isLenient = true
}
