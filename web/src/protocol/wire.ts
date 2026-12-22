/** The wire shapes this client READS. */

/**
 * An identifier as it arrives. The server emits some as JSON strings and some as bare JSON
 * numbers; see this module's header for why that is modelled rather than assumed away.
 */
export type WireId = string | number;

export type WireInstant = string;

/**
 * One user record. `about` is a field of it and not a record of its own: it rides every path
 * that already carries a user, so an about text needs no cursor, no endpoint and no frame.
 *
 * Every field but `id` is optional, and null is the ORDINARY state rather than a defect — every
 * surface that renders a user must render without one. `about` is bounded and made safe at the
 * server boundary, so nothing here re-validates it; it is rendered as text and never as markup,
 * which is a lint rule in this tree (biome.json) rather than a convention.
 */
export interface WireUser {
	id: WireId;
	username?: string | null;
	display_name?: string | null;
	avatar_url?: string | null;
	about?: string | null;
	/**
	 * The tombstone marker: present and `true` only for a deleted account, whose other
	 * identity fields are null. Absent on every live account, so a live payload stays byte for
	 * byte what it was — never read as `=== false`, only ever truthy-checked, which is what
	 * makes an older server's absent key decode as "live".
	 */
	deleted?: boolean;
}

/**
 * One embedded `participants[]` entry: identity, role and the watermarks — and NOTHING of the
 * requester's own settings.
 *
 * `pinned` and `muted_until` are NOT here.
 */
export interface WireParticipant {
	user_id: WireId;
	role?: string;
	joined_at?: WireInstant | null;
	last_read_seq?: number;
	last_read_at?: WireInstant | null;
	last_delivered_seq?: number;
	last_delivered_at?: WireInstant | null;
}

/**
 * One row of the conversation delta's always-present `folders` array — `{id, name, position}`
 * and nothing else. The array is COMPLETE on every page, which is what makes a whole-table
 * replace legal: there is no `removed_folders` key, and a folder deleted on another device
 * disappears because it is not in the next array.
 */
export interface WireFolder {
	id: WireId;
	name: string;
	position?: number;
}

export interface WireConversation {
	id: WireId;
	type?: string;
	title?: string | null;
	avatar_url?: string | null;
	last_seq?: number;
	last_rev?: number;
	last_message_at?: WireInstant | null;
	last_message_preview?: string | null;
	last_message_sender_id?: WireId | null;
	/**
	 * The server's own count, kept on the wire for clients in the field. This client does not
	 * read it: unread is worked out from the reader's own watermark each time it is drawn
	 * (`store/map.ts`'s `unreadOf`).
	 */
	unread_count?: number;
	/**
	 * The reader's mark-as-unread flag, always present on a current server's row. Absent from
	 * an older server, which reads as not marked.
	 */
	marked_unread?: boolean;

	/**
	 * The requester's OWN pin and mute, top-level — read from the same `JOIN participants …
	 * p.user_id = :me` row as `folder_id` and `archived_at`, and exactly as private. See
	 * {@link WireParticipant} for what modelling them in the wrong place cost.
	 */
	pinned?: boolean;
	muted_until?: WireInstant | null;

	/**
	 * For a DM, both participants. For a GROUP, the requester's own row and nothing else — the
	 * full roster comes from `GET …/participants`, because carrying it on every delta poll
	 * would be ~95 KB per group per poll at N=500 against ~330 B.
	 */
	participants?: WireParticipant[];

	/**
	 * The group aggregate, nullable on purpose rather than defaulted to 0.
	 *
	 * `0` is a legitimate value for both `min_*` — a member who has just joined sits at
	 * watermark 0 — so a non-null default cannot distinguish "the aggregate is zero" from
	 * "this payload predates the aggregate", and an older server would silently zero a correct
	 * local value. Null means the server did not say, and the upsert keeps whatever it already
	 * held.
	 */
	member_count?: number | null;
	min_read_seq?: number | null;
	min_delivered_seq?: number | null;

	/**
	 * Both are always present and null when unset, never omitted, and both are written to the
	 * local row VERBATIM rather than MAX-guarded: the delta is authoritative for a
	 * per-participant setting, and the server can legitimately report a LOWER `archived_at` (a
	 * clear, or an archive performed on a device whose clock it ignores).
	 */
	folder_id?: WireId | null;
	archived_at?: WireInstant | null;

