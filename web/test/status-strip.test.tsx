// @vitest-environment happy-dom

import { readFileSync } from "node:fs";
import path from "node:path";
import type { ReactElement } from "react";
import { act, useState } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { t } from "../src/i18n";
import type { StoriesResponse } from "../src/protocol/wire";
import { StatusStrip } from "../src/ui/status/Strip";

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

const SNAPSHOT: StoriesResponse = {
	mine: [],
	peers: [
		{
			// Newest poster first, which is the SERVER's order — and deliberately not
			// alphabetical, so a client-side sort by name would move it.
			user: {
				id: "9",
				username: "zubin",
				display_name: "Zubin",
				avatar_url: null,
			},
			stories: [
				{
					id: 31,
					kind: "text",
					body: "one",
					palette: 3,
					created_at: "2026-09-02T12:00:00Z",
					expires_at: "2026-09-03T12:00:00Z",
					viewed: true,
				},
				{
					id: 32,
					kind: "text",
					body: "two",
					palette: 4,
					created_at: "2026-09-02T12:05:00Z",
					expires_at: "2026-09-03T12:05:00Z",
					viewed: false,
				},
			],
		},
		{
			user: {
				id: "4",
				username: "asha",
				display_name: "Asha",
				avatar_url: null,
			},
			stories: [
				{
					id: 30,
					kind: "image",
					width: 800,
					height: 600,
					created_at: "2026-09-02T09:00:00Z",
					expires_at: "2026-09-03T09:00:00Z",
					viewed: true,
				},
			],
		},
	],
};

/**
 * One peer, one PHOTO story — the kind whose bytes are fetched, which is what the re-render
 * case below counts.
 */
const SNAPSHOT_PHOTO: StoriesResponse = {
	mine: [],
	peers: [
		{
			user: {
				id: "9",
				username: "zubin",
				display_name: "Zubin",
				avatar_url: null,
			},
			stories: [
				{
					id: 30,
					kind: "image",
					width: 800,
					height: 600,
					created_at: "2026-09-02T12:00:00Z",
					expires_at: "2026-09-03T12:00:00Z",
					viewed: false,
				},
			],
		},
	],
};

/** One story of the reader's OWN — the state in which the `+` badge is gone. */
const SNAPSHOT_MINE: StoriesResponse = {
	mine: [
		{
			id: 44,
			kind: "text",
			body: "mine",
			palette: 0,
			created_at: "2026-09-02T08:00:00Z",
			expires_at: "2026-09-03T08:00:00Z",
			viewed: true,
			view_count: 2,
		},
	],
	peers: [],
};

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

function answer(body: unknown, status = 200): Response {
	return new Response(JSON.stringify(body), { status });
}

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	container = document.createElement("div");
	document.body.append(container);
});

afterEach(() => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
	// The snapshot lands a macrotask later; without this the assertions race the fetch.
	await act(async () => {
		await new Promise((resolve) => setTimeout(resolve, 0));
	});
}

function labels(): string[] {
	return [...container.querySelectorAll(".status-cell-label")].map(
		(node) => node.textContent ?? "",
	);
}

