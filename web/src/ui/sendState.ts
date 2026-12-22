import { OP } from "../outbox";
import type { OutboxRow } from "../store/db";

/**
 * A bubble's send state, derived and never stored.
 *
 * The queue already knows. A `msg.send` row exists exactly while the message is unsent, and its
 * `state` is exactly `'queued'` or `'failed'` — so a column on `messages` saying the same thing
 * would be a second mechanism for one truth, and the two would disagree the first time a
 * transaction wrote one and not the other. That is not hypothetical: the acknowledgement path
 * removes the queue row and updates the message row in one commit precisely so neither can be
 * observed without the other, and a third field would need to join that commit at every site or
 * start lying at one of them.
 */
export type SendState = "sent" | "pending" | "failed";

/** The queued or parked state of every message whose own send is still outstanding. */
export function sendStates(
	rows: readonly OutboxRow[],
): Map<string, Exclude<SendState, "sent">> {
	const states = new Map<string, Exclude<SendState, "sent">>();
	for (const row of rows) {
		if (row.op !== OP.SEND && row.op !== OP.UPLOAD) continue;
		// `failed` wins over `queued` for the pair, which is the promotion hazard's own
		// arithmetic seen from the render side: a parked upload takes its send down with it,
		// so the user is shown one failed bubble to act on rather than a bubble that claims to
		// be sending an attachment that will never exist.
		if (row.state === "failed") states.set(row.client_id, "failed");
		else if (!states.has(row.client_id)) states.set(row.client_id, "pending");
	}
	return states;
}

/**
 * One message's send state. See this module's header for why `seq` is consulted at all.
 */
export function sendStateOf(
	localId: string,
	seq: number | null,
	states: ReadonlyMap<string, Exclude<SendState, "sent">>,
): SendState {
	return states.get(localId) ?? (seq === null ? "pending" : "sent");
}