	disappear_seconds?: number | null;

	members_can_send?: boolean;

	members_can_edit_info?: boolean;

	/**
	 * The two halves of the message-request state — two fields because one row means two
	 * different things to its two readers.
	 *
	 * `request` is "this came from somebody I have no tie to and I have not answered", served
	 * only to the RECIPIENT. `pending` is "the other side has not answered yet", served only to
	 * the REQUESTER. Both are derived from one column, `participants.accepted_at`, and
	 * `ConversationSerialiser` tests `request` first — so they are mutually exclusive by
	 * construction and no reader is ever told both.
	 */
	request?: boolean;
	pending?: boolean;

	/** The reader's own draft and the client stamp beside it. */
	draft?: string | null;
	draft_updated_at?: WireInstant | null;
}

export interface WireAttachment {
	id: WireId;
	kind: string;
	mime: string;
	size: number;
	width?: number | null;
	height?: number | null;
	duration_ms?: number | null;
	blurhash?: string | null;
	filename?: string | null;
	evicted?: boolean;
	animated?: boolean;
	/**
	 * The frameless hint: drawn with the sticker's own borderless layout, no BlurHash box, and
	 * no caption — the server refuses a body on one and refuses the hint itself outside `kind
	 * === "image"` and a stored longest edge over 1024 px. Absent means false, the same
	 * additive rule `animated` states.
	 */
	borderless?: boolean;
}

/**
 * One entry of a message row's `reactions` list — `{user_id, emoji}` and nothing else. No
 * `created_at`: the server orders the list by `(created_at, user_id)` so two serialisations of
 * the same state are byte-identical, and then does not transmit it.
 */
export interface WireReaction {
	user_id: WireId;
	emoji: string;
}

/**
 * The `link_preview` object on a message row. Absent entirely when the message holds none,
 * never `"link_preview": null` and never an empty object.
 *
 * Absence also means "not yet". A message whose unfurl job has not run, one whose fetch was
 * refused, one whose host was blocked and one whose page carried no metadata are the same state
 * on this wire — deliberately, because a client that could tell them apart would be an oracle
 * for "is there an HTTP service on 10.0.0.5". Nothing may invent a "pending" state from an
 * absence, and no skeleton or spinner is rendered for one: a spinner would promise something
 * that may never arrive.
 */
export interface WireLinkPreview {
	url: string;
	title?: string | null;
	description?: string | null;
	image?: string | null;
}

export interface WireMessage {
	id: WireId;

	/**
	 * Optional, because the server sends the conversation id once on the container and not on
	 * every message: a sync batch carries `cid` and a socket frame carries it in the envelope.
	 * Requiring it made every `/sync` response fail to deserialise on the Android client, and
	 * the failure was swallowed — message sync silently applied nothing, forever, with no
	 * cursor movement and no log line. Callers pass the container's id as the fallback.
	 */
	conversation_id?: WireId | null;

	/**
	 * Nullable, because a `system` message has NO sender; the server enforces it with a
	 * constraint and emits `"sender_id": null` on both `/sync` and `msg.new`.
	 */
	sender_id?: WireId | null;

	client_id?: string | null;
	parent_message_id?: WireId | null;
	/**
	 * The sender's batch id for one multi-photo send: a UUID string, or null. The server emits
	 * it on every message row, present and null when the row has none; optional here only so a
	 * row from an older server still parses. It never changes after insert. This client does
	 * not draw albums yet; it carries the value through so the two clients hold the same row.
	 */
	album_id?: string | null;
	seq?: number | null;
	rev?: number | null;
	type?: string;
	body?: string | null;
	created_at?: WireInstant | null;
	edited_at?: WireInstant | null;
	deleted_at?: WireInstant | null;

	attachment?: WireAttachment | null;

	/**
	 * The complete reaction list for this row, absent entirely when empty and on every
	 * tombstone. The list is authoritative and full, never a delta — whatever arrives replaces
	 * the local rows wholesale, which is what makes a tombstone clear reactions with no
	 * special case. `null` (absent) and `[]` are therefore THE SAME STATE and both mean
	 * "replace with nothing"; treating absence as "unknown, leave alone" would make a cleared
	 * reaction unclearable on the sync path.
	 */
	reactions?: WireReaction[] | null;

