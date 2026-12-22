/**
 * The queue's two pure policies — backoff and classification. No IO, no imports, no browser.
 *
 * They live in one file because they are one decision from the queue's point of view: what does
 * this outcome cost, and when may it be tried again.
 */

// --- backoff -----------------------------------------------------------------

export interface Policy {
	baseMs: number;
	factor: number;
	capMs: number;
}

/**
 * AWS full jitter: `uniform(0, min(cap, base · factor^(n-1)))`.
 *
 * Full jitter, not equal jitter and not none: without it every client that lost its connection
 * to a restarting server retries in lockstep and knocks it over again. Equal jitter trades half
 * that benefit for a smoother worst case no user perceives at a 1 s base.
 */
export function delayFor(
	attempt: number,
	policy: Policy = OUTBOX_POLICY,
	random: () => number = Math.random,
): number {
	const n = attempt < 1 ? 1 : attempt;
	const ceiling = Math.min(
		policy.capMs,
		policy.baseMs * policy.factor ** (n - 1),
	);
	return random() * ceiling;
}

/**
 * Base 1 s, factor 2, cap 60 s, and no attempt cap for a transient failure.
 *
 * The cap is 60 s and not five or fifteen minutes because the timer is not the recovery
 * mechanism for a long offline period — the connectivity trigger is. The timer is only
 * "insurance for when the OS never reports that connectivity returned", whose browser form is a
 * tab woken from a suspended laptop where no `online` event ever fires, or a captive-portal
 * exit the browser's own reachability heuristic never notices.
 */
export const OUTBOX_POLICY: Policy = {
	baseMs: 1_000,
	factor: 2,
	capMs: 60_000,
};

// --- classification ----------------------------------------------------------

export type Outcome =
	| { kind: "success" }
	| { kind: "unauthenticated" }
	| { kind: "transient"; reason: string }
	| { kind: "terminal"; reason: string };

/**
 * Classification is by HTTP STATUS, never by `ErrorCode`. The code supplies the reason string
 * that reaches the user and the log, and nothing else — a queue that branched on it would have
 * eighteen paths where it has five, and would acquire a nineteenth every time the server named
 * a new refusal.
 */
export function classify(status: number, code?: string | null): Outcome {
	if (status >= 200 && status <= 299) return { kind: "success" };
	if (status === 401) return { kind: "unauthenticated" };
	if (status === 429) return { kind: "transient", reason: "rate_limited" };
	if (status >= 500) return { kind: "transient", reason: "server_error" };
	if (status >= 400 && status <= 499)
		return { kind: "terminal", reason: code ?? "invalid_request" };
	return { kind: "transient", reason: `unexpected_status_${status}` };
}

/**
 * Every throw that is not an API refusal is transient, and never terminal.
 *
 * This is the browser's form of the Kotlin's *"IO, timeout, DNS, TLS — all transient. Never
 * terminal."* In a browser the whole of that class arrives as two names: a `TypeError` from
 * `fetch` — which is what offline, DNS failure, a TLS error, a refused connection and a CORS
 * rejection all look like, because the fetch specification deliberately refuses to distinguish
 * them — and an `AbortError`/`TimeoutError` `DOMException` from a deadline.
 *
 * Treating any of them as terminal would park a message because the user walked into a lift.
 *
 * @returns the reason string to record, which is the throw's constructor name so a log line
 *  says which of the two it was.
 */
export function transientReason(error: unknown): string {
	if (error instanceof Error) return error.name || error.constructor.name;
	return "unknown_error";
}
