import { type BootPath, bootPath } from "./paths";

/** Reading the two URLs this client reads, exactly once. */
let pending: BootPath | null = null;

/**
 * Read `location.pathname` once and replace the URL with `/app`.
 *
 * The replacement happens for either matched path and deliberately does NOT happen for any
 * other address: an ordinary `/app` load must not have its URL rewritten (the server's
 * fallback serves this client from several paths, and rewriting one the reader deliberately
 * typed would be this client acquiring an opinion about routing). So the two are one branch —
 * a path on the allowlist is consumed and erased together.
 */
export function captureBootPath(): void {
	if (typeof location === "undefined") return;
	const found = bootPath(location.pathname);
	if (found === null) return;
	pending = found;
	// `/app` and not `location.pathname` minus the value: this client is mounted at `/app` and
	// that is the address a reload must land on. Wrapped because a `file://` origin and some
	// sandboxes throw on `replaceState`, and failing to tidy the URL is not a reason to refuse
	// the invitation or the profile the reader followed.
	try {
		history.replaceState(null, "", "/app");
	} catch {
		// The value is already out of the URL's way as far as this client is concerned:
		// nothing below reads the path again.
	}
}

/** What this boot arrived with, or null. Idempotent — see this module's header. */
export function pendingBootPath(): BootPath | null {
	return pending;
}

/** Discard it. Called once the value has become the opened pane's own state. */
export function clearBootPath(): void {
	pending = null;
}
