import type { WireStory } from "../../protocol/wire";

/**
 * The viewer's navigation, as arithmetic.
 *
 * "Advance to the next story, then to the next poster, then close" is the only part of the
 * viewer that can be wrong rather than merely ugly, and it is the part a component test reaches
 * through a click, a timer and a paint.
 */

/** Where the viewer is: which reel, and which story inside it. */
export interface Position {
	reel: number;
	index: number;
}

/**
 * The two moves a tap makes. The middle region pauses and is therefore not a move — it changes
 * the CLOCK, not the position, which is why it has no case here.
 */
export type Move = "advance" | "back";

/** The next position, or `null` for "close the viewer". */
export function move(
	counts: readonly number[],
	at: Position,
	action: Move,
): Position | null {
	const last = (counts[at.reel] ?? 0) - 1;
	if (action === "advance") {
		if (at.index < last) return { reel: at.reel, index: at.index + 1 };
		if (at.reel < counts.length - 1) return { reel: at.reel + 1, index: 0 };
		return null;
	}
	if (at.index > 0) return { reel: at.reel, index: at.index - 1 };
	if (at.reel > 0)
		return { reel: at.reel - 1, index: (counts[at.reel - 1] ?? 1) - 1 };
	return at;
}

/**
 * Whether the five-second clock may start — the phone's `ready` gate, for the phone's reason.
 *
 * A text story is ready the moment it is chosen; there is nothing to fetch. An image story is
 * ready only once its bytes have arrived, because the clock is what makes the viewer advance,
 * and a clock that started at selection would march a slow connection through a poster's whole
 * status as a sequence of black frames — each one "shown" for five seconds and none of them
 * ever painted.
 */
export function ready(story: WireStory, image: string | null): boolean {
	return story.kind !== "image" || image !== null;
}

/**
 * The stories this tab has already told the server it saw.
 *
 * Module-level and deliberately not persisted: "per session" is the whole claim. The server's
 * insert is `ON CONFLICT DO NOTHING`, so a reload that writes a second view records nothing
 * new — this set is about not spending a request per re-render and per re-open, not about
 * correctness, and treating it as the latter is how a client ends up believing a view was
 * recorded because it once tried.
 */
const written = new Set<string>();

/**
 * True exactly once per story per session, and never for the reader's own.
 *
 * It marks as it answers, so two effects racing the same story — StrictMode's double mount, or
 * a re-render between the fetch and its resolution — cannot both write. A caller that asked and
 * then decided not to send has spent the story's one chance; that is the right trade for a fact
 * the server folds anyway.
 */
export function shouldWriteView(storyId: string, mine: boolean): boolean {
	if (mine || written.has(storyId)) return false;
	written.add(storyId);
	return true;
}

/**
 * Forget them — called by `session/runtime.ts`'s `endSession`, and by the suite between cases.
 */
export function forgetViews(): void {
	written.clear();
}
