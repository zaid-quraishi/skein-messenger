import type { WireContact } from "../protocol/wire";
import {
	db,
	enqueueCoalescing,
	type LocalConversation,
	type LocalMessage,
	type OutboxDraft,
	type OutboxInput,
	type OutboxRow,
} from "../store/db";
import { bump } from "../store/notify";
import * as session from "../store/session";
import { wake } from "./drain";
import type { SendOpPayload } from "./types";
import { OP } from "./types";

/**
 * Composing, replying, editing and deleting.
 *
 * Every function here commits in one transaction and calls {@link wake} after it. That order is
 * the durability contract: the commit is the point at which the message exists, and the flush
 * is an optimisation on top of a queue that would have drained anyway on the next trigger.
 */

/**
 * The queue's starting state for a new row, in one place so no call site can invent a
 * different one. The twin of `store/db.ts`'s private `draft`, which is what its own `enqueue`
 * uses; the two must agree, and they are three fields plus a clock reading.
 *
 * A row is due immediately: backoff is earned by a failed attempt and never charged up front.
 */
export function queuedDraft(input: OutboxInput): OutboxDraft {
	return {
		...input,
		state: "queued",
		attempts: 0,
		next_attempt_at: 0,
		last_error: null,
	};
}

/**
 * What a send carries INSTEAD of, or beside, a body — the four structured kinds this client
 * composes.
 *
 * One discriminated union rather than one nullable parameter per kind, because the kinds are
 * mutually exclusive by construction — a message is a poll or a sticker or a card, never two —
 * and a union is how that is said in a way the compiler holds. It also keeps the call sites
 * readable: `send(cid, "", null, { kind: "location", lat, lng })` names what is being sent,
 * where a positional form would be a row of `null`s counted by eye.
 */
export type Structured =
	| { kind: "poll"; options: string[]; multi: boolean }
	| { kind: "sticker"; id: string; width: number; height: number }
	| { kind: "contact"; contact: WireContact }
	| { kind: "location"; lat: number; lng: number; label?: string | null };

/**
 * The optimistic chat-list preview for a send.
 *
 * Text and a poll preview as their body (a poll's question IS its body). The three bodyless
 * kinds preview as the server's own marker — U+0001 followed by the type — which
 * `previewLabel` decodes to the reader's language, so the row this frame paints and the row
 * the delta heals it with read identically instead of flickering between a blank and a word.
 */
function previewBody(type: string, body: string): string {
	return type === "text" || type === "poll" ? body : `\u0001${type}`;
}

/**
 * Compose and durably queue one message, returning its compose-time identifier.
 *
 * Not at composer focus, not on a background task, not when the network is checked. Uniqueness
 * is global per sender and never scoped to a conversation, because the server deduplicates on
 * `(sender_id, client_id)` alone: a value reused across conversations would make the second
 * message vanish into the first's acknowledgement. A draft carries no pre-minted identifier, so
 * composing, sending, composing again and sending again produces two different values — which
 * is why a draft, if one is kept, must live beside the outbox and never in it.
 */
