import { db, type OutboxRow } from "../store/db";
import { bump } from "../store/notify";
import * as session from "../store/session";
import { queuedDraft } from "./compose";
import { wake } from "./drain";
import type { PinOpPayload } from "./types";
import { OP } from "./types";

/**
 * Pins — `vote.ts` with a boolean in place of an option set, and deliberately the same file
 * shape section for section, because every property that makes a vote safe to replay is one a
 * pin needs for the same reason.
 */

/**
 * Pin or unpin one message — a desired end state, never a toggle.
 *
 * One transaction, exactly as a reaction's chip and a vote's bar do, and for their reason: a
 * pin bar with no queued operation is a pin that will never happen, and the reverse is a pin
 * the user cannot see they made.
 *
 * @returns whether anything was queued. `false` is the local refusal, not an error.
 */
export async function pin(localId: string, pinned: boolean): Promise<boolean> {
	const me = session.peek()?.userId;
	if (!me) return false;
	const payload = JSON.stringify({ pinned } satisfies PinOpPayload);
	const now = Date.now();

	const database = await db();
	// ONE COMMIT — see `ack.ts`'s header.
	const tx = database.transaction(["messages", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const row = await messages.get(localId);
	let queued = false;
	/*
	 * Refused locally against a row with no server id, a tombstone and a system row — each for
	 * `react.ts`'s reason, and each is a refusal the server also makes: `PinMessage` answers
	 * `404` for a system row and for a tombstone, and the pin routes are `/messages/{id}/pin`,
	 * so a row the server has not named has nothing to name it with. A 4xx here would spend the
	 * client-error budget that revokes the device to learn something the local row already
	 * says.
	 */
	if (row?.server_id && !row.deleted_at && row.type !== "system") {
		queued = true;
		await messages.put({
			...row,
			pinned: pinned ? { by: me, at: new Date(now).toISOString() } : null,
		});
		/*
		 * The coalescing enqueue — `react.ts`'s read-modify-write verbatim, inside the same
		 * transaction as the mark for the same atomicity, preserving `attempts`,
		 * `next_attempt_at` and `id` while resetting only `state`. See that file for why each
		 * of those survives.
		 */
		const outbox = tx.objectStore("outbox");
		const input = {
			op: OP.PIN as string,
			client_id: localId,
			conversation_id: row.conversation_id,
			payload,
			created_at: now,
		};
		const existing = await outbox.index("by_client_op").get([localId, OP.PIN]);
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
