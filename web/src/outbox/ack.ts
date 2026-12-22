import { bindAttachment } from "../media/upload";
import {
	db,
	type LocalConversation,
	type LocalMessage,
	type OutboxRow,
} from "../store/db";
import { isRequest, withOwnMessage } from "../store/map";
import { bump } from "../store/notify";
import * as session from "../store/session";
// Closes no cycle: `sync/engine.ts` imports the protocol, the store and the receipts, and
// nothing under `outbox/`. See `applyMessageAck` for why an acknowledgement pulls a delta.
import { conversationDeltaOnce } from "../sync/engine";
import type { AckSummary, QueuedRow } from "./types";
import { OP } from "./types";

/**
 * Apply what the server answered, and consume the queued operation.
 *
 * Both happen in ONE transaction, so a tab cannot die between them and leave an acknowledged
 * message that is still queued. IndexedDB commits a transaction as soon as nothing is pending
 * in it, so between opening one and `tx.done` nothing here awaits anything but the store.
 * Splitting a transaction in two would raise no error; it would only stop being atomic.
 *
 * An operation whose route answers with no body falls through to {@link consume}: its local
 * write was made when it was queued.
 */
export async function applyAck(row: QueuedRow, ack: AckSummary): Promise<void> {
	if (row.op === OP.REACT) return applyReactAck(row, ack);
	if (row.op === OP.SEND || row.op === OP.EDIT || row.op === OP.DELETE)
		return applyMessageAck(row, ack);
	if (row.op === OP.UPLOAD)
		return ack.attachment
			? bindAttachment(row.client_id, row.id, ack.attachment)
			: consume(row);
	return consume(row);
}

/**
 * The message acknowledgement — one transaction: the promotion, the conversation bump, the
 * sender's own read watermark and the queue-row removal, committing together.
 *
 * The primary key does not change when a send is acknowledged, because it never was the
 * server's id: it is `client_id ?? server_id`, so the optimistic row and the acked row are the
 * same record.
 */
async function applyMessageAck(row: QueuedRow, ack: AckSummary): Promise<void> {
	const me = session.peek()?.userId ?? null;
	const now = Date.now();
	const database = await db();
	const tx = database.transaction(
		["messages", "conversations", "outbox"],
		"readwrite",
	);
	const messages = tx.objectStore("messages");
	const existing = await messages.get(row.client_id);
	/**
	 * Whether the send that just landed was a REPLY TO A REQUEST — read inside the
	 * transaction, acted on after it. See below.
	 */
	let answeredRequest = false;
	const outbox = tx.objectStore("outbox");
	const stored = await outbox.get(row.id);
	const unsent = unsentBody(stored, row, ack);
	if (existing && existing.rev <= (ack.rev ?? 0)) {
		const promoted = promote(existing, row.op, ack, now);
		if (unsent !== null) promoted.body = unsent;
		await messages.put(promoted);
		const conversations = tx.objectStore("conversations");
		const conversation = await conversations.get(promoted.conversation_id);
		if (conversation) {
			answeredRequest = row.op === OP.SEND && isRequest(conversation);
			await conversations.put(
				bumpConversation(conversation, promoted, row.op, me),
			);
		}
	}
	if (stored && unsent !== null) {
		// The send is settled and the user's newer words are not. The row becomes the edit that
		// carries them, in this same commit — unless a later edit is already queued behind it.
		const later = await outbox
			.index("by_client_op")
			.get([row.client_id, OP.EDIT]);
		if (later && later.id !== stored.id) await outbox.delete(row.id);
		else
			await outbox.put({
				...stored,
				op: OP.EDIT,
				payload: JSON.stringify({ body: unsent }),
				state: "queued",
				attempts: 0,
				next_attempt_at: 0,
				last_error: null,
				edited: false,
			});
	} else await outbox.delete(row.id);
	await tx.done;

	// Replying to a message request accepts it, inside the server's send transaction, and no
	// frame says so. Without this pull the conversation would stay under Requests here.
	if (answeredRequest) void conversationDeltaOnce().then(bump, () => undefined);
}

/**
 * The body the user wants and the server does not have, or null when it has it.
 *
 * The server keeps the first body it accepts for an identifier. So an edit is still unsent when
 * it was made while this very attempt was in the air, and when the server answered from an
 * earlier attempt (`deduped`) and the message was edited since it was composed. The second can
 * be wrong in the harmless direction: the earlier attempt may already have carried the edit,
 * and then the same words are sent once more.
 */
