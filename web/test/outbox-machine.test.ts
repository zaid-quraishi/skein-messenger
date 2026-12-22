import { describe, expect, it, vi } from "vitest";
import type { SelectableRow } from "../src/outbox/heads";
import { compareRenderOrder, dueHeads, nextDueAt } from "../src/outbox/heads";
import {
	classify,
	delayFor,
	OUTBOX_POLICY,
	transientReason,
} from "../src/outbox/policy";
import { reduce } from "../src/outbox/reducer";
import type {
	AckSummary,
	OutboxState,
	QueuedRow,
	Transition,
	TriggerEvent,
} from "../src/outbox/types";
import { initialState, OP } from "../src/outbox/types";
import { isTerminal } from "../src/protocol/client";

/** The outbox state machine, proven where proving it is cheap. */

const CID = "91";
const OTHER = "92";

function row(over: Partial<QueuedRow> = {}): QueuedRow {
	return {
		id: 1,
		op: OP.SEND,
		client_id: "c-1",
		conversation_id: CID,
		payload: '{"type":"text","body":"x"}',
		attempts: 0,
		created_at: 1_000,
		...over,
	};
}

/**
 * Sets and Maps do not survive `JSON.stringify`, and every assertion below wants value
 * equality rather than reference equality.
 */
function readable(state: OutboxState) {
	return {
		...state,
		inFlight: [...state.inFlight].sort(),
		heads: [...state.heads.entries()].sort(),
	};
}

const TRIGGERS: TriggerEvent["type"][] = [
	"NetworkValidated",
	"SocketSubscribed",
	"Foregrounded",
	"ProcessStarted",
	"PushReceived",
];

