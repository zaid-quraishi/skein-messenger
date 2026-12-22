package chat.skein.net

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.onUpload
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.forms.ChannelProvider
import io.ktor.client.request.forms.FormBuilder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The reasons `POST /reports` accepts, in the order the picker draws them.
 *
 * A MIRROR of `FileReport::REASONS`, not a validator. The server checks the value against its
 * own copy of this set — which is also what `reports_reason_check` enforces in the schema — and
 * that refusal is the rule. This list exists because a picker has to draw three rows and cannot
 * ask the server what they are; a fourth reason added server-side simply goes undrawn here
 * until somebody adds it, which is the safe direction for the two to drift in.
 */
val REPORT_REASONS = listOf("spam", "harassment", "other")

/**
 * `FileReport`'s own bound on the free-text note, restated so the composer can stop at it
 * rather than have the whole report refused for a few characters nobody counted.
 */
const val REPORT_NOTE_MAX = 500

/**
 * The REST surface. Client→server is always REST; the WebSocket is receive-only, so nothing in
 * this file has a socket counterpart and nothing is ever published as a Pusher client event.
 */
class SkeinApi(private val client: HttpClient, private val endpoints: SkeinEndpoints) {
    private fun url(path: String) = "${endpoints.apiBase}$path"

    /** `202 Accepted`, empty body, identical headers regardless of registration state. */
    suspend fun authStart(email: String) {
        client.post(url("/auth/start")) { setBody(AuthStartRequest(email)) }
    }

    /**
     * `pin` is the optional two-step factor. An armed account answers `409 pin_required` and
     * does NOT consume the code, so the caller prompts and calls again with the same code and
     * the pin — no second endpoint, no pending token, and the code's own TTL bounds the window.
     */
    suspend fun authVerify(email: String, code: String, device: DeviceRegistration, pin: String? = null): AuthVerifyResponse =
        client.post(url("/auth/verify")) { setBody(AuthVerifyRequest(email, code, device, pin)) }.body()

    suspend fun authProfile(username: String, displayName: String): ProfileResponse =
        client.post(url("/auth/profile")) { setBody(ProfileRequest(username, displayName)) }.body()

    /**
     * `DELETE /users/me`: the one call the delete-account confirmation makes, direct and never
     * through the outbox. [confirm] is sent exactly as the field held it, trimmed — the server
     * does its own `@`-strip and case-fold, which is also what
     * [chat.skein.data.matchesAccountConfirmation] mirrors to gate the button, so this call
     * never guesses at a normalisation the server does not perform itself.
     */
    suspend fun deleteAccount(confirm: String) {
        client.delete(url("/users/me")) { setBody(DeleteAccountRequest(confirm.trim())) }
    }

