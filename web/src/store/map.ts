import { t } from "../i18n";
import type {
	WireAttachment,
	WireContact,
	WireConversation,
	WireFolder,
	WireId,
	WireLinkPreview,
	WireLocation,
	WireMessage,
	WireParticipant,
	WirePin,
	WirePoll,
	WireReaction,
	WireSticker,
	WireUser,
} from "../protocol/wire";

export function id(value: WireId | null | undefined): string | null {
	if (value === null || value === undefined) return null;
	return String(value);
}

/**
 * Epoch millis, or null. Nothing downstream ever sees a formatted date or an ISO string —
 * sorting and the typing expiry both compare numbers.
 */
export function millis(value: string | null | undefined): number | null {
	if (!value) return null;
	const parsed = Date.parse(value);
	return Number.isNaN(parsed) ? null : parsed;
}

export interface LocalUser {
	id: string;
	username: string | null;
	display_name: string | null;
	avatar_url: string | null;
	about: string | null;
	/** The tombstone marker: `true` once this device has synced a deleted account's row. */
	deleted: boolean;
}

/**
 * One of the reader's folders.
 *
 * The delta carries the complete set on every page of every response, which is what makes a
 * whole-table replace legal: there is no `removed_folders` key, and a folder deleted on the
 * phone disappears because the next array does not name it.
 */
export interface LocalFolder {
	id: string;
	name: string;
	position: number;
}

export function toLocalFolder(wire: WireFolder): LocalFolder {
	return {
		id: id(wire.id) ?? "",
		name: wire.name,
		// Absent means "the server did not order these", and 0 puts such a folder first in a
		// stable sort rather than dropping it out of the strip.
		position: wire.position ?? 0,
	};
}

/**
 * The mute sentinel: 2100-01-01, and it is Android's `FAR_FUTURE` to the millisecond.
 *
 * "Always" is this instant. The server's column is an instant, not a boolean, so a mute that
 * never ends has to be expressed as a time far enough away that it never arrives — and the two
 * clients must choose the same one, or a chat muted on the phone and read here would report a
 * different end date on each.
 */
export const FAR_FUTURE = 4_102_444_800_000;

/**
 * Whether a conversation is muted now. The comparison is against the clock rather than against
 * null, because the field is an instant: a mute the phone set with a real duration expires by
 * arithmetic here, with nothing to clear it.
 */
export function isMuted(
	row: { muted_until: number | null },
	now: number = Date.now(),
): boolean {
	return row.muted_until !== null && row.muted_until > now;
}

/** Archived means `archived_at` is set, and nothing else. */
export function isArchived(row: { archived_at: number | null }): boolean {
	return row.archived_at !== null;
}

/** Whether the reader marked this conversation as unread. */
export function isMarkedUnread(row: { marked_unread?: boolean }): boolean {
	return row.marked_unread === true;
}

export function myReadSeq(
	row: {
		participants: readonly LocalParticipant[];
		pending_read_seq?: number | null;
	},
	me: string,
): number {
	const held =
		row.participants.find((p) => p.user_id === me)?.last_read_seq ?? 0;
	return Math.max(held, row.pending_read_seq ?? 0);
}

/**
 * Unread, worked out when it is drawn: `max(0, last_seq − myRead)`.
 *
 * Never stored.
 */
export function unreadOf(
	row: {
		last_seq: number;
		participants: readonly LocalParticipant[];
		pending_read_seq?: number | null;
	},
	me: string,
): number {
	return Math.max(0, row.last_seq - myReadSeq(row, me));
}

/**
 * Move the reader's own watermark forward to `seq`, and never back.
 *
 * Returns the same array when nothing moved, so a caller can tell a real advance from a repeat
 * with `!==` and write or redraw only on the first.
 */
export function raiseMyRead(
	participants: LocalParticipant[],
	me: string,
	seq: number,
	at: number | null,
): LocalParticipant[] {
	const held = participants.find((p) => p.user_id === me);
	if (held === undefined) {
		return [
			...participants,
			{
				user_id: me,
				role: "member",
				joined_at: null,
				last_read_seq: seq,
				last_read_at: at,
				last_delivered_seq: 0,
				last_delivered_at: null,
			},
		];
	}
	if (seq <= held.last_read_seq) return participants;
	return participants.map((p) =>
		p === held
			? { ...p, last_read_seq: seq, last_read_at: at ?? p.last_read_at }
			: p,
	);
}