describe("the reducer's transition table, arm by arm", () => {
	describe("the five immediate-retry triggers", () => {
		/*
		 * All five are one arm, and they are asserted one by one rather than as a loop over a
		 * representative because the point of the arm is that the five agree.
		 */
		for (const type of TRIGGERS) {
			it(`${type} clears the delay and asks for rows when idle`, () => {
				const { state, effects } = reduce(initialState(), { type });
				expect(effects).toEqual([
					{ type: "ClearBackoff" },
					{ type: "LoadDueRows" },
				]);
				expect(state.passAborted).toBe(false);
				expect(state.rerunRequested).toBe(false);
			});

			it(`${type} arriving mid-pass asks for a rerun instead of a second pass`, () => {
				// The conflation rule: several triggers inside the same second produce ONE
				// flush. Android buys it with a conflated `MutableSharedFlow(replay = 1,
				// DROP_OLDEST)`; this buys it with `rerunRequested` plus the drainer's lock.
				const { state, effects } = reduce(
					{ ...initialState(), draining: true },
					{ type },
				);
				expect(effects).toEqual([{ type: "ClearBackoff" }]);
				expect(state.rerunRequested).toBe(true);
			});

			it(`${type} clears the delay and NEVER touches attempts`, () => {
				const { effects } = reduce(
					{ ...initialState(), consecutiveFailures: 4 },
					{ type },
				);
				expect(effects.some((e) => e.type === "Reschedule")).toBe(false);
			});
		}

		it("keeps the PushReceived arm a browser can never reach", () => {
			// There is no push on the web, so nothing produces this event.
			expect(reduce(initialState(), { type: "PushReceived" })).toEqual(
				reduce(initialState(), { type: "NetworkValidated" }),
			);
		});
	});

	describe("Wake", () => {
		it("starts a pass when none is running", () => {
			const { state, effects } = reduce(initialState(), { type: "Wake" });
			expect(effects).toEqual([{ type: "LoadDueRows" }]);
			expect(state.draining).toBe(true);
			expect(state.passAborted).toBe(false);
		});

		it("sets the rerun flag rather than starting a second pass", () => {
			const { state, effects } = reduce(
				{ ...initialState(), draining: true },
				{ type: "Wake" },
			);
			expect(effects).toEqual([]);
			expect(state.rerunRequested).toBe(true);
		});
	});

	it("ManualRetry requeues, arms the schedule and asks for rows, in that order", () => {
		// The order is the assertion: requeue first, so the rows the load returns are the ones
		// the tap just revived rather than the ones it was about to.
		const { state, effects } = reduce(
			{ ...initialState(), passAborted: true },
			{ type: "ManualRetry", clientId: "c-9" },
		);
		expect(effects).toEqual([
			{ type: "Requeue", clientId: "c-9" },
			{ type: "EnsureScheduled" },
			{ type: "LoadDueRows" },
		]);
		expect(state.passAborted).toBe(false);
	});

	describe("DueRowsLoaded", () => {
		it("attempts one head per conversation, in id order", () => {
			const rows = [
				row({ id: 4, client_id: "b", conversation_id: OTHER }),
				row({ id: 1, client_id: "a" }),
				row({ id: 2, client_id: "a2" }),
			];
			const { state, effects } = reduce(initialState(), {
				type: "DueRowsLoaded",
				rows,
				now: 0,
			});
			expect(
				effects.map((e) => (e.type === "Attempt" ? e.row.id : e.type)),
			).toEqual([1, 4]);
			expect(readable(state).inFlight).toEqual(["a", "b"]);
			expect(readable(state).heads).toEqual([
				[CID, "a"],
				[OTHER, "b"],
			]);
		});

		it("excludes an operation whose attempt is already in flight", () => {
			/*
			 * "At most one attempt per queued operation SHALL be in flight at any moment", and
			 * it lives here rather than in the store because "in flight" is not a durable fact:
			 * a row whose process died mid-attempt must be indistinguishable from one that
			 * never started. That is the property that makes replay safe, so the exclusion has
			 * to be in-memory or it would survive a crash and wedge a conversation for ever.
			 */
			const { effects } = reduce(
				{ ...initialState(), inFlight: new Set(["a"]) },
				{
					type: "DueRowsLoaded",
					rows: [row({ id: 1, client_id: "a" })],
					now: 0,
				},
			);
			expect(effects).toEqual([]);
		});

		it("stops the pass and cancels the schedule when nothing is due", () => {
			const { state, effects } = reduce(
				{ ...initialState(), draining: true },
				{ type: "DueRowsLoaded", rows: [], now: 0 },
			);
			expect(effects).toEqual([{ type: "CancelScheduled" }]);
			expect(state.draining).toBe(false);
		});

		it("attempts nothing once the pass has been aborted", () => {
			// The schedule is NOT cancelled here: rows exist and are due, so there is
			// something to come back to — the pass gave up on the network, not on the queue.
			const { state, effects } = reduce(
				{ ...initialState(), draining: true, passAborted: true },
				{ type: "DueRowsLoaded", rows: [row()], now: 0 },
			);
			expect(effects).toEqual([]);
			expect(state.draining).toBe(false);
		});
	});

	describe("the four outcomes", () => {
		const busy = (over: Partial<OutboxState> = {}): OutboxState => ({
			...initialState(),
			draining: true,
			inFlight: new Set(["c-1"]),
			heads: new Map([[CID, "c-1"]]),
			...over,
		});

		const ack: AckSummary = {
			client_id: "c-1",
			message_id: "7",
			seq: 3,
			rev: 4,
		};

		it("AttemptSucceeded applies the acknowledgement and releases the head", () => {
			const { state, effects } = reduce(busy({ consecutiveFailures: 3 }), {
				type: "AttemptSucceeded",
				row: row(),
				ack,
			});
			expect(effects).toEqual([{ type: "ApplyAck", row: row(), ack }]);
			expect(readable(state).inFlight).toEqual([]);
			expect(readable(state).heads).toEqual([]);
			expect(state.consecutiveFailures).toBe(0);
		});

		it("AttemptRejected parks the row and reports its op to the shell", () => {
			/*
			 * The one place `row.op` leaves the reducer, and it leaves as *data* rather than
			 * as a branch. The shell needs it because parking an `att.upload` has to park its
			 * paired `msg.send` in the same step — and that coupling belongs to the shell,
			 * because the thing that motivates it is the head query's predicate, which is the
			 * shell's.
			 */
			const { state, effects } = reduce(busy(), {
				type: "AttemptRejected",
				row: row({ op: OP.UPLOAD }),
				reason: "validation_failed",
			});
			expect(effects).toEqual([
				{
					type: "MarkFailed",
					id: 1,
					reason: "validation_failed",
					clientId: "c-1",
					conversationId: CID,
					op: OP.UPLOAD,
				},
			]);
			expect(readable(state).inFlight).toEqual([]);
		});

		it("AttemptFailed reschedules, arms the timer and aborts the pass", () => {
			/*
			 * `passAborted` is easy to mistake for pessimism. During an outage every row is
			 * due and every attempt fails, and without it a forty-message backlog burns forty
			 * socket timeouts per pass — in a browser, also forty entries in the network panel
			 * and forty chances to spend the client-error budget. One failed attempt is enough
			 * evidence that the network, not the row, is the problem.
			 */
			const { state, effects } = reduce(
				busy(),
				{
					type: "AttemptFailed",
					row: row({ attempts: 2 }),
					reason: "TypeError",
					now: 5_000,
				},
				OUTBOX_POLICY,
				() => 0.5,
			);
			expect(effects).toEqual([
				{
					type: "Reschedule",
					id: 1,
					// The count is incremented HERE and written by the store verbatim: the
					// reducer owns the arithmetic, and a store that also counted would be a
					// second opinion about the same number.
					attempts: 3,
					at: 5_000 + 0.5 * 4_000,
					reason: "TypeError",
				},
				{ type: "EnsureScheduled" },
				{ type: "AbortPass" },
			]);
			expect(state.passAborted).toBe(true);
			expect(state.consecutiveFailures).toBe(1);
			expect(readable(state).inFlight).toEqual([]);
		});

		it("Unauthenticated clears the session and LEAVES THE ROW QUEUED", () => {
			/*
			 * The arm that is neither terminal nor transient, and the one whose absence would
			 * be silent: "a revoked device must not lose the user's message". Nothing here
			 * parks the row and nothing here reschedules it — it simply stays, so a session
			 * that comes back finds the user's words still queued.
			 *
			 * The assertion is therefore on what is absent. A tidy-up that "handled" 401 by
			 * parking the row would emit `MarkFailed` and would still pass every behavioural
			 * test that only checks the session was cleared.
			 */
			const { state, effects } = reduce(busy(), {
				type: "Unauthenticated",
				row: row(),
			});
			expect(effects).toEqual([
				{ type: "ClearSession" },
				{ type: "AbortPass" },
			]);
			expect(effects.some((e) => e.type === "MarkFailed")).toBe(false);
			expect(effects.some((e) => e.type === "Reschedule")).toBe(false);
			expect(state.draining).toBe(false);
			expect(readable(state).inFlight).toEqual([]);
		});

		it("releases the head as well as the in-flight entry, on every outcome", () => {
			// A row released from `inFlight` but left in `heads` would wedge its conversation
			// for the rest of the pass, so all four arms share one `release`. Asserted across
			// all four so a fifth outcome cannot be added with only half of it.
			const outcomes = [
				{ type: "AttemptSucceeded", row: row(), ack } as const,
				{ type: "AttemptRejected", row: row(), reason: "x" } as const,
				{ type: "AttemptFailed", row: row(), reason: "x", now: 0 } as const,
				{ type: "Unauthenticated", row: row() } as const,
			];
			for (const event of outcomes) {
				const { state } = reduce(busy(), event);
				expect(readable(state)).toMatchObject({ inFlight: [], heads: [] });
			}
		});
	});

	it("Expired is inert, because the sweep is a bulk update with no per-row event", () => {
		// No producer, here as on Android, and that is the point rather than an oversight. Its
		// reconciliation — an abandoned reaction dropping its optimistic chip — is manual and
		// lives beside the sweep in the shell, which is asserted in `outbox-store.test.ts`.
		const before = {
			...initialState(),
			draining: true,
			consecutiveFailures: 2,
		};
		const { state, effects } = reduce(before, {
			type: "Expired",
			clientId: "c-1",
		});
		expect(effects).toEqual([]);
		expect(state).toBe(before);
	});

	describe("Drained", () => {
		it("cancels the schedule when nothing asked for a rerun", () => {
			const { state, effects } = reduce(
				{ ...initialState(), draining: true, passAborted: true },
				{ type: "Drained" },
			);
			expect(effects).toEqual([{ type: "CancelScheduled" }]);
			expect(state).toMatchObject({
				draining: false,
				passAborted: false,
				rerunRequested: false,
			});
		});

		it("sweeps once more when a trigger arrived mid-pass", () => {
			const { state, effects } = reduce(
				{ ...initialState(), draining: true, rerunRequested: true },
				{ type: "Drained" },
			);
			expect(effects).toEqual([{ type: "LoadDueRows" }]);
			expect(state.rerunRequested).toBe(false);
		});
	});

	it("NEVER inspects row.op", () => {
		const trace = (op: string): string => {
			const seed = { ...initialState(), draining: true };
			const subject = row({ op });
			const steps: Transition[] = [
				reduce(seed, { type: "DueRowsLoaded", rows: [subject], now: 0 }),
				reduce(seed, {
					type: "AttemptSucceeded",
					row: subject,
					ack: { client_id: "c-1" },
				}),
				reduce(seed, { type: "AttemptRejected", row: subject, reason: "r" }),
				reduce(
					seed,
					{ type: "AttemptFailed", row: subject, reason: "r", now: 0 },
					OUTBOX_POLICY,
					() => 0.25,
				),
				reduce(seed, { type: "Unauthenticated", row: subject }),
			];
			return JSON.stringify(
				steps.map((step) => ({
					state: readable(step.state),
					effects: step.effects,
				})),
			)
				.split(op)
				.join("<op>");
		};

		expect(trace(OP.SEND)).toEqual(trace(OP.UPLOAD));
		expect(trace(OP.REACT)).toEqual(trace(OP.DELETE));
	});
});

