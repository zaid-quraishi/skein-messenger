import { note } from "../diagnostics/ring";
import { endSession } from "../session/runtime";
import {
	allOutbox,
	db,
	expireOlderThan,
	type LocalMessage,
	type OutboxRow,
	requeue,
	reschedule,
} from "../store/db";
import { bump } from "../store/notify";
import * as session from "../store/session";
import { applyAck } from "./ack";
import { nextDueAt } from "./heads";
import type { OutboxEffect, StarOpPayload } from "./types";
import { OP } from "./types";

/**
 * The effect handlers. Everything here is IO, and every one of them is one store transaction.
 *
 * The reducer produced these; nothing here decides anything.
 */

export const EXPIRY_MS = 24 * 60 * 60 * 1000;

/**
 * Arm the schedule timer, replacing any timer already armed. Injected by the drainer so this
 * module holds no timer of its own and nothing here starts a second one.
 */
export interface Scheduler {
	ensure(): Promise<void>;
	cancel(): void;
}

export async function runEffects(
	effects: readonly OutboxEffect[],
	scheduler: Scheduler,
): Promise<void> {
	for (const effect of effects) {
		switch (effect.type) {
			case "ApplyAck":
				await applyAck(effect.row, effect.ack);
				bump();
				break;
			case "MarkFailed":
				await park(effect.id, effect.reason, effect.clientId, effect.op);
				bump();
				break;
			case "Reschedule":
				await reschedule(effect.id, effect.attempts, effect.at, effect.reason);
				break;
			case "ClearBackoff":
				await clearBackoff();
				break;
			case "EnsureScheduled":
				await scheduler.ensure();
				break;
			case "CancelScheduled":
				if (!(await hasQueued())) scheduler.cancel();
				break;
			case "Requeue":
				await requeue(effect.clientId, Date.now());
				bump();
				break;
			case "ClearSession":
				await endSession();
				break;
			// Driven by the drain loop, which reads `state.passAborted` and re-reads the head
			// set itself. Listed rather than defaulted so an effect added later cannot be
			// silently swallowed by a `default:` that meant these two.
			case "AbortPass":
			case "LoadDueRows":
			case "Attempt":
				break;
		}
	}
}

/**
 * Park a row — and, for an upload, its send in the same step.
 *
 * `'failed'` is the only terminal resting place, and a parked row is never silently discarded:
 * it stays readable, retryable by hand under its original identifier, and deletable locally
 * with no server call.
 */
async function park(
	id: number,
	reason: string,
	clientId: string,
	op: string,
): Promise<void> {
	const database = await db();
	const tx = database.transaction(["outbox", "messages", "stars"], "readwrite");
	const outbox = tx.objectStore("outbox");
	const row = await outbox.get(id);
	if (row) await outbox.put({ ...row, state: "failed", last_error: reason });
	note("error", `park:${op}:${reason}:${clientId}`);
	// The mark, withdrawn in the same commit as the row that failed to carry it. Inlined
	// rather than factored,: `idb`'s per-transaction store
	// type is not nameable outside the expression that produced it, so a helper taking one
	// would have to be typed `any`.
	if (op === OP.STAR && row && starWithdrawn(row.payload))
		await tx.objectStore("stars").delete(clientId);
	// Its send is parked with it. Left queued, the send would now be the oldest live row of the
	// conversation and go out naming an attachment that was never created.
	if (op === OP.UPLOAD) {
		const send = await outbox
			.index("by_client_op")
			.get([clientId, OP.SEND as string]);
		if (send)
			await outbox.put({ ...send, state: "failed", last_error: reason });
	}
	if (op === OP.REACT) {
		const me = session.peek()?.userId;
		const messages = tx.objectStore("messages");
		const message = await messages.get(clientId);
		if (message && me) await messages.put(withoutMine(message, me));
	}
	if (op === OP.PIN) {
		const me = session.peek()?.userId;
		const messages = tx.objectStore("messages");
		const message = await messages.get(clientId);
		if (message && me) await messages.put(withoutMyPin(message, me));
	}
	await tx.done;
}

