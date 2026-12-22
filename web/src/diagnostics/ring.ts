import type { ProblemReportEntry } from "../protocol/wire";

/**
 * The client's own log, and it is 200 lines long, in memory, and structurally incapable of
 * holding a message.
 */

const CAPACITY = 200;

type Level = "log" | "warn" | "error";

const entries: ProblemReportEntry[] = [];

/**
 * Record one line. The one entrance, whether the caller is {@link install}'s interception or
 * this client's own code.
 *
 * `event` is a caller-supplied label and is truncated rather than trusted: it is the one free
 * string in the payload, and 80 characters is enough for `park:msg.send:http_413` and not
 * enough for a sentence somebody typed.
 */
export function note(level: Level, event: string): void {
	entries.push({
		level,
		event: event.slice(0, 80),
		at: new Date().toISOString(),
	});
	if (entries.length > CAPACITY) entries.splice(0, entries.length - CAPACITY);
}

/** The buffer, oldest first, as the request body wants it. */
export function report(): ProblemReportEntry[] {
	if (entries.length === 0)
		return [
			{ level: "log", event: "problem.report", at: new Date().toISOString() },
		];
	return [...entries];
}

/**
 * Test seam. Nothing in the application calls it: the buffer's whole life is the tab's.
 */
export function reset(): void {
	entries.length = 0;
}

let installed = false;

/**
 * Wrap `console.log`, `console.warn` and `console.error` so their calls are recorded.
 *
 * Called once from `main.tsx`, before the application renders, because a log that starts when
 * the Help page opens has recorded nothing about the failure the reader came to report.
 * Idempotent — a second call would otherwise wrap the wrapper and double every entry.
 *
 * The original function is always called, with the original arguments, first. This is a tap,
 * not a replacement: a developer's console must keep working exactly as it did.
 */
export function install(): void {
	if (installed || typeof console === "undefined") return;
	installed = true;
	for (const level of ["log", "warn", "error"] as const) {
		const original = console[level].bind(console);
		console[level] = (...args: unknown[]) => {
			original(...args);
			note(level, label(args[0]));
		};
	}
}

/**
 * One console argument, reduced to something that cannot carry content.
 *
 * An `Error` gives its `name` and never its `message`: the class of failure is what triage
 * needs and the message is the half that can quote anything. A string is truncated. Anything
 * else — an object, an array, a `Blob` — becomes its `typeof` and is otherwise discarded,
 * which is the rule that makes `console.error("failed", message)` incapable of leaking: only
 * the first argument is looked at, and only when it is one of those two shapes.
 */
function label(value: unknown): string {
	if (value instanceof Error) return value.name;
	if (typeof value === "string") return value;
	return typeof value;
}
