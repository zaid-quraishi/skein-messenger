import * as session from "../store/session";
import type {
	AttachmentMeta,
	BlocksResponse,
	BroadcastAuthResponse,
	ConfigResponse,
	ConsentResponse,
	ConversationDeltaResponse,
	DevicesResponse,
	EnabledResponse,
	GroupWriteResponse,
	InviteCodeResponse,
	InvitePreviewResponse,
	LinkCollectResponse,
	LinkEstablishResponse,
	MsgAck,
	MsgDeleteResult,
	MsgEditResult,
	MsgReactResult,
	PresenceResponse,
	PresenceVisibility,
	PresenceVisibilityResponse,
	ProblemReportEntry,
	ProblemReportResponse,
	ReportReason,
	ReportResponse,
	RosterResponse,
	SendPayload,
	StarredResponse,
	StoriesResponse,
	StoryResponse,
	StoryViewersResponse,
	SyncCursor,
	SyncResponse,
	UploadResponse,
	UserResponse,
	WireAttachment,
	WireStickerCatalog,
} from "./wire";

const API = "/api/v1";

export interface ApiError {
	code: string;
	message?: string | null;
	fields?: Record<string, string[]> | null;
	retry_after?: number | null;
}

export class ApiErrorException extends Error {
	readonly status: number;
	readonly error: ApiError;

	constructor(status: number, error: ApiError) {
		super(`HTTP ${status} ${error.code}: ${error.message ?? ""}`);
		this.name = "ApiErrorException";
		this.status = status;
		this.error = error;
	}

	/**
	 * True for the two statuses that mean "this credential is finished" — the trigger for
	 * ending the session and discarding the store. 419 is included because a Laravel
	 * authentication failure can surface as one and the consequence is identical.
	 */
	get isUnauthenticated(): boolean {
		return this.status === 401 || this.status === 419;
	}
}

/** A client error is terminal for the request that caused it. */
export function isTerminal(status: number): boolean {
	return status >= 400 && status < 500;
}

function statusCode(status: number): string {
	if (status === 401) return "unauthenticated";
	if (status === 404) return "not_found";
	if (status === 429) return "rate_limited";
	if (status >= 500) return "server_error";
	return "invalid_request";
}

async function toApiError(response: Response): Promise<ApiError> {
	const text = await response.text().catch(() => "");
	try {
		const body = JSON.parse(text) as { error?: ApiError };
		if (body.error?.code) return body.error;
	} catch {
		// Not the envelope; fall through to the status-derived code below.
	}
	return {
		code: statusCode(response.status),
		message: text.slice(0, 300),
		retry_after: Number(response.headers.get("Retry-After")) || null,
	};
}

interface RequestOptions {
	method?: string;
	/** JSON unless it is a {@link FormData}, which is sent verbatim — see {@link raw}. */
	body?: unknown;
	/** Headers that are not the bearer credential — today, only the pairing secret. */
	headers?: Record<string, string>;
	/**
	 * Send no `Authorization` header. The two unauthenticated pairing routes, and nothing
	 * else: every other call on this client is a device speaking as itself.
	 */
	anonymous?: boolean;
	signal?: AbortSignal;
}

async function raw(
	path: string,
	options: RequestOptions = {},
): Promise<Response> {
	const headers: Record<string, string> = {
		Accept: "application/json",
		...options.headers,
	};
	const multipart = options.body instanceof FormData;
	if (options.body !== undefined && !multipart)
		headers["Content-Type"] = "application/json";
	if (!options.anonymous) {
		const token = session.peek()?.token;
		// The credential is presented EXPLICITLY on each request. No cookie is relied upon,
		// and `credentials` is left at its default so none is sent even same-origin.
		if (token) headers.Authorization = `Bearer ${token}`;
	}
	const init: RequestInit = {
		method: options.method ?? "GET",
		headers,
		...(options.body !== undefined
			? {
					body: multipart
						? (options.body as FormData)
						: JSON.stringify(options.body),
				}
			: {}),
		...(options.signal ? { signal: options.signal } : {}),
	};
	const response = await fetch(API + path, init);
	if (!response.ok)
		throw new ApiErrorException(response.status, await toApiError(response));
	return response;
}

/**
 * One request, and what it answered — for the session that asked, or not at all.
 *
 * A response can arrive after the user signed out, and after somebody else signed in. The
 * caller would store it as its own, so a request made under a session that has ended throws
 * here instead, whatever the server said.
 */
async function request<T>(
	path: string,
	options: RequestOptions,
	read: (response: Response) => Promise<T>,
): Promise<T> {
	const asking = session.peek();
	const answer = await raw(path, options).then(read);
	if (asking && !options.anonymous && !session.isLive(asking))
		throw new Error("the session that asked has ended");
	return answer;
}

function json<T>(path: string, options: RequestOptions = {}): Promise<T> {
	return request(path, options, async (response) =>
		response.status === 204 ? (undefined as T) : ((await response.json()) as T),
	);
}

/**
 * `{v, t, id?, cid?, d}` — one codec, one place the protocol version is checked. Null
 * properties are omitted rather than sent as null, matching the Kotlin client's `explicitNulls
 * = false`, so both clients put the same bytes on the wire.
 */
const PROTOCOL_VERSION = 1;

