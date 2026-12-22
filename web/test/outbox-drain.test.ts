import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { OP } from "../src/outbox/types";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

/**
 * The drain SHELL, and the one invariant it runs on.
 *
 * `outbox-machine.test.ts` proves the reducer exhaustively and `outbox-store.test.ts` proves
 * the commits against a real IndexedDB — and both of them stub `outbox/drain` away, for good
 * reasons stated in each.
 */

const CID = "91";

const hooks = vi.hoisted(() => ({
	/** What the mocked `attempt` does with the row it is handed. Replaced per case. */
	attempt: async (_row: unknown): Promise<unknown> => ({ type: "Drained" }),
	/**
	 * Runs before every real `runEffects`, so a case can throw at, or hold open, one exact
	 * point in a pass. Replaced per case.
	 */
	beforeEffects: async (
		_effects: readonly { type: string }[],
	): Promise<void> => {},
}));

vi.mock("../src/outbox/attempt", () => ({
	attempt: (row: unknown) => hooks.attempt(row),
}));

/*
 * The real effect handlers, with a seam in front of them. Nothing is stubbed: every case below
 * still writes to the real store through the real handlers, because the failures being
 * reproduced are about ORDER — what has already been reduced when a trigger lands — and a
 * stand-in for the handlers would move the very awaits that make the seam exist.
 */
vi.mock("../src/outbox/effects", async (importOriginal) => {
	const actual = await importOriginal<typeof import("../src/outbox/effects")>();
	return {
		...actual,
		runEffects: async (
			effects: readonly { type: string }[],
			scheduler: Parameters<typeof actual.runEffects>[1],
		) => {
			await hooks.beforeEffects(effects);
			return actual.runEffects(
				effects as Parameters<typeof actual.runEffects>[0],
				scheduler,
			);
		},
	};
});

const { drainOnce, inFlight, stop, wake } = await import("../src/outbox/drain");

/**
 * A queued row that is due now. `id` is supplied rather than generated: the key path is `id`,
 * so IndexedDB takes the value given and advances its generator past it.
 */
async function queueOne(id = 1): Promise<void> {
	const database = await store.db();
	await database.add("outbox", {
		id,
		op: OP.SEND,
		client_id: `c-${id}`,
		conversation_id: CID,
		payload: JSON.stringify({ type: "text", body: "x" }),
		state: "queued",
		attempts: 0,
		next_attempt_at: 0,
		last_error: null,
		created_at: Date.now(),
	});
}

/**
 * Wait for a condition the drainer reaches on its own schedule of microtasks and timers.
 * Bounded, so a wedged queue fails the assertion rather than hanging the run.
 */
async function until(
	predicate: () => boolean,
	budgetMs = 500,
): Promise<boolean> {
	const deadline = Date.now() + budgetMs;
	while (Date.now() < deadline) {
		if (predicate()) return true;
		await new Promise((resolve) => setTimeout(resolve, 5));
	}
	return predicate();
}

/**
 * A transient failure whose backoff lands in the PAST, so the row is due again immediately.
 *
 * The reducer computes `next_attempt_at` as `event.now + delayFor(attempts)` and the event
 * carries its own clock, which is what makes this expressible without a fake timer. Without it
 * every case would have to wait out a real jittered second to see the second attempt, and a
 * case that waits is a case that goes flaky on a loaded machine.
 */
function failedLongAgo(row: unknown) {
	return {
		type: "AttemptFailed",
		row,
		reason: "offline",
		now: Date.now() - 60_000,
	};
}

/**
 * Wait until the drainer is genuinely idle, and fail loudly if it never is.
 *
 * A case does not end when its assertions do. `stop()` clears the schedule timer and resets the
 * module state; it cannot cancel a pass that is mid-await inside IndexedDB. Every case here
 * finishes on an attempt COUNT, which `until` reaches the instant the count is hit — so the
 * pass that produced it is still inside `runPass`'s loop, and `failedLongAgo` keeps its row
 * due. That straggler then outlives its own case: it reads the queue again, finds the next
 * case's row, and calls the hook the next case has just installed.
 */
async function quiesce(): Promise<void> {
	for (let i = 0; i < 200; i += 1) {
		const pass = inFlight();
		if (pass) {
			await pass.catch(() => {});
			continue;
		}
		await new Promise((resolve) => setTimeout(resolve, 0));
		if (!inFlight()) return;
	}
	throw new Error("the drainer never went idle");
}

beforeEach(async () => {
	session.put({ token: "t", userId: "7", deviceId: "d", deviceName: "web" });
	hooks.attempt = async (row) => failedLongAgo(row);
	hooks.beforeEffects = async () => {};
});

