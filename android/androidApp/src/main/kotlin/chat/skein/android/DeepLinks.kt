package chat.skein.android

import chat.skein.data.isInviteCode
import chat.skein.format.ProfileLinks

/** What an incoming link is allowed to mean. */
internal object DeepLinks {

    /** The complete set of things a link may ask for. Note what is not here. */
    internal sealed interface Target {
        data class Conversation(val conversationId: String) : Target

        /**
         * `skein://link…` — a link that tried to start device pairing.
         *
         * It carries nothing, deliberately and structurally. Whatever the link said — a code in
         * the path, a code in a query parameter, a code in a fragment — is dropped here and
         * never reaches navigation, the confirmation, or a field.
         */
        data object LinkWarning : Target

        /**
         * `skein://u/{handle}` or `https://{webHost}/app/u/{handle}` — somebody's profile.
         *
         * It carries the handle and nothing else, which is what makes it safe to reach by link
         * at all: the handle is a public name, the target it opens is a read-only preview, and
         * the DM it can lead to takes a further deliberate tap. Compare [LinkWarning] — that
         * one carries nothing because nothing it could carry may be acted on; this one carries
         * the one value the preview needs and no action.
         */
        data class UserPreview(val username: String) : Target

        /**
         * `https://{webHost}/app/join/{code}` — a group invite link.
         *
         * An invite code IS carried, and the difference from [LinkWarning] is the whole reason
         * that is not a contradiction: an invite code is designed to be shared and reaches the
         * same two-step preview a pasted one does — `GET /invites/{code}` names the group, and
         * Join is a separate tap. A pairing code is designed to be seen on a screen you are
         * holding, and no amount of preview makes a relayed one safe. So one travels and the
         * other cannot.
         */
        data class JoinInvite(val code: String) : Target
    }

    /**
     * Resolve a link, or `null` if it is not ours and nothing should happen.
     *
     * @param scheme the URI scheme — `skein` or `https`
     * @param host the URI host: `c`, `link` or `u` on our own scheme, [webHost] on `https`
     * @param segments the path segments, already split
     */
    fun resolve(scheme: String?, host: String?, segments: List<String>, webHost: String = BuildConfig.WEB_HOST): Target? = when (scheme) {
        SCHEME -> resolveAppScheme(host, segments)
        SCHEME_HTTPS -> if (host.equals(webHost, ignoreCase = true)) resolveWebPath(segments) else null
        else -> null
    }

    private fun resolveAppScheme(host: String?, segments: List<String>): Target? = when (host) {
        HOST_CONVERSATION -> segments.firstOrNull()?.takeIf { it.isNotBlank() }?.let(Target::Conversation)

        // Every shape of linking URL collapses to the same warning. There is no branch on what
        // it carried because nothing it carries is read.
        HOST_LINK -> Target.LinkWarning

        /*
         * `singleOrNull` and NOT `firstOrNull`, so that one string has one answer.
         *
         * `firstOrNull` ignored anything after the handle, which made `skein://u/asha/extra` a
         * profile link HERE and not a profile link everywhere else: the https branch below
         * rejects a fourth segment outright, and `ProfileLinks.usernameFromLink` — the
         * scanner's parser — drops the prefix to `asha/extra` and refuses it, so the same URL
         * opened a profile as an intent and was shown as a refused pairing code from a QR. A
         * trailing segment is a different URL on both schemes, exactly as the docblock claims.
         */
        HOST_USER -> segments.singleOrNull()?.takeIf(ProfileLinks::isUsername)?.let(Target::UserPreview)

        else -> null
    }

    private fun resolveWebPath(segments: List<String>): Target? {
        if (segments.size != WEB_PATH_SEGMENTS || segments[0] != PATH_APP) return null
        val value = segments[2]
        return when (segments[1]) {
            PATH_USER -> value.takeIf(ProfileLinks::isUsername)?.let(Target::UserPreview)
            PATH_JOIN -> value.takeIf(::isInviteCode)?.let(Target::JoinInvite)
            else -> null
        }
    }

    private const val SCHEME = "skein"
    private const val SCHEME_HTTPS = "https"
    private const val HOST_CONVERSATION = "c"
    private const val HOST_LINK = "link"
    private const val HOST_USER = "u"
    private const val PATH_APP = "app"
    private const val PATH_USER = "u"
    private const val PATH_JOIN = "join"

    /** `/app/{u|join}/{value}` — three, exactly; a trailing segment is a different URL. */
    private const val WEB_PATH_SEGMENTS = 3
}