    suspend fun devices(): List<WireDevice> {
        val response: HttpResponse = client.get(url("/devices"))
        val text = response.body<JsonElement>()
        // The server may answer either a bare array or `{devices: […]}`; accept both rather
        // than making the client brittle over a container key.
        return if (text is kotlinx.serialization.json.JsonArray) {
            SkeinJson.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(WireDevice.serializer()), text)
        } else {
            SkeinJson.decodeFromJsonElement(DeviceListResponse.serializer(), text).devices
        }
    }

    suspend fun revokeDevice(deviceId: String) {
        client.delete(url("/devices/$deviceId"))
    }

    /**
     * `PUT /devices/me/push-token` — it acts only on the calling device and carries no device
     * id in the path.
     */
    suspend fun registerPushToken(token: String?) {
        client.put(url("/devices/me/push-token")) { setBody(keyed("push_token", token?.let(::JsonPrimitive))) }
    }

    /**
     * `{"<key>": value|null}` with the key ALWAYS present — for the routes that validate it
     * `present|nullable`, where null is a clear. `SkeinJson` drops a null property from a
     * request class, so a clear sent that way was `{}` and a 422 (`NullClearBodyTest`);
     * [setDraft] and the folder payload learnt this first.
     */
    private fun keyed(key: String, value: JsonPrimitive?): JsonObject = buildJsonObject { put(key, value ?: JsonNull) }

    suspend fun heartbeat() {
        client.post(url("/heartbeat"))
    }

    /** `POST /devices/link` — confirm a pairing code with this device's credential. */
    suspend fun confirmDeviceLink(code: String) {
        client.post(url("/devices/link")) {
            setBody(buildJsonObject { put("code", JsonPrimitive(code)) })
        }
    }

    /**
     * `200`, never `201`: find-or-create is idempotent and a different status would disclose
     * whether the conversation already existed.
     */
    suspend fun createDirectConversation(peerUserId: String): ConversationResponse =
        client.post(url("/conversations")) { setBody(CreateConversationRequest("dm", peerUserId)) }.body()

    suspend fun conversationDelta(since: String?, limit: Int = CONVERSATION_PAGE): ConversationDeltaResponse =
        client.get(url("/conversations")) {
            since?.let { parameter("since", it) }
            parameter("limit", limit)
        }.body()

    /**
     * `POST /conversations/{id}/accept` — the message-request gate's explicit half. `204`, and
     * idempotent: a second call is a zero-row update on the server, so a retry after an
     * uncertain response cannot undo anything.
     *
     * POST rather than PUT because it is not a field with two values. There is no un-accept —
     * declining a request is BLOCKING, which already exists, already hides the conversation and
     * already has its own copy — so a `setAccepted(false)` here would be a second, weaker way
     * of saying something the product already says properly.
     */
    suspend fun acceptConversation(conversationId: String) {
        client.post(url("/conversations/$conversationId/accept"))
    }

    suspend fun setPinned(conversationId: String, pinned: Boolean) {
        client.put(url("/conversations/$conversationId/pinned")) { setBody(PinnedRequest(pinned)) }
    }

    /**
     * `{"muted_until": iso|null}` through [keyed]: an Unmute sent as a request class was `{}`,
     * a swallowed 422, and a chat the next delta muted again.
     */
    suspend fun setMuted(conversationId: String, mutedUntilIso: String?) {
        client.put(url("/conversations/$conversationId/muted")) { setBody(keyed("muted_until", mutedUntilIso?.let(::JsonPrimitive))) }
    }

    /**
     * The disappearing timer — [setMuted]'s per-field shape on a shared column, and its
     * explicit null: turning the timer off is the key with null, never a lost key.
     */
    suspend fun setDisappearTimer(conversationId: String, seconds: Long?) {
        client.put(url("/conversations/$conversationId/disappear")) { setBody(keyed("seconds", seconds?.let(::JsonPrimitive))) }
    }

    /**
     * The cross-device draft — `{"draft": "…"|null, "updated_at": iso}`, answered `200
     * {"stored": …}`. Rate-limited `draft` at 60/min server-side, which is what the client's
     * 1.5 s quiet window ([DraftSync.PUT_QUIET_MS]) is sized against.
     */
    suspend fun setDraft(conversationId: String, draft: String?, updatedAtIso: String): Boolean {
        val payload = buildJsonObject {
            put("draft", draft?.let(::JsonPrimitive) ?: JsonNull)
            put("updated_at", JsonPrimitive(updatedAtIso))
        }
        val response = client.put(url("/conversations/$conversationId/draft")) { setBody(payload) }

        // A body this client cannot read is not a stored draft. `runCatching` covers the empty
        // `204` an older server answers as well as any other unparseable answer, and both take
        // the safe branch: a sync that did not happen is never recorded as one.
        return runCatching { response.body<DraftAck>() }.getOrNull()?.stored == true
    }

    // Plain REST in [setPinned]'s and [setMuted]'s shape: one per-field `PUT` on the acting
    // user's own participant row, `204` with no body, no envelope, and no retry — the outbox IS
    // the retry, and every one of these has a durable queue row behind it.

    /**
     * `PUT /conversations/{id}/folder` — `{"folder_id": 7|null}`, `204`.
     *
     * Idempotent in both directions and unconditional on the server, so a replayed op leaves
     * the server exactly where a single application would have.
     */
    suspend fun setConversationFolder(conversationId: String, payload: JsonElement) {
        client.put(url("/conversations/$conversationId/folder")) { setBody(payload) }
    }

    /**
     * `PUT /conversations/{id}/archived` — `{"archived": true|false}`, `204`.
     *
     * A boolean, not a timestamp, and not a toggle. The instant is the server's own `now()`; a
     * client supplying it would be supplying a clock the server cannot trust. And the payload
     * naming a desired end state rather than an inversion is what makes a replay safe — a
     * toggle replayed twice self-cancels and the user's archive silently undoes itself.
     */
    suspend fun setConversationArchived(conversationId: String, payload: JsonElement) {
        client.put(url("/conversations/$conversationId/archived")) { setBody(payload) }
    }

    /**
     * `DELETE /conversations/{id}/scheduled/{clientId}` — always `204`.
     *
     * Already cancelled, already promoted, never existed, somebody else's: one answer, because
     * the client does the same thing in every case. This op may drain hours after the gesture,
     * by which time "already promoted" is the *expected* outcome rather than an error, and a
     * terminal 4xx would put a failure indicator on an operation that behaved correctly. The
     * honest report of a lost race is the promoted message arriving through the ordinary paths
     * and the strip entry becoming its bubble.
     */
    suspend fun cancelScheduled(conversationId: String, clientId: String) {
        client.delete(url("/conversations/$conversationId/scheduled/$clientId"))
    }

    /** `POST /conversations/{cid}/messages` carrying `scheduled_at` — the park. */
    suspend fun scheduleMessage(envelope: Envelope): ScheduleAck {
        val conversationId = requireNotNull(envelope.cid) { "msg.send envelope must carry cid" }
        return client.post(url("/conversations/$conversationId/messages")) { setBody(envelope) }.body()
    }

    /**
     * `GET /conversations/{id}/scheduled` — the caller's own pending parks, for reconciliation
     * rather than rendering.
     *
     * A plain read in [conversationDelta]'s and [participants]' shape: no envelope, no cursor,
     * no retry. The strip itself renders from the local `message` table, so this is called
     * when a conversation opens on a device that has none of them — a fresh install — and by
     * nothing else.
     */
    suspend fun scheduledMessages(conversationId: String): List<WireScheduledMessage> =
        client.get(url("/conversations/$conversationId/scheduled")).body<ScheduledListResponse>().scheduled

    /**
     * `201 {id, name, position}` — the position is usable immediately, with no second request.
     */
    suspend fun createFolder(name: String): WireFolder = client.post(url("/folders")) { setBody(FolderNameRequest(name)) }.body()

    /** `200 {id, name, position}`. Somebody else's id matches zero rows and is a `404`. */
    suspend fun renameFolder(folderId: String, name: String): WireFolder =
        client.patch(url("/folders/$folderId")) { setBody(FolderNameRequest(name)) }.body()

    /**
     * `PATCH /folders` — one request for the whole strip, not one per drag.
     *
     * Two PATCHes differ by segment count, so Laravel routes them with no ordering rule and a
     * rename can never be read as a reorder. An id that is not the caller's is ignored with a
     * 200 rather than refused: the statement's `AND f.user_id = :me` makes it match zero rows,
     * so scoping is structural and there is no branch to forget.
     */
    suspend fun reorderFolders(folderIds: List<String>): List<WireFolder> = client.patch(url("/folders")) {
        setBody(ReorderFoldersRequest(folderIds.mapNotNull { it.toLongOrNull() }))
    }.body<FolderListResponse>().folders

    /**
     * `204`. The conversations filed here are unfiled by `ON DELETE SET NULL` in the storage
     * engine, so there is no application sweep and no "are you sure, N conversations are filed
     * here" round trip — the client counts that from the store it already holds.
     */
    suspend fun deleteFolder(folderId: String) {
        client.delete(url("/folders/$folderId"))
    }

    // None of these enters the outbox. The outbox carries `MSG_SEND` only: it exists for the
    // one operation whose durability the user was promised by seeing a pending bubble.

    /**
     * `POST /conversations/groups` — `201`, always, including the idempotent replay: a
     * different status on the retry would tell the caller which of its two attempts committed,
     * which is the fact [creationKey] exists to make irrelevant.
     *
     * Mint one key per create *attempt* and reuse it verbatim on retry.
     */
    suspend fun createGroup(title: String, usernames: List<String>, creationKey: String, avatarUrl: String? = null): ConversationResponse =
        client.post(url("/conversations/groups")) {
            setBody(CreateGroupRequest(title, avatarUrl, usernames, creationKey))
        }.body()

    /**
     * `200` with the updated conversation and users — the only membership route that answers
     * with a body, because the caller has just changed who is in the group and a second
     * request for the roster would race the change it just made.
     */
    suspend fun addParticipant(conversationId: String, username: String): ConversationResponse =
        client.post(url("/conversations/$conversationId/participants")) { setBody(AddParticipantRequest(username)) }.body()

    /**
     * Admin-only. Distinct from [leaveGroup] because the two have different authorisation,
     * different succession behaviour and different system messages.
     */
    suspend fun removeParticipant(conversationId: String, userId: String) {
        client.delete(url("/conversations/$conversationId/participants/$userId"))
    }

    /**
     * `participants/me`, mirroring `PUT /devices/me/push-token`: it acts only on the caller
     * and carries no user id in the path.
     */
    suspend fun leaveGroup(conversationId: String) {
        client.delete(url("/conversations/$conversationId/participants/me"))
    }

    suspend fun setParticipantRole(conversationId: String, userId: String, role: String) {
        client.put(url("/conversations/$conversationId/participants/$userId/role")) { setBody(SetRoleRequest(role)) }
    }

    suspend fun setGroupTitle(conversationId: String, title: String) {
        client.put(url("/conversations/$conversationId/title")) { setBody(SetTitleRequest(title)) }
    }

    suspend fun setGroupAvatar(conversationId: String, avatarUrl: String?) {
        client.put(url("/conversations/$conversationId/avatar")) { setBody(keyed("avatar_url", avatarUrl?.let(::JsonPrimitive))) }
    }

    /** Null and empty both clear it; the permission is the title's. */
    suspend fun setGroupDescription(conversationId: String, description: String?) {
        client.put(url("/conversations/$conversationId/description")) { setBody(SetDescriptionRequest(description)) }
    }

    /** One setting per call, admin-only whatever `members_can_edit_info` says. */
    suspend fun setGroupPermission(conversationId: String, setting: String, value: Boolean) {
        client.put(url("/conversations/$conversationId/permissions")) { setBody(SetPermissionRequest(setting, value)) }
    }

    /** Admin-only. Null means the group has no active code. */
    suspend fun inviteCode(conversationId: String): String? =
        client.get(url("/conversations/$conversationId/invite")).body<InviteCodeResponse>().code

    /**
     * Admin-only, and it always MINTS A FRESH CODE — "create link" and "reset link" are one
     * verb server-side, so a leaked code dies the moment an admin taps either affordance.
     */
    suspend fun resetInviteCode(conversationId: String): String? =
        client.put(url("/conversations/$conversationId/invite")).body<InviteCodeResponse>().code

    suspend fun revokeInviteCode(conversationId: String) {
        client.delete(url("/conversations/$conversationId/invite"))
    }

    /** Title, avatar and member count — everything a code holder may see before joining. */
    suspend fun previewInvite(code: String): InvitePreview = client.get(url("/invites/$code")).body()

    /** Joins, or no-ops for a current member; either way the response names the group. */
    suspend fun joinInvite(code: String): ConversationResponse = client.post(url("/invites/$code")).body()

    suspend fun readReceipts(): Boolean = client.get(url("/me/read-receipts")).body<EnabledResponse>().enabled

    /** Set, not toggle — `setPresenceVisibility`'s rule, for a privacy control. */
    suspend fun setReadReceipts(enabled: Boolean): Boolean =
        client.put(url("/me/read-receipts")) { setBody(EnabledRequest(enabled)) }.body<EnabledResponse>().enabled

    /** Whether a PIN is armed. There is no call that reads its value; none exists. */
    suspend fun pinArmed(): Boolean = client.get(url("/me/pin")).body<EnabledResponse>().enabled

    /** Arm or change. Exactly six digits; the server refuses anything else. */
    suspend fun setPin(pin: String) {
        client.put(url("/me/pin")) { setBody(PinRequest(pin)) }
    }

    suspend fun clearPin() {
        client.delete(url("/me/pin"))
    }

    /**
     * Records agreement to a policy update, in the background — the one-time notice on the chat
     * list, never a screen of its own. [version] is the `policy_version` the notice named;
     * `ConsentController` (now `User::recordConsent()`) stores it and discharges the obligation
     * only when it is `>=` the configured one, so agreement recorded against older words never
     * discharges newer ones. Sign-in agreement takes a different path entirely —
     * `policy_accepted` on `POST /auth/verify` (`AuthVerifyRequest`), recorded server-side in
     * that same request.
     */
    suspend fun recordConsent(version: Int) {
        client.post(url("/me/consent")) { setBody(RecordConsentRequest(version)) }
    }

    /** The full roster, unpaginated — the 500-member cap *is* the bound. */
    suspend fun participants(conversationId: String): RosterResponse = client.get(url("/conversations/$conversationId/participants")).body()

    /** Exact match, case-insensitive. */
    suspend fun userByUsername(username: String): WireUser =
        client.get(url("/users")) { parameter("username", username) }.body<UserResponse>().user

    /**
     * The profile edit: display name and about text, in one request.
     *
     * Username is immutable after CompleteProfile, and propagation is free — the write bumps
     * `users.updated_at`, so every device that renders the name picks both up on its next
     * conversation delta through the referenced-users clause.
     */
    suspend fun updateProfile(displayName: String, about: String?): WireUser = client.patch(url("/me/profile")) {
        setBody(
            buildJsonObject {
                put("display_name", JsonPrimitive(displayName))
                put("about", about?.let(::JsonPrimitive) ?: JsonNull)
            },
        )
    }.body<UserResponse>().user

    /** `GET /users/{id}/presence` — is this person around, or when were they last. */
    suspend fun presence(userId: String): WirePresence = client.get(url("/users/$userId/presence")).body<PresenceResponse>().presence

    /** `GET /me/presence-visibility` — the caller's own setting, visible to nobody else. */
    suspend fun presenceVisibility(): String = client.get(url("/me/presence-visibility")).body<PresenceVisibilityResponse>().visibility

    /**
     * `PUT /me/presence-visibility` — set, not toggle, and it returns the stored value.
     *
     * The per-field-setting shape `/conversations/{id}/pinned`, `/muted`, `/archived` and
     * `/folder` already establish. Set rather than toggle for `PUT /blocks/{id}`'s reason: a
     * client retrying after an uncertain response must not invert the user's intent, which for
     * a privacy control is the worst failure available.
     */
    suspend fun setPresenceVisibility(visibility: String): String = client.put(url("/me/presence-visibility")) {
        setBody(PresenceVisibilityRequest(visibility))
    }.body<PresenceVisibilityResponse>().visibility

    /** `GET /blocks` — whom this user has blocked, with the user records to render them. */
    suspend fun blocks(): BlocksResponse = client.get(url("/blocks")).body()

    /**
     * `PUT /blocks/{id}` — set, not toggle, and idempotent: blocking an already-blocked user
     * is one row and a 204. A toggle would let a client retrying after an uncertain response
     * invert the user's intent, which for a safety control is the worst failure available. 204
     * for a self-block and for an id naming nobody, by the same statement.
     */
    suspend fun block(userId: String) {
        client.put(url("/blocks/$userId"))
    }

    /**
     * `DELETE /blocks/{id}` — clear, not toggle, and idempotent for the same reason: zero rows
     * is the end state the caller asked for, not an error.
     */
    suspend fun unblock(userId: String) {
        client.delete(url("/blocks/$userId"))
    }

    /**
     * `POST /me/avatar` — the second multipart request on this client, and the only other one.
     *
     * It answers the presented user, not a bare URL, exactly as `PATCH /me/profile` does: the
     * caller has just changed a field of its own profile and renders the result, so the
     * response goes straight through `upsertUser` and a second request for it would race the
     * change it just made.
     */
    suspend fun uploadAvatar(file: UploadPart): WireUser = client.post(url("/me/avatar")) { multipartFile(file) }.body<UserResponse>().user

    /** `DELETE /me/avatar` — back to the monogram, never to a stored default image. */
    suspend fun clearAvatar(): WireUser = client.delete(url("/me/avatar")).body<UserResponse>().user

    /**
     * `POST /conversations/{id}/avatar` — the group's avatar by upload, beside the URL-taking
     * [setGroupAvatar] which is untouched.
     *
     * `204`, no body: the server processes the bytes and hands the resulting reference to the
     * same `SetGroupAvatar` the `PUT` uses, so the new value reaches this device by the
     * conversation delta that already carries it — the one path that also reaches every other
     * participant. Admin-only, refused before any byte is processed.
     */
    suspend fun uploadGroupAvatar(conversationId: String, file: UploadPart) {
        client.post(url("/conversations/$conversationId/avatar")) { multipartFile(file) }
    }

    /**
     * Batched profile resolution for a `sender_id` with no local row — a departed member's old
     * messages, which the roster endpoint by definition cannot cover. Scoped server-side to
     * users sharing a conversation with the requester and capped at 100.
     */
    suspend fun usersByIds(ids: List<String>): List<WireUser> {
        if (ids.isEmpty()) return emptyList()
        return client.get(url("/users")) { parameter("ids", ids.joinToString(",")) }.body<UserListResponse>().users
    }

    /**
     * `GET /search` — a plain read in the shape of [conversationDelta], [participants] and
     * [usersByIds]: query parameters, no envelope, no retry, and no outbox.
     *
     * Structured parameters only, and the text one is named `text`. There is no operator
     * grammar on the server: `from:`, `in:`, `before:`, `after:` and `has:link` are resolved on
     * the device into these parameters by `chat.skein.search.SearchQueryParser`, so a `text`
     * value containing `from:someone` is matched as literal text. That is what makes the two
     * executors comparable at all.
     */
    suspend fun search(
        text: String,
        fromUserId: String? = null,
        conversationId: String? = null,
        before: String? = null,
        after: String? = null,
        hasLink: Boolean = false,
        cursor: String? = null,
    ): SearchResponse = client.get(url("/search")) {
        parameter("text", text)
        fromUserId?.let { parameter("from_user_id", it) }
        conversationId?.let { parameter("conversation_id", it) }
        before?.let { parameter("before", it) }
        after?.let { parameter("after", it) }
        // Omitted entirely when false: `$request->boolean('has_link')` reads an absent
        // parameter as false, so sending `has_link=false` would be a byte that says nothing.
        if (hasLink) parameter("has_link", true)
        cursor?.let { parameter("cursor", it) }
        // No `limit`: the server's default page size is 30 and so is the local half's, so
        // sending one would be a parameter whose only possible value is the default. The
        // endpoint clamps rather than refuses, so adding it later cannot fail.
    }.body()

    /**
     * `201` on create, `200` on a dedupe hit with a byte-identical body. Both settle the
     * send. A `200` also says that the body on the server is the first attempt's, which
     * [MsgAck.deduped] carries to the one reader that needs it.
     */
    suspend fun sendMessage(envelope: Envelope): MsgAck {
        val conversationId = requireNotNull(envelope.cid) { "msg.send envelope must carry cid" }
        val response = client.post(url("/conversations/$conversationId/messages")) { setBody(envelope) }
        return response.body<Envelope>().decode(MsgAck.serializer())
            .copy(deduped = response.status == HttpStatusCode.OK)
    }

    suspend fun editMessage(messageId: String, body: String): MsgEditResult {
        val envelope = Envelope.of(
            OpType.MSG_EDIT,
            id = messageId,
            d = SkeinJson.encodeToJsonElement(EditPayload.serializer(), EditPayload(body)),
        )
        return client.patch(url("/messages/$messageId")) { setBody(envelope) }.body<Envelope>().decode(MsgEditResult.serializer())
    }

    /** Idempotent: a repeat returns the original `deleted_at` and `rev`. */
    suspend fun deleteMessage(messageId: String): MsgDeleteResult =
        client.delete(url("/messages/$messageId")).body<Envelope>().decode(MsgDeleteResult.serializer())

    // Two routes, not one toggle. The verb IS the operation: `PUT` names the emoji to hold,
    // `DELETE` names none, so a clear is unreachable from a malformed set and vice versa. That
    // is what makes the outbox's replay-after-a-lost-response safe — a desired end state
    // re-sent leaves the server where one application would have, whereas a toggle replayed
    // twice self-cancels and the user's reaction silently vanishes.

    /**
     * Sets or replaces this user's reaction. One per user per message, held by the server's
     * own primary key rather than by agreement between two codebases.
     */
    suspend fun setReaction(messageId: String, emoji: String): MsgReactResult {
        val envelope = Envelope.of(
            OpType.MSG_REACT,
            id = messageId,
            d = SkeinJson.encodeToJsonElement(ReactPayload.serializer(), ReactPayload(emoji)),
        )
        return client.put(url("/messages/$messageId/reaction")) { setBody(envelope) }
            .body<Envelope>().decode(MsgReactResult.serializer())
    }

    /**
     * Clears this user's reaction. Reads no request body at all, and answers with whatever the
     * other participants still hold — an empty list is a state the caller must render.
     */
    suspend fun clearReaction(messageId: String): MsgReactResult =
        client.delete(url("/messages/$messageId/reaction")).body<Envelope>().decode(MsgReactResult.serializer())

    // Plain REST in the house shape: no envelope, and no retry here. The two writes answer
    // `204` with no body — a star allocates no `rev`, moves no `seq` and produces no frame, so
    // there is nothing for an envelope's `t`, `cid` and `d` to carry, and `PUT
    // /conversations/{id}/pinned` and `DELETE /folders/{id}` already answer this way.

    /**
     * Sets this user's private mark. Idempotent: a repeat leaves exactly one mark and is not
     * an error, which is what lets an uncertain client retry without inverting intent.
     */
    suspend fun starMessage(messageId: String) {
        client.put(url("/messages/$messageId/star"))
    }

    /**
     * Clears it. Idempotent in the other direction and cannot fail: unstarring something that
     * is not starred answers `204`, so the caller holds the end state it asked for.
     */
    suspend fun unstarMessage(messageId: String) {
        client.delete(url("/messages/$messageId/star"))
    }

    suspend fun votePoll(messageId: String, options: List<Int>) {
        client.put(url("/messages/$messageId/vote")) { setBody(VotePayload(options)) }
    }

    /** Author-only, one-way, idempotent — a repeat close answers 200 and changes nothing. */
    suspend fun closePoll(messageId: String) {
        client.post(url("/messages/$messageId/poll/close"))
    }

    // The reaction pair's verbs, for the reaction pair's reason: the verb IS the operation, so
    // a malformed set can never be read as a clear. Both idempotent, both desired end states,
    // and every refusal (404 folded gate, 410) is Terminal under `classify()`.

    suspend fun pinMessage(messageId: String) {
        client.put(url("/messages/$messageId/pin"))
    }

    suspend fun unpinMessage(messageId: String) {
        client.delete(url("/messages/$messageId/pin"))
    }

    /**
     * `GET /starred` — search's list, verbatim, which is why it decodes into [SearchResponse]
     * rather than into a type of its own.
     *
     * The body is `{results: [{cid, message}, …], next_cursor, has_more}` with `message`
     * byte-identical to a `/sync` batch row, produced by the same server-side serialiser. The
     * consequence is the reason the shape was copied rather than invented: a client applies one
     * decoder, and a field added to a message row appears here without a second change — which
     * is exactly why the `filename` this same change adds needed no work in this file.
     */
    suspend fun starred(cursor: String? = null): SearchResponse = client.get(url("/starred")) {
        cursor?.let { parameter("cursor", it) }
    }.body()

    /**
     * `GET /messages/{id}/receipts` — who has received and who has read one of your own
     * messages.
     *
     * Own-messages-only is enforced inside the server's statement, so "not mine", "not a
     * participant" and "no such message" are one indistinguishable `404`. The client must not
     * try to tell them apart and does not: [chat.skein.ui.MessageInfoUi] renders one retry.
     */
    suspend fun messageReceipts(messageId: String): ReceiptsResponse = client.get(url("/messages/$messageId/receipts")).body()

    /**
     * `POST /attachments` — the only request on this client that does not send JSON.
     *
     * `201` on a first upload and `200` on a replay of the same `upload_key`, with a
     * byte-identical body in both cases: exactly the send path's contract, so "did this already
     * happen" is one rule everywhere and a client that ignores the status is still correct.
     */
    suspend fun uploadAttachment(
        meta: AttachmentMeta,
        file: UploadPart,
        thumb: UploadPart? = null,
        onProgress: suspend (sent: Long, total: Long?) -> Unit = { _, _ -> },
    ): WireAttachment {
        val body = MultiPartFormDataContent(
            formData {
                append("meta", SkeinJson.encodeToString(AttachmentMeta.serializer(), meta))
                appendPart("file", file)
                thumb?.let { appendPart("thumb", it) }
            },
        )
        val response = client.post(url("/attachments")) {
            setBody(body)
            headers.remove(HttpHeaders.ContentType)
            contentType(body.contentType)
            timeout { requestTimeoutMillis = UPLOAD_TIMEOUT_MS }
            onUpload { sent, total -> onProgress(sent, total) }
        }
        return response.body<UploadResponse>().attachment
    }

    /**
     * `POST /attachments/{id}/derive` — forwarding's only endpoint, and the whole of the server
     * surface a media forward touches.
     *
     * Plain REST in the house shape: no envelope, no request body, and the source named as a
     * route segment. A text forward reaches nothing here at all — it is a send carrying a copy
     * of the body, byte-identical to typing it — so this exists solely because a media forward
     * needs a handle on bytes it must not copy.
     */
    suspend fun deriveAttachment(sourceAttachmentId: String): WireAttachment =
        client.post(url("/attachments/$sourceAttachmentId/derive")).body<UploadResponse>().attachment

    /**
     * `GET /attachments/{id}` (or `/thumb`), streamed straight into [into] — a 25 MB video is
     * never materialised as a `ByteArray`.
     *
     * Uses `prepareGet`/`execute` rather than `get`, because the response body has to stay a
     * channel; that path bypasses the client-wide response validator, so the status is checked
     * here with the same [ApiError.fromBody] mapping the validator uses. Getting that wrong
     * would write a JSON error envelope into a file and present it to the user as their
     * photograph.
     */
    suspend fun downloadAttachment(id: String, thumb: Boolean = false, into: suspend (ByteReadChannel) -> Unit) {
        val path = if (thumb) "/attachments/$id/thumb" else "/attachments/$id"
        client.prepareGet(url(path)).execute { response ->
            val status = response.status.value
            if (status !in 200..299) {
                val text = runCatching { response.bodyAsText() }.getOrDefault("")
                throw SkeinApiException(status, ApiError.fromBody(status, text, response.headers[HttpHeaders.RetryAfter]?.toIntOrNull()))
            }
            into(response.bodyAsChannel())
        }
    }

    /** The whole curated catalog, complete on every response. */
    suspend fun stickers(): WireStickerCatalog = client.get(url("/stickers")).body()

    /**
     * The bytes, [downloadAttachment]'s streaming shape on the catalog route.
     *
     * [thumb] picks the 192 px static route the picker uses: the same server route pair
     * `/attachments/{id}` and `/thumb` already carry, one route more.
     */
    suspend fun downloadSticker(id: String, thumb: Boolean = false, into: suspend (ByteReadChannel) -> Unit) {
        val path = if (thumb) "/stickers/$id/thumb" else "/stickers/$id/file"
        client.prepareGet(url(path)).execute { response ->
            val status = response.status.value
            if (status !in 200..299) {
                val text = runCatching { response.bodyAsText() }.getOrDefault("")
                throw SkeinApiException(status, ApiError.fromBody(status, text, response.headers[HttpHeaders.RetryAfter]?.toIntOrNull()))
            }
            into(response.bodyAsChannel())
        }
    }

    /** The whole visible status world, complete on every response. */
    suspend fun stories(): WireStorySnapshot = client.get(url("/stories")).body()

    suspend fun postTextStory(body: String, palette: Int): WireStory =
        client.post(url("/stories")) { setBody(TextStoryRequest(body, palette)) }
            .body<StoryResponse>().story

    /**
     * An image story: the avatar upload's one-part multipart plus the caption as an ordinary
     * field — PHP reads both from one form.
     */
    suspend fun postImageStory(file: UploadPart, caption: String?): WireStory {
        val body = MultiPartFormDataContent(
            formData {
                appendPart("file", file)
                caption?.takeIf { it.isNotBlank() }?.let { append("caption", it) }
            },
        )
        val response = client.post(url("/stories")) {
            setBody(body)
            headers.remove(HttpHeaders.ContentType)
            contentType(body.contentType)
            timeout { requestTimeoutMillis = UPLOAD_TIMEOUT_MS }
        }
        return response.body<StoryResponse>().story
    }

    suspend fun viewStory(id: Long) {
        client.post(url("/stories/$id/view"))
    }

    suspend fun storyViewers(id: Long): WireStoryViewers = client.get(url("/stories/$id/viewers")).body()

    suspend fun deleteStory(id: Long) {
        client.delete(url("/stories/$id"))
    }

    /** The bytes, [downloadSticker]'s streaming shape on the story route. */
    suspend fun downloadStory(id: Long, into: suspend (ByteReadChannel) -> Unit) {
        client.prepareGet(url("/stories/$id/file")).execute { response ->
            val status = response.status.value
            if (status !in 200..299) {
                val text = runCatching { response.bodyAsText() }.getOrDefault("")
                throw SkeinApiException(status, ApiError.fromBody(status, text, response.headers[HttpHeaders.RetryAfter]?.toIntOrNull()))
            }
            into(response.bodyAsChannel())
        }
    }

    suspend fun advanceRead(conversationId: String, seq: Long) {
        client.post(url("/conversations/$conversationId/read")) {
            setBody(envelopeOf(OpType.READ, conversationId, SeqPayload(seq), SeqPayload.serializer()))
        }
    }

    suspend fun advanceDelivered(conversationId: String, seq: Long) {
        client.post(url("/conversations/$conversationId/delivered")) {
            setBody(envelopeOf(OpType.DELIVERED, conversationId, SeqPayload(seq), SeqPayload.serializer()))
        }
    }

    /**
     * Sets the mark-as-unread flag. The server ignores the body, so the envelope carries an
     * empty object and no seq.
     */
    suspend fun markUnread(conversationId: String) {
        client.post(url("/conversations/$conversationId/unread")) {
            setBody(envelopeOf(OpType.UNREAD, conversationId, JsonObject(emptyMap()), JsonObject.serializer()))
        }
    }

    /**
     * Typing travels over REST, not as a Pusher client event: channels are per-user, so a
     * client can never publish into another user's channel.
     */
    suspend fun typing(conversationId: String, on: Boolean) {
        client.post(url("/conversations/$conversationId/typing")) {
            setBody(envelopeOf(OpType.TYPING, conversationId, TypingPayload(on), TypingPayload.serializer()))
        }
    }

    @kotlinx.serialization.Serializable
    data class PlaceCallResponse(
        @kotlinx.serialization.SerialName("call_id") val callId: Long? = null,
        val state: String,
        val reason: String? = null,
    )

    @kotlinx.serialization.Serializable
    data class TurnCredentials(val username: String, val credential: String, val ttl: Long, val uris: List<String>)

    suspend fun placeCall(conversationId: String, sdp: String, kind: String = "voice"): PlaceCallResponse = client.post(url("/calls")) {
        setBody(mapOf("conversation_id" to conversationId, "sdp" to sdp, "kind" to kind))
    }.body()

    suspend fun answerCall(callId: Long, sdp: String) {
        client.post(url("/calls/$callId/answer")) { setBody(mapOf("sdp" to sdp)) }
    }

    suspend fun declineCall(callId: Long) {
        client.post(url("/calls/$callId/decline")) { setBody(emptyMap<String, String>()) }
    }

    suspend fun endCall(callId: Long, failed: Boolean = false) {
        client.post(url("/calls/$callId/end")) {
            setBody(if (failed) mapOf("reason" to "failed") else emptyMap())
        }
    }

    suspend fun relayIce(callId: Long, candidate: String) {
        client.post(url("/calls/$callId/ice")) { setBody(mapOf("candidate" to candidate)) }
    }

    suspend fun turnCredentials(): TurnCredentials = client.get(url("/calls/turn-credentials")).body()

    /**
     * `since_rev` is exclusive: a cursor of R requests rows whose `rev` is strictly greater
     * than R. An inclusive/exclusive mistake here silently drops or duplicates exactly one
     * message per sync, which is why it is pinned in this doc comment.
     */
    suspend fun sync(cursors: List<SyncCursor>, limit: Int = SYNC_LIMIT, requestId: String? = null): SyncResponse {
        val payload = SkeinJson.encodeToJsonElement(SyncRequestPayload.serializer(), SyncRequestPayload(cursors, limit))
        val envelope = Envelope.of(OpType.SYNC_REQUEST, id = requestId, d = payload)
        return client.post(url("/sync")) { setBody(envelope) }.body<Envelope>().decode(SyncResponse.serializer())
    }

    // --- realtime support --------------------------------------------------

    suspend fun authoriseChannel(socketId: String, channelName: String): BroadcastAuthResponse =
        client.post("${endpoints.apiBase}/broadcasting/auth") {
            setBody(BroadcastAuthRequest(socketId, channelName))
        }.body()

    suspend fun runtimeConfig(): RuntimeConfig = client.get(url("/config")).body()

    /**
     * `POST /problem-reports` — the note a user wrote, the build it came from, and the client's
     * own log lines. Answers the report id.
     *
     * `note` ≤ 500, `app_version` ≤ 32, `platform` ≤ 16, `os_version` ≤ 32, `entries` ≤ 600 —
     * all from one `validate()` call in `ProblemReportController`.
     */
    suspend fun problemReport(
        note: String?,
        entries: List<ProblemReportEntry>,
        appVersion: String,
        platform: String,
        osVersion: String,
    ): Long = client.post(url("/problem-reports")) {
        setBody(
            ProblemReportRequest(
                entries = entries,
                note = note?.take(NOTE_MAX),
                appVersion = appVersion.take(VERSION_MAX),
                platform = platform.take(PLATFORM_MAX),
                osVersion = osVersion.take(VERSION_MAX),
            ),
        )
    }.body<ProblemReportResponse>().reportId

    /**
     * `POST /reports` — the reporter, the reported user, optionally the conversation and
     * message they are pointing at, a reason from a closed set and an optional note. Answers
     * the id.
     *
     * `spam`, `harassment`, `other` — `FileReport::REASONS` on the server, which is also what
     * the `reports_reason_check` constraint enforces. It is repeated here because the picker
     * has to draw three rows and cannot ask the server what they are, and it is a MIRROR rather
     * than a validator: the server refuses anything outside its own set and that refusal is the
     * rule.
     */
    suspend fun report(
        reportedUserId: String,
        reason: String,
        conversationId: String? = null,
        messageId: String? = null,
        note: String? = null,
    ): Long = client.post(url("/reports")) {
        setBody(
            ReportRequest(
                reportedUserId = reportedUserId,
                reason = reason,
                conversationId = conversationId,
                // A message is named INSIDE its conversation and the server verifies the pair,
                // so an id with no conversation beside it names nothing verifiable (a 422
                // there). Dropped rather than sent alone, which is a fact about this payload
                // rather than a second validator.
                messageId = messageId?.takeIf { conversationId != null },
                note = note?.trim()?.takeIf { it.isNotEmpty() },
            ),
        )
    }.body<ReportResponse>().reportId

    private fun <T> envelopeOf(t: String, cid: String, payload: T, serializer: kotlinx.serialization.KSerializer<T>): Envelope =
        Envelope.of(t, cid = cid, d = SkeinJson.encodeToJsonElement(serializer, payload))

    private companion object {
        const val CONVERSATION_PAGE = 100
        const val SYNC_LIMIT = 200

        /** Ten minutes: 25 MB on a slow uplink, with room to spare. See [uploadAttachment]. */
        const val UPLOAD_TIMEOUT_MS = 600_000L

        /** `ProblemReportController`'s own `max:` bounds. See [problemReport]. */
        const val NOTE_MAX = 500
        const val VERSION_MAX = 32
        const val PLATFORM_MAX = 16
    }
}

