import { allOutbox } from "../store/db";
import { attempt } from "./attempt";
import { dueAt, expireStale, runEffects, type Scheduler } from "./effects";
import { dueHeads } from "./heads";
import { reduce } from "./reducer";
import type { OutboxEvent, OutboxState, TriggerEvent } from "./types";
import { initialState } from "./types";

/**
 * The outbox's side effects: when to run a pass, and the pass itself. What a pass decides is in
 * `reducer.ts`, which touches nothing.
 *
 * One drain at a time per origin. Everything that could mean "try now" (coming online, the tab
 * becoming visible, the socket, a new message, a manual retry) calls {@link wake} or
 * {@link trigger}, and nothing else sends for the outbox. There is no queue in memory: every
 * step reads the store again.
 */
const LOCK = "skein.outbox";
const DEFAULT_BUDGET_MS = 30_000;

let state: OutboxState = initialState();
let timer: ReturnType<typeof setTimeout> | null = null;
/** The pass this tab is running, if any. See {@link drainOnce}. */
let running: Promise<void> | null = null;
let listening = false;

/**
 * The one schedule's timer — Android's WorkManager unique work, in the form a browser has.
 */
const scheduler: Scheduler = {
	async ensure(): Promise<void> {
		const at = await dueAt();
		if (at === null) return;
		if (timer) clearTimeout(timer);
		timer = setTimeout(
			() => {
				timer = null;
				wake();
			},
			Math.max(0, at - Date.now()),
		);
	},
	cancel(): void {
		if (timer) clearTimeout(timer);
		timer = null;
	},
};

/**
 * Ask for a flush.
 *
 * Several triggers inside the same second produce one flush, not concurrent duplicate attempts.
 * Android buys that with a conflated `MutableSharedFlow(replay = 1, DROP_OLDEST)`; this buys it
 * with the reducer's `rerunRequested` plus the lock, which is the same conflation with no flow
 * library. A wake arriving mid-pass sets the flag and returns; the `Drained` arm then re-emits
 * `LoadDueRows` and the pass runs once more.
 */
export function wake(): void {
	apply({ type: "Wake" });
}

/**
 * One of the immediate-retry triggers. Each clears the accumulated delay and preserves
 * `attempts` — see the reducer's trigger arm.
 */
export function trigger(event: TriggerEvent): void {
	apply(event);
}

/**
 * Manual retry: the original identifier is reused, never a new one — even for a message the
 * server had in fact stored — `attempts` and `next_attempt_at` are reset, `created_at` is
 * restamped so the 24-hour window restarts from the tap, and `payload` is untouched because
 * the upload key lives in it and reusing it is what makes the retry idempotent rather than a
 * second upload.
 *
 * No `op` filter, deliberately: one tap revives an upload and the send that names its
 * attachment together, in key order, with no second code path — which is why the promotion
 * hazard needs a counterpart on the failure side and none here.
 */
export function retry(clientId: string): void {
	apply({ type: "ManualRetry", clientId });
}

/** Reduce one event, run what it asked for, and start a pass if it asked for rows. */
function apply(event: OutboxEvent): void {
	const transition = reduce(state, event);
	state = transition.state;
	void runEffects(transition.effects, scheduler)
		.then(() => {
			if (transition.effects.some((e) => e.type === "LoadDueRows"))
				return drainOnce();
			return undefined;
		})
		.catch(unwedge);
}

/**
 * Keep one promise: `draining` is true only while a pass is running.
 *
 * A trigger that finds it true only asks for a rerun. So if a pass dies without clearing it, or
 * never starts, every later trigger is swallowed and nothing is sent until the page is
 * reloaded. A rerun that was asked for is started again here; after a plain failure the next
 * trigger does it, or a pass that always throws would spin.
 */
function unwedge(): void {
	if (running) return;
	if (!state.draining && state.inFlight.size === 0) return;
	const again = state.rerunRequested;
	state = {
		...state,
		draining: false,
		rerunRequested: false,
		passAborted: false,
		inFlight: new Set(),
		heads: new Map(),
	};
	if (again) wake();
}

/**
 * Ask for a flush, and serialise this tab's passes.
 *
 * Returns when the pass finishes, so a caller can await quiescence rather than guess at it.
 */
