/**
 * The typing indicator's local state.
 *
 * A typing signal has a fifteen-second life and describes a moment. Persisting it would survive
 * a reload and pin `typing…` on a peer who closed their laptop an hour ago, which is the
 * failure this expiry exists to prevent — so it lives here, in memory, and is lost with the
 * tab, which is exactly right for a fact whose whole meaning is "right now".
 */

import { bump } from "../store/notify";

export const TYPING_TIMEOUT_MS = 15_000;

interface Signal {
	userId: string;
	at: number;
}

const signals = new Map<string, Signal>();

/**
 * Apply a `typing` frame. `on: false` clears immediately rather than waiting out the timeout —
 * a peer who emptied their composer said so, and the timeout is for the case where nobody said
 * anything.
 */
export function noteTyping(cid: string, userId: string, on: boolean): void {
	if (on) signals.set(cid, { userId, at: Date.now() });
	else signals.delete(cid);
	bump();
}

/**
 * Who is typing in this conversation right now, or null. Expiry is evaluated on read rather
 * than on a timer: there is nothing to schedule, nothing to cancel, and no way for a stale
 * entry to outlive its window by being missed.
 */
export function typingUser(
	cid: string,
	now: number = Date.now(),
): string | null {
	const signal = signals.get(cid);
	if (!signal) return null;
	if (now - signal.at >= TYPING_TIMEOUT_MS) {
		signals.delete(cid);
		return null;
	}
	return signal.userId;
}

/**
 * Milliseconds of life left in a signal stamped at `at`. Zero or less means it has already
 * expired and the indicator clears immediately.
 */
export function typingRemainingMs(at: number, now: number): number {
	return TYPING_TIMEOUT_MS - (now - at);
}

/** Dropped with the session, like everything else that describes it. */
export function clearTyping(): void {
	signals.clear();
}