/**
 * One streamed multipart part: how many bytes, and how to open them. The factory is called by
 * Ktor when it writes the part, so the channel is never held open longer than the write.
 */
class UploadPart(val size: Long, val contentType: String, val open: () -> ByteReadChannel)

/**
 * A one-part `file` multipart body, with the inherited JSON content type replaced by the
 * generated boundary — [SkeinApi.uploadAttachment]'s third detail, extracted because the two
 * avatar routes need exactly it and a second hand-rolled copy is how one of them ends up
 * sending a body PHP cannot parse.
 */
private fun HttpRequestBuilder.multipartFile(file: UploadPart) {
    val body = MultiPartFormDataContent(formData { appendPart("file", file) })
    setBody(body)
    headers.remove(HttpHeaders.ContentType)
    contentType(body.contentType)
}

private fun FormBuilder.appendPart(name: String, part: UploadPart) = append(
    name,
    ChannelProvider(part.size) { part.open() },
    Headers.build {
        append(HttpHeaders.ContentType, part.contentType)
        // A placeholder, never the user's filename: it exists only so PHP treats the part as
        // an uploaded file. See uploadAttachment's docblock.
        append(HttpHeaders.ContentDisposition, "filename=\"$name\"")
    },
)

@kotlinx.serialization.Serializable
private data class BroadcastAuthRequest(
    @kotlinx.serialization.SerialName("socket_id") val socketId: String,
    @kotlinx.serialization.SerialName("channel_name") val channelName: String,
)

private fun <T> Envelope.decode(serializer: kotlinx.serialization.KSerializer<T>): T = SkeinJson.decodeFromJsonElement(
    serializer,
    if (d is JsonObject ||
        d !is kotlinx.serialization.json.JsonNull
    ) {
        d
    } else {
        JsonObject(emptyMap())
    },
)