	/**
	 * `null` here is authoritative, exactly as an absent `reactions` is: it means "this
	 * message holds no preview", and the apply path turns it into a removal rather than into
	 * "leave whatever is there alone" — which is what makes a tombstone drop its card and a
	 * server-side removal converge, with no deletion tracking.
	 */
	link_preview?: WireLinkPreview | null;

	/** The poll on a `type: "poll"` message. */
	poll?: WirePoll | null;
	/**
	 * The sticker on a `type: "sticker"` message: a catalog REFERENCE the server resolves to
	 * id/pack/dimensions — never bytes, never a URL. Absent on every other type; absence is
	 * authoritative on a tombstone, the poll's own rule.
	 */
	sticker?: WireSticker | null;

	/**
	 * The RESOLVED mention list: user ids, absent when nobody is mentioned and on every
	 * tombstone. The server is the authority on resolution — no client re-parses a body to
	 * decide who was mentioned.
	 */
	mentions?: WireId[] | null;

	/**
	 * The pin: present while pinned, absent while not — and the absence is authoritative, which
	 * is the whole of "an unpin converges" on the sync path. Most rows are unpinned, which is
	 * why the server spends no bytes saying so on any of them.
	 *
	 * The `pin.update` frame carries the opposite convention, and it is the one asymmetry on
	 * this wire worth stating twice: the frame is a point-in-time answer about one message, so
	 * it always carries the key and sends `null` on an unpin — a frame that omitted it would be
	 * indistinguishable from a frame about something else. See `frames.ts`.
	 */
	pinned?: WirePin | null;

	/**
	 * The contact card on a `type: "contact"` row. Absent on every other type, and absent
	 * rather than null on a tombstone — the poll's authoritative-absence rule.
	 */
	contact?: WireContact | null;

	/** The coordinate on a `type: "location"` row. The poll's rules. */
	location?: WireLocation | null;

	/**
	 * When the disappearing timer will tombstone this row, or absent when it will not.
	 *
	 * IMMUTABLE once present, and nothing computes from it. A message keeps the timer it was
	 * born under, so this never changes; and the client runs NO expiry clock — the row goes
	 * when the server's tombstone arrives by `rev`, exactly as a manual deletion does. Its
	 * whole use is drawing a glyph that says "this one disappears".
	 */
	expires_at?: WireInstant | null;
}

/**
 * Who pinned a message and when.
 *
 * `by` is the reactions register — a STRING id rather than this file's {@link WireId}, and that
 * is the serialiser's own cast (`'by' => (string) $row->pinned_by`) rather than an assumption:
 * it is compared against a device's own identity and never used in arithmetic.
 */
export interface WirePin {
	by: string;
	at?: string | null;
}

/**
 * Who a contact card names — a REFERENCE the server resolves to the CURRENT profile at
 * serialisation, never a frozen copy. That is the feature rather than an implementation detail:
 * identity here is username-based, so a card in a three-month-old message renders the name its
 * subject answers to today.
 *
 * The carried values are therefore a FALLBACK for a user this device has never synced; a
 * renderer holding a local `users` row prefers it.
 */
export interface WireContact {
	user_id: string;
	username?: string | null;
	display_name?: string | null;
	avatar_url?: string | null;
	/** The tombstone marker, {@link WireUser.deleted}'s rule applied to the contact card. */
	deleted?: boolean;
}

/**
 * A static coordinate with an optional label. Both numbers are `float` by the serialiser's own
 * cast, because pgsql hands `numeric` back as a string and a client modelling a latitude as a
 * number would silently receive `"19.076000"`.
 */
export interface WireLocation {
	lat: number;
	lng: number;
	label?: string | null;
}

/**
 * A sticker message's reference: dimensions ride the wire so the bubble is sized before a byte
 * of the image arrives — the media renderer's own rule.
 */
export interface WireSticker {
	id: string;
	pack_id?: string | null;
	width: number;
	height: number;
	/**
	 * Whether this sticker plays: a catalog fact, identical for every reader, carried on the
	 * message row itself so a reader of a RETIRED sticker — which has no catalog entry to look
	 * it up in — still knows.
	 */
	animated?: boolean;
	/**
	 * The sticker's accessible label, and the catalog's own fact rather than anything this
	 * client infers.
	 */
	emoji?: string | null;
}