export async function send(
	conversationId: string,
	body: string,
	parent: string | null = null,
	/**
	 * What this send carries beside — or instead of — a body, or null for ordinary text.
	 *
	 * Threaded through the one compose transaction rather than given a `sendPoll`, a
	 * `sendContact` and a `sendLocation` of their own, because each of them is an ordinary
	 * message and every property this function documents — one commit, the pending row and the
	 * queue entry together, the clock rule, the `local_created_at` floor — is one they need
	 * identically. Three copies of that transaction would be three places for the next rule to
	 * be applied to two of them.
	 */
	extra: Structured | null = null,
): Promise<string> {
	const clientId = crypto.randomUUID();
	const senderId = session.peek()?.userId ?? null;
	const now = Date.now();
	const type = extra?.kind ?? "text";
	const payload: SendOpPayload = {
		type,
		/*
		 * Only text and a poll carry a body. A poll's question IS the ordinary message body on
		 * both sides; a sticker, a contact card and a location are the server's bodyless kinds
		 * and it refuses a body on any of them (`refuseVoiceBody`), so sending an empty string
		 * would be a `422` on a field that should not have been there.
		 */
		...(type === "text" || type === "poll" ? { body } : {}),
		...(parent ? { parent_message_id: parent } : {}),
		...(extra?.kind === "poll"
			? { poll: { options: extra.options, multi: extra.multi } }
			: {}),
		...(extra?.kind === "sticker" ? { sticker: { id: extra.id } } : {}),
		// The REFERENCE and nothing else: the server resolves the card from the id at read
		// time, so a name or an avatar sent alongside would be this client asserting a profile
		// the server owns — and one that may be a rename out of date by then.
		...(extra?.kind === "contact"
			? { contact: { user_id: extra.contact.user_id } }
			: {}),
		...(extra?.kind === "location"
			? {
					location: {
						lat: extra.lat,
						lng: extra.lng,
						...(extra.label ? { label: extra.label } : {}),
					},
				}
			: {}),
	};
	const serialised = JSON.stringify(payload);

	const database = await db();
	// ONE COMMIT. Nothing below may await anything that is not an IndexedDB request.
	const tx = database.transaction(
		["messages", "outbox", "conversations"],
		"readwrite",
	);
	const messages = tx.objectStore("messages");
	/*
	 * `local_created_at = max(now, highest in this conversation + 1)` — Android's
	 * `insertPending` verbatim, because a device clock can go backwards and a user who rolled
	 * theirs back mid-session must not be able to reorder their own unsent messages.
	 *
	 * The last entry in render order is the right answer and costs one cursor step rather than
	 * a scan: pending rows all share the `ord` sentinel, so the last of *them* is the newest
	 * compose time, and if there are none the last acked row's `local_created_at` is its
	 * server `created_at`, which ascends with `seq`.
	 */
	const newest = await messages
		.index("by_conversation_ord")
		.openCursor(conversationRange(conversationId), "prev");
	const localCreatedAt = Math.max(
		now,
		(newest?.value.local_created_at ?? 0) + 1,
	);
	await messages.put(
		pending(
			clientId,
			conversationId,
			senderId,
			parent,
			body,
			localCreatedAt,
			extra,
		),
	);
	await tx.objectStore("outbox").add(
		queuedDraft({
			op: OP.SEND,
			client_id: clientId,
			conversation_id: conversationId,
			payload: serialised,
			created_at: now,
		}) as OutboxRow,
	);
	const conversations = tx.objectStore("conversations");
	const conversation = await conversations.get(conversationId);
	if (conversation)
		await conversations.put(
			// A bodyless kind's preview is its MARKER, never the empty body: previewLabel
			// decodes it to the same word the server's own preview will carry, so the
			// optimistic row and the delta-healed row read identically. The three markers are
			// SendMessage's own, and this expression grows with that one.
			withPreview(
				conversation,
				previewBody(type, body),
				senderId,
				localCreatedAt,
			),
		);
	await tx.done;

	bump();
	wake();
	return clientId;
}

