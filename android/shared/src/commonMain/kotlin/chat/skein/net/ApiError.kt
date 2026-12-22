package chat.skein.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * There is exactly one error shape on this API. Do not special-case a Laravel-style `{message,
 * errors}` — the server renders this envelope on every route.
 */
@Serializable
data class ErrorEnvelope(@SerialName("error") val error: ApiError)

@Serializable
data class ApiError(
    @SerialName("code") val code: String = ErrorCode.SERVER_ERROR.wire,
    @SerialName("message") val message: String? = null,
    @SerialName("fields") val fields: Map<String, List<String>>? = null,
    @SerialName("retry_after") val retryAfter: Int? = null,
) {
    val errorCode: ErrorCode get() = ErrorCode.from(code)

    companion object {
        private const val MAX_BODY = 300

        /**
         * Decodes the house error envelope, falling back to a status-derived code when the
         * body is not one — a proxy's HTML 502, say, or a truncated response.
         *
         * Extracted from `buildHttpClient`'s response validator because the attachment
         * download path parses the same envelope (it streams its response and so cannot go
         * through the validator's `bodyAsText`), and two copies of this mapping is two places
         * for `410 attachment_evicted` to stop being recognised.
         */
        fun fromBody(status: Int, body: String, retryAfter: Int? = null): ApiError =
            runCatching { SkeinJson.decodeFromString<ErrorEnvelope>(body).error }
                .getOrElse {
                    ApiError(
                        code = when {
                            status == 401 -> ErrorCode.UNAUTHENTICATED.wire
                            status == 404 -> ErrorCode.NOT_FOUND.wire
                            status == 429 -> ErrorCode.RATE_LIMITED.wire
                            status >= 500 -> ErrorCode.SERVER_ERROR.wire
                            else -> ErrorCode.INVALID_REQUEST.wire
                        },
                        message = body.take(MAX_BODY),
                        retryAfter = retryAfter,
                    )
                }
    }
}

enum class ErrorCode(val wire: String) {
    INVALID_REQUEST("invalid_request"),
    UNAUTHENTICATED("unauthenticated"),
    INVALID_CODE("invalid_code"),
    PROFILE_REQUIRED("profile_required"),
    NOT_FOUND("not_found"),
    USERNAME_TAKEN("username_taken"),
    PROFILE_ALREADY_COMPLETE("profile_already_complete"),
    VALIDATION_FAILED("validation_failed"),
    USERNAME_RESERVED("username_reserved"),
    ACCOUNT_LOCKED("account_locked"),
    RATE_LIMITED("rate_limited"),
    SERVER_ERROR("server_error"),

    ATTACHMENT_NOT_FOUND("attachment_not_found"),
    ATTACHMENT_CONFLICT("attachment_conflict"),
    ATTACHMENT_EVICTED("attachment_evicted"),
    ATTACHMENT_TOO_LARGE("attachment_too_large"),

    /* `410` on a reaction against a tombstoned message. */
    MESSAGE_GONE("message_gone"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wire }

        fun from(wire: String?): ErrorCode = byWire[wire] ?: SERVER_ERROR
    }
}

/**
 * Thrown by the API layer so callers can branch on [Outcome] rather than on HTTP internals.
 */
class SkeinApiException(val status: Int, val apiError: ApiError) : Exception("HTTP $status ${apiError.code}: ${apiError.message ?: ""}") {
    val outcome: Outcome get() = classify(status, apiError.errorCode)
}
