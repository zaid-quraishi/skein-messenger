package chat.skein.data

import chat.skein.net.SkeinApi
import chat.skein.net.SkeinApiException
import chat.skein.net.WireDevice
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The device list is the only way a user can notice a leaked token, so it is a first-class
 * screen rather than a debug affordance. No token or push-token value ever appears in the
 * payload.
 */
class DeviceRepository(
    private val api: SkeinApi,
    private val session: SessionStore,
    private val isDecoy: () -> Boolean = { false },
    /**
     * This handset's own display name, for [list]'s decoy arm. Defaulted to a neutral constant
     * no test needs to supply a real [chat.skein.platform.Platform] for.
     */
    private val deviceName: () -> String = { "This device" },
    /**
     * Wall-clock millis for [list]'s decoy row, which the real list always has a "last seen"
     * for.
     */
    private val nowMillis: () -> Long = { 0L },
) {
    suspend fun list(): List<WireDevice> = if (isDecoy()) localOnly() else api.devices()

    private fun localOnly(): List<WireDevice> {
        val id = session.peek()?.deviceId ?: return emptyList()
        // Seen now: the server stamps the handset drawing the real list on every request, so
        // the real row never reads "last seen unknown" and this one must not either.
        val now = Timestamps.formatIso(nowMillis())
        return listOf(WireDevice(id = id, name = deviceName(), lastSeenAt = now, current = true))
    }

    /**
     * Revoke another device — and revoking this one is [signOut], not a second way to do it.
     *
     * The device list offers Revoke on every row including the current handset, so there are
     * two controls in the product that end this session: that button and the hub's Sign out.
     */
    suspend fun revoke(deviceId: String) {
        if (session.peek()?.deviceId == deviceId) {
            signOut()
            return
        }
        api.revokeDevice(deviceId)
    }

    /**
     * Sign out: revoke, then wipe and clear — and wipe and clear regardless.
     *
     * The revoke is what makes signing out visible on the user's other devices. Without it the
     * credential is merely forgotten here and the server goes on listing a session under Linked
     * devices that nothing will ever use again — a row the user cannot distinguish from a
     * leaked token, on the one screen whose whole job is spotting one.
     */
    suspend fun signOut() {
        val id = session.peek()?.deviceId
        if (id != null) runCatching { withTimeoutOrNull(REVOKE_TIMEOUT_MS) { api.revokeDevice(id) } }
        session.endSession()
    }

    /**
     * Delete the account: `DELETE /users/me`, then the same departure sign-out uses, and no
     * second wipe.
     *
     * The endpoint answers `204` on success and `401` on the ordinary repeat — a lost first
     * response confirmed the account is already gone, since tokens never expire
     * (`config/sanctum.php`).
     */
    suspend fun deleteAccount(confirm: String) {
        try {
            api.deleteAccount(confirm)
        } catch (e: SkeinApiException) {
            if (e.status != HTTP_UNAUTHORIZED) throw e
        }
        session.endSession()
    }

    /**
     * Token lifecycle: store the last successfully-registered value, compare on every cold
     * start, and re-register unconditionally once per app version to recover from a
     * server-side `UNREGISTERED` clearing.
     */
    suspend fun syncPushToken(token: String?, appVersion: String) {
        val sent = session.get(SyncKeys.PUSH_TOKEN_SENT)
        val sentVersion = session.get(SyncKeys.PUSH_TOKEN_APP_VERSION)
        if (token != null && token == sent && appVersion == sentVersion) return
        api.registerPushToken(token)
        if (token != null) session.put(SyncKeys.PUSH_TOKEN_SENT, token)
        session.put(SyncKeys.PUSH_TOKEN_APP_VERSION, appVersion)
    }

    private companion object {
        /**
         * Three seconds. Long enough for the request to land on any working connection, short
         * enough that a user on a dead one does not watch a spinner to leave an app they have
         * already decided to leave.
         */
        const val REVOKE_TIMEOUT_MS = 3_000L

        const val HTTP_UNAUTHORIZED = 401
    }
}