interface Envelope<T> {
	v: number;
	t: string;
	/**
	 * The client's correlation handle for a request it made, and it is not one thing: on a
	 * send it is the compose-time identifier the server reads as `client_id`
	 * (`SendMessageRequest` merges `id` into `client_id` when the latter is absent); on an
	 * edit or a reaction it is the server message id the route already names. Server-
	 * originated frames omit it — a frame the client did not ask for has nothing to correlate
	 * against.
	 */
	id?: string;
	cid?: string;
	d: T;
}

function envelope<T>(
	t: string,
	d: T,
	ids: { id?: string; cid?: string } = {},
): Envelope<T> {
	return { v: PROTOCOL_VERSION, t, ...ids, d };
}

/**
 * Every `msg.*` route answers inside the envelope; every other route answers a bare body.
 * Unwrapping in one place is what keeps that asymmetry from being re-decided per call.
 */
async function envelopeJson<T>(
	path: string,
	options: RequestOptions,
): Promise<T> {
	return (await json<Envelope<T>>(path, options)).d;
}

// --- reads -------------------------------------------------------------------

/**
 * `GET /api/v1/config` — public, and the reason nothing about the socket endpoint is compiled
 * into this client. The key, host, port and scheme all come from here, exactly as the Android
 * client discovers them, so the WebSocket endpoint can move without a redeploy of anything
 * that talks to it.
 */
export function config(signal?: AbortSignal) {
	return json<ConfigResponse>("/config", signal ? { signal } : {});
}

export function conversationDelta(since: string | null, signal?: AbortSignal) {
	const query = since ? `?since=${encodeURIComponent(since)}` : "";
	return json<ConversationDeltaResponse>(
		`/conversations${query}`,
		signal ? { signal } : {},
	);
}

export async function sync(
	cursors: SyncCursor[],
	limit: number,
	signal?: AbortSignal,
) {
	const body: Envelope<{ cursors: SyncCursor[]; limit: number }> = {
		v: PROTOCOL_VERSION,
		t: "sync.request",
		d: { cursors, limit },
	};
	const envelope = await json<Envelope<SyncResponse>>("/sync", {
		method: "POST",
		body,
		...(signal ? { signal } : {}),
	});
	return envelope.d ?? {};
}

export function participants(conversationId: string, signal?: AbortSignal) {
	return json<RosterResponse>(
		`/conversations/${encodeURIComponent(conversationId)}/participants`,
		signal ? { signal } : {},
	);
}

export function presence(userId: string, signal?: AbortSignal) {
	return json<PresenceResponse>(
		`/users/${encodeURIComponent(userId)}/presence`,
		signal ? { signal } : {},
	);
}

/** Bytes, with the credential. */
export function bytes(path: string, signal?: AbortSignal): Promise<Blob> {
	return request(path, signal ? { signal } : {}, (response) => response.blob());
}

/**
 * `channelData` is present only for a `presence-`-prefixed `channelName` (see {@link
 * BroadcastAuthResponse}'s docblock) and must ride back into the `pusher:subscribe` frame's
 * own `channel_data` field unparsed — `SkeinSocket.authorise` is the one caller.
 */
export function authoriseChannel(
	socketId: string,
	channelName: string,
): Promise<{ auth: string; channelData?: string }> {
	return json<BroadcastAuthResponse>("/broadcasting/auth", {
		method: "POST",
		body: { socket_id: socketId, channel_name: channelName },
	}).then((body) => ({ auth: body.auth, channelData: body.channel_data }));
}

// Every one of these routes is already called by the Android client, and no server change of
// any kind stands behind them: no route, no request field, no rate limiter, no error code, no
// frame.

/**
 * `POST /conversations/{cid}/messages` — the send.
 *
 * The envelope is `{v, t, id, cid, d}` with `id` carrying the compose-time identifier:
 * `SendMessageRequest` merges `id` into `client_id` when `client_id` is absent, so one envelope
 * shape serves both clients. The body `cid` is redundant with the path segment on purpose — one
 * codec for the REST carrier and the socket carrier — and the server refuses a disagreement
 * with `422` rather than silently preferring one, so both are taken from the same argument here
 * and cannot disagree.
 */
export function sendMessage(
	conversationId: string,
	clientId: string,
	payload: SendPayload,
): Promise<MsgAck & { deduped: boolean }> {
	return request(
		`/conversations/${encodeURIComponent(conversationId)}/messages`,
		{
			method: "POST",
			body: envelope("msg.send", payload, {
				id: clientId,
				cid: conversationId,
			}),
		},
		async (response) => ({
			...((await response.json()) as Envelope<MsgAck>).d,
			deduped: response.status === 200,
		}),
	);
}

/** `PATCH /messages/{id}` — the edit. */
export function editMessage(
	messageId: string,
	body: string,
): Promise<MsgEditResult> {
	return envelopeJson<MsgEditResult>(
		`/messages/${encodeURIComponent(messageId)}`,
		{
			method: "PATCH",
			body: envelope("msg.edit", { body }, { id: messageId }),
		},
	);
}

/**
 * `DELETE /messages/{id}` — idempotent, and a repeat returns the original `deleted_at` and
 * `rev`. No request body: the one value a delete needs is a route segment.
 */
export function deleteMessage(messageId: string): Promise<MsgDeleteResult> {
	return envelopeJson<MsgDeleteResult>(
		`/messages/${encodeURIComponent(messageId)}`,
		{ method: "DELETE" },
	);
}