/**
 * The reader's own message at `seq` has reached this row — from this tab's send
 * acknowledgement, a `msg.new`, or a sync batch.
 *
 * The server moved the sender's watermark to the message inside the send and cleared their mark
 * there too, so both happen here. The mark is cleared only when the message moved the
 * watermark. An older message of mine that comes back in a batch — an edit raises its `rev` and
 * so re-serves it — is not a new send, and must not clear a mark the reader set after writing
 * it.
 */
export function withOwnMessage(
	row: LocalConversation,
	me: string,
	seq: number,
	at: number | null,
): LocalConversation {
	const participants = raiseMyRead(row.participants, me, seq, at);
	return participants === row.participants
		? row
		: { ...row, participants, marked_unread: false };
}

/**
 * Whether this conversation is a REQUEST for the reader: somebody they have no tie to opened
 * it, and they have not answered.
 */
export function isRequest(row: { request: boolean }): boolean {
	return row.request === true;
}

/**
 * The same column read by the other party: the person the reader wrote to has not answered yet.
 * {@link isRequest}'s rule for its reason, and the two are mutually exclusive by construction —
 * the server tests `request` first and serves one field or neither.
 */
export function isPending(row: { pending: boolean }): boolean {
	return row.pending === true;
}

/** The server's preview marker (`Preview::MARKER`): U+0001 and a kind, never user text. */
export const PREVIEW_MARKER = "\u0001";

/** The system kinds the server writes a bare marker for (`Preview::systemMarker`). */
export const SYSTEM_KINDS: ReadonlySet<string> = new Set([
	"group_created",
	"member_added",
	"member_removed",
	"member_left",
	"member_promoted",
	"member_demoted",
	"title_changed",
	"avatar_changed",
	"timer_changed",
	"member_joined",
	"description_changed",
	"permissions_changed",
]);

/**
 * The list preview a live system message leaves: the server's own marker for its kind, then a
 * space and the JSON body.
 *
 * The body is what lets the list word the line with names at render time, as the transcript
 * does (`ui/systemLine.tsx`); `ui/preview.ts` decodes it. The server never writes anything
 * after a system marker, and no user text can start with U+0001, so the shape cannot be
 * mistaken for anything else. A body that does not parse leaves the generic marker, never raw
 * JSON.
 */
export function systemPreview(body: string | null | undefined): string {
	let kind: unknown = null;
	try {
		kind = (JSON.parse(body ?? "") as { k?: unknown }).k;
	} catch {
		// Not a body this client can word; the generic line below is the honest fallback.
	}
	return typeof kind === "string" && SYSTEM_KINDS.has(kind)
		? `${PREVIEW_MARKER}${kind} ${body}`
		: `${PREVIEW_MARKER}event`;
}

/**
 * The preview a delta row leaves, keeping a named system preview this client already holds.
 *
 * The server's preview for a system row is its bare marker, with no body to name anyone from,
 * and a `conv.changed` after a rename re-serves the row within a second. So while the server
 * still describes the same last message — the same `last_seq` — and its preview is exactly the
 * bare marker of the kind held, the held preview (marker, space, body) stays. Anything else is
 * the server's to say, verbatim-or-kept exactly as before.
 */
function previewAfterDelta(
	wire: WireConversation,
	existing: LocalConversation | undefined,
): string | null {
	const served = wire.last_message_preview;
	const held = existing?.last_message_preview;
	if (
		served &&
		held &&
		existing &&
		(wire.last_seq ?? existing.last_seq) === existing.last_seq &&
		served.startsWith(PREVIEW_MARKER) &&
		SYSTEM_KINDS.has(served.slice(PREVIEW_MARKER.length)) &&
		held.startsWith(`${served} `)
	)
		return held;
	return served ?? held ?? null;
}