/**
 * The 24-hour sweep and its one reconciliation, together.
 *
 * Run at the top of every drain, over rows that are still `queued` and whose compose time is
 * older than the cutoff — so a page that has been closed for a week neither resets nor extends
 * anybody's window.
 */
export async function expireStale(now = Date.now()): Promise<void> {
	const swept = await expireOlderThan(now - EXPIRY_MS);
	const optimistic = swept.filter(
		(row) => row.op === OP.REACT || row.op === OP.PIN || row.op === OP.STAR,
	);
	if (optimistic.length === 0) return;
	const database = await db();
	const tx = database.transaction(["messages", "stars"], "readwrite");
	const messages = tx.objectStore("messages");
	const me = session.peek()?.userId;
	for (const row of optimistic) {
		if (row.op === OP.STAR) {
			if (starWithdrawn(row.payload))
				await tx.objectStore("stars").delete(row.client_id);
			continue;
		}
		const message = await messages.get(row.client_id);
		if (!message || !me) continue;
		await messages.put(
			row.op === OP.REACT
				? withoutMine(message, me)
				: withoutMyPin(message, me),
		);
	}
	await tx.done;
	bump();
}

/**
 * The message without this device's user's reaction — the failure path, and the only thing a
 * terminal or expired `msg.react` leaves behind to clean up.
 *
 * A pure function rather than a store operation, so the two callers keep their own `get`/`put`
 * inside their own transactions: `idb`'s per-transaction store type is not nameable outside the
 * expression that produced it, and a helper that took one would have to be typed `any` — which
 * is a worse trade than two explicit lines at each site, in a module whose whole discipline is
 * that a transaction's contents are visible where it is opened.
 */
function withoutMine(message: LocalMessage, me: string): LocalMessage {
	return {
		...message,
		reactions: message.reactions.filter((r) => String(r.user_id) !== me),
	};
}

/**
 * The message without the pin this device optimistically claimed — {@link withoutMine} for
 * `msg.pin`, and the same shape for the same reason.
 *
 * `pin.ts` writes `{by: me, at: now}` on the gesture so the bar appears without waiting for a
 * round trip. When that operation dies terminally or is swept, the mark has to go, because
 * nothing else will remove it: the pin never reached the server, so the message allocated no
 * revision and appears in no later batch, and the bar would stand until the store was
 * discarded.
 */
function withoutMyPin(message: LocalMessage, me: string): LocalMessage {
	if (!message.pinned || String(message.pinned.by) !== me) return message;
	return { ...message, pinned: null };
}

function starWithdrawn(payload: string): boolean {
	return (JSON.parse(payload) as StarOpPayload).starred;
}

/**
 * `next_attempt_at = 0 WHERE state = 'queued'` — and nothing else.
 *
 * This is what an immediate-retry trigger clears. It deliberately does not touch `attempts`: a
 * network that reappears and immediately fails again must not restart at a 1 s ceiling, because
 * it probably is not really back. And it deliberately does not touch a `failed` row: un-parking
 * is the user's decision, not the network's.
 *
 * Not a store operation, because it is the queue's policy rather than the store's: the store is
 * the durable table, and "which rows a trigger frees" is a rule about the schedule.
 */
async function clearBackoff(): Promise<void> {
	const database = await db();
	const tx = database.transaction("outbox", "readwrite");
	let cursor = await tx.store.openCursor();
	while (cursor) {
		if (cursor.value.state === "queued" && cursor.value.next_attempt_at !== 0)
			await cursor.update({ ...cursor.value, next_attempt_at: 0 });
		cursor = await cursor.continue();
	}
	await tx.done;
}

async function hasQueued(): Promise<boolean> {
	return (await allOutbox()).some((row) => row.state === "queued");
}

/** When this queue next has something to do without a trigger, or null. */
export async function dueAt(now = Date.now()): Promise<number | null> {
	return nextDueAt(await allOutbox(), now);
}

export type { OutboxRow };