/*
 * The verb IS the operation: `PUT` names the emoji to hold, `DELETE` names none — so a clear is
 * unreachable from a malformed set and vice versa. That is what makes the outbox's
 * replay-after-a-lost-response safe: a desired end state re-sent leaves the server exactly
 * where one application would have, whereas "a toggle replayed twice self-cancels and the
 * user's reaction silently vanishes". It is also why the queued operation coalesces on the
 * message, not on the emoji: set-then-change-then-clear collapses to the clear and puts one
 * request on the wire.
 */

/**
 * Sets or replaces this user's reaction. One per user per message, held by the server's own
 * primary key rather than by agreement between two codebases.
 */
export function setReaction(
	messageId: string,
	emoji: string,
): Promise<MsgReactResult> {
	return envelopeJson<MsgReactResult>(
		`/messages/${encodeURIComponent(messageId)}/reaction`,
		{
			method: "PUT",
			body: envelope("msg.react", { emoji }, { id: messageId }),
		},
	);
}

/**
 * Clears this user's reaction. Reads no request body at all, and answers with whatever the
 * other participants still hold — an empty list is a state the caller must render.
 */
export function clearReaction(messageId: string): Promise<MsgReactResult> {
	return envelopeJson<MsgReactResult>(
		`/messages/${encodeURIComponent(messageId)}/reaction`,
		{ method: "DELETE" },
	);
}

/**
 * The sticker catalog: one GET, complete on every response — the picker renders it directly; a
 * set this bounded needs no local mirror in this client. `Help.tsx`'s Acknowledgements section
 * reads the same response for the same reason: a pack's credit is a catalog fact, and there is
 * exactly one catalog.
 */
export async function getStickers(
	signal?: AbortSignal,
): Promise<WireStickerCatalog> {
	return await json<WireStickerCatalog>("/stickers", signal ? { signal } : {});
}

export function votePoll(
	messageId: string,
	options: number[],
): Promise<unknown> {
	return envelopeJson<unknown>(
		`/messages/${encodeURIComponent(messageId)}/vote`,
		{ method: "PUT", body: { options } },
	);
}

/*
 * PINS — the reaction pair's two verbs, and for the reaction pair's reason.
 *
 * `PUT` pins and `DELETE` unpins: two desired end states, both idempotent, neither a toggle.
 * The server's own `PinMessage` short-circuits a resubmitted end state before it allocates a
 * revision, so a replay after a lost response costs one query and changes nothing — which is
 * exactly what an at-most-once-in-flight, at-least-once-delivered queue needs of the operations
 * it carries.
 */

/**
 * Pin. Refused with a `404` for a member of a group, a system row and a tombstone alike — the
 * server folds every one of them into the same answer, so nothing here can tell them apart and
 * the affordance is simply not drawn.
 */
export function pinMessage(messageId: string): Promise<unknown> {
	return envelopeJson<unknown>(
		`/messages/${encodeURIComponent(messageId)}/pin`,
		{ method: "PUT" },
	);
}

/**
 * Unpin. Idempotent against a message nobody has pinned, which is what makes the queued clear
 * safe to replay.
 */
export function unpinMessage(messageId: string): Promise<unknown> {
	return envelopeJson<unknown>(
		`/messages/${encodeURIComponent(messageId)}/pin`,
		{ method: "DELETE" },
	);
}

/**
 * Star. `204`, idempotent, and a `404` for a tombstone, a system row or a conversation this
 * user is not in — one indistinguishable answer, so nothing here can tell them apart.
 */
export async function starMessage(messageId: string): Promise<void> {
	await raw(`/messages/${encodeURIComponent(messageId)}/star`, {
		method: "PUT",
	});
}

/**
 * Unstar. `204` for a message that was never starred and for one that does not exist alike:
 * the caller asked for an end state and holds it afterwards, which is what makes the queued
 * clear safe to replay.
 */
export async function unstarMessage(messageId: string): Promise<void> {
	await raw(`/messages/${encodeURIComponent(messageId)}/star`, {
		method: "DELETE",
	});
}

/**
 * `GET /starred` — this user's own starred messages, newest first, paged.
 *
 * A read, so it is not queued and never was: the queue exists for what must survive an
 * interruption, and a list re-read on the next open has nothing to survive. Its body is
 * `/search`'s body verbatim by the server's own decision, so the `message` inside each entry is
 * byte-identical to a `/sync` batch row and this client applies its one message decoder to it
 * rather than a second one that could drift.
 */
export function starred(cursor?: string | null, signal?: AbortSignal) {
	const query = cursor ? `?cursor=${encodeURIComponent(cursor)}` : "";
	return json<StarredResponse>(`/starred${query}`, signal ? { signal } : {});
}

/**
 * `PUT /conversations/{id}/disappear` — set or clear the disappearing timer.
 *
 * `seconds` is sent as an explicit `null` to clear rather than omitted, because the server
 * validates it `present|nullable|integer`: a body that lost the key is a `422`, not a clear.
 * That is the same rule `/muted` and `/folder` apply, and it exists so a destructive operation
 * cannot be the failure mode of a dropped field.
 */
export async function setDisappearTimer(
	conversationId: string,
	seconds: number | null,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/disappear`, {
		method: "PUT",
		body: { seconds },
	});
}

/**
 * `PUT /conversations/{id}/draft` — the cross-device composer draft.
 *
 * `updated_at` is the client's stamp for the text being sent, and the server never substitutes
 * its own clock for it. That is the whole of the concurrency rule: the write lands only when
 * the stamp is newer than the one already stored, so a slow request cannot overwrite a newer
 * draft from the user's other device. Sending it means the caller must mint the stamp when it
 * saves the text locally, not when it gets round to pushing it.
 */
export async function setDraft(
	conversationId: string,
	draft: string | null,
	updatedAt: string,
): Promise<boolean> {
	const answer = await json<{ stored?: boolean } | undefined>(
		`/conversations/${encodeURIComponent(conversationId)}/draft`,
		{ method: "PUT", body: { draft, updated_at: updatedAt } },
	);
	return answer?.stored === true;
}

export async function advanceRead(
	conversationId: string,
	seq: number,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/read`, {
		method: "POST",
		body: envelope("read", { seq }, { cid: conversationId }),
	});
}

