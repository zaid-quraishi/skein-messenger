import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import { ApiErrorException, bytes } from "../protocol/client";
import { endSession } from "../session/runtime";
import { getVersion, subscribe } from "../store/notify";
import * as session from "../store/session";

/**
 * Reading the local store from React.
 *
 * `useSyncExternalStore` over the store's version counter, and nothing else: there is no query
 * library here because there is one thing to know — *the store changed, re-read* — and a
 * library that also does caching, retries and invalidation would be three behaviours this
 * client must not have. Retries in particular: see `protocol/client.ts`.
 *
 * `key` is what identifies the query rather than a dependency array, so the effect's
 * dependencies stay two primitives and there is no spread for a linter to be unsure about.
 */
export function useLiveQuery<T>(
	key: string,
	load: () => Promise<T>,
	initial: T,
): T {
	const version = useSyncExternalStore(subscribe, getVersion, getVersion);
	const [value, setValue] = useState<T>(initial);
	// The latest-loader ref: the effect re-runs on `key` and on `version`, and reads the
	// current closure rather than depending on its identity, which would re-run on every
	// render of every caller that defines the loader inline.
	const loader = useRef(load);
	loader.current = load;

	/*
	 * `key` and `version` are RE-TRIGGERS rather than values the body reads: `key` identifies
	 * the query that the loader closes over, and `version` is the store's change counter. The
	 * exhaustive-dependencies rule models a dependency as "a value used inside the effect",
	 * which this pattern deliberately inverts — removing either would leave every view pinned
	 * to whatever it read on mount, which is the one failure a live query cannot have.
	 */
	// biome-ignore lint/correctness/useExhaustiveDependencies: re-trigger deps; see above.
	useEffect(() => {
		let live = true;
		void loader
			.current()
			.then((next) => {
				if (live) setValue(next);
			})
			.catch(() => {
				// A read of the local store failing is not recoverable by retrying it, and
				// this hook does not own the session. The paint stays at whatever it held.
			});
		return () => {
			live = false;
		};
	}, [key, version]);

	return value;
}

/**
 * The current session, live across tabs.
 *
 * The `storage` event is what makes this cross-tab: the tab that receives `conn.close` clears
 * the credential, and every other tab of this origin observes the removal through this hook
 * and re-renders into the unpaired state.
 */
export function useSession(): session.Session | null {
	return useSyncExternalStore(session.subscribe, session.peek, session.peek);
}

/** Bytes → an object URL, revoked on unmount. */
export function useObjectUrl(
	path: string | null,
	/**
	 * Called once when this fetch fails for a reason other than the session ending — never for
	 * an unmount or a `path` change, which abort the request rather than fail it.
	 * `ui/Media.tsx`'s animated bubble is the one caller that passes it: "a failed original
	 * fetch (a 410 the row has not heard of, a network error) falls back to `/thumb`", and
	 * every other call site is unaffected by adding an optional third-from-last-refactor
	 * parameter nobody else passes.
	 */
	onError?: (status?: number) => void,
): string | null {
	const [url, setUrl] = useState<string | null>(null);
	// The latest callback, read from the effect rather than closed over by it — see
	// `useLiveQuery`'s identical ref for why: an inline arrow at the call site must not re-run
	// this fetch on every render of every caller that defines one.
	const onErrorRef = useRef(onError);
	onErrorRef.current = onError;

	useEffect(() => {
		if (!path) {
			setUrl(null);
			return;
		}
		const controller = new AbortController();
		let objectUrl: string | null = null;
		let live = true;

		void bytes(path, controller.signal)
			.then((blob) => {
				if (!live) return;
				objectUrl = URL.createObjectURL(blob);
				setUrl(objectUrl);
			})
			.catch((error: unknown) => {
				if (error instanceof ApiErrorException && error.isUnauthenticated) {
					void endSession();
					return;
				}
				// Not an abort from the cleanup below: `live` is already false by the time
				// THAT rejection reaches here, so this is a genuine failure of a fetch that is
				// still wanted.
				if (live)
					onErrorRef.current?.(
						error instanceof ApiErrorException ? error.status : undefined,
					);
			});

		return () => {
			live = false;
			controller.abort();
			if (objectUrl) URL.revokeObjectURL(objectUrl);
		};
	}, [path]);

	return url;
}