/** `GET /stickers` — the whole curated catalog, complete on every response. */
export interface WireStickerCatalog {
	packs: WireStickerPack[];
}

export interface WireStickerPack {
	id: number;
	key: string;
	title: string;
	stickers: {
		id: number;
		width: number;
		height: number;
		/** {@link WireSticker.animated}'s rule, per catalog entry. */
		animated?: boolean;
		/** {@link WireSticker.emoji}'s rule, per catalog entry. */
		emoji?: string | null;
	}[];
	/**
	 * The pack's own credit: the one sentence CC BY and MIT both require, a link to the
	 * licence, and — for a licence that needs the text itself to travel with the copies (MIT) —
	 * the full notice.
	 */
	attribution?: string | null;
	license_url?: string | null;
	license_text?: string | null;
}

export interface WirePollOption {
	label: string;
	voters: WireId[];
}

export interface WirePoll {
	options: WirePollOption[];
	multi: boolean;
	closed_at: string | null;
}

export interface WireDevice {
	id: WireId;
	name?: string | null;
	platform?: string;
	last_seen_at?: WireInstant | null;
	created_at?: WireInstant | null;
	current?: boolean;
}

// --- responses ---------------------------------------------------------------

export interface ConversationDeltaResponse {
	server_time?: WireInstant | null;
	next_since?: string | null;
	has_more?: boolean;
	conversations?: WireConversation[];
	users?: WireUser[];
	badge?: number;
	removed?: WireId[];
	/**
	 * The requester's complete folder set, on every page of every response including an empty
	 * one. It is not narrowed by `since` and does not paginate: the envelope's other keys
	 * describe CHANGE, this one describes STATE, so a client that received a page can resolve
	 * every `folder_id` on it without a second request.
	 */
	folders?: WireFolder[];
	/**
	 * The policy version an account owes, named on every page while it owes one and absent once
	 * agreement is recorded — so a page without it means nothing is owed (`sync/engine.ts`
	 * clears the notice on it).
	 */
	policy_version?: number;
}

/**
 * `since_rev` is exclusive: a cursor of R requests rows whose `rev` is strictly > R. An
 * inclusive/exclusive mistake here silently drops or duplicates exactly one message per sync,
 * which is why it is pinned in this comment on both clients.
 */
export interface SyncCursor {
	cid: string;
	since_rev: number;
}

export interface SyncRequestPayload {
	cursors: SyncCursor[];
	limit: number;
}

export interface SyncBatch {
	cid: WireId;
	messages?: WireMessage[];
	/**
	 * The revision the client is current up to after applying this batch: the highest `rev` in
	 * the batch when non-empty, and the conversation's current `last_rev` when empty.
	 */
	last_rev?: number;
	last_seq?: number;
	has_more?: boolean;
}

export interface SyncResponse {
	server_time?: WireInstant | null;
	batches?: SyncBatch[];
	/**
	 * Omitted for response-budget reasons; their cursors are left untouched so they are simply
	 * asked for again on the next pass.
	 */
	deferred?: WireId[];
	/**
	 * Conversations the user does not participate in — reconciled locally rather than retried
	 * in a loop.
	 */
	dropped?: WireId[];
}

/**
 * `GET /conversations/{id}/participants` — the group's roster, and the pane's source of truth
 * for the reader's own role.
 *
 * The `participants` rows here are the full membership, unlike the delta's, which carries the
 * requester's own row and nothing else for a group — see {@link WireConversation.participants}
 * for the byte budget that decided that. So this is the only response from which a member list
 * can be drawn, and the only one from which `participants[me].role` can be read: a role
 * inferred from the conversation row would be inferred from a row that names one participant.
 */
export interface RosterResponse {
	participants?: WireParticipant[];
	users?: WireUser[];
	description?: string | null;
}

/**
 * `GET`/`PUT /conversations/{id}/invite` — the code, or null when the group has none. Not the
 * link: the link is `{web_url}/app/join/{code}` and every client builds it from `/config`'s
 * `web_url`, so the server never states one origin for another.
 */
export interface InviteCodeResponse {
	code?: string | null;
}

/** `GET /invites/{code}` — what a previewer may see before joining. */
export interface InvitePreviewResponse {
	title?: string | null;
	avatar_url?: string | null;
	member_count?: number;
}