export function drainOnce(budgetMs = DEFAULT_BUDGET_MS): Promise<void> {
	// The lock below elects one tab. This is what keeps one tab from running two passes: a
	// caller that arrives mid-pass gets that pass, and a rerun after it.
	if (running) {
		state = reduce(state, { type: "Wake" }).state;
		return running;
	}
	// Set before the first await, so the `Wake` above can never find `draining` false and ask
	// for a second pass that this one is already going to serve.
	state = { ...state, draining: true, passAborted: false };
	running = withLock(async () => {
		while (await runPass(budgetMs));
	}).finally(() => {
		running = null;
		unwedge();
	});
	return running;
}

/**
 * The pass this tab is running, or `null` when the drainer is idle.
 *
 * This is here for the SUITE, and for a hazard the app does not have. A page has one drainer
 * for its whole lifetime and never needs to know when it is between passes; a test file has one
 * per case, and {@link stop} cannot cancel a pass that is mid-await inside IndexedDB. It clears
 * the timer and resets the state, and the pass goes on looping — reading the queue, finding the
 * next case's row, and attempting it. That case then measures a drain it never asked for, which
 * is a cross-case flake reproducible only in a full run.
 */
export function inFlight(): Promise<void> | null {
	return running;
}

/**
 * One tab drains at a time. The browser releases the lock when the tab holding it dies, so
 * there is no lease and no unload handler.
 *
 * This saves requests; it is not what makes a send happen once. The server deduplicates by
 * client id, so a browser without Web Locks drains anyway.
 */
function withLock<T>(work: () => Promise<T>): Promise<T> {
	const locks = globalThis.navigator?.locks;
	if (!locks) return work();
	return locks.request(LOCK, { mode: "exclusive" }, work) as Promise<T>;
}

/**
 * One drain pass.
 *
 * The queue is read again on every iteration, because an acknowledgement removes a row and a
 * newer edit can rewrite one while the pass runs. The first transient failure ends the pass: it
 * is evidence enough that the network is the problem, and each further row would only time out.
 *
 * @returns whether to sweep again: a trigger arrived meanwhile, or the time ran out with rows
 *  left. The rerun stays inside the lock, so another tab cannot slip in between.
 */
async function runPass(budgetMs: number): Promise<boolean> {
	const deadline = Date.now() + budgetMs;
	await expireStale();
	state = { ...state, draining: true, passAborted: false };

	// Whether the pass stopped because its time was up, rather than because nothing was due or
	// the network failed. Only then are there rows left that nobody will come back for: they
	// are due already, so no timer is armed for them.
	let outOfTime = false;
	while (true) {
		const rows = dueHeads(await allOutbox(), Date.now());
		const loaded = reduce(state, {
			type: "DueRowsLoaded",
			rows,
			now: Date.now(),
		});
		state = loaded.state;
		const attempts = loaded.effects.filter((e) => e.type === "Attempt");
		await runEffects(loaded.effects, scheduler);
		if (attempts.length === 0) break;

		let aborted = false;
		for (const effect of attempts) {
			const outcome = await attempt(effect.row);
			const next = reduce(state, outcome);
			state = next.state;
			await runEffects(next.effects, scheduler);
			if (state.passAborted) {
				aborted = true;
				break;
			}
		}
		if (aborted) break;
		if (Date.now() >= deadline) {
			outOfTime = true;
			break;
		}
	}

	const done = reduce(state, { type: "Drained" });
	state = done.state;
	await runEffects(
		done.effects.filter((e) => e.type !== "LoadDueRows"),
		scheduler,
	);
	return outOfTime || done.effects.some((e) => e.type === "LoadDueRows");
}

/** Wire the browser's triggers and flush. */
export function start(): void {
	if (!listening) {
		listening = true;
		globalThis.addEventListener?.("online", onOnline);
		globalThis.document?.addEventListener("visibilitychange", onVisible);
	}
	trigger({ type: "ProcessStarted" });
}

/**
 * Release the listeners and the timer. For tests and for a teardown that unmounts the app; the
 * lock needs no release, because the browser drops it when the tab does.
 */
export function stop(): void {
	if (listening) {
		listening = false;
		globalThis.removeEventListener?.("online", onOnline);
		globalThis.document?.removeEventListener("visibilitychange", onVisible);
	}
	scheduler.cancel();
	state = initialState();
}

function onOnline(): void {
	trigger({ type: "NetworkValidated" });
}

function onVisible(): void {
	if (globalThis.document?.visibilityState === "visible")
		trigger({ type: "Foregrounded" });
}