export interface LocalParticipant {
	user_id: string;
	role: string;
	joined_at: number | null;
	last_read_seq: number;
	last_read_at: number | null;
	last_delivered_seq: number;
	last_delivered_at: number | null;
}

export interface LocalConversation {
	id: string;
	type: string;
	title: string | null;
	avatar_url: string | null;
	last_seq: number;
	last_rev: number;
	last_message_at: number | null;
	last_message_preview: string | null;
	last_message_sender_id: string | null;
	/**
	 * The reader's own mark-as-unread flag: a dot on the row and a place under Unread, and no
	 * watermark moved. Written VERBATIM from the delta, which is authoritative for the reader's
	 * own record — `folder_id`'s rule. This device writes it optimistically for its own mark
	 * and its own "Mark as read", and clears it on its own read and on the reader's own
	 * message.
	 */
	marked_unread: boolean;
	/**
	 * This device's own Mark as read, while the server has not yet confirmed it: the `seq` it
	 * read to, or null. {@link myReadSeq} reads it as part of myRead, so the count clears the
	 * moment the reader chooses; it is kept APART from the reader's participant record so that
	 * a refusal can take it back by clearing it, without ever lowering the real watermark —
	 * which may have been raised, meanwhile, by a read on the phone. A confirmation folds it
	 * into that record and clears it. Local only, never from the wire; absent on a record
	 * written before it existed, which reads as none.
	 */
	pending_read_seq?: number | null;
	pinned: boolean;
	muted_until: number | null;
	participants: LocalParticipant[];
	member_count: number | null;
	min_read_seq: number | null;
	min_delivered_seq: number | null;
	folder_id: string | null;
	archived_at: number | null;
	/** The disappearing timer in seconds, `null` off. */
	disappear_seconds: number | null;
	/**
	 * Whether ordinary members may send here. Never null and open by default, so the
	 * composer's gate is one boolean test and an older payload gates nothing — see {@link
	 * mergeConversation}. Read by `ui/Conversation.tsx`'s `canSend`, which mirrors the
	 * predicate the server's own allocating statement carries.
	 */
	members_can_send: boolean;
	/**
	 * Whether ordinary members may rename the group or change its photo. Never null and closed
	 * by default, which is the server's own column default rather than a mirror of its
	 * neighbour.
	 */
	members_can_edit_info: boolean;
	/**
	 * The message-request state, split in two because one server column means two different
	 * things to its two readers.
	 *
	 * `request`: somebody with no tie to the reader opened this DM and the reader has not
	 * answered. `pending`: the reader opened it and the other side has not answered. Both are
	 * absent from the wire when false, both are stored as a real boolean here, and every read
	 * goes through {@link isRequest} / {@link isPending} so the `=== true` is written once.
	 */
	request: boolean;
	pending: boolean;

	/**
	 * The sync cursor, kept on the conversation row rather than in a table of its own — there
	 * is already exactly one row per conversation, and absence of a row simply means
	 * `since_rev: 0`. Local only: it is never read from a delta and never written by one.
	 */
	last_synced_rev: number;

	partially_synced: boolean;
}

