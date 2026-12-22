import type { WireReaction } from "../protocol/wire";
import { db, type OutboxRow } from "../store/db";
import { bump } from "../store/notify";
import * as session from "../store/session";
import { queuedDraft } from "./compose";
import { wake } from "./drain";
import type { ReactOpPayload } from "./types";
import { OP } from "./types";

/**
 * Reactions.
 *
 * A reaction rides the one queue and gets no machinery of its own — no second store, no second
 * schedule, no second retry policy.
 */

/**
 * The server's bound, mirrored locally so a refusal is local rather than a 4xx against the
 * client-error budget. Bytes, not code points — an emoji is several bytes and the server
 * counts bytes.
 */
const EMOJI_MAX_BYTES = 64;

/**
 * Set or clear this user's reaction on one message — a desired end state, never a toggle.
 *
 * `emoji` is the emoji to hold, or `null` to hold none.
 *
 * @returns whether anything was queued. `false` is the local refusal below, not an error.
 */
export async function react(
	localId: string,
	emoji: string | null,
): Promise<boolean> {
	const me = session.peek()?.userId;
	if (!me) return false;
	const chosen = emoji === null ? null : normalise(emoji);
	if (emoji !== null && chosen === null) return false;
	const payload = JSON.stringify(
		(chosen === null ? {} : { emoji: chosen }) satisfies ReactOpPayload,
	);
	const now = Date.now();

	const database = await db();
	// ONE COMMIT — see `ack.ts`'s header.
	const tx = database.transaction(["messages", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const row = await messages.get(localId);
	let queued = false;
	/*
	 * Refused locally against a message that holds no server identifier: no local row, no
	 * queued operation, no network attempt, and the queue untouched. It has nothing to name —
	 * every reaction route is `/messages/{id}/reaction`, and the id is the server's.
	 */
	if (row?.server_id && !row.deleted_at) {
		queued = true;
		const mine: WireReaction[] = row.reactions.filter(
			(r) => String(r.user_id) !== me,
		);
		if (chosen !== null) mine.push({ user_id: me, emoji: chosen });
		await messages.put({ ...row, reactions: mine });
		/*
		 * The coalescing enqueue — a read-modify-write, never a bare `put`, and written here
		 * rather than called from `store/db.ts`'s `enqueueCoalescing` because it has to be
		 * inside the transaction that wrote the chip.
		 */
		const outbox = tx.objectStore("outbox");
		const input = {
			op: OP.REACT as string,
			client_id: localId,
			conversation_id: row.conversation_id,
			payload,
			created_at: now,
		};
		const existing = await outbox
			.index("by_client_op")
			.get([localId, OP.REACT]);
		if (existing)
			await outbox.put({ ...existing, payload, state: "queued" as const });
		else await outbox.add(queuedDraft(input) as OutboxRow);
	}
	await tx.done;

	if (queued) {
		bump();
		wake();
	}
	return queued;
}

/**
 * NFC and 64 bytes, matching the server's rule so a refusal is local.
 *
 * The server normalises to NFC and bounds the byte length; doing both here means a user who
 * pastes something absurd gets nothing rather than a 422 — and a 422 counts against the budget
 * whose exhaustion revokes the device. The local check is a courtesy and the server's is the
 * enforcement, exactly as the media caps are.
 *
 * @returns the normalised emoji, or `null` if it cannot be sent.
 */
function normalise(emoji: string): string | null {
	const value = emoji.normalize("NFC");
	if (value.length === 0) return null;
	return new TextEncoder().encode(value).length <= EMOJI_MAX_BYTES
		? value
		: null;
}
