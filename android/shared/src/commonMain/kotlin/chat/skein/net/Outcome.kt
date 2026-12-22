package chat.skein.net

/**
 * The whole retry policy, as one pure function. The outbox depends on this being right, so it
 * is a single expression with no IO and no platform dependency — which also makes it trivially
 * testable on the JVM.
 */
sealed interface Outcome {
    data object Success : Outcome

    data object Unauthenticated : Outcome

    data class Transient(val reason: String? = null) : Outcome

    data class Terminal(val reason: String) : Outcome
}

fun classify(status: Int, code: ErrorCode? = null): Outcome = when {
    status in 200..299 -> Outcome.Success

    status == 401 -> Outcome.Unauthenticated

    status == 429 -> Outcome.Transient("rate_limited")

    status >= 500 -> Outcome.Transient("server_error")

    status in 400..499 -> Outcome.Terminal(code?.wire ?: "invalid_request")

    // A status below 200 is not something an HTTP client should surface; treat it the way a
    // socket read error is treated — worth retrying, never worth failing a row.
    else -> Outcome.Transient("unexpected_status_$status")
}