export interface GroupWriteResponse {
	conversation?: WireConversation | null;
	users?: WireUser[];
}

/**
 * `GET /users/{id}/presence` — three bodies and one status. The route always answers 200: for a
 * hidden target, a reciprocally blinded requester, a block in either direction, a stranger, and
 * a user id that names nobody. A 404 for an unknown user against a 200 for a known one would be
 * a user-enumeration oracle, and a 403 appearing the moment somebody blocked you would be a
 * block notification.
 *
 * `last_seen_at` is a key of one state and not a nullable field of all three: an `online`
 * answer carries no instant at all, because returning one beside it would restore the precision
 * the minute-flooring removes.
 */
export interface WirePresence {
	state: string;
	last_seen_at?: WireInstant | null;
}

export interface PresenceResponse {
	presence: WirePresence;
}

/**
 * `GET /api/v1/config` — public, and the reason nothing about the socket endpoint is compiled
 * into this client.
 */
export interface ConfigResponse {
	protocol_version?: number;
	ws?: {
		key?: string | null;
		host?: string | null;
		port?: number | null;
		scheme?: string | null;
	};
	limits?: Record<string, number | null>;
	/** The public origin serving this client, without a trailing slash. */
	web_url?: string | null;
}

export interface BroadcastAuthResponse {
	auth: string;
	channel_data?: string;
}

/**
 * The `d` of `POST /conversations/{cid}/messages`.
 *
 * `type` is `text` or `media`.
 */
export interface SendPayload {
	type: string;
	body?: string | null;
	attachment_id?: string | null;
	parent_message_id?: string | null;
	/**
	 * The poll a `type: "poll"` send carries. The QUESTION is not here — it is `body`, because
	 * a poll's question is the ordinary message body on both sides.
	 */
	poll?: { options: string[]; multi: boolean };
	/** The sticker a `type: "sticker"` send names: the reference, nothing else. */
	sticker?: { id: string };
	/**
	 * The person a `type: "contact"` send names — an id and nothing else, matching the server's
	 * `contact()` validator exactly.
	 *
	 * The card's name, handle and avatar are resolved by the server at read time, so a client
	 * that sent them alongside would be asserting a profile it does not own and would put a
	 * rename-stale name into a message that outlives it. The picker's own copy of the profile
	 * stays local, on the PENDING row, where it is a guess this device makes about its own
	 * bubble rather than a claim on the wire.
	 */
	contact?: { user_id: string };
	/**
	 * The coordinate a `type: "location"` send carries. The optional label goes through the
	 * server's caption rules; the two numbers are bounds-checked there against the column's
	 * own CHECKs, and this client sends what the browser gave it rather than rounding — a
	 * second opinion about precision is a second place to be wrong.
	 */
	location?: { lat: number; lng: number; label?: string };
}

/** The `msg.ack` `d`. */
export interface MsgAck {
	client_id: string;
	message_id: WireId;
	seq: number;
	rev: number;
	created_at?: WireInstant | null;
	/**
	 * The album id the send carried, echoed from the stored row: present and null when the
	 * send was not part of an album.
	 */
	album_id?: string | null;
	attachment?: WireAttachment;
}

/** The `msg.edit` `d`. `edited_at` is the server's stamp, not the client's. */
export interface MsgEditResult {
	message_id: WireId;
	seq: number;
	rev: number;
	edited_at?: WireInstant | null;
}

/**
 * The `msg.delete` `d`. Idempotent: a repeat returns the original `deleted_at` and `rev`,
 * which is why a replayed delete needs no special case anywhere.
 */
export interface MsgDeleteResult {
	message_id: WireId;
	seq: number;
	rev: number;
	deleted_at?: WireInstant | null;
}

/**
 * `PUT` and `DELETE /messages/{id}/reaction` answer the same three keys: the message's new
 * `rev` and its complete, authoritative reaction list — never a delta, exactly as {@link
 * WireMessage.reactions} is never a delta. An empty list is a state the caller must render.
 *
 * There is no `seq`, and the omission is load-bearing. A reaction allocates a revision on its
 * message and moves neither the conversation's sequence nor the message's position, so
 * shipping the message's existing `seq` would invite a client to route this acknowledgement
 * through the message-ack path — which advances the conversation's counters and the sender's
 * own read watermark. Omitting the field makes that misuse un-writable rather than merely
 * wrong.
 */