/**
 * `POST /conversations/{id}/unread` — `204`. Sets the reader's mark-as-unread flag and moves
 * no watermark, so there is no `seq` to send and no body is read; the server tells the
 * reader's other devices to pull their delta. A read clears it.
 *
 * Not fire-and-forget, unlike its two neighbours: it is a person's choice with a visible
 * answer (the dot), so `ui/chat/perChat.ts` calls it directly and reverts on a refusal.
 */
export async function markUnread(conversationId: string): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/unread`, {
		method: "POST",
	});
}

export async function advanceDelivered(
	conversationId: string,
	seq: number,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/delivered`, {
		method: "POST",
		body: envelope("delivered", { seq }, { cid: conversationId }),
	});
}

/**
 * Typing travels over REST, never as a socket publish: channels are per-user, so a client can
 * never publish into another user's channel.
 */
export async function typing(
	conversationId: string,
	on: boolean,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/typing`, {
		method: "POST",
		body: envelope("typing", { on }, { cid: conversationId }),
	});
}

/**
 * The whole-request deadline for an upload, and the only call on this client that has one.
 *
 * `fetch` imposes no deadline of its own, so this adds one where there was none rather than
 * raising an existing one — but the arithmetic that chose the number is the Kotlin's and is
 * unchanged: a 25 MB document on a 1 Mbps uplink is roughly 200 seconds, so any deadline in the
 * tens of seconds would time out, be classified transient, retry from zero and time out again,
 * forever, on the user's data.
 */
const UPLOAD_TIMEOUT_MS = 600_000;

/**
 * `POST /attachments` — the only request on this client that does not send JSON.
 *
 * `201` on a first upload and `200` on a replay of the same `upload_key`, byte-identical in
 * both cases: exactly the send path's contract, so "did this already happen" is one rule
 * everywhere.
 */
export function uploadAttachment(
	meta: AttachmentMeta,
	file: Blob,
	thumb?: Blob | null,
	signal?: AbortSignal,
): Promise<WireAttachment> {
	const form = new FormData();
	form.append("meta", JSON.stringify(meta));
	form.append("file", file, "file");
	if (thumb) form.append("thumb", thumb, "thumb");

	const deadline = AbortSignal.timeout(UPLOAD_TIMEOUT_MS);
	return json<UploadResponse>("/attachments", {
		method: "POST",
		body: form,
		signal: signal ? AbortSignal.any([signal, deadline]) : deadline,
	}).then((body) => body.attachment);
}

export const PAIRING_SECRET_HEADER = "X-Pairing-Secret";

/**
 * `POST /api/v1/link` — unauthenticated. Creates no device and issues no credential. The key
 * is `device_name`, matching the server's validator — it validates `device_name` as optional,
 * so a mis-keyed body would not fail, it would silently discard the proposed name and every
 * web session would pair as the server-side default. Caught by the cross-track contract diff,
 * pinned here.
 */
export function linkEstablish(name: string, signal?: AbortSignal) {
	return json<LinkEstablishResponse>("/link", {
		method: "POST",
		body: { device_name: name },
		anonymous: true,
		...(signal ? { signal } : {}),
	});
}

/** `GET /api/v1/link` — authorised by the secret, never by the code. */
export function linkCollect(secret: string, signal?: AbortSignal) {
	return json<LinkCollectResponse>("/link", {
		anonymous: true,
		headers: { [PAIRING_SECRET_HEADER]: secret },
		...(signal ? { signal } : {}),
	});
}

/*
 * The one deliberate widening of the outbox discipline: call signalling is a live negotiation
 * with a 45-second referee — store-and-forward through the outbox would queue a ring to be
 * answered after everyone hung up.
 */

export interface TurnCredentials {
	username: string;
	credential: string;
	ttl: number;
	uris: string[];
}

/** `POST /api/v1/calls/{id}/answer` — the web client's one lifecycle claim. */
export function answerCall(callId: number, sdp: string) {
	return json<{ call_id: number; state: string }>(`/calls/${callId}/answer`, {
		method: "POST",
		body: { sdp },
	});
}

export function declineCall(callId: number) {
	return json<{ call_id: number; state: string; reason: string }>(
		`/calls/${callId}/decline`,
		{ method: "POST", body: {} },
	);
}

export function endCall(callId: number, failed = false) {
	return json<{ call_id: number; state: string; reason: string }>(
		`/calls/${callId}/end`,
		{ method: "POST", body: failed ? { reason: "failed" } : {} },
	);
}

export function relayCallIce(callId: number, candidate: string) {
	return json<{ relayed: boolean }>(`/calls/${callId}/ice`, {
		method: "POST",
		body: { candidate },
	});
}

/**
 * `GET /api/v1/calls/turn-credentials` — 503 while coturn is undeployed; the caller treats
 * that as "host candidates only", which is the acceptance rig's reality.
 */
export function turnCredentials(signal?: AbortSignal) {
	return json<TurnCredentials>("/calls/turn-credentials", {
		...(signal ? { signal } : {}),
	});
}

/*
 * Call signalling is exempt because it is a live negotiation under a 45-second referee — a
 * queued ring is answered after everyone hung up. A SETTING is exempt because it is a request
 * with a visible answer: the toggle on screen claims the server's state, so one that queued
 * offline and applied an hour later would be a toggle that lied about its state for an hour.
 * `setDisappearTimer` already embodies the rule; this is the same rule applied to the account's
 * own settings rather than to a conversation's.
 */

/**
 * `GET /me/read-receipts`. Read when the Privacy page opens and never cached across sessions:
 * the phone may have changed it.
 */
export function readReceipts(signal?: AbortSignal) {
	return json<EnabledResponse>("/me/read-receipts", signal ? { signal } : {});
}

/**
 * `PUT /me/read-receipts` — answers the value it stored, so the caller can settle its
 * optimistic flip on the server's word rather than on its own guess.
 */
export function setReadReceipts(enabled: boolean) {
	return json<EnabledResponse>("/me/read-receipts", {
		method: "PUT",
		body: { enabled },
	});
}

/**
 * `POST /me/consent` — the background record behind the one-time policy-change notice. Named
 * for the version the notice was shown for, not the configured one: the two can differ by the
 * width of one deploy, and posting what was actually shown is what keeps `POST /me/consent`'s
 * own contract ("agreement recorded against older words is not agreement to newer ones")
 * intact.
 */
export function recordConsent(version: number) {
	return json<ConsentResponse>("/me/consent", {
		method: "POST",
		body: { version },
	});
}

/**
 * `GET /me/presence-visibility` — answers only its owner. There is no route on this API that
 * reports anybody else's, and that absence is a disclosure control rather than an omission: a
 * value stating that a user hides their presence is itself the disclosure the setting
 * prevents.
 */
export function presenceVisibility(signal?: AbortSignal) {
	return json<PresenceVisibilityResponse>(
		"/me/presence-visibility",
		signal ? { signal } : {},
	);
}

export function setPresenceVisibility(visibility: PresenceVisibility) {
	return json<PresenceVisibilityResponse>("/me/presence-visibility", {
		method: "PUT",
		body: { visibility },
	});
}

/**
 * `GET /me/pin` — `{enabled}`, and there is nothing else to ask for: the PIN itself is a hash
 * on the server and no route reads it back.
 */
export function pinArmed(signal?: AbortSignal) {
	return json<EnabledResponse>("/me/pin", signal ? { signal } : {});
}

/**
 * `PUT /me/pin` — arm or change, `204`.
 *
 * The six-digit rule is the SERVER's (`ManagePin::arm` refuses anything else with a `422`),
 * and the page's own check is a courtesy that stops a user submitting a request that cannot
 * succeed — not a second validator that could disagree with the one that decides.
 */
export async function setPin(pin: string): Promise<void> {
	await raw("/me/pin", { method: "PUT", body: { pin } });
}

/** `DELETE /me/pin` — disarm, `204`, idempotent. */
export async function clearPin(): Promise<void> {
	await raw("/me/pin", { method: "DELETE" });
}

/** `GET /blocks` — the list and the user records it names, in one response. */
export function blocks(signal?: AbortSignal) {
	return json<BlocksResponse>("/blocks", signal ? { signal } : {});
}

/** `DELETE /blocks/{userId}` — `204`, and idempotent against an id nobody has blocked. */
export async function unblock(userId: string): Promise<void> {
	await raw(`/blocks/${encodeURIComponent(userId)}`, { method: "DELETE" });
}

/**
 * `GET /devices` — non-revoked devices only, newest activity first, the calling device flagged
 * `current` by the server rather than matched by the client.
 */
export function devices(signal?: AbortSignal) {
	return json<DevicesResponse>("/devices", signal ? { signal } : {});
}

/**
 * `DELETE /devices/{id}` — `204`, idempotent, `404` for a device this user does not own.
 *
 * It is also this client's sign-out. Revoking the current device is permitted and kills the
 * token that made the request, so signing out is this call on our own device id and the
 * ordinary revocation handling does the rest — one path, rather than a second sign-out state to
 * keep consistent with the first.
 */
export async function revokeDevice(
	deviceId: string,
	signal?: AbortSignal,
): Promise<void> {
	await raw(`/devices/${encodeURIComponent(deviceId)}`, {
		method: "DELETE",
		...(signal ? { signal } : {}),
	});
}

/**
 * `DELETE /users/me` — account deletion, behind the same typed confirmation on both clients:
 * `confirm` is the caller's field value, trimmed, and the server does its own comparison — this
 * function neither strips a leading `@` nor lower-cases, because that is the server's rule to
 * enforce and this client's to obey.
 */
export async function deleteAccount(
	confirm: string,
	signal?: AbortSignal,
): Promise<void> {
	await raw("/users/me", {
		method: "DELETE",
		body: { confirm },
		...(signal ? { signal } : {}),
	});
}

/**
 * `PATCH /me/profile` — display name and about; the username is immutable and is not a field of
 * this request.
 *
 * Only the keys the user changed are sent, because the server applies exactly the keys it
 * receives (`array_key_exists`, never `isset`, so `about: null` is a CLEAR and an absent
 * `about` is "leave it alone"). Sending both every time would work, and would also bump
 * `users.updated_at` — pushing a user-row delta to every peer — for a field nobody touched.
 */
export function updateProfile(fields: {
	display_name?: string;
	about?: string | null;
}) {
	return json<UserResponse>("/me/profile", { method: "PATCH", body: fields });
}

/**
 * `POST /me/avatar` — multipart, one `file` part, answering the presented user row.
 *
 * {@link uploadAttachment}'s two multipart rules apply unchanged and for the same reasons: no
 * `Content-Type` of ours (see {@link raw} — `fetch` derives it with the boundary from the
 * `FormData`, and a hand-set one leaves PHP with neither `$_POST` nor `$_FILES`), and a fixed
 * placeholder part filename rather than the user's, because PHP needs a `filename=` present to
 * populate `$_FILES` at all while the server derives kind, media type and storage key from the
 * BYTES and reads the part's name nowhere.
 */
export function uploadAvatar(file: Blob) {
	const form = new FormData();
	form.append("file", file, "avatar");
	return json<UserResponse>("/me/avatar", { method: "POST", body: form });
}

/**
 * `DELETE /me/avatar` — back to the monogram, not to a stored default image. Answers the user
 * row like the upload does, so both settle the same way.
 */
export function clearAvatar() {
	return json<UserResponse>("/me/avatar", { method: "DELETE" });
}

/** `POST /problem-reports` — the Help page's report. `201` `{report_id}`. */
export function problemReport(report: {
	entries: ProblemReportEntry[];
	note?: string | null;
	app_version?: string;
	platform?: string;
	os_version?: string;
}) {
	return json<ProblemReportResponse>("/problem-reports", {
		method: "POST",
		body: report,
	});
}

/**
 * `PUT /conversations/{id}/pinned` — `{pinned}`, `204`. A per-user row on `participants`:
 * nobody else sees it, and it takes the desired state rather than a toggle so a replayed
 * request cannot invert what the first attempt already set.
 */
export async function setPinned(
	conversationId: string,
	pinned: boolean,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/pinned`, {
		method: "PUT",
		body: { pinned },
	});
}