describe("the status strip renders the snapshot and no opinion of its own", () => {
	it("keeps the server's poster order and rings by the server's viewed flags", async () => {
		globalThis.fetch = (() =>
			Promise.resolve(answer(SNAPSHOT))) as unknown as typeof fetch;

		await render(<StatusStrip />);

		// My status first, then the posters exactly as they arrived.
		expect(labels()).toEqual(["My status", "Zubin", "Asha"]);

		const rings = [...container.querySelectorAll(".status-ring")];
		// Zubin has an unviewed story among two; Asha's only story is viewed. A component that
		// asked "has this tab opened it" instead of reading the flag would ring both.
		expect(rings[1]?.className).toContain("status-ring-unviewed");
		expect(rings[2]?.className).toContain("status-ring-viewed");
	});

	it("carries the + while the reader has posted nothing, and never draws an empty row", async () => {
		globalThis.fetch = (() =>
			Promise.resolve(
				answer({ mine: [], peers: [] }),
			)) as unknown as typeof fetch;

		await render(<StatusStrip />);

		// One LABELLED cell, and it is the post affordance: posting has to be discoverable,
		// and a strip of nothing else is chrome. This is the phone's behaviour exactly. The
		// compose door beside it carries no label, because the labels in this row name people.
		expect(labels()).toEqual(["My status"]);
		expect(container.querySelectorAll(".status-plus")).toHaveLength(1);
		expect(container.querySelectorAll("button.status-add-cell")).toHaveLength(
			1,
		);
	});

	it("drops the + once the reader has a live story of their own", async () => {
		globalThis.fetch = (() =>
			Promise.resolve(
				answer({
					mine: [
						{
							id: 44,
							kind: "text",
							body: "mine",
							palette: 0,
							created_at: "2026-09-02T08:00:00Z",
							expires_at: "2026-09-03T08:00:00Z",
							viewed: true,
							view_count: 2,
						},
					],
					peers: [],
				}),
			)) as unknown as typeof fetch;

		await render(<StatusStrip />);

		expect(container.querySelectorAll(".status-plus")).toHaveLength(0);
	});

	it("leaves the strip as it was when the snapshot cannot be read", async () => {
		/*
		 * A failed read raises nothing and retries nothing. Retrying on a timer is how a
		 * browser client spends the client-error budget that revokes its own device, and a
		 * banner over a status strip would announce a failure about content the reader never
		 * asked for. The `+` survives, so posting still works with the network down to the
		 * story routes.
		 */
		globalThis.fetch = (() =>
			Promise.resolve(
				answer({ error: { code: "server_error" } }, 500),
			)) as unknown as typeof fetch;

		await render(<StatusStrip />);

		expect(labels()).toEqual(["My status"]);
	});

	it("names a deleted poster by the tombstone, cell label and monogram both", async () => {
		globalThis.fetch = (() =>
			Promise.resolve(
				answer({
					mine: [],
					peers: [
						{
							user: {
								id: "9",
								username: null,
								display_name: null,
								avatar_url: null,
								deleted: true,
							},
							stories: SNAPSHOT.peers?.[0]?.stories ?? [],
						},
					],
				}),
			)) as unknown as typeof fetch;

		await render(<StatusStrip />);

		expect(labels()).toEqual(["My status", t("deleted_account")]);
		// The SECOND `.status-cell` — the first is "My status", whose own avatar is a real
		// initial ("M") and not this case's subject.
		const cells = container.querySelectorAll(".status-cell .avatar-fallback");
		expect(cells[1]?.textContent).toBe("?");
	});
});

/**
 * A stand-in for `ChatList`: something that re-renders the strip without changing anything the
 * strip reads. The real one does this on every write to the conversation or user store — an
 * arriving message, a receipt, a presence change.
 */
function Host() {
	const [n, setN] = useState(0);
	return (
		<>
			<button type="button" className="host-bump" onClick={() => setN(n + 1)}>
				{n}
			</button>
			<StatusStrip />
		</>
	);
}

describe("the strip's handlers survive its parent re-rendering", () => {
	it("does not re-fetch an open story's bytes when the chat list re-renders", async () => {
		/*
		 * The defect this exists for is invisible in the strip and fatal in the viewer. The
		 * handlers passed down to `StoryViewer` decide the identity of its `go`, `go` is a
		 * dependency of the effect that fetches the picture, and a fresh arrow per render
		 * therefore aborts the in-flight request, blanks the frame and restarts the five-second
		 * clock — on every arriving message. On a slow link, where the store bumps faster than
		 * the image, the photograph never finishes and the viewer hangs on black with no timer
		 * to move it, which is exactly what the `ready` gate exists to prevent.
		 */
		let bytesFetched = 0;
		globalThis.fetch = ((input: RequestInfo | URL) => {
			const url = String(input);
			if (url.endsWith("/file")) {
				bytesFetched += 1;
				return Promise.resolve(new Response(new Blob(["jpeg"])));
			}
			if (url.endsWith("/view"))
				return Promise.resolve(new Response(null, { status: 204 }));
			return Promise.resolve(answer(SNAPSHOT_PHOTO));
		}) as unknown as typeof fetch;

		await render(<Host />);

		// The peer's cell — My status is always first — opens the viewer on their photo.
		await act(async () => {
			(
				container.querySelectorAll("button.status-cell")[1] as HTMLButtonElement
			).click();
		});
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});

		expect(bytesFetched).toBe(1);

		for (let i = 0; i < 3; i += 1) {
			await act(async () => {
				container.querySelector<HTMLButtonElement>(".host-bump")?.click();
			});
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});
		}

		expect(bytesFetched).toBe(1);
	});
});

