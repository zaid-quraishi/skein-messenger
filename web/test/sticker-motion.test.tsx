// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import type { WireSticker } from "../src/protocol/wire";
import { StickerBubble } from "../src/ui/conversation/StickerBubble";

/**
 * A sticker bubble under the reader's own motion preference, over the real
 * `useObjectUrl`/`usePrefersReducedMotion` hooks and a `fetch` this file intercepts.
 */

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;
const realMatchMedia = globalThis.matchMedia;
let requests: string[];

function setReducedMotion(reduced: boolean): void {
	globalThis.matchMedia = ((query: string) => ({
		matches: reduced,
		media: query,
		addEventListener: () => {},
		removeEventListener: () => {},
		// biome-ignore lint/suspicious/noExplicitAny: a minimal MediaQueryList stand-in.
	})) as any;
}

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	container = document.createElement("div");
	document.body.append(container);
	setReducedMotion(false);
	requests = [];
	globalThis.fetch = ((input: string) => {
		requests.push(String(input));
		return Promise.resolve(
			new Response(new Blob([new Uint8Array([1])], { type: "image/webp" }), {
				status: 200,
			}),
		);
	}) as typeof fetch;
});

afterEach(() => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	globalThis.fetch = realFetch;
	globalThis.matchMedia = realMatchMedia;
});

function sticker(id: string, extra: Partial<WireSticker> = {}): WireSticker {
	return { id, pack_id: "1", width: 256, height: 256, ...extra };
}

async function render(wire: WireSticker): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(<StickerBubble sticker={wire} />);
	});
	for (let turn = 0; turn < 5; turn += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

describe("a sticker bubble under reduced motion", () => {
	it("shows the thumbnail with a play control when the sticker moves", async () => {
		setReducedMotion(true);
		await render(sticker("77", { animated: true, emoji: "😂" }));

		expect(requests.some((r) => r.includes("/stickers/77/thumb"))).toBe(true);
		expect(requests.some((r) => r.endsWith("/stickers/77/file"))).toBe(false);
		expect(container.querySelector(".sticker-play")).not.toBeNull();
		expect(container.querySelector("img")?.getAttribute("alt")).toBe(
			"Sticker: 😂",
		);
	});

	it("swaps to the animated file on a tap", async () => {
		setReducedMotion(true);
		await render(sticker("77", { animated: true }));
		requests = [];

		const play = container.querySelector(".sticker-play");
		expect(play).not.toBeNull();
		await act(async () => {
			(play as HTMLButtonElement).click();
		});
		for (let turn = 0; turn < 5; turn += 1)
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});

		expect(requests.some((r) => r.endsWith("/stickers/77/file"))).toBe(true);
	});

	it("a STILL sticker always renders /file, reduced motion or not", async () => {
		setReducedMotion(true);
		await render(sticker("88", { animated: false }));

		expect(requests.some((r) => r.endsWith("/stickers/88/file"))).toBe(true);
		expect(requests.some((r) => r.includes("/stickers/88/thumb"))).toBe(false);
		expect(container.querySelector(".sticker-play")).toBeNull();
	});

	it("an OLD sticker with no `animated` field renders /file too", async () => {
		setReducedMotion(true);
		await render({ id: "89", pack_id: "1", width: 256, height: 256 });

		expect(requests.some((r) => r.endsWith("/stickers/89/file"))).toBe(true);
		expect(requests.some((r) => r.includes("/stickers/89/thumb"))).toBe(false);
	});

	it("an animated sticker plays outright when motion is not reduced", async () => {
		setReducedMotion(false);
		await render(sticker("99", { animated: true }));

		expect(requests.some((r) => r.endsWith("/stickers/99/file"))).toBe(true);
		expect(requests.some((r) => r.includes("/stickers/99/thumb"))).toBe(false);
	});

	it("the play button's own name carries the sticker's label (ux-parity-R7)", async () => {
		setReducedMotion(true);
		await render(sticker("77", { animated: true, emoji: "😀" }));

		const play = container.querySelector(".sticker-play");
		// `aria-label` wins over an inner element's `alt` in the accessible-name computation,
		// so the button's own label must carry the sticker's, not just "Play animation" on its
		// own.
		expect(play?.getAttribute("aria-label")).toMatch(/Sticker: 😀/);
	});

	it("does not revoke the thumbnail's own url out from under it while a tap's file download is pending (ux-parity-R9)", async () => {
		setReducedMotion(true);
		const revoked = new Set<string>();
		const realRevoke = URL.revokeObjectURL;
		URL.revokeObjectURL = ((url: string) => {
			revoked.add(url);
			realRevoke.call(URL, url);
		}) as typeof URL.revokeObjectURL;

		const deferred: { resolve: (() => void) | null } = { resolve: null };
		globalThis.fetch = ((input: string) => {
			const url = String(input);
			requests.push(url);
			if (url.includes("/thumb"))
				return Promise.resolve(
					new Response(
						new Blob([new Uint8Array([1])], { type: "image/webp" }),
						{ status: 200 },
					),
				);
			return new Promise<Response>((resolve) => {
				deferred.resolve = () =>
					resolve(
						new Response(
							new Blob([new Uint8Array([2])], { type: "image/webp" }),
							{ status: 200 },
						),
					);
			});
		}) as typeof fetch;

		try {
			await render(sticker("77", { animated: true }));
			const thumbSrc = container.querySelector("img")?.getAttribute("src");
			expect(thumbSrc).toBeTruthy();

			const play = container.querySelector(".sticker-play");
			await act(async () => {
				(play as HTMLButtonElement).click();
			});
			for (let turn = 0; turn < 5; turn += 1)
				await act(async () => {
					await new Promise((resolve) => setTimeout(resolve, 0));
				});

			// The file request is in flight and deliberately unresolved — the exact window the
			// bug blanks.
			expect(revoked.has(thumbSrc as string)).toBe(false);

			deferred.resolve?.();
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});
		} finally {
			URL.revokeObjectURL = realRevoke;
		}
	});
});