/** `PUT /conversations/{id}/muted` — `{muted_until}`, `204`. */
export async function setMuted(
	conversationId: string,
	mutedUntil: string | null,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/muted`, {
		method: "PUT",
		body: { muted_until: mutedUntil },
	});
}

/**
 * `PUT /conversations/{id}/archived` — `{archived}`, `204`.
 *
 * A boolean, where `/muted` takes a timestamp, and the asymmetry is the server's: the archive
 * instant is server-stamped, so a client supplying one would be supplying a clock the server
 * cannot trust. A client that sent `archived_at` anyway would have it discarded — there is no
 * rule for it.
 */
export async function setArchived(
	conversationId: string,
	archived: boolean,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/archived`, {
		method: "PUT",
		body: { archived },
	});
}

/** `PUT /conversations/{id}/folder` — `{folder_id}`, `204`. */
export async function setFolder(
	conversationId: string,
	folderId: string | null,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/folder`, {
		method: "PUT",
		body: { folder_id: folderId === null ? null : Number(folderId) },
	});
}

/**
 * `PUT /conversations/{id}/title` — `204`. The gate is `requireEditInfo`: an admin, or any
 * member while `members_can_edit_info` is open.
 */
export async function setTitle(
	conversationId: string,
	title: string,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/title`, {
		method: "PUT",
		body: { title },
	});
}