function unsentBody(
	stored: OutboxRow | undefined,
	row: QueuedRow,
	ack: AckSummary,
): string | null {
	if (!stored || (row.op !== OP.SEND && row.op !== OP.EDIT)) return null;
	const wanted = (JSON.parse(stored.payload) as { body?: string | null }).body;
	const sent = (JSON.parse(row.payload) as { body?: string | null }).body;
	const behind =
		wanted !== sent || (ack.deduped === true && stored.edited === true);
	return behind ? (wanted ?? "") : null;
}

/** The promoted row: the server's identifiers over the local row's content. Pure, so the
 *  transaction above stays a sequence of store operations and nothing else. */
function promote(
	existing: LocalMessage,
	op: string,
	ack: AckSummary,
	now: number,
): LocalMessage {
	const deleted = op === OP.DELETE;
	const seq = ack.seq ?? existing.seq;
	return {
		...existing,
		server_id: ack.message_id ?? existing.server_id,
		seq,
		// `ord` is the sort key and `seq` is the sequence; they are written together and mean
		// different things. A promoted row leaves the pending window here, which is the whole
		// of "acknowledged by `seq`, pending after the highest known `seq`".
		ord: seq ?? Number.MAX_SAFE_INTEGER,
		rev: Math.max(existing.rev, ack.rev ?? 0),
		body: deleted ? null : existing.body,
		created_at:
			op === OP.SEND
				? (ack.created_at ?? existing.created_at)
				: existing.created_at,
		edited_at:
			op === OP.EDIT
				? (ack.created_at ?? existing.edited_at)
				: existing.edited_at,
		deleted_at: deleted ? (ack.created_at ?? now) : existing.deleted_at,
	};
}

/**
 * The conversation bump, and the sender's own read watermark.
 *
 * Advancing my own watermark on my own send is the local half of what the server already does
 * atomically inside the send transaction: a message I wrote must never contribute to my own
 * unread count. Without it, a user who sent the last message in a conversation would see their
 * own words counted as unread on the chat list until a sync corrected it.
 *
 * MAX-guarded throughout, because a socket frame for the same message may already have bumped
 * these — and a watermark that moved backwards would un-read a message.
 */
function bumpConversation(
	conversation: LocalConversation,
	message: LocalMessage,
	op: string,
	me: string | null,
): LocalConversation {
	const seq = message.seq ?? 0;
	const next: LocalConversation = { ...conversation };
	if (op === OP.SEND && seq > next.last_seq) {
		next.last_seq = seq;
		next.last_message_at = message.created_at ?? next.last_message_at;
		next.last_message_preview = message.body ?? next.last_message_preview;
		next.last_message_sender_id = message.sender_id;
	}
	next.last_rev = Math.max(next.last_rev, message.rev);
	if (me && seq > 0)
		return withOwnMessage(next, me, seq, message.created_at ?? Date.now());
	return next;
}

/**
 * The reaction acknowledgement. The list it carries is complete and replaces the local one, but
 * only if it is still the newest: a `reaction.update` frame may have overtaken it, and then the
 * frame's list stays.
 */
async function applyReactAck(row: QueuedRow, ack: AckSummary): Promise<void> {
	const database = await db();
	const tx = database.transaction(["messages", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const existing = await messages.get(row.client_id);
	if (existing) {
		const rev = ack.rev ?? 0;
		const settled = Math.max(existing.rev, rev);
		await messages.put({
			...existing,
			rev: settled,
			reactions: settled === rev ? (ack.reactions ?? []) : existing.reactions,
		});
	}
	const outbox = tx.objectStore("outbox");
	if (unchanged(await outbox.get(row.id), row)) await outbox.delete(row.id);
	await tx.done;
}

/**
 * The `204`-with-no-body family: consuming the queue row IS the whole acknowledgement. The
 * optimistic local write already happened at compose time in the same transaction as the queue
 * row, and the route answered nothing to apply.
 */
async function consume(row: QueuedRow): Promise<void> {
	const database = await db();
	const tx = database.transaction("outbox", "readwrite");
	if (unchanged(await tx.store.get(row.id), row)) await tx.store.delete(row.id);
	await tx.done;
}

/**
 * Whether the row still says what the attempt sent. A newer tap can rewrite a row while its
 * request is in the air; deleting it by id alone would lose that tap.
 */
function unchanged(stored: OutboxRow | undefined, row: QueuedRow): boolean {
	return stored?.payload === row.payload;
}
