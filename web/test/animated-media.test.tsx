// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import type { WireAttachment } from "../src/protocol/wire";
import { AttachmentBubble } from "../src/ui/Media";

/**
 * The animated bubble: which URL it fetches, and when — by size, by the reader's own motion
 * preference, by eviction, and by a failed fetch — over the real
 * `useObjectUrl`/`usePrefersReducedMotion` hooks and a `fetch` this file intercepts, rather
 * than a shallow mock of `AttachmentBubble` itself.
 */

const ATTACHMENT_ID = "att-1";

function attachment(extra: Partial<WireAttachment> = {}): WireAttachment {
	return {
		id: ATTACHMENT_ID,
		kind: "image",
		mime: "image/gif",
		size: 1_000_000,
		width: 100,
		height: 100,
		blurhash: "LKO2?U%2Tw=w]~RBVZRi};RPxuwH",
		...extra,
	};
}

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;
const realMatchMedia = globalThis.matchMedia;
let requests: string[];

/**
 * A `matchMedia` stub for `(prefers-reduced-motion: reduce)` — happy-dom's own always answers
 * `matches: false` with no way to flip it from here, so this file installs its own, exactly as
 * `usePrefersReducedMotion`'s consumer needs: `.matches`, and the two listener methods the
 * hook subscribes and unsubscribes with.
 */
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
		const url = String(input);
		requests.push(url);
		if (url.includes("/attachments/att-1/thumb") && FAIL_THUMB)
			return Promise.resolve(new Response(null, { status: 500 }));
		if (
			url.includes("/attachments/att-1") &&
			!url.includes("/thumb") &&
			FAIL_ORIGINAL
		)
			return Promise.resolve(new Response(null, { status: 410 }));
		return Promise.resolve(
			new Response(
				new Blob([new Uint8Array([1, 2, 3])], { type: "image/gif" }),
				{
					status: 200,
				},
			),
		);
	}) as typeof fetch;
	FAIL_ORIGINAL = false;
	FAIL_THUMB = false;
});

let FAIL_ORIGINAL = false;
let FAIL_THUMB = false;

afterEach(() => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	globalThis.fetch = realFetch;
	globalThis.matchMedia = realMatchMedia;
});

async function render(wire: WireAttachment): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(<AttachmentBubble attachment={wire} localId="local-1" />);
	});
	for (let turn = 0; turn < 5; turn += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

describe("an animated attachment's automatic fetch", () => {
	it("fetches the original when it is small, not evicted, and motion is not reduced", async () => {
		await render(attachment({ animated: true, size: 500_000 }));

		expect(requests.some((r) => r.endsWith("/attachments/att-1"))).toBe(true);
		// The thumbnail must NOT also be fetched: gating on the resolved state instead of the
		// INTENT would double-request every auto-eligible animated row.
		expect(requests.some((r) => r.includes("/thumb"))).toBe(false);
		expect(container.querySelector("img")).not.toBeNull();
		// No badge/play button while showing the original outright.
		expect(container.querySelector(".gif-badge")).toBeNull();
	});

	it("shows the thumbnail with a badge, not the original, over the 3 MB bound", async () => {
		await render(attachment({ animated: true, size: 5_000_000 }));

		expect(requests.some((r) => r.endsWith("/attachments/att-1"))).toBe(false);
		expect(requests.some((r) => r.includes("/attachments/att-1/thumb"))).toBe(
			true,
		);
		// The size travels with the badge once it is why the original was not fetched
		// automatically — Android's own "GIF · N MB", in the same SI unit: five million bytes
		// is 5.0 MB on both clients, not 4.7.
		expect(container.querySelector(".gif-badge")?.textContent).toBe(
			"GIF · 5.0 MB",
		);
	});

	it("a click on the badge loads the original", async () => {
		await render(attachment({ animated: true, size: 4 * 1024 * 1024 }));
		requests.length = 0;

		const button = container.querySelector(".bubble-media-play");
		expect(button).not.toBeNull();
		await act(async () => {
			(button as HTMLButtonElement).click();
		});
		for (let turn = 0; turn < 5; turn += 1)
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});

		expect(requests.some((r) => r.endsWith("/attachments/att-1"))).toBe(true);
	});

	it("never requests the original for an evicted row, size and motion aside", async () => {
		await render(attachment({ animated: true, size: 500_000, evicted: true }));

		expect(requests.some((r) => r.endsWith("/attachments/att-1"))).toBe(false);
		expect(requests.some((r) => r.includes("/thumb"))).toBe(true);
		expect(container.textContent).toContain("No longer stored");
	});

	it("shows the thumbnail with a play mark under reduced motion, even when small", async () => {
		setReducedMotion(true);
		await render(attachment({ animated: true, size: 100 }));

		expect(requests.some((r) => r.endsWith("/attachments/att-1"))).toBe(false);
		expect(requests.some((r) => r.includes("/attachments/att-1/thumb"))).toBe(
			true,
		);
	});

	it("falls back to the thumbnail when the original's own fetch fails", async () => {
		FAIL_ORIGINAL = true;
		await render(attachment({ animated: true, size: 500_000 }));

		// The original was attempted…
		expect(
			requests.filter((r) => r.endsWith("/attachments/att-1")).length,
		).toBeGreaterThan(0);
		// …and the thumbnail picked it up rather than leaving the bubble empty.
		expect(requests.some((r) => r.includes("/attachments/att-1/thumb"))).toBe(
			true,
		);
		expect(container.querySelector("img")).not.toBeNull();
	});

	it("an ordinary (non-animated) image is unaffected: thumbnail only, no badge", async () => {
		await render(attachment({ animated: false, size: 500_000 }));

		expect(requests.some((r) => r.endsWith("/attachments/att-1"))).toBe(false);
		expect(requests.some((r) => r.includes("/thumb"))).toBe(true);
		expect(container.querySelector(".gif-badge")).toBeNull();
	});

	it("badges an over-cap row with its size, not just the word GIF (ux-parity-R11)", async () => {
		await render(attachment({ animated: true, size: 6 * 1024 * 1024 }));

		const badge = container.querySelector(".gif-badge")?.textContent ?? "";
		expect(badge).toContain("6");
		expect(badge).toContain("MB");
	});
});

