// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { WireStory } from "../src/protocol/wire";
import { forgetViews } from "../src/ui/status/reel";
import { type Reel, StoryViewer } from "../src/ui/status/Viewer";

/**
 * The session, seeded before ANY import runs — `store/session.ts` reads `localStorage` once at
 * module scope, so a `beforeEach` would be too late.
 */
vi.hoisted(() => {
	globalThis.localStorage?.setItem(
		"skein.session",
		JSON.stringify({
			token: "t",
			userId: "7",
			deviceId: "d1",
			deviceName: "this browser",
		}),
	);
});

function story(id: number, body: string, over: Partial<WireStory> = {}) {
	return {
		id,
		kind: "text",
		body,
		palette: 0,
		created_at: "2026-09-02T10:00:00Z",
		expires_at: "2026-09-03T10:00:00Z",
		viewed: false,
		...over,
	} satisfies WireStory;
}

function peerReel(...stories: WireStory[]): Reel {
	return { title: "Zubin", stories, mine: false };
}

function ownReel(...stories: WireStory[]): Reel {
	return { title: "My status", stories, mine: true };
}

/**
 * Every request this surface makes, in order, so an assertion can name the one that matters.
 */
let calls: { url: string; method: string }[] = [];
/**
 * Requests parked until a test resolves them — how "the answer arrives late" is written.
 */
let parked: Map<string, (value: Response) => void>;
let park: Set<string>;

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	vi.useFakeTimers();
	forgetViews();
	calls = [];
	parked = new Map();
	park = new Set();
	container = document.createElement("div");
	document.body.append(container);

	globalThis.fetch = ((input: RequestInfo | URL, init?: RequestInit) => {
		const url = String(input);
		const method = init?.method ?? "GET";
		calls.push({ url, method });
		const key = `${method} ${url}`;
		if (park.has(key))
			return new Promise<Response>((resolve) => parked.set(key, resolve));
		return Promise.resolve(new Response(null, { status: 204 }));
	}) as unknown as typeof fetch;
});

afterEach(() => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	vi.useRealTimers();
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
	await settle();
}

/**
 * Let every already-resolved promise land. `setTimeout(0)` is unavailable here — the timers
 * are fake and the clock is the thing under test — so the microtask queue is drained by hand.
 */
async function settle(): Promise<void> {
	await act(async () => {
		await Promise.resolve();
		await Promise.resolve();
		await Promise.resolve();
	});
}

async function tick(ms: number): Promise<void> {
	await act(async () => {
		vi.advanceTimersByTime(ms);
	});
	await settle();
}

function shown(): string {
	return container.querySelector(".status-text")?.textContent ?? "";
}

function button(name: string): HTMLButtonElement {
	const found = [...container.querySelectorAll("button")].find(
		(node) =>
			node.textContent?.trim() === name ||
			node.getAttribute("aria-label") === name,
	);
	if (!found) throw new Error(`no button named ${name}`);
	return found as HTMLButtonElement;
}

async function click(name: string): Promise<void> {
	await act(async () => {
		button(name).click();
	});
	await settle();
}

describe("the five-second clock", () => {
	it("re-arms for EVERY story, not just the first", async () => {
		/*
		 * The regression this exists for: the timeout keyed on the boolean `running` alone.
		 * Two ready stories in a row leave `running` true across the move, so the effect never
		 * re-runs, no second timeout is ever set, and the viewer sits on story two for as long
		 * as the reader leaves it there — never advancing, never closing. `move()` is correct
		 * throughout; nothing calls it.
		 */
		const onClose = vi.fn();
		await render(
			<StoryViewer
				reels={[peerReel(story(1, "one"), story(2, "two"), story(3, "three"))]}
				start={0}
				onClose={onClose}
			/>,
		);

		expect(shown()).toBe("one");
		await tick(5_000);
		expect(shown()).toBe("two");
		await tick(5_000);
		expect(shown()).toBe("three");
		await tick(5_000);
		// The last story of the last reel: the advance has nowhere to go but out.
		expect(onClose).toHaveBeenCalledTimes(1);
	});
});