describe("backoff is AWS full jitter, taken rather than re-derived", () => {
	it("holds the policy's four numbers", () => {
		expect(OUTBOX_POLICY).toEqual({ baseMs: 1_000, factor: 2, capMs: 60_000 });
	});

	it("puts every delay inside its attempt's window, for every attempt", () => {
		/*
		 * `uniform(0, min(cap, base · factor^(n-1)))`.
		 *
		 * The window is asserted as `[0, ceiling)` rather than the `(0, ceiling]` full jitter
		 * is stated as, because `Math.random()` returns `[0, 1)` and the two differ only at
		 * endpoints of measure zero.
		 */
		for (let attempt = 1; attempt <= 20; attempt++) {
			const ceiling = Math.min(60_000, 1_000 * 2 ** (attempt - 1));
			expect(delayFor(attempt, OUTBOX_POLICY, () => 0)).toBe(0);
			expect(delayFor(attempt, OUTBOX_POLICY, () => 0.999999)).toBeLessThan(
				ceiling,
			);
			for (let sample = 0; sample < 50; sample++) {
				const delay = delayFor(attempt, OUTBOX_POLICY);
				expect(delay).toBeGreaterThanOrEqual(0);
				expect(delay).toBeLessThan(ceiling);
			}
		}
	});

	it("holds the cap for every further attempt, without an attempt limit", () => {
		// 1000·2^6 = 64 000 is the first ceiling above the cap, so attempt 7 is where the cap
		// starts biting and it must never stop.
		for (const attempt of [7, 8, 20, 100, 10_000]) {
			expect(delayFor(attempt, OUTBOX_POLICY, () => 1)).toBe(60_000);
		}
		expect(delayFor(6, OUTBOX_POLICY, () => 1)).toBe(32_000);
	});

	it("clamps a zeroth or negative attempt to the base window", () => {
		expect(delayFor(0, OUTBOX_POLICY, () => 1)).toBe(1_000);
		expect(delayFor(-5, OUTBOX_POLICY, () => 1)).toBe(1_000);
	});

	it("does not send two clients that failed at the same instant back together", () => {
		const delays = new Set(
			Array.from({ length: 200 }, () => delayFor(5, OUTBOX_POLICY)),
		);
		expect(delays.size).toBeGreaterThan(100);
	});
});