function pending(
	clientId: string,
	conversationId: string,
	senderId: string | null,
	parent: string | null,
	body: string,
	localCreatedAt: number,
	extra: Structured | null = null,
): LocalMessage {
	const type = extra?.kind ?? "text";
	return {
		// The LOCAL identity. It is the compose-time identifier now and stays it after the
		// acknowledgement, which is what makes the pending row and the acked row the same row.
		id: clientId,
		server_id: null,
		conversation_id: conversationId,
		sender_id: senderId,
		client_id: clientId,
		parent_message_id: parent,
		album_id: null,
		seq: null,
		ord: Number.MAX_SAFE_INTEGER,
		local_created_at: localCreatedAt,
		rev: 0,
		type,
		// The three bodyless kinds hold no body locally either, so the bubble renders the card
		// rather than an empty line above it — the shape the server's own row will have.
		body: type === "text" || type === "poll" ? body : null,
		created_at: null,
		edited_at: null,
		deleted_at: null,
		attachment: null,
		reactions: [],
		link_preview: null,
		// The optimistic options, no voters — what the server's own row replaces wholesale
		// when the acknowledgement's sync round-trip lands on this same record.
		poll:
			extra?.kind === "poll"
				? {
						options: extra.options.map((label) => ({ label, voters: [] })),
						multi: extra.multi,
						closed_at: null,
					}
				: null,
		// Empty until the server resolves at acknowledgement — the client never pre-decides
		// who a body mentions.
		mentions: [],
		// The optimistic reference: dimensions from the catalog the picker offered, so the
		// sender's own bubble is sized before the acknowledgement.
		sticker:
			extra?.kind === "sticker"
				? { id: extra.id, width: extra.width, height: extra.height }
				: null,
		/*
		 * A pin is somebody's later decision about a message that does not exist yet, and an
		 * expiry is stamped by `SendMessage` from the conversation's timer at the moment the
		 * send is allocated. Guessing either here would put a glyph on a bubble before the
		 * server had agreed to it.
		 */
		pinned: null,
		contact: extra?.kind === "contact" ? extra.contact : null,
		location:
			extra?.kind === "location"
				? { lat: extra.lat, lng: extra.lng, label: extra.label ?? null }
				: null,
		expires_at: null,
	};
}

/**
 * Edit, whichever side of the acknowledgement the message is on.
 *
 * Once a body has been accepted, never try to deliver an edit by resending the same
 * compose-time identifier — the server applies first-write-wins and would answer the original
 * acknowledgement with the stored body unchanged. A queued `msg.edit` against the assigned
 * message id is the only thing that works, and it is also when the edited marker becomes
 * correct.
 */
export async function edit(localId: string, body: string): Promise<void> {
	if (await editUnacknowledged(localId, body)) {
		bump();
		wake();
		return;
	}
	await queueOp(localId, OP.EDIT, JSON.stringify({ body }));
}

/**
 * Edit before the acknowledgement: rewrite the queued payload and the local body in place.
 *
 * The identifier, the compose time and the queue position are all left alone, and the edited
 * marker is deliberately not set: nothing was ever edited, because nothing was ever sent. Only
 * `payload` changes on the queue row — `state`, `attempts` and `next_attempt_at` are untouched,
 * matching `Outbox.sq`'s `updatePayload`, so a user rewriting a message against a dead network
 * cannot reset their own backoff.
 */
async function editUnacknowledged(
	localId: string,
	body: string,
): Promise<boolean> {
	const database = await db();
	const tx = database.transaction(
		["messages", "outbox", "conversations"],
		"readwrite",
	);
	const messages = tx.objectStore("messages");
	const row = await messages.get(localId);
	let handled = false;
	if (row && row.seq === null) {
		handled = true;
		const outbox = tx.objectStore("outbox");
		const queued = await outbox.index("by_client_op").get([localId, OP.SEND]);
		if (queued && queued.state !== "failed") {
			const payload = JSON.parse(queued.payload) as SendOpPayload;
			await outbox.put({
				...queued,
				payload: JSON.stringify({ ...payload, body }),
				// The server may already hold the old body: see `ack.ts`'s `unsentBody`.
				edited: true,
			});
		}
		await messages.put({ ...row, body });
		const conversations = tx.objectStore("conversations");
		const conversation = await conversations.get(row.conversation_id);
		if (conversation)
			await conversations.put(
				withPreview(conversation, body, row.sender_id, row.local_created_at),
			);
	}
	await tx.done;
	return handled;
}

