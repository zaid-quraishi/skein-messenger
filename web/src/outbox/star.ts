import { db, type OutboxRow } from "../store/db";
import { bump } from "../store/notify";
import { queuedDraft } from "./compose";
import { wake } from "./drain";
import type { StarOpPayload } from "./types";
import { OP } from "./types";

/**
 * Stars — `pin.ts` with the mark moved off the message, and deliberately the same file shape
 * section for section, because every property that makes a pin safe to replay is one a star
 * needs for the same reason.
 *
 * A star rides the one queue and gets no machinery of its own. It qualifies for the reaction's
 * ordinary reason — the user has expressed an intent about a message that exists, and a dropped
 * connection must not silently discard it — and it is the one thing the settings tree writes
 * that is NOT a direct call: everything else there is a request with a visible answer, while
 * this is a private per-message desired end state.
 */

/**
 * Star or unstar one message — a desired end state, never a toggle.
 *
 * One transaction, exactly as a pin's bar and a reaction's chip do, and for their reason: a
 * star with no queued operation is a star that will never happen, and the reverse is a star
 * the user cannot see they made.
 *
 * @returns whether anything was queued. `false` is the local refusal, not an error.
 */
export async function star(
	localId: string,
	starred: boolean,
): Promise<boolean> {
	const payload = JSON.stringify({ starred } satisfies StarOpPayload);
	const now = Date.now();

	const database = await db();
	// ONE COMMIT — see `ack.ts`'s header.
	const tx = database.transaction(["messages", "stars", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const row = await messages.get(localId);
	let queued = false;
	/*
	 * Refused locally against a row with no server id, a tombstone and a system row — each for
	 * `pin.ts`'s reason, and each is a refusal the server also makes: `StarMessage`'s gate is
	 * the `participants` join inside its own statement, so a tombstone and a message this user
	 * cannot see are one indistinguishable `404`, and the route is `/messages/{id}/star`, so a
	 * row the server has not named has nothing to name it with.
	 */
	if (row?.server_id && !row.deleted_at && row.type !== "system") {
		queued = true;
		const stars = tx.objectStore("stars");
		if (starred)
			await stars.put({
				id: localId,
				cid: row.conversation_id,
				starred_at: now,
			});
		else await stars.delete(localId);
		/*
		 * The coalescing enqueue — `pin.ts`'s read-modify-write verbatim, inside the same
		 * transaction as the mark for the same atomicity, preserving `attempts`,
		 * `next_attempt_at` and `id` while resetting only `state`. See `react.ts` for why each
		 * of those survives.
		 */
		const outbox = tx.objectStore("outbox");
		const input = {
			op: OP.STAR as string,
			client_id: localId,
			conversation_id: row.conversation_id,
			payload,
			created_at: now,
		};
		const existing = await outbox.index("by_client_op").get([localId, OP.STAR]);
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
 * The local ids that still have a `msg.star` row behind them.
 *
 * `store/db.ts`'s `reconcileStars` prunes marks the server's page did not name, and a star made
 * a second ago is exactly the mark that page cannot know about. Rather than teach the store
 * what a `msg.star` row is — it never inspects `op`, by rule — the set is read here, where the
 * vocabulary lives, and handed over as data.
 *
 * Parked rows are included and that is deliberate, in both directions.
 */
export async function pendingStars(): Promise<Set<string>> {
	const rows = await (await db()).getAll("outbox");
	return new Set(
		rows.filter((row) => row.op === OP.STAR).map((row) => row.client_id),
	);
}