describe("posting a SECOND status", () => {
	it("keeps a compose door on the strip once the + badge has gone", async () => {
		/*
		 * The door that does not time out.
		 *
		 * The viewer carries one too, and that one is under the reader's thumb when the thought
		 * arrives — but the own reel runs the same five seconds a peer's does and a
		 * single-story reel closes on the advance (`status-viewer.test.tsx`, "runs the same
		 * five-second clock a peer's does"), so a control reachable only from in there is on
		 * screen for five seconds per open. A poster who opens My status to read the view count
		 * and pauses to think would be locked out for the story's full 24 hours.
		 */
		globalThis.fetch = (() =>
			Promise.resolve(answer(SNAPSHOT_MINE))) as unknown as typeof fetch;

		await render(<StatusStrip />);

		expect(container.querySelectorAll(".status-plus")).toHaveLength(0);
		const add = container.querySelector<HTMLButtonElement>(
			"button.status-add-cell",
		);
		expect(add).not.toBeNull();
		// Its own button, and not one nested in the cell beside it.
		expect(add?.closest("button.status-cell")).toBeNull();
		expect(add?.getAttribute("aria-label")).toBe("New status");

		await act(async () => {
			add?.click();
		});

		expect(container.querySelectorAll(".status-compose")).toHaveLength(1);
		expect(container.querySelectorAll(".status-viewer")).toHaveLength(0);
	});

	it("reaches the composer from the viewer once the + badge has gone", async () => {
		/*
		 * The `+` badge is the composer's door only while `mine` is empty. Once the reader has
		 * posted, the cell opens the viewer — so unless the viewer carries a door of its own,
		 * a browser user is locked out of posting for the story's full 24 hours while the same
		 * account on the phone posts as often as it likes. This walks the whole route: cell,
		 * viewer, compose control, sheet.
		 */
		globalThis.fetch = ((input: RequestInfo | URL) => {
			const url = String(input);
			if (url.endsWith("/view"))
				return Promise.resolve(new Response(null, { status: 204 }));
			return Promise.resolve(answer(SNAPSHOT_MINE));
		}) as unknown as typeof fetch;

		await render(<StatusStrip />);

		expect(container.querySelectorAll(".status-plus")).toHaveLength(0);

		await act(async () => {
			container.querySelector<HTMLButtonElement>("button.status-cell")?.click();
		});
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});

		expect(container.querySelectorAll(".status-viewer")).toHaveLength(1);

		await act(async () => {
			container
				.querySelector<HTMLButtonElement>('button[aria-label="New status"]')
				?.click();
		});

		expect(container.querySelectorAll(".status-compose")).toHaveLength(1);
	});
});

describe("the strip's place in the chat list", () => {
	it("sits under the header, above the folder tabs, above the rows", () => {
		const source = readFileSync(
			path.resolve(import.meta.dirname, "../src/ui/ChatList.tsx"),
			"utf8",
		);
		const at = (needle: string): number => {
			const index = source.indexOf(needle);
			expect(index, `${needle} is missing from ChatList.tsx`).toBeGreaterThan(
				-1,
			);
			expect(source.indexOf(needle, index + 1), `${needle} is not unique`).toBe(
				-1,
			);
			return index;
		};

		const header = at("</header>");
		const strip = at("<StatusStrip />");
		const tabs = at('"folder-tabs"');
		const search = at('"list-search"');
		const rows = at("<ul>");

		expect(strip).toBeGreaterThan(header);
		expect(tabs).toBeGreaterThan(strip);
		expect(search).toBeGreaterThan(tabs);
		expect(rows).toBeGreaterThan(search);
	});
});

describe("the strip's own layout rules", () => {
	/*
	 * Two declarations in `app.css` are behaviour rather than decoration, and both fail
	 * silently: nothing throws, nothing logs, the elements are all present in the DOM and the
	 * feature is simply unusable. They are asserted from the stylesheet itself because there
	 * is no layout engine here to ask instead — `e2e/status.spec.ts` measures the consequence
	 * in a real one.
	 */
	const styled = (className: string): CSSStyleDeclaration => {
		const style = document.createElement("style");
		style.textContent = readFileSync(
			path.resolve(import.meta.dirname, "../src/app.css"),
			"utf8",
		);
		document.head.append(style);
		const node = document.createElement("div");
		node.className = className;
		container.append(node);
		return getComputedStyle(node);
	};

	it("keeps the strip out of the chat list's shrinking", () => {
		/*
		 * `.chat-list` is a column flex container of definite height, so its children share
		 * the negative free space a long list creates — and because the strip is a scroll
		 * container (`overflow-x: auto`) its automatic minimum size is 0 rather than its
		 * content's. With the default `flex-shrink: 1` the whole strip is crushed to nothing
		 * the moment the reader has enough conversations to overflow the window, which is the
		 * ordinary case: no My-status cell, no rings, no route to the composer or the viewer
		 * at all.
		 */
		expect(styled("status-strip").flexShrink).toBe("0");
	});

	it("lets a tap fall through the caption to the region under it", () => {
		// The caption band is painted over the three tap regions. Without this the bottom of a
		// captioned photo — where a thumb lands on a narrow window — stops advancing the
		// story.
		expect(styled("status-caption").pointerEvents).toBe("none");
	});
});
