import type { QueuedRow } from "./types";

/** The two pure list rules the queue needs. */

/**
 * A row as the store holds it: {@link QueuedRow} plus the two columns the selection reads and
 * the reducer does not. Declared structurally rather than imported from `store/db`, so this
 * file stays in the pure half.
 */
export interface SelectableRow extends QueuedRow {
	state: "queued" | "failed";
	next_attempt_at: number;
}

/**
 * One row per conversation: its oldest row that is not parked, if that row is due now.
 *
 * The oldest is chosen before the due times are looked at. While it waits out a backoff its
 * conversation sends nothing, because a later message must not overtake it. Parked rows are
 * skipped, or one refused message would block its conversation for ever.
 *
 * The whole queue is read and grouped in memory: it is one person's unsent work, tens of rows.
 */
export function dueHeads(
	rows: readonly SelectableRow[],
	now: number,
): SelectableRow[] {
	const lowest = new Map<string, SelectableRow>();
	for (const row of rows) {
		if (row.state === "failed") continue;
		const held = lowest.get(row.conversation_id);
		if (!held || row.id < held.id) lowest.set(row.conversation_id, row);
	}
	return [...lowest.values()]
		.filter((row) => row.state === "queued" && row.next_attempt_at <= now)
		.sort((a, b) => a.id - b.id);
}

/**
 * The minimum of `next_attempt_at` over the rows that are queued but not yet due — i.e. when
 * this queue next has something to do without a trigger. The timer that stands in for
 * Android's WorkManager schedule is armed from it; `null` means nothing is waiting.
 */
export function nextDueAt(
	rows: readonly SelectableRow[],
	now: number,
): number | null {
	let earliest: number | null = null;
	for (const row of rows) {
		if (row.state !== "queued" || row.next_attempt_at <= now) continue;
		if (earliest === null || row.next_attempt_at < earliest)
			earliest = row.next_attempt_at;
	}
	return earliest;
}

/**
 * The message fields render order is computed from. A structural subset of `store/map.ts`'s
 * `LocalMessage`, for this file's stated reason.
 */
export interface OrderedMessage {
	ord: number;
	local_created_at: number;
}

/**
 * Render order: acknowledged messages by sequence, then unsent ones by the time they were
 * written. Unsent rows share one `ord` that is higher than any real sequence.
 */
export function compareRenderOrder(
	a: OrderedMessage,
	b: OrderedMessage,
): number {
	return a.ord - b.ord || a.local_created_at - b.local_created_at;
}