/**
 * The reader's own motion preference, live: `<img>` cannot be paused once its bytes have
 * arrived, so an animated bubble decides which bytes to fetch from this before it fetches
 * anything, and keeps deciding — a reader who changes the OS setting mid-session (Android's
 * "Remove animations", a desktop's own toggle) gets the new answer on the next render rather
 * than needing a reload.
 */
const REDUCED_MOTION_QUERY = "(prefers-reduced-motion: reduce)";

function reducedMotionQueryList(): MediaQueryList | null {
	return typeof matchMedia === "function"
		? matchMedia(REDUCED_MOTION_QUERY)
		: null;
}

function subscribeReducedMotion(callback: () => void): () => void {
	const list = reducedMotionQueryList();
	if (!list) return () => {};
	// `addEventListener` rather than the deprecated `addListener`: every engine this client
	// supports has carried it for years, and there is no older fallback path left anywhere
	// else in this file to match.
	list.addEventListener("change", callback);
	return () => list.removeEventListener("change", callback);
}

function peekReducedMotion(): boolean {
	return reducedMotionQueryList()?.matches ?? false;
}

export function usePrefersReducedMotion(): boolean {
	return useSyncExternalStore(
		subscribeReducedMotion,
		peekReducedMotion,
		peekReducedMotion,
	);
}

/**
 * An absolute product URL, or a bare storage key, reduced to the path `protocol/client.ts`
 * takes.
 *
 * The server emits avatar and link-preview addresses as its own absolute URLs, and the API
 * client prefixes `/api/v1`, so an absolute address has to lose its origin and that prefix or
 * it would be requested at `/api/v1/https://…`. Anything whose origin is not this one is
 * refused outright and returns null: a link preview's image must come from the product's own
 * address and never from the origin the link names, and this is the last place that can be
 * enforced before a URL reaches an `<img>`.
 */
export function toApiPath(value: string | null | undefined): string | null {
	if (!value) return null;
	if (value.startsWith("/api/v1/")) return value.slice("/api/v1".length);
	if (value.startsWith("/")) return value;
	if (!value.includes("://")) return null;
	try {
		const parsed = new URL(value);
		if (parsed.origin !== globalThis.location?.origin) return null;
		return parsed.pathname.startsWith("/api/v1/")
			? parsed.pathname.slice("/api/v1".length)
			: parsed.pathname;
	} catch {
		return null;
	}
}

/**
 * The longest delay `setTimeout` honours; anything longer fires at once. A mute further off
 * than ~24.8 days — "Always" is the year 2100 — is re-checked at that horizon instead.
 */
const MAX_TIMEOUT = 2 ** 31 - 1;

/**
 * Re-render when the soonest timed mute among `rows` ends.
 *
 * `isMuted` compares `muted_until` against the clock, but only when something renders, so an
 * 8-hour mute kept its 🔕 on a list nobody touched. The phone re-checks when the soonest mute
 * ends; this is the same rule: one timer, for the soonest end still ahead, re-armed on every
 * render. Nothing is written — the stored instant was always right; only the drawing was late.
 */
export function useMuteExpiry(
	rows: ReadonlyArray<{ muted_until: number | null }>,
): void {
	const [, setTick] = useState(0);
	const now = Date.now();
	let soonest: number | null = null;
	for (const row of rows) {
		const until = row.muted_until;
		if (until !== null && until > now && (soonest === null || until < soonest))
			soonest = until;
	}
	useEffect(() => {
		if (soonest === null) return;
		const timer = setTimeout(
			() => setTick((tick) => tick + 1),
			Math.min(soonest - Date.now() + 1, MAX_TIMEOUT),
		);
		return () => clearTimeout(timer);
	}, [soonest]);
}
