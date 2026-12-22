import type { TurnCredentials } from "../protocol/client";

/** "Protect my IP in calls" — the device-local setting, and the one decision it makes. */

/**
 * One key, and a bare flag rather than the JSON object `skein.notify` holds: there is one
 * setting, so a shape to hold it would be ceremony. Absent means off, which is the default and
 * the fail-safe direction for a value that can be unreadable.
 */
const KEY = "skein.calls.relay";
const ON = "on";

/**
 * What this page was told, for the browser that cannot write it down.
 *
 * Storage stays the authority whenever it answers, so this is consulted only when reading it
 * throws — there is no value here shadowing a key another tab just changed.
 */
let unpersisted = false;

/** Whether every call from this browser must go through the relay. */
export function forceRelay(): boolean {
	try {
		const storage = globalThis.localStorage;
		if (storage) return storage.getItem(KEY) === ON;
	} catch {
		// Storage blocked outright — a browser configured to refuse site data throws on the
		// property itself. Off is still the honest answer for a setting nobody has touched
		// here: the call proceeds as it did before the setting existed rather than failing for
		// a preference nobody can see.
	}
	return unpersisted;
}

export function setForceRelay(on: boolean): void {
	// Assigned BEFORE the write and unconditionally, because the write is the part that
	// throws: a mirror set afterwards would be skipped in exactly the case it exists for.
	unpersisted = on;
	try {
		if (on) globalThis.localStorage?.setItem(KEY, ON);
		else globalThis.localStorage?.removeItem(KEY);
	} catch {
		// See forceRelay. A preference that cannot be persisted is still applied for this
		// page's life, which is better than a switch that refuses to move — and that sentence
		// is only true because of the line above.
	}
}

/**
 * Thrown by {@link iceConfiguration} when the setting is on and no relay can be reached.
 *
 * A class rather than a flag on the result, because the call site is `rtc.ts`'s `openSession`
 * and it already throws for the other setup failure — a refused microphone — into one `catch`
 * in `call/index.ts`. That `catch` needs to tell the two apart: a refused microphone leaves
 * the surface quietly, and this one has a sentence to show.
 */
export class RelayUnavailableError extends Error {
	constructor() {
		super("relay required by preference but unavailable");
		this.name = "RelayUnavailableError";
	}
}

/** A relay, as opposed to a STUN server — the URI half of {@link hasUsableRelay}. */
function isRelay(uri: string): boolean {
	return /^turns?:/i.test(uri);
}

/**
 * A relay this browser can actually ALLOCATE on: a `turn:`/`turns:` URI and the credentials to
 * open a channel there.
 *
 * The credential half is not belt-and-braces, and leaving it out is what this function was
 * added to fix.
 */
function hasUsableRelay(ice: TurnCredentials | null): boolean {
	return (
		!!ice &&
		nonBlank(ice.username) &&
		nonBlank(ice.credential) &&
		urisOf(ice).some(isRelay)
	);
}

/*
 * `json<T>()` in `protocol/client.ts` is an unchecked cast, so `TurnCredentials` describes what
 * the endpoint is supposed to send and nothing verifies that it did.
 */
function nonBlank(value: unknown): boolean {
	return typeof value === "string" && value.trim() !== "";
}

function urisOf(ice: TurnCredentials | null): string[] {
	if (!ice || !Array.isArray(ice.uris)) return [];
	return ice.uris.filter((uri): uri is string => typeof uri === "string");
}

/**
 * The peer configuration for one call — the whole of this feature's decision, pure so that it
 * can be walked in a test against no browser and no camera.
 *
 * `ice` is null when the credential fetch failed, which is `rtc.ts`'s existing `.catch(() =>
 * null)`: a 503 while coturn is undeployed means host candidates only, and with the setting
 * OFF that is unchanged behaviour. With it ON, anything {@link hasUsableRelay} refuses — a
 * failed fetch, a STUN-only answer, a relay with no credentials — is the relay being
 * unavailable, and there is no configuration to answer with.
 */
export function iceConfiguration(
	ice: TurnCredentials | null,
	relayOnly: boolean,
): RTCConfiguration {
	const servers: RTCIceServer[] = urisOf(ice).map((uri) =>
		isRelay(uri) && ice
			? { urls: uri, username: ice.username, credential: ice.credential }
			: { urls: uri },
	);
	if (!relayOnly) return { iceServers: servers };
	if (!hasUsableRelay(ice)) throw new RelayUnavailableError();
	return { iceServers: servers, iceTransportPolicy: "relay" };
}
