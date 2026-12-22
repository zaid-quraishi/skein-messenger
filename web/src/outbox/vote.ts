import { db, type OutboxRow } from "../store/db";
import { bump } from "../store/notify";
import * as session from "../store/session";
import { queuedDraft } from "./compose";
import { wake } from "./drain";
import type { VoteOpPayload } from "./types";
import { OP } from "./types";

/**
 * Poll votes — `react.ts` with a set in place of an emoji, and deliberately the same file shape
 * section for section, because every property that makes a reaction safe to replay is one a
 * vote needs for the same reason.
 *
 * A vote rides the one queue and gets no machinery of its own. The payload is the voter's whole
 * desired option set — an empty list is a retraction, not a malformed request — so a replay
 * after a reload or a lost response leaves the server exactly where one application would have,
 * and vote-change-retract while offline collapses to the last intent under the `(client_id,
 * op)` unique index.
 */

/**
 * Cast, change or retract this user's vote on one poll — a desired end state, never a toggle.
 *
 * One transaction, exactly as a reaction's chip does and for its reason: a moved bar with no
 * queued operation is a vote that will never happen, and the reverse is a vote the user cannot
 * see they cast.
 *
 * @returns whether anything was queued. `false` is the local refusal, not an error.
 */
export async function vote(
	localId: string,
	options: number[],
): Promise<boolean> {
	const me = session.peek()?.userId;
	if (!me) return false;
	const wanted = [...new Set(options)].sort((a, b) => a - b);
	const payload = JSON.stringify({ options: wanted } satisfies VoteOpPayload);
	const now = Date.now();

	const database = await db();
	// ONE COMMIT — see `ack.ts`'s header.
	const tx = database.transaction(["messages", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const row = await messages.get(localId);
	let queued = false;
	/*
	 * Refused locally against a row with no server id, a tombstone, a non-poll, a closed poll,
	 * and an out-of-range index — each for `react.ts`'s reason: the route needs a server id,
	 * the server would answer 410/404/409/422, and a 4xx spends the client-error budget to
	 * learn something the local row already says.
	 */
	const poll = row?.poll;
	if (
		row?.server_id &&
		!row.deleted_at &&
		poll &&
		poll.closed_at === null &&
		wanted.every((index) => index >= 0 && index < poll.options.length) &&
		(poll.multi || wanted.length <= 1)
	) {
		queued = true;
		const optionsPatched = poll.options.map((option, index) => ({
			...option,
			voters: wanted.includes(index)
				? [...option.voters.filter((v) => String(v) !== me), me]
				: option.voters.filter((v) => String(v) !== me),
		}));
		await messages.put({
			...row,
			poll: { ...poll, options: optionsPatched },
		});
		/*
		 * The coalescing enqueue — `react.ts`'s read-modify-write verbatim, inside the same
		 * transaction as the bar for the same atomicity, preserving `attempts`,
		 * `next_attempt_at` and `id` while resetting only `state`. See that file for why each
		 * of those survives.
		 */
		const outbox = tx.objectStore("outbox");
		const input = {
			op: OP.VOTE as string,
			client_id: localId,
			conversation_id: row.conversation_id,
			payload,
			created_at: now,
		};
		const existing = await outbox.index("by_client_op").get([localId, OP.VOTE]);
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