/**
 * `PUT /conversations/{id}/avatar` — `{avatar_url}`, `204`. This client uses it only to CLEAR
 * (null); setting is the upload below, because a browser has a file rather than a URL somebody
 * else is hosting. `present|nullable`, so the key is always sent. The gate is {@link
 * setTitle}'s — edit-info, on both arms of the route.
 */
export async function setGroupAvatar(
	conversationId: string,
	avatarUrl: string | null,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/avatar`, {
		method: "PUT",
		body: { avatar_url: avatarUrl },
	});
}

/**
 * `POST /conversations/{id}/avatar` — multipart, one `file` part, `204`.
 *
 * {@link uploadAvatar}'s two multipart rules apply unchanged and for its reasons: no
 * `Content-Type` of ours (see {@link raw} — `fetch` derives it with the boundary from the
 * `FormData`), and a fixed placeholder part filename rather than the user's, because PHP needs
 * a `filename=` present to populate its file array at all while the server derives kind, media
 * type and storage key from the BYTES.
 */
export async function uploadGroupAvatar(
	conversationId: string,
	file: Blob,
): Promise<void> {
	const form = new FormData();
	form.append("file", file, "avatar");
	await raw(`/conversations/${encodeURIComponent(conversationId)}/avatar`, {
		method: "POST",
		body: form,
	});
}

/**
 * `PUT /conversations/{id}/description` — `204`. Empty and null both clear, and the permission
 * is the title's on the server (edit-info) — which makes this the one group control this
 * client offers a non-admin member, and only while `members_can_edit_info` is open.
 */
export async function setDescription(
	conversationId: string,
	description: string | null,
): Promise<void> {
	await raw(
		`/conversations/${encodeURIComponent(conversationId)}/description`,
		{
			method: "PUT",
			body: { description },
		},
	);
}

/**
 * `PUT /conversations/{id}/permissions` — `{setting, value}`, `204`.
 *
 * One setting per call, mirroring the server's own rule: a tap is one request, one system
 * message and one thing to undo, and there is no Apply button whose partial failure would
 * leave the pane disagreeing with the group. Admin-only whatever `members_can_edit_info` says
 * — members may not govern what members may do.
 */
export async function setPermission(
	conversationId: string,
	setting: "members_can_send" | "members_can_edit_info",
	value: boolean,
): Promise<void> {
	await raw(
		`/conversations/${encodeURIComponent(conversationId)}/permissions`,
		{
			method: "PUT",
			body: { setting, value },
		},
	);
}

/**
 * `POST /conversations/{id}/participants` — `{username}`, answering the conversation and the
 * new roster. Any current member may add; only removal and role changes are admin-only. The
 * handle is sent with a leading `@` stripped, because the field the server matches is the
 * username and the sigil is how a person writes one.
 */
export function addParticipant(conversationId: string, username: string) {
	return json<GroupWriteResponse>(
		`/conversations/${encodeURIComponent(conversationId)}/participants`,
		{ method: "POST", body: { username: username.replace(/^@/, "") } },
	);
}

/**
 * `PUT /conversations/{id}/participants/{userId}/role` — `{role}`, `204`. One route for
 * promote and demote, because demote is the same code path as promote and a pair of verbs
 * would be two ways to write one field.
 */
export async function setRole(
	conversationId: string,
	userId: string,
	role: "admin" | "member",
): Promise<void> {
	await raw(
		`/conversations/${encodeURIComponent(conversationId)}/participants/${encodeURIComponent(userId)}/role`,
		{ method: "PUT", body: { role } },
	);
}

/** `DELETE /conversations/{id}/participants/{userId}` — `204`, admin-only. */
export async function removeParticipant(
	conversationId: string,
	userId: string,
): Promise<void> {
	await raw(
		`/conversations/${encodeURIComponent(conversationId)}/participants/${encodeURIComponent(userId)}`,
		{ method: "DELETE" },
	);
}

/**
 * `DELETE /conversations/{id}/participants/me` — `204`.
 *
 * `me` rather than the caller's own id, and a separate route from removal because the two
 * carry different authorisation, different succession behaviour and different system messages.
 * Leaving deletes nothing locally: the conversation goes when the next delta names it in
 * `removed`, which is the one path that also reaches this user's other devices.
 */
export async function leaveGroup(conversationId: string): Promise<void> {
	await raw(
		`/conversations/${encodeURIComponent(conversationId)}/participants/me`,
		{ method: "DELETE" },
	);
}

/**
 * `GET /conversations/{id}/invite` — the code, or null. Admin-only.
 *
 * Fetched on demand and never with the roster, which is the Android section's decision and its
 * reason: the code admits anyone holding it, so a pane that loaded it on every open would put
 * a secret in front of every admin who came to do something else.
 */
export function invite(conversationId: string, signal?: AbortSignal) {
	return json<InviteCodeResponse>(
		`/conversations/${encodeURIComponent(conversationId)}/invite`,
		signal ? { signal } : {},
	);
}

/**
 * `PUT /conversations/{id}/invite` — mint, answering the new code. Create and reset are one
 * verb: minting always replaces, so a leaked link dies the moment an admin acts and no window
 * exists in which two codes are valid.
 */
export function resetInvite(conversationId: string) {
	return json<InviteCodeResponse>(
		`/conversations/${encodeURIComponent(conversationId)}/invite`,
		{ method: "PUT" },
	);
}

/** `DELETE /conversations/{id}/invite` — `204`, idempotent. */
export async function revokeInvite(conversationId: string): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/invite`, {
		method: "DELETE",
	});
}

