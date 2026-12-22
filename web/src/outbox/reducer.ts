import { delayFor, OUTBOX_POLICY, type Policy } from "./policy";
import type {
	OutboxEffect,
	OutboxEvent,
	OutboxState,
	QueuedRow,
	Transition,
} from "./types";

export function reduce(
	state: OutboxState,
	event: OutboxEvent,
	policy: Policy = OUTBOX_POLICY,
	random: () => number = Math.random,
): Transition {
	switch (event.type) {
		// --- triggers --------------------------------------------------------
		/*
		 * Each immediate-retry trigger clears the accumulated delay and deliberately preserves
		 * `attempts`: a network that reappears and immediately fails again must not restart at
		 * a 1 s ceiling. It probably is not really back.
		 *
		 * That is the whole of `ClearBackoff` — `next_attempt_at = 0 WHERE state='queued'`, and
		 * nothing else.
		 */
		case "NetworkValidated":
		case "SocketSubscribed":
		case "Foregrounded":
		case "ProcessStarted":
		case "PushReceived":
			return {
				state: { ...state, passAborted: false, rerunRequested: state.draining },
				effects: state.draining
					? [{ type: "ClearBackoff" }]
					: [{ type: "ClearBackoff" }, { type: "LoadDueRows" }],
			};

		/*
		 * Several triggers inside the same second must produce one flush, not concurrent
		 * duplicate attempts. A wake arriving while a drain is running sets a "run again" flag
		 * rather than starting a second pass — which is what Android buys with a conflated
		 * `MutableSharedFlow(replay = 1, DROP_OLDEST)` and this client buys with this boolean
		 * plus the drainer's lock.
		 */
		case "Wake":
			return state.draining
				? { state: { ...state, rerunRequested: true }, effects: [] }
				: {
						state: { ...state, passAborted: false, draining: true },
						effects: [{ type: "LoadDueRows" }],
					};

		case "ManualRetry":
			return {
				state: { ...state, passAborted: false },
				effects: [
					{ type: "Requeue", clientId: event.clientId },
					{ type: "EnsureScheduled" },
					{ type: "LoadDueRows" },
				],
			};

		// --- the pass --------------------------------------------------------
		case "DueRowsLoaded": {
			if (state.passAborted || event.rows.length === 0) {
				return {
					state: { ...state, draining: false, heads: new Map() },
					effects: event.rows.length === 0 ? [{ type: "CancelScheduled" }] : [],
				};
			}
			/*
			 * Strict FIFO per conversation, at most one attempt in flight per operation: one
			 * head per conversation, and conversations flush independently so a stalled one
			 * never delays another.
			 *
			 * The rows arriving here have already been filtered to *queued and due* and
			 * grouped by the shell (`heads.ts`); what this arm adds is the in-flight
			 * exclusion, which cannot live in the store because "in flight" is not a durable
			 * fact — a row whose process died mid-attempt must be indistinguishable from one
			 * that never started.
			 */
			const heads = pickHeads(event.rows, state.inFlight);
			const inFlight = new Set(state.inFlight);
			const nextHeads = new Map(state.heads);
			for (const row of heads) {
				inFlight.add(row.client_id);
				nextHeads.set(row.conversation_id, row.client_id);
			}
			return {
				state: { ...state, draining: true, inFlight, heads: nextHeads },
				effects: heads.map((row) => ({ type: "Attempt", row }) as const),
			};
		}

		// --- outcomes --------------------------------------------------------
		case "AttemptSucceeded":
			return {
				state: {
					...release(state, event.row),
					consecutiveFailures: 0,
					passAborted: false,
				},
				effects: [{ type: "ApplyAck", row: event.row, ack: event.ack }],
			};

		/*
		 * Only a 4xx that cannot succeed on retry marks a row failed. The row stays visible
		 * with a failure indicator distinct from the pending one and is never silently
		 * discarded: it is retryable by hand under its original identifier and deletable
		 * locally with no server call.
		 *
		 * The reducer stays op-agnostic here as everywhere else — it reports which row failed
		 * and what its op was, and the shell decides that an `att.upload` also fails its send.
		 * Putting that coupling here would make a pure function know about the head-selection
		 * predicate that motivates it.
		 */
		case "AttemptRejected":
			return {
				state: release(state, event.row),
				effects: [
					{
						type: "MarkFailed",
						id: event.row.id,
						reason: event.reason,
						clientId: event.row.client_id,
						conversationId: event.row.conversation_id,
						op: event.row.op,
					},
				],
			};

		/*
		 * No attempt cap for a transient failure — see `OUTBOX_POLICY`.
		 *
		 * `passAborted` matters and is easy to mistake for pessimism: during an outage every
		 * row is due and every attempt fails, and without it a forty-message backlog burns
		 * forty socket timeouts per pass. One failed attempt is enough evidence that the
		 * network, not the row, is the problem. In a browser that is also forty entries in the
		 * network panel and forty chances to spend the client-error budget.
		 */
		case "AttemptFailed": {
			const attempts = event.row.attempts + 1;
			// A server that names a wait is told nothing useful by a request before it is over.
			const at =
				event.now +
				Math.max(delayFor(attempts, policy, random), event.retryAfterMs ?? 0);
			return {
				state: {
					...release(state, event.row),
					passAborted: true,
					consecutiveFailures: state.consecutiveFailures + 1,
				},
				effects: [
					{
						type: "Reschedule",
						id: event.row.id,
						attempts,
						at,
						reason: event.reason,
					},
					{ type: "EnsureScheduled" },
					{ type: "AbortPass" },
				],
			};
		}

		/*
		 * 401 is neither terminal nor transient: it clears the session and routes to pairing.
		 * The row is left queued — a revoked device must not lose the user's message, so
		 * nothing here parks it and nothing here reschedules it.
		 */
		case "Unauthenticated":
			return {
				state: {
					...release(state, event.row),
					passAborted: true,
					draining: false,
				},
				effects: [{ type: "ClearSession" }, { type: "AbortPass" }],
			};

		case "Expired":
			return { state, effects: [] };

		case "Drained":
			return {
				state: {
					...state,
					draining: false,
					heads: new Map(),
					passAborted: false,
					rerunRequested: false,
				},
				effects: state.rerunRequested
					? [{ type: "LoadDueRows" }]
					: [{ type: "CancelScheduled" }],
			};
	}
}

/**
 * One head per conversation: the lowest id among the rows that are not already being
 * attempted. The rows are already queued-and-due by construction — see `heads.ts`, which owns
 * the half of this rule that reads the store.
 */
function pickHeads(
	rows: readonly QueuedRow[],
	inFlight: ReadonlySet<string>,
): QueuedRow[] {
	const heads = new Map<string, QueuedRow>();
	for (const row of rows) {
		if (inFlight.has(row.client_id)) continue;
		const held = heads.get(row.conversation_id);
		if (!held || row.id < held.id) heads.set(row.conversation_id, row);
	}
	// Sorted so *"attempted sequentially in id order"* is true by construction rather than by
	// whatever order the caller happened to read the store in.
	return [...heads.values()].sort((a, b) => a.id - b.id);
}

function release(state: OutboxState, row: QueuedRow): OutboxState {
	const inFlight = new Set(state.inFlight);
	inFlight.delete(row.client_id);
	const heads = new Map(state.heads);
	heads.delete(row.conversation_id);
	return { ...state, inFlight, heads };
}

export type { OutboxEffect };