describe("a click on the play control after a failed original (ux-parity-R8)", () => {
	it("retries the fetch: a network error is not terminal for the CONTROL, only the request", async () => {
		let originalCalls = 0;
		globalThis.fetch = ((input: string) => {
			const url = String(input);
			requests.push(url);
			if (url.includes("/thumb"))
				return Promise.resolve(
					new Response(new Blob([new Uint8Array([9])], { type: "image/gif" }), {
						status: 200,
					}),
				);
			originalCalls += 1;
			if (originalCalls === 1) return Promise.reject(new Error("offline"));
			return Promise.resolve(
				new Response(
					new Blob([new Uint8Array([1, 2, 3])], { type: "image/gif" }),
					{ status: 200 },
				),
			);
		}) as typeof fetch;

		// Over the auto-fetch bound: the only original request is the deliberate one the
		// clicks below make.
		await render(attachment({ animated: true, size: 4 * 1024 * 1024 }));
		const first = container.querySelector(".bubble-media-play");
		expect(first).not.toBeNull();

		await act(async () => {
			(first as HTMLButtonElement).click();
		});
		for (let turn = 0; turn < 5; turn += 1)
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});
		expect(originalCalls).toBe(1);

		// The button must still be there AND still do something: this is the exact bug —
		// `originalFailed` blocks a second fetch and the click's `setWantsOriginal(true)`
		// alone cannot clear it.
		const retry = container.querySelector(".bubble-media-play");
		expect(retry).not.toBeNull();
		await act(async () => {
			(retry as HTMLButtonElement).click();
		});
		for (let turn = 0; turn < 5; turn += 1)
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});

		expect(originalCalls).toBe(2);
	});

	it("a 410 renders NO play control at all — the original is gone, not merely unfetched", async () => {
		FAIL_ORIGINAL = true;
		await render(attachment({ animated: true, size: 500_000 }));

		expect(container.querySelector(".bubble-media-play")).toBeNull();
		// The thumbnail still shows, plainly (no dead control wrapped around it).
		expect(container.querySelector("img")).not.toBeNull();
	});
});

describe("tap-to-play keeps the picture on screen while the original downloads (ux-parity-R9)", () => {
	it("does not blank a 6 MB row's thumbnail while the click's own fetch is pending", async () => {
		const deferred: { resolve: (() => void) | null } = { resolve: null };
		globalThis.fetch = ((input: string) => {
			const url = String(input);
			requests.push(url);
			if (url.includes("/thumb"))
				return Promise.resolve(
					new Response(new Blob([new Uint8Array([9])], { type: "image/gif" }), {
						status: 200,
					}),
				);
			return new Promise<Response>((resolve) => {
				deferred.resolve = () =>
					resolve(
						new Response(
							new Blob([new Uint8Array([1, 2, 3])], { type: "image/gif" }),
							{ status: 200 },
						),
					);
			});
		}) as typeof fetch;

		await render(attachment({ animated: true, size: 6 * 1024 * 1024 }));
		expect(container.querySelector("img")).not.toBeNull();

		const button = container.querySelector(".bubble-media-play");
		await act(async () => {
			(button as HTMLButtonElement).click();
		});
		for (let turn = 0; turn < 5; turn += 1)
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});

		// The original request is now in flight and deliberately unresolved — the frame this
		// test exists to check.
		expect(container.querySelector("img")).not.toBeNull();

		deferred.resolve?.();
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
	});
});

describe("a borderless attachment is bounded like a sticker (ux-parity-R10)", () => {
	it("a 534×534 borderless attachment renders no wider than a catalog sticker", async () => {
		await render(
			attachment({
				borderless: true,
				animated: false,
				width: 534,
				height: 534,
			}),
		);

		const figure = container.querySelector(
			"figure.bubble-media",
		) as HTMLElement;
		expect(figure).not.toBeNull();
		expect(Number.parseInt(figure.style.width, 10)).toBeLessThanOrEqual(128);
	});
});

describe("the play control's own accessible name (ux-parity-R7)", () => {
	it("names the picture, not just the word 'Play animation'", async () => {
		await render(
			attachment({ animated: true, size: 4 * 1024 * 1024, filename: null }),
		);

		const button = container.querySelector(".bubble-media-play");
		expect(button?.getAttribute("aria-label")).toContain("GIF");
	});
});

describe("a borderless attachment", () => {
	it("paints no Blurhash placeholder while its thumbnail is in flight", async () => {
		const deferred: { resolve: (() => void) | null } = { resolve: null };
		globalThis.fetch = (() =>
			new Promise<Response>((resolve) => {
				deferred.resolve = () =>
					resolve(
						new Response(
							new Blob([new Uint8Array([1])], { type: "image/webp" }),
							{ status: 200 },
						),
					);
			})) as typeof fetch;

		await render(attachment({ borderless: true, animated: false }));

		// The request is in flight and nothing has resolved yet — the frame this test is
		// checking — and still no `.blurhash` canvas.
		expect(container.querySelector(".blurhash")).toBeNull();
		expect(container.querySelector("img")).toBeNull();

		deferred.resolve?.();
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
	});
});