/**
 * `GET /invites/{code}` — title, avatar and member count, and no conversation id.
 *
 * Preview precedes join on every client, and that ordering is what makes acting on a shared
 * link safe: the reader is told which group they are about to enter before anything is
 * written. The route carries its own throttle server-side, so a refusal here can be a `429`
 * and is terminal for this fetch like every other read on this client.
 */
export function previewInvite(code: string, signal?: AbortSignal) {
	return json<InvitePreviewResponse>(
		`/invites/${encodeURIComponent(code)}`,
		signal ? { signal } : {},
	);
}

/**
 * `POST /invites/{code}` — join, or a no-op for someone who is already a member; either way
 * the answer names the conversation, which is the only way a client learns the id a preview
 * deliberately withholds.
 */
export function joinInvite(code: string) {
	return json<GroupWriteResponse>(`/invites/${encodeURIComponent(code)}`, {
		method: "POST",
	});
}

export async function block(userId: string): Promise<void> {
	await raw(`/blocks/${encodeURIComponent(userId)}`, { method: "PUT" });
}

/**
 * `GET /stories` — the whole status model, in one response.
 *
 * `{mine, peers}`: my live stories with their view counts, then every visible poster with my
 * `viewed` flag on each of theirs, posters ordered by their newest. The audience is the
 * server's, evaluated at read time by one predicate shared by the snapshot, the bytes and the
 * view write — so a story missing from this answer is a story this reader may not see, and
 * there is nothing here for the client to filter or infer.
 */
export function stories(signal?: AbortSignal) {
	return json<StoriesResponse>("/stories", signal ? { signal } : {});
}

/**
 * `POST /stories {body, palette}` — a text story on a curated palette. `201 {story}`.
 *
 * The palette is an INDEX and never a colour: the server bounds it at 0-11 and stores the
 * integer, and `ui/status/palette.ts` owns what each index looks like on both clients. A client
 * that could name a hex could name one nobody else renders.
 */
export function postTextStory(body: string, palette: number) {
	return json<StoryResponse>("/stories", {
		method: "POST",
		body: { body, palette },
	}).then((response) => response.story);
}