/**
 * Delete, whichever side of the acknowledgement the message is on.
 *
 * After the acknowledgement it is a queued `msg.delete`, which is idempotent server-side: a
 * repeat returns the original tombstone, so a replayed delete needs no special case anywhere.
 * The local row is marked deleted in the same transaction as the queue row, so the bubble goes
 * at once rather than when the network permits.
 */
export async function deleteMessage(localId: string): Promise<void> {
	if (await deleteUnacknowledged(localId)) {
		bump();
		return;
	}
	const database = await db();
	const tx = database.transaction(["messages", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const row = await messages.get(localId);
	if (row) {
		await messages.put({ ...row, deleted_at: Date.now(), body: null });
		await tx.objectStore("outbox").add(
			queuedDraft({
				op: OP.DELETE,
				client_id: localId,
				conversation_id: row.conversation_id,
				payload: "{}",
				created_at: Date.now(),
			}) as OutboxRow,
		);
	}
	await tx.done;
	bump();
	wake();
}

/**
 * Deleting a never-acknowledged message: the queued operations and the local row go, with no
 * server call — there is no server-side identifier to name.
 *
 * The convergence note, which is the reason this is safe rather than merely convenient: if the
 * server had in fact stored it — the send landed and its response was lost — it reappears
 * through ordinary sync as an acknowledged message the user can then delete normally. That is
 * convergence rather than silent divergence, and it is why no attempt is made here to find out
 * which of the two happened.
 */
async function deleteUnacknowledged(localId: string): Promise<boolean> {
	const database = await db();
	const tx = database.transaction(["messages", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const row = await messages.get(localId);
	let handled = false;
	if (row && row.seq === null) {
		handled = true;
		const outbox = tx.objectStore("outbox");
		let cursor = await outbox
			.index("by_client_op")
			.openCursor(IDBKeyRange.bound([localId], [localId, []]));
		while (cursor) {
			await cursor.delete();
			cursor = await cursor.continue();
		}
		await messages.delete(localId);
	}
	await tx.done;
	return handled;
}

/**
 * Queue an operation that owns no message write of its own.
 *
 * `msg.edit` after the acknowledgement is the only caller: the local body was already
 * rewritten optimistically, so this is one row in one store and `store/db.ts`'s `enqueueCoalescing` is
 * exactly the right shape for it. Its `client_id` is the message's local id — see
 * `types.ts` on the coalescing key — which is what lets a send row and an edit row for one
 * message coexist under the unique `(client_id, op)` index.
 */
async function queueOp(
	localId: string,
	op: string,
	payload: string,
): Promise<void> {
	const row = await (await db()).get("messages", localId);
	if (!row) return;
	// Coalescing: a second edit before the first has drained replaces it. A plain `add` breaks
	// the unique index and the second edit is lost.
	await enqueueCoalescing({
		op,
		client_id: localId,
		conversation_id: row.conversation_id,
		payload,
		created_at: Date.now(),
	});
	bump();
	wake();
}

/**
 * Every row of one conversation over the render index, pending rows included — the same bound
 * `store/db.ts`'s reader uses, restated here because the store does not export it and a
 * second, subtly different range would be a real defect: the upper bound sits exactly on the
 * `ord` sentinel, which is what admits pending rows rather than truncating just before them.
 */
function conversationRange(conversationId: string): IDBKeyRange {
	return IDBKeyRange.bound(
		[conversationId, 0, 0],
		[conversationId, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER],
	);
}

/**
 * The conversation with its optimistic preview applied, so the chat list reorders the moment
 * the user presses send rather than when the server answers.
 *
 * A pure function rather than a store operation, so both callers keep their own `get`/`put`
 * inside their own transactions — `idb`'s per-transaction store type is not nameable outside
 * the expression that produced it, and a helper that took one would have to be typed `any`.
 */
function withPreview(
	conversation: LocalConversation,
	body: string,
	senderId: string | null,
	at: number,
): LocalConversation {
	return {
		...conversation,
		last_message_preview: body,
		last_message_sender_id: senderId,
		last_message_at: at,
	};
}
