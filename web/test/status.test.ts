import { beforeEach, describe, expect, it } from "vitest";
import type { WireStory } from "../src/protocol/wire";
import { endSession } from "../src/session/runtime";
import { STORY_PALETTES, storyPalette } from "../src/ui/status/palette";
import {
	forgetViews,
	move,
	type Position,
	ready,
	shouldWriteView,
} from "../src/ui/status/reel";

/**
 * The status surface's decidable parts.
 *
 * Everything here is a pure function, and that is the point of `ui/status/reel.ts` and
 * `ui/status/palette.ts` existing at all: the navigation, the readiness gate, the once-per-
 * session view guard and the palette are the four things about this feature that can be wrong
 * rather than merely ugly, and each is asserted as arithmetic instead of through a click, a
 * timer and a paint.
 */

function story(over: Partial<WireStory> = {}): WireStory {
	return {
		id: 1,
		kind: "text",
		created_at: "2026-09-02T10:00:00Z",
		expires_at: "2026-09-03T10:00:00Z",
		viewed: false,
		...over,
	};
}

describe("the palette is twelve colours addressed by index", () => {
	/*
	 * `PostStory::MAX_PALETTE` is 11 and the server validates nothing else about the value, so
	 * the index space is defined ENTIRELY by this list's length. A thirteenth colour would be
	 * postable from this client and refused by the server; an eleventh would leave two indices
	 * that render as the fallback. Neither shows up anywhere else.
	 */
	it("has exactly twelve, matching the server's 0-11", () => {
		expect(STORY_PALETTES).toHaveLength(12);
	});

	it("keeps Android's order, so an index means one colour on both clients", () => {
		expect(STORY_PALETTES[0]?.background).toBe("#264653");
		expect(STORY_PALETTES[7]?.background).toBe("#7209B7");
		expect(STORY_PALETTES[11]?.background).toBe("#495057");
	});

	it("falls back to the first for an index it does not know", () => {
		// The phone's `getOrElse`, for the phone's reason: the server's bound could outlive
		// this list by one deploy, and a story is rendered rather than refused.
		expect(storyPalette(99)).toBe(STORY_PALETTES[0]);
		expect(storyPalette(null)).toBe(STORY_PALETTES[0]);
	});

	it("pairs every colour with ink it can actually be read in", () => {
		for (const entry of STORY_PALETTES)
			expect(contrast(entry.background, entry.ink)).toBeGreaterThanOrEqual(4.5);
	});
});

describe("the viewer's movement", () => {
	/*
	 * The table. Positions in, positions out, `null` for "close" — every edge of "advance,
	 * then next poster, then close" in one place, which is the whole reason the movement is a
	 * function rather than four `setState` calls in a component.
	 */
	const counts = [2, 1, 3];
	const cases: {
		name: string;
		at: Position;
		action: "advance" | "back";
		next: Position | null;
	}[] = [
		{
			name: "advance inside a reel steps forward",
			at: { reel: 0, index: 0 },
			action: "advance",
			next: { reel: 0, index: 1 },
		},
		{
			name: "advance past a reel's last story opens the next poster at its first",
			at: { reel: 0, index: 1 },
			action: "advance",
			next: { reel: 1, index: 0 },
		},
		{
			name: "advance through a single-story reel moves on at once",
			at: { reel: 1, index: 0 },
			action: "advance",
			next: { reel: 2, index: 0 },
		},
		{
			name: "advance past the LAST poster's last story closes",
			at: { reel: 2, index: 2 },
			action: "advance",
			next: null,
		},
		{
			name: "back inside a reel steps back",
			at: { reel: 2, index: 2 },
			action: "back",
			next: { reel: 2, index: 1 },
		},
		{
			name: "back from a reel's first story lands on the previous poster's LAST",
			at: { reel: 2, index: 0 },
			action: "back",
			next: { reel: 1, index: 0 },
		},
		{
			name: "back from the very first story stays, and never closes",
			at: { reel: 0, index: 0 },
			action: "back",
			next: { reel: 0, index: 0 },
		},
	];

	for (const each of cases)
		it(each.name, () => {
			expect(move(counts, each.at, each.action)).toEqual(each.next);
		});

	it("closes on the last story of a single-reel viewer — My status's own case", () => {
		// Opening My status hands the viewer one reel, so its last advance has nowhere to go
		// but out. This is the phone's entire viewer, and the browser's when the reader opens
		// their own.
		expect(move([1], { reel: 0, index: 0 }, "advance")).toBeNull();
	});
});

describe("the ready gate", () => {
	it("is open at once for a text story, which has nothing to fetch", () => {
		expect(ready(story({ kind: "text" }), null)).toBe(true);
	});

	it("is shut for an image story until its bytes arrive", () => {
		expect(ready(story({ kind: "image" }), null)).toBe(false);
		expect(ready(story({ kind: "image" }), "blob:x")).toBe(true);
	});
});

describe("a view is written once per story per session", () => {
	beforeEach(forgetViews);

	it("answers once for a peer's story and never again", () => {
		expect(shouldWriteView("31", false)).toBe(true);
		expect(shouldWriteView("31", false)).toBe(false);
		// A different story is a different fact.
		expect(shouldWriteView("32", false)).toBe(true);
	});

	it("never writes for the reader's own", () => {
		// `StoryController::view` no-ops on the poster's own story, so a request whose only
		// possible outcome is a no-op is one this client should not make.
		expect(shouldWriteView("31", true)).toBe(false);
		// And asking about it as mine must not consume the peer case's one chance — a story
		// cannot be both, but the guard must not silently couple the two answers.
		expect(shouldWriteView("31", false)).toBe(true);
	});

	it("marks as it answers, so two racing effects cannot both write", () => {
		// StrictMode mounts every effect twice. The guard has to be a test-and-set rather than
		// a test followed by a set at the call site, or the double mount sends two requests.
		const answers = [
			shouldWriteView("40", false),
			shouldWriteView("40", false),
		];
		expect(answers.filter(Boolean)).toHaveLength(1);
	});

	it("is forgotten when the session ends, so the next account writes its own views", async () => {
		/* The set is keyed by story id and lives for the TAB. */
		expect(shouldWriteView("31", false)).toBe(true);

		await endSession();

		expect(shouldWriteView("31", false)).toBe(true);
	});
});

/**
 * WCAG 2.x relative luminance and contrast ratio, over `#rrggbb`. Twelve lines rather than a
 * dependency: it is one formula, it is used by one assertion, and a colour library would be
 * bought to compute it.
 */
function contrast(a: string, b: string): number {
	const light = Math.max(luminance(a), luminance(b));
	const dark = Math.min(luminance(a), luminance(b));
	return (light + 0.05) / (dark + 0.05);
}

function luminance(hex: string): number {
	const channels = [1, 3, 5].map((at) => {
		const value = Number.parseInt(hex.slice(at, at + 2), 16) / 255;
		return value <= 0.03928 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
	});
	return (
		0.2126 * (channels[0] as number) +
		0.7152 * (channels[1] as number) +
		0.0722 * (channels[2] as number)
	);
}