/**
 * `POST /stories` multipart — a photo with an optional caption. `201 {story}`.
 *
 * {@link uploadAttachment}'s two multipart rules apply unchanged and for the same reasons: no
 * `Content-Type` of ours (see {@link raw} — `fetch` derives it with the boundary from the
 * `FormData`), and a fixed placeholder part filename rather than the user's, because PHP needs
 * a `filename=` present to populate `$_FILES` at all while `PostStory` sniffs the MIME from the
 * bytes and reads the part's name nowhere.
 */
export function postImageStory(file: Blob, caption?: string | null) {
	const form = new FormData();
	form.append("file", file, "story");
	if (caption) form.append("caption", caption);
	return json<StoryResponse>("/stories", { method: "POST", body: form }).then(
		(response) => response.story,
	);
}

/**
 * `GET /stories/{id}/file` — the picture, with the credential, through {@link bytes}.
 *
 * The route literal lives here and not at the call site, which is the difference from
 * `ui/Media.tsx`'s attachment reads: an attachment's bytes route is a pure read whose sibling
 * `POST /attachments` is the mutation, so the ban is on the collection literal alone.
 * `/stories` is banned whole — the post, the view and the delete all hang off it — so the story
 * bytes path is built in this module like every other story route.
 */
export function storyBytes(storyId: string, signal?: AbortSignal) {
	return bytes(`/stories/${encodeURIComponent(storyId)}/file`, signal);
}

/**
 * `POST /stories/{id}/view` — the viewer's own fact, sent when a peer's story fronts. `204`.
 *
 * Idempotent by the primary key server-side, and a no-op on the reader's own story, so the
 * client's once-per-session guard is about not spending requests rather than about
 * correctness. Nothing is read back: the ring dims from the next snapshot.
 */
export async function viewStory(storyId: string): Promise<void> {
	await json<void>(`/stories/${encodeURIComponent(storyId)}/view`, {
		method: "POST",
	});
}

/**
 * `GET /stories/{id}/viewers` — who has seen one of MY stories, in view order. Poster-only:
 * every other reader gets the same 404 a missing story gets, because a viewer list is a fact
 * about the poster's audience and belongs to the poster alone.
 */
export function storyViewers(storyId: string, signal?: AbortSignal) {
	return json<StoryViewersResponse>(
		`/stories/${encodeURIComponent(storyId)}/viewers`,
		signal ? { signal } : {},
	);
}

/**
 * `DELETE /stories/{id}` — the poster's early delete, which is an IMMEDIATE hard deletion of
 * the row, its view rows and its file. `204`, and there is nothing to reconcile afterwards
 * except the next snapshot.
 */
export async function deleteStory(storyId: string): Promise<void> {
	await json<void>(`/stories/${encodeURIComponent(storyId)}`, {
		method: "DELETE",
	});
}

/** `GET /users?username=` — the profile behind a handle, or `404`. */
export function lookupUser(username: string, signal?: AbortSignal) {
	return json<UserResponse>(
		`/users?username=${encodeURIComponent(username.replace(/^@/, ""))}`,
		signal ? { signal } : {},
	);
}

/**
 * `POST /conversations` — `{type: "dm", peer_user_id}`, the existing find-or-create.
 *
 * A request with a visible answer, and therefore NOT a queued mutation, on `joinInvite`'s rule
 * one door along: the answer IS the conversation the reader is about to be shown, so an open
 * that queued offline and applied an hour later would leave a Message button that had claimed
 * to work sitting in front of nothing. Its one caller is `src/ui/people/`, and it owes no
 * revert because it makes no local guess — the preview waits for the answer and writes the rows
 * the answer carries.
 */
export function openDm(peerUserId: string) {
	return json<GroupWriteResponse>("/conversations", {
		method: "POST",
		body: { type: "dm", peer_user_id: Number(peerUserId) },
	});
}

/** `POST /conversations/{id}/accept` — `204`, idempotent. */
export async function acceptConversation(
	conversationId: string,
): Promise<void> {
	await raw(`/conversations/${encodeURIComponent(conversationId)}/accept`, {
		method: "POST",
	});
}

/**
 * `POST /reports` — `201 {report_id}`.
 *
 * The payload is a reported user, an optional conversation, an optional message and a reason
 * from the closed set — there is no field for content, and the `reports` table has no column
 * that could hold one. An operator resolves the message through its id if they must, which is
 * also why deleting the message does not make it unreportable.
 */
export function report(fields: {
	reported_user_id: string;
	conversation_id?: string | null;
	message_id?: string | null;
	reason: ReportReason;
	note?: string | null;
}) {
	return json<ReportResponse>("/reports", {
		method: "POST",
		/*
		 * The ids go as NUMBERS, `setFolder`'s conversion and for its reason: the server
		 * validates `integer`, and this client models every id as a string. A string id would
		 * be a `422` on a route whose other refusals are all 404s — the one shape of failure
		 * this dialog could not explain.
		 *
		 * The two optional ids are OMITTED rather than sent null when absent, because
		 * `conversation_id` is `required_with:message_id` on the server and an explicit null
		 * beside a message id would be a validation failure the reader cannot act on.
		 */
		body: {
			reported_user_id: Number(fields.reported_user_id),
			...(fields.conversation_id
				? { conversation_id: Number(fields.conversation_id) }
				: {}),
			...(fields.message_id ? { message_id: Number(fields.message_id) } : {}),
			reason: fields.reason,
			...(fields.note ? { note: fields.note } : {}),
		},
	});
}
