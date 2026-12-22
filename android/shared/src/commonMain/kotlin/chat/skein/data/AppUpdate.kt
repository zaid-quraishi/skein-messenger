package chat.skein.data

import chat.skein.LockState
import chat.skein.net.AndroidUpdate
import chat.skein.platform.UNKNOWN_BUILD_NUMBER

/**
 * What an install should do about its own version, as one pure function.
 *
 * This is the only decision in the product that can refuse to run an app that is already on
 * somebody's phone.
 */
object AppUpdate {

    /**
     * What this install should do, given what the server said.
     *
     * @param installedBuild this install's own `versionCode`, or [UNKNOWN_BUILD_NUMBER] if the
     *   platform could not read it.
     * @param policy the `update.android` block, or null from a server too old to send one, a
     *   request that failed, or a deployment that has stated nothing.
     */
    fun decide(installedBuild: Long, policy: AndroidUpdate?): UpdateState {
        // An install that cannot name its own build is not evidence of anything. Checked first
        // and separately, because 0 would otherwise compare as below every real floor.
        if (installedBuild <= UNKNOWN_BUILD_NUMBER) return UpdateState.Unknown
        if (policy == null) return UpdateState.Unknown

        val minimum = policy.minBuild
        if (minimum != null && installedBuild < minimum) {
            return UpdateState.Blocked(policy.downloadUrl)
        }

        // Advisory, and never consulted for blocking — a deployment that set only this one has
        // said "there is a newer build", not "stop".
        val latest = policy.latestBuild
        if (latest != null && installedBuild < latest) {
            return UpdateState.Available(policy.downloadUrl, latest)
        }

        return if (minimum == null && latest == null) UpdateState.Unknown else UpdateState.UpToDate
    }

    /**
     * Whether Help › Version's Update can do anything: a newer build exists, and either Play
     * installed this copy or the server said where the direct download lives.
     */
    fun updateStartable(state: UpdateState, viaPlay: Boolean): Boolean =
        state is UpdateState.Available && (viaPlay || state.downloadUrl != null)

    fun shouldPrompt(state: UpdateState, promptedBuild: Long?, viaPlay: Boolean, lock: LockState, callActive: Boolean): Boolean =
        state is UpdateState.Available &&
            state.downloadUrl != null &&
            !viaPlay &&
            promptedBuild != state.latestBuild &&
            (lock == LockState.Off || lock == LockState.Real) &&
            !callActive
}

/**
 * The four things an install can be, and the reason there are four rather than a boolean.
 *
 * [Unknown] and [UpToDate] both mean "carry on", and collapsing them would lose the only
 * distinction a user-facing surface needs: whether the app is entitled to SAY it is up to
 * date. It is entitled to say so when a server answered; it is not when nothing did.
 */
sealed interface UpdateState {

    /** Nothing was learned, so nothing may be claimed and nothing may be blocked. */
    data object Unknown : UpdateState

    data object UpToDate : UpdateState

    /**
     * A newer build exists. The app keeps working; the user is offered it once per
     * [latestBuild], and the Help › Version row starts it.
     */
    data class Available(val downloadUrl: String?, val latestBuild: Long) : UpdateState

    /**
     * This build is below the floor this deployment states, and must stop.
     *
     * [downloadUrl] is null on a Play install and on any deployment that has not said where
     * its direct APK lives, so the screen that renders this has to work without it — being
     * told to update with no way to do it is the worst version of this screen, and the null is
     * the case that produces it.
     */
    data class Blocked(val downloadUrl: String?) : UpdateState
}
