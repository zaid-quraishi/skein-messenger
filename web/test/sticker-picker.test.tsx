// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { Composer } from "../src/ui/Composer";

/**
 * The sticker picker: its cells load thumbnails and nothing else, and its credit line is the
 * door to Help's Acknowledgements.
 *
 * `outbox/drain` is stubbed for `test/compose-cards.test.tsx`'s reason, verbatim: nothing here
 * sends, but `Composer` imports the module at the top level regardless.
 */
vi.mock("../src/outbox/drain", () => ({
	wake: vi.fn(),
	retry: vi.fn(),
	trigger: vi.fn(),
	start: vi.fn(),
	stop: vi.fn(),
	drainOnce: vi.fn(async () => {}),
}));

const ME = "7";
const CID = "91";

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

const CATALOG = {
	packs: [
		{
			id: 1,
			key: "moods",
			title: "Moods",
			stickers: [
				{ id: 10, width: 128, height: 128, animated: false, emoji: "😂" },
				{ id: 11, width: 128, height: 128, animated: true, emoji: "🎉" },
			],
			attribution:
				"Noto Emoji Animation © Google, https://googlefonts.github.io/noto-emoji-animation/, licensed CC BY 4.0, provided as is with no warranties.",
			license_url: "https://creativecommons.org/licenses/by/4.0/",
			license_text: null,
		},
	],
};

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;
let requests: string[];

beforeEach(async () => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	container = document.createElement("div");
	document.body.append(container);
	requests = [];
	globalThis.fetch = ((input: string) => {
		const url = String(input);
		requests.push(url);
		if (url.endsWith("/stickers"))
			return Promise.resolve(
				new Response(JSON.stringify(CATALOG), {
					status: 200,
					headers: { "Content-Type": "application/json" },
				}),
			);
		if (url.includes("/stickers/") && url.endsWith("/file"))
			// The picker must never reach this: a fetch here is the failure this file exists
			// to catch, so it is answered with something visibly wrong rather than with a
			// normal image — a 500 that would surface as a broken cell if the assertion below
			// somehow missed it.
			return Promise.resolve(new Response(null, { status: 500 }));
		return Promise.resolve(
			new Response(new Blob([new Uint8Array([1])], { type: "image/webp" }), {
				status: 200,
			}),
		);
	}) as typeof fetch;
	await store.putUsers([{ id: ME, username: "me", display_name: "Me" }]);
});

afterEach(async () => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	globalThis.fetch = realFetch;
	await store.wipe();
	session.clear();
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

async function settle(turns = 6): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

async function openPicker(onOpenHelp?: () => void): Promise<void> {
	await render(
		<StrictMode>
			<Composer
				cid={CID}
				me={ME}
				replyTo={null}
				onCancelReply={() => {}}
				editing={null}
				onCancelEdit={() => {}}
				mentionables={[]}
				{...(onOpenHelp ? { onOpenHelp } : {})}
			/>
		</StrictMode>,
	);
	await settle();
	const stickerButton = container.querySelector<HTMLButtonElement>(
		'button[aria-label="Sticker"]',
	);
	if (!stickerButton) throw new Error("no sticker button");
	await act(async () => {
		stickerButton.click();
	});
	await settle();
}

describe("the sticker picker's cells", () => {
	it("requests only /thumb URLs, never /file", async () => {
		await openPicker();

		const stickerRequests = requests.filter((r) => r.includes("/stickers/"));
		expect(stickerRequests.length).toBeGreaterThan(0);
		expect(stickerRequests.every((r) => r.endsWith("/thumb"))).toBe(true);
		expect(container.querySelectorAll(".sticker-cell img").length).toBe(2);
	});

	it("labels a cell by its catalog emoji", async () => {
		await openPicker();

		const images = Array.from(container.querySelectorAll(".sticker-cell img"));
		expect(images.map((img) => img.getAttribute("alt")).sort()).toEqual([
			"Sticker: 🎉",
			"Sticker: 😂",
		]);
	});
});

describe("the sticker picker's credit line", () => {
	it("shows the selected pack's attribution under the grid", async () => {
		await openPicker();

		expect(container.querySelector(".sticker-credit")?.textContent).toContain(
			"Noto Emoji Animation © Google",
		);
	});

	it("opens Help when tapped, wired through Conversation and App", async () => {
		let opened = 0;
		await openPicker(() => {
			opened += 1;
		});

		const credit =
			container.querySelector<HTMLButtonElement>(".sticker-credit");
		expect(credit?.tagName).toBe("BUTTON");
		await act(async () => {
			credit?.click();
		});

		expect(opened).toBe(1);
	});

	it("renders inert text, not a dead control, when no caller wired onOpenHelp", async () => {
		await openPicker(undefined);

		const credit = container.querySelector(".sticker-credit");
		// A `<p>`, not a `<button>` nobody can reach — this file's own standing rule against a
		// control that does nothing (`RightPane`'s docblock states it for the identical reason
		// one door along).
		expect(credit?.tagName).toBe("P");
	});
});
