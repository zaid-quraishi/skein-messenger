import type {
	SendPayload,
	WireAttachment,
	WireReaction,
} from "../protocol/wire";

/** The outbox state machine's vocabulary. */

// --- the operation vocabulary -----------------------------------------------

/** The five kinds this client queues. */
export const OP = {
	SEND: "msg.send",
	EDIT: "msg.edit",
	DELETE: "msg.delete",
	REACT: "msg.react",
	UPLOAD: "att.upload",
	VOTE: "msg.vote",
	PIN: "msg.pin",
	STAR: "msg.star",
} as const;

export type Op = (typeof OP)[keyof typeof OP];

export type CoalescingKey = string;

/** The `msg.send` payload — the envelope's `d`, verbatim. */
export type SendOpPayload = SendPayload;

/**
 * The `msg.edit` payload. Carries no message id: the id is resolved from the local row at
 * attempt time, exactly as the Kotlin's does, so an edit queued before its send is
 * acknowledged still names the right message once the send lands.
 */
export interface EditOpPayload {
	body: string;
}

/**
 * The `msg.delete` payload. Empty: the one value a delete needs is a route segment, and the
 * route segment is resolved from the local row at attempt time.
 */
export type DeleteOpPayload = Record<string, never>;

/**
 * The `msg.react` payload — the desired end state, an emoji to hold or none, never a change to
 * be applied to whatever the server holds.
 *
 * That is what makes replay idempotent by construction, and it is why the wire has two verbs
 * rather than one toggle: "a toggle replayed twice self-cancels and the user's reaction
 * silently vanishes".
 */
export interface ReactOpPayload {
	emoji?: string | null;
}

/**
 * The `msg.vote` payload — the voter's whole option set, never a delta.
 *
 * The react payload's discipline applied to a set: an empty list is a legitimate value (a
 * retraction), replay converges by construction, and vote-change-retract while offline
 * collapses to the last intent under the same `(client_id, op)` coalescing rule.
 */
export interface VoteOpPayload {
	options: number[];
}

/**
 * The `msg.pin` payload — the desired end state as a boolean.
 *
 * The reaction's discipline with the smallest possible set of end states, and the two-verb
 * wire is what carries it: `PUT` is the pin and `DELETE` is the clear, so a replayed pin
 * cannot become an unpin. Pin-then-unpin while offline collapses to the last intent under the
 * same `(client_id, op)` coalescing rule, and one request reaches the server rather than two.
 */
export interface PinOpPayload {
	pinned: boolean;
}

/**
 * The `msg.star` payload — the desired end state as a boolean.
 *
 * {@link PinOpPayload} verbatim with the field renamed, because the wire is the pin's wire one
 * route along: `PUT /messages/{id}/star` sets and `DELETE` clears, both `204`, both
 * idempotent. So a replayed star cannot become an unstar, and star-then-unstar while offline
 * collapses to the last intent under the same `(client_id, op)` coalescing rule with one
 * request reaching the server rather than two.
 */
export interface StarOpPayload {
	starred: boolean;
}

/**
 * The `att.upload` payload — the JSON half of an upload, and not the bytes.
 *
 * `outbox.payload` is a JSON string by decision (`store/db.ts`: it is what makes
 * `deleteIfUnchanged`'s compare-and-swap "one string comparison, no new column, no
 * versioning"), so a `Blob` cannot travel in it. The bytes ride the queue row instead —
 * `OutboxRow.bytes` and `OutboxRow.thumb_bytes` — which keeps them durable under the same
 * commit, the same expiry and the same manual retry as everything else, and keeps them out of
 * the string the compare-and-swap compares.
 */
export interface UploadOpPayload {
	upload_key: string;
	meta: unknown;
}

// --- the row, as the reducer sees it -----------------------------------------

/**
 * One durable queue row, as the reducer sees it.
 *
 * Deliberately narrower than the stored row: no `state`, no `next_attempt_at`, no
 * `last_error`. The reducer decides what those should become; it never reads what they are,
 * because the shell has already filtered the rows it hands over by exactly those columns. The
 * stored `OutboxRow` is structurally assignable to this, so the shell passes rows straight
 * through with no mapping layer.
 */
export interface QueuedRow {
	id: number;
	op: string;
	client_id: string;
	conversation_id: string;
	payload: string;
	attempts: number;
	created_at: number;
}