export interface MsgReactResult {
	message_id: WireId;
	rev: number;
	reactions?: WireReaction[];
}

/**
 * The `meta` part of `POST /attachments`, serialised to JSON as one multipart field.
 *
 * `upload_key` is a distinct UUID minted at compose time and is NOT the message's compose-time
 * identifier.
 */
export interface AttachmentMeta {
	upload_key: string;
	kind: string;
	width?: number | null;
	height?: number | null;
	duration_ms?: number | null;
	blurhash?: string | null;
	original?: boolean;
	filename?: string | null;
}

/**
 * `POST /attachments` answers `{"attachment": {…}}` on both `201` and `200` — a bare body
 * rather than an envelope, like every other non-`msg.*` route on this API.
 */
export interface UploadResponse {
	attachment: WireAttachment;
}

/** `POST /api/v1/link` — unauthenticated. Opens a pairing session. */
export interface LinkEstablishResponse {
	code: string;
	secret: string;
	expires_at: WireInstant;
}

/** `GET /api/v1/link` — authorised by the secret and never by the code. */
export interface LinkCollectResponse {
	status?: string;
	token?: string;
	device?: WireDevice;
	user?: WireUser;
}

/**
 * `GET`/`PUT /me/read-receipts` and `GET /me/pin` — one key, one boolean, three routes.
 *
 * They share a shape rather than each declaring their own because they answer the same
 * question about two different switches, and a second identical interface is a second thing to
 * keep identical. The PIN's answer is the one that matters: it is `{enabled}` and NEVER the
 * value — `PrivacyController` reads `pin_hash IS NOT NULL` and there is no route on this API
 * from which a PIN can be read back, so the page can show whether one is armed and cannot show
 * one.
 */
export interface EnabledResponse {
	enabled: boolean;
}

/**
 * `POST /me/consent`'s answer: the row's own two columns, after the write — or after a no-op,
 * when the posted version did not discharge the obligation. This client does not read either
 * field; it only needs the request to succeed.
 */
export interface ConsentResponse {
	consent_version: number | null;
	consented_at: string | null;
}

/**
 * The two values `SetPresenceVisibility::VALUES` permits, and the two Android offers. The
 * server validates against them AND a `users_presence_visibility_check` constraint stands
 * behind that, so a third value cannot reach this client from a conforming server.
 */
export type PresenceVisibility = "everyone" | "nobody";

export interface PresenceVisibilityResponse {
	visibility: PresenceVisibility;
}

/** One row of `GET /blocks`. */
export interface WireBlock {
	user_id: WireId;
	created_at?: WireInstant | null;
}

/**
 * `GET /blocks` — the list wrapped with the user records it names, which is the roster's own
 * `{rows, users}` shape: a Privacy screen renders names and avatars from one response instead
 * of issuing a request per entry.
 */
export interface BlocksResponse {
	blocks?: WireBlock[];
	users?: WireUser[];
}

/**
 * `GET /devices` — the account's non-revoked devices, current one flagged. No token and no
 * push-token value appears in it: the server's presenter is an allow-list.
 */
export interface DevicesResponse {
	devices?: WireDevice[];
}

/**
 * What `PATCH /me/profile`, `POST /me/avatar` and `DELETE /me/avatar` all answer: the caller's
 * own row, presented. The caller has just changed a field of its own profile and renders the
 * result, so a second request for it would race the change it just made.
 *
 * `GET /users?username=` answers the same shape from the same presenter, which is the point of
 * sharing it: a profile is parsed from one place whether it is the reader's own or a
 * stranger's, so the preview cannot come to expect a field the profile page does not.
 */
export interface UserResponse {
	user: WireUser;
}

/**
 * One entry of `GET /starred`.
 *
 * `message` is byte-identical to a `/sync` batch row, because `StarController` builds it with
 * `MessageSerialiser::rows()` untouched — the server's own recorded reason being that "a client
 * applies one decoder, and a field added to a message row appears here without a second
 * change". So this client decodes it with `toLocalMessage` and never with a second reader.
 */
export interface StarredEntry {
	cid: WireId;
	message: WireMessage;
}