export interface LocalMessage {
	/**
	 * The local identity: `client_id ?? server_id`, which is Android's rule verbatim.
	 *
	 * The consequence is that reconciliation costs nothing and needs no dedupe pass. A message
	 * composed here exists before the server has named it; the acknowledgement, the `msg.new`
	 * frame and the sync batch that later carry it all land on the row that is already here,
	 * because the server echoes `client_id` on every one of them. A key that changed at
	 * acknowledgement would instead be a delete-and-reinsert — a new key, a new virtualiser
	 * item, a lost scroll position, and for one instant two bubbles.
	 */
	id: string;
	/**
	 * The server's identity, or null while the message is still only this device's.
	 *
	 * A separate unique index rather than the primary key. Null is the ordinary state for an
	 * unacknowledged row, and it is safe under a unique index because IndexedDB adds no index
	 * entry for a record whose index key path yields a value that is not a valid key — and
	 * neither `null` nor `undefined` is a valid key. Pending rows are therefore simply absent
	 * from the index and cannot collide with one another, which is exactly what SQLite spells
	 * `WHERE server_id IS NOT NULL` on `message_server_id`.
	 */
	server_id: string | null;
	conversation_id: string;
	sender_id: string | null;
	client_id: string | null;
	parent_message_id: string | null;
	/**
	 * The sender's batch id for one multi-photo send, or null. Carried through from every
	 * server row and never read yet: the web does not draw albums.
	 */
	album_id: string | null;
	/**
	 * The server's sequence authority, and the only field anything reads as a sequence.
	 *
	 * Null until the server assigns one.
	 */
	seq: number | null;
	/**
	 * The sort key, and nothing reads it as a sequence — see {@link LocalMessage.seq}.
	 *
	 * `seq ?? Number.MAX_SAFE_INTEGER`, which is Android's `COALESCE(seq,
	 * 9223372036854775807)` (`Message.sq`'s `message_render` index and `messagePage`'s `ORDER
	 * BY`). SQLite can put that expression *in* an index; IndexedDB cannot index an expression
	 * at all, so the coalesced value has to be a stored field.
	 */
	ord: number;
	/**
	 * This device's compose/receipt clock, and the tie-break beneath {@link LocalMessage.ord}
	 * — so pending rows sort among themselves by compose time.
	 *
	 * For a pending row the store writes `max(now, highest in this conversation + 1)`
	 * (Android's `insertPending`), so a user rolling their clock backwards mid-session cannot
	 * reorder their own unsent messages. For a server-sourced row it is `created_at ?? now`,
	 * and it is written only on insert — see `putMessage`.
	 */
	local_created_at: number;
	rev: number;
	type: string;
	body: string | null;
	created_at: number | null;
	edited_at: number | null;
	deleted_at: number | null;
	attachment: WireAttachment | null;
	/**
	 * Authoritative and full, never a delta: absent and `[]` are the same state, and both mean
	 * "replace with nothing".
	 */
	reactions: WireReaction[];
	link_preview: WireLinkPreview | null;
	/** The poll on a `type: "poll"` row. */
	poll: WirePoll | null;
	/** The sticker reference on a `type: "sticker"` row. The poll's rules. */
	sticker: WireSticker | null;
	/**
	 * The resolved mention ids. Stored for the renderer and for parity with the phone's
	 * mirror; the browser posts no notifications, so no gate reads it here.
	 */
	mentions: WireId[];
	/**
	 * The pin, or null while the message is not pinned.
	 *
	 * Held as the wire object rather than flattened to a boolean, because both of its fields
	 * are read: `at` is what orders the pin bar when a conversation holds several, and `by` is
	 * who to name. Absence is authoritative on every arrival path — a batch row, a `msg.new`,
	 * and the `pin.update` frame — which is the whole of "an unpin converges" with no deletion
	 * tracking anywhere.
	 */
	pinned: WirePin | null;
	/**
	 * The contact card on a `type: "contact"` row. Held as the wire object, like `attachment`
	 * and `sticker`, because it is a reference the renderer resolves against the `users` store
	 * rather than a record with local rules of its own.
	 */
	contact: WireContact | null;
	/** The coordinate on a `type: "location"` row. The contact's rule. */
	location: WireLocation | null;
	/**
	 * When the timer will tombstone this row, epoch millis, or null. Read by one thing — the
	 * bubble's glyph — and by no clock: see {@link WireMessage.expires_at}.
	 */
	expires_at: number | null;
}

export function toLocalUser(wire: WireUser): LocalUser {
	return {
		id: id(wire.id) ?? "",
		username: wire.username ?? null,
		display_name: wire.display_name ?? null,
		avatar_url: wire.avatar_url ?? null,
		about: wire.about ?? null,
		deleted: wire.deleted === true,
	};
}

export function userName(
	user:
		| {
				display_name?: string | null;
				username?: string | null;
				deleted?: boolean;
		  }
		| null
		| undefined,
	fallback: string,
): string {
	if (user?.deleted) return t("deleted_account");
	return user?.display_name ?? user?.username ?? fallback;
}

