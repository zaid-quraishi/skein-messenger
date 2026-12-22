/**
 * Where the credential lives, and what it costs.
 *
 * The session token lives in the browser alongside the message store, and an XSS in this client
 * is a full session compromise.
 */

/** One key, so `clear()` cannot half-forget a session. */
const KEY = "skein.session";

/**
 * Everything the client needs to be a device: the credential, and the two ids the socket
 * subscribes with. `deviceName` is the name this browser proposed at establishment, echoed
 * back by the server's own device record at collection.
 */
export interface Session {
	token: string;
	userId: string;
	deviceId: string;
	deviceName: string | null;
}

function parse(raw: string | null): Session | null {
	if (!raw) return null;
	try {
		const value = JSON.parse(raw) as Partial<Session>;
		if (
			typeof value.token !== "string" ||
			typeof value.userId !== "string" ||
			typeof value.deviceId !== "string"
		) {
			return null;
		}
		return {
			token: value.token,
			userId: value.userId,
			deviceId: value.deviceId,
			deviceName:
				typeof value.deviceName === "string" ? value.deviceName : null,
		};
	} catch {
		// A half-written or hand-edited value is no session. Returning null puts the client in
		// the unpaired state, which is recoverable; throwing at module scope would make the
		// application unbootable until the user found devtools.
		return null;
	}
}

let current: Session | null = parse(readRaw());

function readRaw(): string | null {
	try {
		return globalThis.localStorage?.getItem(KEY) ?? null;
	} catch {
		// Storage can throw outright in a browser configured to block it. A client that cannot
		// persist a session is still a client that can pair and run until the tab closes,
		// which is strictly better than a blank page.
		return null;
	}
}

const listeners = new Set<() => void>();

function notify(): void {
	for (const listener of listeners) listener();
}

export function peek(): Session | null {
	return current;
}

/** The session being signed out, from the start of the sign-out until the next `put`. */
let ended: Session | null = null;

/**
 * Mark the held session as over. Called first in a sign-out, before the store is deleted:
 * the credential itself is only cleared at the end, so without this mark everything that
 * runs in between would still see a session.
 */
export function end(): void {
	ended = current;
}

/** Whether this is still the session this browser is signed in as. */
export function isLive(session: Session | null): boolean {
	return (
		session !== null &&
		session.token === current?.token &&
		session.token !== ended?.token
	);
}

export function put(session: Session): void {
	current = session;
	ended = null;
	try {
		globalThis.localStorage?.setItem(KEY, JSON.stringify(session));
	} catch {
		// See readRaw: an in-memory session is still a session.
	}
	notify();
}

/**
 * Forget the credential. The local store is discarded separately and always alongside
 * this — see `endSession` in `session/runtime.ts`, which is the only correct way to end
 * a session, because a revoked session must not leave the account's history readable in the
 * browser.
 */
export function clear(): void {
	current = null;
	try {
		globalThis.localStorage?.removeItem(KEY);
	} catch {
		// See readRaw.
	}
	notify();
}

/**
 * Subscribe to session changes, from this tab and from every other tab of this origin.
 *
 * The `storage` event is the cross-tab half and it is why revocation needs no coordination
 * protocol: the tab that receives `conn.close` clears the key, and every other tab observes
 * the removal and re-renders into the unpaired state. The event does NOT fire in the tab that
 * made the change, which is what {@link notify} covers.
 *
 * Shaped for `useSyncExternalStore`: returns its own unsubscribe.
 */
export function subscribe(listener: () => void): () => void {
	listeners.add(listener);
	const onStorage = (event: StorageEvent) => {
		if (event.key !== null && event.key !== KEY) return;
		current = parse(readRaw());
		listener();
	};
	globalThis.addEventListener?.("storage", onStorage);
	return () => {
		listeners.delete(listener);
		globalThis.removeEventListener?.("storage", onStorage);
	};
}