describe("the delete confirmation", () => {
	it("stops the clock while it is open, and deletes the story it was opened ON", async () => {
		/*
		 * A confirmation over a running clock is how the wrong thing gets deleted: the poster
		 * reads the question, the viewer advances underneath it, and Confirm now names a story
		 * they never asked to remove. Two independent guards are asserted here — the clock
		 * stops, and the confirmation is keyed to an identity rather than to a boolean —
		 * because either one alone leaves a way in.
		 */
		const onClose = vi.fn();
		await render(
			<StoryViewer
				reels={[ownReel(story(11, "first"), story(12, "second"))]}
				start={0}
				onClose={onClose}
			/>,
		);

		await click("Delete");
		await tick(20_000);

		// Four clock-lengths later, still the story the poster armed the confirmation on.
		expect(shown()).toBe("first");

		await click("Confirm");

		expect(calls.filter((each) => each.method === "DELETE")).toEqual([
			{ url: "/api/v1/stories/11", method: "DELETE" },
		]);
	});

	it("dies with the story it was opened on when the reel changes underneath", async () => {
		/*
		 * The clock is not the only thing that can move a viewer. A snapshot refreshed under
		 * an open viewer is shorter when a story has expired or was deleted from another
		 * device — and the strip fires exactly that refresh on the way IN to My status. A
		 * confirmation held as a boolean in the button survives that and now names whatever
		 * story took the position; keyed to the story's identity it simply is not armed any
		 * more.
		 */
		const onClose = vi.fn();
		const view = (stories: WireStory[]) => (
			<StoryViewer reels={[ownReel(...stories)]} start={0} onClose={onClose} />
		);
		await render(view([story(11, "first"), story(12, "second")]));

		await click("Delete");
		expect(shown()).toBe("first");

		await act(async () => {
			root?.render(view([story(12, "second")]));
		});
		await settle();

		expect(shown()).toBe("second");
		expect(() => button("Confirm")).toThrow();
	});

	it("waits for the DELETE before letting the strip re-read the snapshot", async () => {
		/*
		 * `onClose` is what makes the strip re-fetch `GET /stories`. Fired in the same tick as
		 * the DELETE, the read wins often enough to matter and hands back the story being
		 * removed: the ring stays, the viewer it opens 404s straight back out, and nothing
		 * re-reads until the poster acts again. "Delete did nothing", from a delete that
		 * worked.
		 */
		park.add("DELETE /api/v1/stories/11");
		const onClose = vi.fn();
		await render(
			<StoryViewer
				reels={[ownReel(story(11, "first"))]}
				start={0}
				onClose={onClose}
			/>,
		);

		await click("Delete");
		await click("Confirm");

		expect(calls.some((each) => each.method === "DELETE")).toBe(true);
		expect(onClose).not.toHaveBeenCalled();

		await act(async () => {
			parked.get("DELETE /api/v1/stories/11")?.(
				new Response(null, { status: 204 }),
			);
		});
		await settle();

		expect(onClose).toHaveBeenCalledTimes(1);
	});
});

describe("a 404 on the view write", () => {
	it("does not move a reader who has already moved", async () => {
		/*
		 * The write is fired when a story fronts and the answer can arrive whenever. A 404 is
		 * "gone, or never yours", which advances — but advancing from the reader's CURRENT
		 * position skips a story that is perfectly fine, and from the last one closes the
		 * viewer under them. The refusal is about the story it was issued for, so it may only
		 * move a reader still standing there.
		 */
		park.add("POST /api/v1/stories/1/view");
		const onClose = vi.fn();
		await render(
			<StoryViewer
				reels={[peerReel(story(1, "one"), story(2, "two"), story(3, "three"))]}
				start={0}
				onClose={onClose}
			/>,
		);

		// The reader moves on by hand before the answer lands.
		await click("Next status");
		expect(shown()).toBe("two");

		await act(async () => {
			parked.get("POST /api/v1/stories/1/view")?.(
				new Response(JSON.stringify({ error: { code: "not_found" } }), {
					status: 404,
				}),
			);
		});
		await settle();

		// Still on the story the reader chose. A stale advance would show "three".
		expect(shown()).toBe("two");
		expect(onClose).not.toHaveBeenCalled();
	});
});

describe("the reader's own reel", () => {
	it("offers a way to post another status", async () => {
		/*
		 * The strip's `+` badge is gone the moment `mine` is non-empty, so without this
		 * control a browser user who has posted once cannot post again until the story expires
		 * a day later — while the same account on the phone taps `+` and posts. This is the
		 * phone's `onCompose`, and the viewer is where the phone puts it.
		 */
		const onCompose = vi.fn();
		await render(
			<StoryViewer
				reels={[ownReel(story(11, "first"))]}
				start={0}
				onClose={vi.fn()}
				onCompose={onCompose}
			/>,
		);

		await click("New status");
		expect(onCompose).toHaveBeenCalledTimes(1);
	});

	it("runs the same five-second clock a peer's does, so this door times out", async () => {
		/*
		 * The reader's own reel is NOT privileged: `running` carries no `mine` term, and a
		 * single-story reel has nowhere to advance to, so the advance closes the viewer
		 * outright.
		 */
		const onClose = vi.fn();
		await render(
			<StoryViewer
				reels={[ownReel(story(11, "first"))]}
				start={0}
				onClose={onClose}
				onCompose={vi.fn()}
			/>,
		);

		expect(() => button("New status")).not.toThrow();
		expect(onClose).not.toHaveBeenCalled();

		await tick(5_000);
		expect(onClose).toHaveBeenCalledTimes(1);
	});

	it("offers it on the reader's own reel only", async () => {
		// A peer's chrome has no compose control, no view count and no Delete: `onCompose` is
		// only handed down for `mine`, and the button hangs off the same flag.
		await render(
			<StoryViewer
				reels={[peerReel(story(1, "one"))]}
				start={0}
				onClose={vi.fn()}
				onCompose={vi.fn()}
			/>,
		);

		expect(() => button("New status")).toThrow();
	});
});