/**
 * The greater of what the wire says and what is held; absent on the wire keeps the held.
 */
function maxHeld(
	incoming: number | null | undefined,
	held: number | null | undefined,
): number | null {
	if (incoming === null || incoming === undefined) return held ?? null;
	if (held === null || held === undefined) return incoming;
	return Math.max(incoming, held);
}

/** One participant row, MONOTONIC in both watermarks against whatever is held. */
function toLocalParticipant(
	wire: WireParticipant,
	held?: LocalParticipant,
): LocalParticipant {
	const read = wire.last_read_seq ?? 0;
	const keptRead = held !== undefined && held.last_read_seq > read;
	const delivered = wire.last_delivered_seq ?? 0;
	const keptDelivered =
		held !== undefined && held.last_delivered_seq > delivered;

	return {
		user_id: id(wire.user_id) ?? "",
		role: wire.role ?? "member",
		joined_at: millis(wire.joined_at),
		last_read_seq: keptRead ? held.last_read_seq : read,
		last_read_at: keptRead ? held.last_read_at : millis(wire.last_read_at),
		last_delivered_seq: keptDelivered ? held.last_delivered_seq : delivered,
		last_delivered_at: keptDelivered
			? held.last_delivered_at
			: millis(wire.last_delivered_at),
	};
}

/**
 * Merge a delta row over whatever is already held.
 *
 * Three different merge rules live here, and each is a decision rather than an oversight:
 *
 * - The three group aggregates keep the local value when the server says null, because `0` is a
 *   legitimate aggregate (a member who has just joined sits at watermark 0), so a defaulted 0
 *   could not tell "the aggregate is zero" apart from "this payload predates the aggregate" —
 *   and an older server would silently zero a correct local value.
 */
export function mergeConversation(
	wire: WireConversation,
	existing: LocalConversation | undefined,
): LocalConversation {
	const key = id(wire.id) ?? "";
	return {
		id: key,
		type: wire.type ?? existing?.type ?? "dm",
		title: wire.title ?? null,
		avatar_url: wire.avatar_url ?? null,
		last_seq: wire.last_seq ?? existing?.last_seq ?? 0,
		last_rev: wire.last_rev ?? existing?.last_rev ?? 0,
		last_message_at:
			millis(wire.last_message_at) ?? existing?.last_message_at ?? null,
		last_message_preview: previewAfterDelta(wire, existing),
		last_message_sender_id:
			id(wire.last_message_sender_id) ??
			existing?.last_message_sender_id ??
			null,
		// Verbatim, `folder_id`'s rule: the delta is authoritative for the reader's own
		// record, and a `??` chain would keep a mark the phone had already cleared. `=== true`
		// so an older server, which never sends the key, reads as "not marked" rather than as
		// unknown.
		marked_unread: wire.marked_unread === true,
		pinned: wire.pinned ?? existing?.pinned ?? false,
		muted_until: millis(wire.muted_until),
		participants: wire.participants
			? wire.participants.map((p) =>
					toLocalParticipant(
						p,
						existing?.participants?.find(
							(held) => held.user_id === id(p.user_id),
						),
					),
				)
			: (existing?.participants ?? []),
		member_count: wire.member_count ?? existing?.member_count ?? null,
		// Monotonic for `toLocalParticipant`'s reason and by the same rule: a masked 0 is not
		// nullish, so `??` alone would let a withheld aggregate erase a held one.
		min_read_seq: maxHeld(wire.min_read_seq, existing?.min_read_seq),
		min_delivered_seq: maxHeld(
			wire.min_delivered_seq,
			existing?.min_delivered_seq,
		),
		folder_id: id(wire.folder_id),
		archived_at: millis(wire.archived_at),
		// Verbatim, `folder_id`'s rule: the serialiser emits this column on every row and null
		// when unset, so the delta is authoritative and a guard would make "turn the timer off
		// on another device" an instruction this client could never apply.
		disappear_seconds: wire.disappear_seconds ?? null,
		// NOT verbatim, and the asymmetry with the line above is the point: `false` is the
		// closed state, so a `??` chain is exactly right — the server's boolean when it sent
		// one, otherwise what is held, otherwise OPEN. Defaulting a missing flag to `false`
		// would silence the composer of every conversation on a payload that simply predates
		// the flag, which is the one failure mode a permission gate must not have.
		members_can_send:
			wire.members_can_send ?? existing?.members_can_send ?? true,
		// The same `??` chain, ending in the OTHER default — `false`, because that is the
		// server's own column default and not because it is the safe-looking answer. The two
		// flags disagree about what absence means precisely because they gate opposite risks:
		// silencing a member is the failure to avoid above, and handing every member the
		// group's name and photo is the failure to avoid here.
		members_can_edit_info:
			wire.members_can_edit_info ?? existing?.members_can_edit_info ?? false,
		/*
		 * VERBATIM, and this is the third merge rule rather than a fourth copy of the second:
		 * `folder_id` and `archived_at` are written verbatim because the delta is authoritative
		 * for a per-participant fact, and `accepted_at` is exactly that. It is also the one
		 * place where a `??` chain would be actively harmful — the server DROPS `request` the
		 * moment the conversation is accepted, so `wire.request ?? existing?.request` would
		 * keep a banner and a Requests row on screen for ever, on both devices, with nothing
		 * able to clear them. Absence is the answer "no", not the answer "unchanged".
		 */
		request: wire.request === true,
		pending: wire.pending === true,
		last_synced_rev: existing?.last_synced_rev ?? 0,
		partially_synced: existing?.partially_synced ?? false,
		// Local, `last_synced_rev`'s rule: a Mark as read the server has not answered yet is
		// this device's to settle, and a delta landing in between must not drop it.
		pending_read_seq: existing?.pending_read_seq ?? null,
	};
}