afterEach(async () => {
	/*
	 * Join the pass that is still running before anything is reset, because `stop()` does not.
	 *
	 * `stop()` releases the listeners and the timer and resets the state; the pass in flight is
	 * untouched, and this module is a singleton. A case that ends the moment its attempt count
	 * reaches the number it was waiting for leaves the rest of that pass running, and what is
	 * left runs inside the next case: it calls the hooks that case installed in its own
	 * `beforeEach` and consumes the single rejection route 1 arms — so the wedge that case is
	 * about never happens, its `attempt` is called after all, and "the queue stayed deaf" fails
	 * on work that was never its own.
	 */
	hooks.attempt = async (row) => failedLongAgo(row);
	hooks.beforeEffects = async () => {};
	await drainOnce().catch(() => {});
	stop();
	await store.wipe();
	await quiesce();
	session.clear();
	vi.clearAllMocks();
});

describe("the drain shell cannot be left deaf", () => {
	it("sweeps again after a pass that threw", async () => {
		/*
		 * Route 2 — the pass itself rejects.
		 *
		 * `runPass` awaits `expireStale`, `allOutbox` and `runEffects` outside any `try`, so
		 * one store error rejects the whole pass and skips the `Drained` that would have
		 * cleared `draining`.
		 */
		await queueOne();
		const calls: unknown[] = [];
		hooks.attempt = async (row) => {
			calls.push(row);
			if (calls.length === 1) throw new Error("the store went away");
			return failedLongAgo(row);
		};

		await drainOnce().catch(() => {});
		expect(calls).toHaveLength(1);

		wake();
		expect(await until(() => calls.length === 2)).toBe(true);
	});

	it("sweeps again after an effect chain that rejected before the pass began", async () => {
		/*
		 * Route 1 — the chain between the reducer and the pass rejects.
		 *
		 * `apply` sets the state the reducer returned SYNCHRONOUSLY and only calls `drainOnce`
		 * in a `.then`. So when `runEffects` rejects — one aborted IndexedDB transaction during
		 * an offline burst is enough — `draining` has already been set true by the trigger and
		 * the pass that was going to clear it never starts at all.
		 */
		await queueOne();
		const calls: unknown[] = [];
		hooks.attempt = async (row) => {
			calls.push(row);
			return failedLongAgo(row);
		};
		/*
		 * The rejection names the batch this case is ABOUT — the `LoadDueRows` the `wake()`
		 * below emits — rather than whichever call happens to reach the seam first. That is
		 * legibility, not a flake fix: the cross-case straggler that made this case flaky runs
		 * ordinary passes and therefore carries ordinary `LoadDueRows` batches of its own, so
		 * no predicate here could tell one from the other. `afterEach`'s `quiesce()` is what
		 * makes a straggler impossible; this gate is what makes the case's intent readable.
		 */
		let rejectOnce = true;
		hooks.beforeEffects = async (effects) => {
			if (!rejectOnce || !effects.some((each) => each.type === "LoadDueRows"))
				return;
			rejectOnce = false;
			throw new Error("transaction aborted");
		};

		wake();
		expect(await until(() => calls.length === 1, 200)).toBe(false);

		wake();
		expect(await until(() => calls.length === 1)).toBe(true);
	});

	it("serves a trigger that lands in the seam at the end of a pass", async () => {
		await queueOne();
		const calls: unknown[] = [];
		hooks.attempt = async (row) => {
			calls.push(row);
			return failedLongAgo(row);
		};

		let open!: () => void;
		const gate = new Promise<void>((resolve) => {
			open = resolve;
		});
		let seam = false;
		hooks.beforeEffects = async (effects) => {
			if (seam || !effects.some((effect) => effect.type === "CancelScheduled"))
				return;
			seam = true;
			await gate;
		};

		const pass = drainOnce();
		expect(await until(() => seam)).toBe(true);

		// Inside the seam: the trigger a returning network sends, landing on a pass that has
		// finished deciding but has not finished running.
		wake();
		await new Promise((resolve) => setTimeout(resolve, 20));

		open();
		await pass;
		expect(await until(() => calls.length === 2)).toBe(true);
	});
});

it("runs one pass at a time in a tab whose browser has no Web Locks", async () => {
	// With Web Locks the cross-tab lock would queue the second pass as well, and hide whether
	// the tab's own guard is there.
	vi.stubGlobal("navigator", {});
	try {
		await queueOne(1);
		let open = 0;
		let most = 0;
		let release = () => {};
		const held = new Promise<void>((resolve) => {
			release = resolve;
		});
		hooks.attempt = async (row) => {
			open += 1;
			most = Math.max(most, open);
			await held;
			open -= 1;
			return { type: "AttemptRejected", row, reason: "refused" };
		};

		const first = drainOnce();
		expect(await until(() => open === 1)).toBe(true);
		// Another conversation, so nothing but the guard keeps a second pass from sending it.
		const database = await store.db();
		const [row] = await store.allOutbox();
		await database.add("outbox", {
			...(row as store.OutboxRow),
			id: 2,
			client_id: "c-2",
			conversation_id: "92",
		});
		const second = drainOnce();
		await until(() => open === 2, 100);
		release();
		await Promise.all([first, second]);

		expect(most).toBe(1);
		expect((await store.allOutbox()).map((queued) => queued.state)).toEqual([
			"failed",
			"failed",
		]);
	} finally {
		vi.unstubAllGlobals();
	}
});