/**
 * All eighteen `ErrorCode` values, each with the status `server/app/Support/ErrorCode.php` maps
 * it to.
 */
const ERROR_CODES: readonly [string, number][] = [
	["invalid_request", 400],
	["unauthenticated", 401],
	["invalid_code", 401],
	["profile_required", 403],
	["not_found", 404],
	["attachment_not_found", 404],
	["username_taken", 409],
	["profile_already_complete", 409],
	["attachment_conflict", 409],
	["poll_closed", 409],
	["attachment_evicted", 410],
	["message_gone", 410],
	["attachment_too_large", 413],
	["validation_failed", 422],
	["username_reserved", 422],
	["account_locked", 423],
	["rate_limited", 429],
	["server_error", 500],
];

describe("classification is by HTTP status, never by ErrorCode", () => {
	it("covers the whole of ErrorCode and nothing less", () => {
		expect(ERROR_CODES).toHaveLength(18);
	});

	it("answers every one of the eighteen from its status alone", () => {
		/*
		 * *"The code supplies the reason string that reaches the user and the log, and nothing
		 * else"* — a queue that branched on it would have eighteen paths where it has five,
		 * and would acquire a nineteenth every time the server named a new refusal.
		 *
		 * The two 401 codes are the visible proof of that: `unauthenticated` and
		 * `invalid_code` mean completely different things and are classified identically,
		 * because the status is what the queue is allowed to read.
		 */
		const expected = (status: number): string =>
			status === 401
				? "unauthenticated"
				: status === 429 || status >= 500
					? "transient"
					: "terminal";

		for (const [code, status] of ERROR_CODES) {
			expect(classify(status, code).kind, `${code} (${status})`).toBe(
				expected(status),
			);
		}
	});

	it("carries the code through as the reason on a terminal refusal, and never as a branch", () => {
		expect(classify(422, "validation_failed")).toEqual({
			kind: "terminal",
			reason: "validation_failed",
		});
		// …and a terminal refusal with no code is still terminal. The reason degrades; the
		// classification does not depend on it.
		expect(classify(422)).toEqual({
			kind: "terminal",
			reason: "invalid_request",
		});
		// The two transient statuses name themselves rather than the server's code, because
		// the reason is about the queue's own decision and not about the refusal.
		expect(classify(429, "rate_limited")).toEqual({
			kind: "transient",
			reason: "rate_limited",
		});
		expect(classify(503, "server_error")).toEqual({
			kind: "transient",
			reason: "server_error",
		});
	});

	it("treats every 2xx as success", () => {
		for (const status of [200, 201, 202, 204, 299])
			expect(classify(status).kind).toBe("success");
	});

	it("treats a status below 200 as transient, never as a row to park", () => {
		// Not something an HTTP client should surface; treated the way a socket read error is
		// — worth retrying, never worth failing a row on.
		expect(classify(100)).toEqual({
			kind: "transient",
			reason: "unexpected_status_100",
		});
		expect(classify(0).kind).toBe("transient");
	});

	it("disagrees with the pairing poll's isTerminal on exactly two statuses", () => {
		const disagree = [400, 401, 403, 404, 409, 410, 413, 422, 423, 429].filter(
			(status) => isTerminal(status) !== (classify(status).kind === "terminal"),
		);
		expect(disagree).toEqual([401, 429]);
	});

	it("names a throw by its constructor, because the browser refuses to distinguish them", () => {
		/*
		 * In a browser the whole of *"IO, timeout, DNS, TLS — all transient. Never terminal"*
		 * arrives as two names: a `TypeError` from `fetch` — which is what offline, DNS
		 * failure, a TLS error, a refused connection and a CORS rejection all look like,
		 * because the fetch specification deliberately refuses to distinguish them — and an
		 * `AbortError`/`TimeoutError` `DOMException` from a deadline.
		 */
		expect(transientReason(new TypeError("Failed to fetch"))).toBe("TypeError");
		expect(transientReason(new DOMException("aborted", "AbortError"))).toBe(
			"AbortError",
		);
		expect(transientReason(new DOMException("timed out", "TimeoutError"))).toBe(
			"TimeoutError",
		);
		expect(transientReason("not an error at all")).toBe("unknown_error");
	});
});