/**
 * A batch or `msg.new` row as it is stored.
 *
 * `fallbackCid` is the container's conversation id: the server sends it once — on the sync
 * batch, or in the socket envelope — and never on every message row. See
 * `WireMessage.conversation_id` for what requiring it per row cost the Android client.
 */
export function toLocalMessage(
	wire: WireMessage,
	fallbackCid: string,
): LocalMessage {
	const serverId = id(wire.id);
	const clientId = wire.client_id ?? null;
	const seq = wire.seq ?? null;
	const createdAt = millis(wire.created_at);
	return {
		id: clientId ?? serverId ?? "",
		server_id: serverId,
		conversation_id: id(wire.conversation_id) ?? fallbackCid,
		sender_id: id(wire.sender_id),
		client_id: clientId,
		parent_message_id: id(wire.parent_message_id),
		album_id: wire.album_id ?? null,
		seq,
		ord: seq ?? Number.MAX_SAFE_INTEGER,
		// Android's `localCreatedAt = m.createdAt ?: clock.nowMillis()`. The fallback is
		// unreachable for a real server row — every message the server emits carries
		// `created_at` — and exists so the field is never absent, because an undefined
		// component silently drops the record out of the compound render index.
		local_created_at: createdAt ?? Date.now(),
		rev: wire.rev ?? 0,
		type: wire.type ?? "text",
		body: wire.body ?? null,
		created_at: createdAt,
		edited_at: millis(wire.edited_at),
		deleted_at: millis(wire.deleted_at),
		attachment: wire.attachment ?? null,
		// `reactions.orEmpty()` is not a defensive null check: absence and `[]` are the same
		// state, so there is nothing to distinguish. Reading absence as "unknown, leave alone"
		// would make a cleared reaction unclearable on the sync path.
		reactions: wire.reactions ?? [],
		link_preview: wire.link_preview ?? null,
		poll: wire.poll ?? null,
		sticker: wire.sticker ?? null,
		mentions: wire.mentions ?? [],
		// Absence is a REMOVAL here, exactly as it is for the reactions above: a row that
		// carries no pin object is a row that is not pinned, so an unpin performed on another
		// device converges through the ordinary sync path with nothing tracking the deletion.
		pinned: wire.pinned ?? null,
		contact: wire.contact ?? null,
		location: wire.location ?? null,
		expires_at: millis(wire.expires_at),
	};
}
