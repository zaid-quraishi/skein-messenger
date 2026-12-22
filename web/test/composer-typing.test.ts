import { describe, expect, it } from "vitest";
import { composingNow } from "../src/ui/Composer";

/**
 * The typing signal's one decision, as a pure function.
 *
 * The composer reads `loadDraft(cid)` into the field on entry. A signal keyed on the text alone
 * therefore fires on the first render after opening a conversation that was half typed into
 * yesterday: `watchTyping(cid, true)` posts "typing…" to the peer about a composer nobody is
 * composing in, and re-posts it every six seconds for as long as the tab stays open — spending
 * a per-user send budget on a claim that is not true. Seeding a field is not typing in it. Nor
 * is loading an edit target's body into it, nor moving the caret, nor selecting a word in order
 * to press B on it.
 */
describe("a seeded draft is not composition in progress", () => {
	it("stays silent for a draft the user has not touched", () => {
		expect(composingNow("half a sentence", null, "c-1")).toBe(false);
	});

	it("speaks once the user has changed the text in this conversation", () => {
		expect(composingNow("half a sentence!", "c-1", "c-1")).toBe(true);
	});

	it("stays silent in a conversation the user has not typed in yet", () => {
		// Switching conversations: the field is about to be seeded with c-2's draft while the
		// state still remembers c-1. A boolean would read true for that render and post typing
		// to the wrong peer — the same bug, one frame narrower.
		expect(composingNow("c-2's stored draft", "c-1", "c-2")).toBe(false);
	});

	it("falls silent when the composer empties, which is what clears the peer's indicator", () => {
		expect(composingNow("", "c-1", "c-1")).toBe(false);
		expect(composingNow("  \n ", "c-1", "c-1")).toBe(false);
	});
});