function selectable(over: Partial<SelectableRow> = {}): SelectableRow {
	return { ...row(), state: "queued", next_attempt_at: 0, ...over };
}

describe("head selection: strict FIFO per conversation, conversations independent", () => {
	it("takes the lowest id in each conversation and no more", () => {
		const heads = dueHeads(
			[
				selectable({ id: 3, conversation_id: OTHER }),
				selectable({ id: 1 }),
				selectable({ id: 2 }),
				selectable({ id: 4, conversation_id: OTHER }),
			],
			0,
		);
		expect(heads.map((r) => r.id)).toEqual([1, 3]);
	});

	it("skips a failed row, so a parked one cannot wedge its conversation for ever", () => {
		const heads = dueHeads(
			[selectable({ id: 1, state: "failed" }), selectable({ id: 2 })],
			0,
		);
		expect(heads.map((r) => r.id)).toEqual([2]);
	});

	it("yields NO head when the conversation's oldest queued row is still backing off", () => {
		const heads = dueHeads(
			[
				selectable({ id: 1, next_attempt_at: 10_000 }),
				selectable({ id: 2, next_attempt_at: 0 }),
			],
			5_000,
		);
		expect(heads).toEqual([]);
	});

	it("does not let one stalled conversation delay another", () => {
		const heads = dueHeads(
			[
				selectable({ id: 1, next_attempt_at: 10_000 }),
				selectable({ id: 2, conversation_id: OTHER }),
			],
			5_000,
		);
		expect(heads.map((r) => r.id)).toEqual([2]);
	});

	it("reports when the queue next has something to do without a trigger", () => {
		const rows = [
			selectable({ id: 1, next_attempt_at: 9_000 }),
			selectable({ id: 2, conversation_id: OTHER, next_attempt_at: 7_000 }),
			// A parked row is never due: un-parking is the user's decision, not the timer's.
			selectable({ id: 3, state: "failed", next_attempt_at: 1_000 }),
		];
		expect(nextDueAt(rows, 5_000)).toBe(7_000);
		expect(nextDueAt([selectable({ next_attempt_at: 0 })], 5_000)).toBeNull();
		expect(nextDueAt([selectable({ state: "failed" })], 0)).toBeNull();
	});
});