/**
 * `GET /starred` — `/search`'s response shape verbatim, which is a copy on purpose.
 *
 * `next_cursor` is the id to send back and is never constructed by the client; `has_more` is
 * the server saying the page was full. There is no total, anywhere, deliberately: a count of
 * what somebody has starred is a fact about their reading that nothing needs.
 */
export interface StarredResponse {
	results?: StarredEntry[];
	next_cursor?: string | null;
	has_more?: boolean;
}

/**
 * One line of the log a problem report carries.
 *
 * Three keys, and the shape is the privacy rule rather than a convenience.
 * `ProblemReportController` refuses any entry carrying a `body`, `preview`, `text`, `message`
 * or `content` key with a `422`, and this interface is closed so a client cannot build one:
 * there is no index signature here, so a field added to an entry is a compile error at the one
 * place entries are made rather than a `422` discovered in production.
 */
export interface ProblemReportEntry {
	level: string;
	event: string;
	at: string;
}

/**
 * `POST /problem-reports` — `{report_id}`, `201`. The id is not secret and identifies nothing
 * about the content; it exists so a support conversation can quote it, which is why the page
 * shows it rather than a tick.
 */
export interface ProblemReportResponse {
	report_id: number;
}

/**
 * The closed set of report reasons, and it is closed on the server — `FileReport::REASONS` in
 * PHP, a `reports_reason_check` in Postgres, and a test there that fails if only one of the two
 * moves.
 *
 * A union type rather than a runtime array here, so the picker's own list (`ui/safety/`) is
 * checked against it at compile time and this module grows no fourth export for three words. A
 * reason outside the set is a `422`, so an unchecked string would be a control that can only
 * fail.
 */
export type ReportReason = "spam" | "harassment" | "other";

/**
 * `POST /reports` — `{report_id}`, `201`. `ProblemReportController`'s status and key, so the
 * two report gestures on this API answer in one shape and one parser reads both. The id is
 * what the client shows: it identifies the REPORT and nothing about what was reported.
 */
export interface ReportResponse {
	report_id: number;
}

/**
 * One story, the shape `PostStory::wire()` builds and the only one it builds — the post
 * response, the snapshot's `mine`, and the snapshot's peers all come out of that one static, so
 * this interface is the whole story vocabulary on this wire.
 */
export interface WireStory {
	id: WireId;
	kind: "text" | "image";
	created_at: WireInstant;
	expires_at: WireInstant;
	width?: number;
	height?: number;
	body?: string;
	palette?: number;
	/**
	 * Whether THIS reader has viewed it. Always `true` on the reader's own stories — the
	 * server sets it so rather than leaving a poster's own strip permanently unread.
	 */
	viewed: boolean;
	/** The reader's own stories only. */
	view_count?: number;
}

/**
 * One poster and their live stories, in post order. The `user` is the four-key shape
 * `StoryController::index` builds by hand rather than {@link WireUser} — it carries no
 * `about`, and its `id` is a string there.
 */
export interface WireStoryPeer {
	user: WireUser;
	stories: WireStory[];
}

/**
 * `GET /stories` — the whole visible world in one response, and the model this client holds:
 * the strip, the viewer and the viewers list all render from it, and nothing about a story is
 * written to IndexedDB.
 *
 * Peers arrive ordered by their newest story, and the order is the server'S — the audience is
 * evaluated at read time by one predicate, so a client that re-sorted or re-filtered would be a
 * second opinion about who may see what.
 */
export interface StoriesResponse {
	mine?: WireStory[];
	peers?: WireStoryPeer[];
}

/** `POST /stories` — `201 {story}`. The posted story, in the snapshot's own shape. */
export interface StoryResponse {
	story: WireStory;
}

/**
 * One row of `GET /stories/{id}/viewers`, which only the poster may read. `user_id` is a
 * string there and `viewed_at` is the instant the view row was written.
 */
export interface WireStoryViewer {
	user_id: WireId;
	username?: string | null;
	display_name?: string | null;
	avatar_url?: string | null;
	viewed_at?: WireInstant | null;
	/**
	 * The tombstone marker, {@link WireUser.deleted}'s rule applied to a viewer who has since
	 * deleted their account.
	 */
	deleted?: boolean;
}

/** `GET /stories/{id}/viewers` — the poster's own audience, in view order. */
export interface StoryViewersResponse {
	viewers?: WireStoryViewer[];
}