/**
 * The acknowledgement fields the reducer carries; the full acknowledgement is applied by the
 * shell (`ack.ts`).
 *
 * Every field but `client_id` is optional, because the four kinds answer four shapes: an
 * upload's response carries an attachment and none of the message fields, a reaction's carries
 * a `rev` and a list and none of the rest, a delete's carries a tombstone, and a send's carries
 * the message fields. The shell branches on `row.op` before reading any of them, which is what
 * keeps a defaulted message field from ever being observed on an upload.
 */
export interface AckSummary {
	client_id: string;
	message_id?: string;
	seq?: number;
	rev?: number;
	created_at?: number | null;
	/** A send only: the server already had this message, and kept the body it had. */
	deduped?: boolean;
	attachment?: WireAttachment | null;
	/**
	 * The server's complete, authoritative list for the message — a reaction acknowledgement
	 * replaces, never merges, and an empty list is a legitimate value because it is what a
	 * cleared reaction looks like.
	 */
	reactions?: WireReaction[] | null;
}

// --- the state ---------------------------------------------------------------

export interface OutboxState {
	/**
	 * The `client_id` of every operation with an attempt in flight. This is the whole of *"at
	 * most one attempt per queued operation SHALL be in flight at any moment"*.
	 */
	readonly inFlight: ReadonlySet<string>;
	/** conversation id → the `client_id` currently being attempted for that conversation. */
	readonly heads: ReadonlyMap<string, string>;
	readonly passAborted: boolean;
	readonly consecutiveFailures: number;
	readonly draining: boolean;
	readonly rerunRequested: boolean;
}

export function initialState(): OutboxState {
	return {
		inFlight: new Set(),
		heads: new Map(),
		passAborted: false,
		consecutiveFailures: 0,
		draining: false,
		rerunRequested: false,
	};
}

// --- events ------------------------------------------------------------------

/** The event vocabulary, with the Kotlin's names kept verbatim. */
export type OutboxEvent =
	| { type: "Wake" }
	| { type: "DueRowsLoaded"; rows: readonly QueuedRow[]; now: number }
	| { type: "AttemptSucceeded"; row: QueuedRow; ack: AckSummary }
	| { type: "AttemptRejected"; row: QueuedRow; reason: string }
	/** `now` travels on the event so the reducer stays a pure function of its inputs. */
	| {
			type: "AttemptFailed";
			row: QueuedRow;
			reason: string | null;
			now: number;
			/** What a `429` asked for, in milliseconds. A floor under the backoff. */
			retryAfterMs?: number;
	  }
	| { type: "Unauthenticated"; row: QueuedRow }
	| { type: "NetworkValidated" }
	| { type: "SocketSubscribed" }
	| { type: "Foregrounded" }
	| { type: "ProcessStarted" }
	| { type: "PushReceived" }
	| { type: "ManualRetry"; clientId: string }
	/** No producer — the sweep is a bulk update. See {@link reduce}. */
	| { type: "Expired"; clientId: string }
	| { type: "Drained" };

/**
 * The five immediate-retry triggers, as one set, so the reducer's arm and the shell's wiring
 * cannot drift apart.
 */
export type TriggerEvent = Extract<
	OutboxEvent,
	{
		type:
			| "NetworkValidated"
			| "SocketSubscribed"
			| "Foregrounded"
			| "ProcessStarted"
			| "PushReceived";
	}
>;

// --- effects -----------------------------------------------------------------

/**
 * What the shell must do. Every one of these is IO; none of them is decided here.
 *
 * `MarkFailed` carries `clientId`, `conversationId` and `op` alongside the id, and the third
 * is load-bearing rather than convenience: the head query skips failed rows, so the handler
 * has to know whether the row it is parking is an `att.upload` — that one has to take its
 * `msg.send` sibling down with it, or the send is promoted rather than merely unblocked. The
 * reducer already holds `row.op`, so this costs one field and no query, and the coupling stays
 * in the shell where the predicate that motivates it lives.
 */
export type OutboxEffect =
	| { type: "LoadDueRows" }
	| { type: "Attempt"; row: QueuedRow }
	| { type: "ApplyAck"; row: QueuedRow; ack: AckSummary }
	| {
			type: "MarkFailed";
			id: number;
			reason: string;
			clientId: string;
			conversationId: string;
			op: string;
	  }
	| {
			type: "Reschedule";
			id: number;
			attempts: number;
			at: number;
			reason: string | null;
	  }
	| { type: "ClearBackoff" }
	| { type: "EnsureScheduled" }
	| { type: "CancelScheduled" }
	| { type: "AbortPass" }
	| { type: "ClearSession" }
	| { type: "Requeue"; clientId: string };

export interface Transition {
	state: OutboxState;
	effects: readonly OutboxEffect[];
}