describe("the render-order rule, stated once as a value", () => {
	it("puts pending after the highest known seq, and pending among themselves by compose time", () => {
		/*
		 * "acknowledged by `seq`; pending after the highest known `seq`; pending among
		 * themselves by compose time" — ascending `ord`, then ascending `local_created_at`.
		 *
		 * `ord` is `seq ?? Number.MAX_SAFE_INTEGER`, which is Android's `COALESCE(seq,
		 * 9223372036854775807)` with the coalesce materialised into a stored column because
		 * IndexedDB cannot index an expression.
		 */
		const pending = (at: number) => ({
			ord: Number.MAX_SAFE_INTEGER,
			local_created_at: at,
		});
		const acked = (seq: number) => ({ ord: seq, local_created_at: seq * 10 });

		const ordered = [pending(200), acked(3), pending(100), acked(1)].sort(
			compareRenderOrder,
		);
		expect(ordered).toEqual([acked(1), acked(3), pending(100), pending(200)]);
	});
});

// --- the one throw that must not be transient ---------------------------------

vi.mock("../src/protocol/client", async (importOriginal) => ({
	...(await importOriginal<typeof import("../src/protocol/client")>()),
	sendMessage: vi.fn(),
}));
vi.mock("../src/media/upload", async (importOriginal) => ({
	...(await importOriginal<typeof import("../src/media/upload")>()),
	uploadStaged: vi.fn(),
}));

describe("an attempt turns a throw into exactly one outcome event", () => {
	/*
	 * The classifier above is a pure function over a number; this is the wiring that decides
	 * which number it ever sees. Both halves are needed, and the join between them is where
	 * the one genuine exception lives.
	 *
	 * The two collaborators are stubbed and nothing else is: the row, the store and the
	 * reducer are real, so what is proven is the branch rather than a mock's shape.
	 */
	async function outcomeOf(thrown: unknown, over: Partial<QueuedRow> = {}) {
		const client = await import("../src/protocol/client");
		const media = await import("../src/media/upload");
		const { attempt } = await import("../src/outbox/attempt");
		vi.mocked(client.sendMessage).mockRejectedValue(thrown);
		vi.mocked(media.uploadStaged).mockRejectedValue(thrown);
		return attempt(row(over));
	}

	it("parks on a terminal status and backs off on a transient one", async () => {
		const { ApiErrorException } = await import("../src/protocol/client");
		const refusal = (status: number, code: string) =>
			new ApiErrorException(status, { code, message: code });

		expect(await outcomeOf(refusal(422, "validation_failed"))).toMatchObject({
			type: "AttemptRejected",
			reason: "validation_failed",
		});
		expect(await outcomeOf(refusal(429, "rate_limited"))).toMatchObject({
			type: "AttemptFailed",
			reason: "rate_limited",
		});
		expect(await outcomeOf(refusal(503, "server_error"))).toMatchObject({
			type: "AttemptFailed",
			reason: "server_error",
		});
		expect(await outcomeOf(refusal(401, "unauthenticated"))).toMatchObject({
			type: "Unauthenticated",
		});
	});

	it("treats a fetch failure and an abort as transient", async () => {
		expect(await outcomeOf(new TypeError("Failed to fetch"))).toMatchObject({
			type: "AttemptFailed",
			reason: "TypeError",
		});
		expect(
			await outcomeOf(new DOMException("aborted", "AbortError")),
		).toMatchObject({ type: "AttemptFailed", reason: "AbortError" });
	});

	it("treats LOST BYTES as terminal — the one throw that must not back off", async () => {
		/*
		 * The single exception to "every non-API throw is transient", and it is deliberate. A
		 * queued upload whose staged bytes are gone — the tab that prepared them was reloaded —
		 * can never succeed, so a transient classification would be an infinite retry of an
		 * upload that is dead, on the user's data, for ever.
		 */
		const { MediaBytesLostError } = await import("../src/media/upload");
		expect(
			await outcomeOf(new MediaBytesLostError("c-1"), { op: OP.UPLOAD }),
		).toMatchObject({ type: "AttemptRejected", reason: "media_bytes_lost" });
	});

	it("parks an operation kind it does not recognise", async () => {
		// The `default` arm is the extension point, and until an arm exists a kind falls here
		// and PARKS rather than retrying — a coherent failure rather than a hole.
		expect(
			await outcomeOf(new TypeError("x"), { op: "conv.set_folder" }),
		).toEqual({
			type: "AttemptRejected",
			row: row({ op: "conv.set_folder" }),
			reason: "unknown_op_conv.set_folder",
		});
	});
});
