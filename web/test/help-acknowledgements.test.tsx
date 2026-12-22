// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { Help } from "../src/ui/settings/Help";

/**
 * Help's Acknowledgements section: every listed pack's own credit, read live from `GET
 * /stickers`, plus the two static entries this bundle owes on its own — the flag font and its
 * loader.
 */

const CATALOG = {
	packs: [
		{
			id: 1,
			key: "moods",
			title: "Moods",
			stickers: [{ id: 10, width: 128, height: 128 }],
			attribution: "Noto Emoji Animation © Google, licensed CC BY 4.0.",
			license_url: "https://creativecommons.org/licenses/by/4.0/",
			license_text: null,
		},
		{
			id: 2,
			key: "blobs",
			title: "Blobs",
			stickers: [{ id: 20, width: 128, height: 128 }],
			attribution:
				"Fluent Emoji 3D (animated) © Microsoft Corporation, MIT License.",
			license_url: "https://github.com/microsoft/fluentui-emoji-animated",
			license_text: "MIT License\n\nCopyright (c) Microsoft Corporation.",
		},
		// A pack seeded before the credit columns existed: no attribution, no licence link, no
		// licence text. Must render nothing for it rather than a title with blank lines under
		// it.
		{
			id: 3,
			key: "legacy",
			title: "Legacy",
			stickers: [{ id: 30, width: 64, height: 64 }],
		},
	],
};

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	container = document.createElement("div");
	document.body.append(container);
	globalThis.fetch = (() =>
		Promise.resolve(
			new Response(JSON.stringify(CATALOG), {
				status: 200,
				headers: { "Content-Type": "application/json" },
			}),
		)) as typeof fetch;
});

afterEach(() => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	globalThis.fetch = realFetch;
});

async function render(scrollToAcknowledgements = false): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(
			<Help
				onBack={() => {}}
				scrollToAcknowledgements={scrollToAcknowledgements}
			/>,
		);
	});
	for (let turn = 0; turn < 6; turn += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

describe("Help's Acknowledgements section", () => {
	it("lists every listed pack that carries a credit, and skips the one that does not", async () => {
		await render();

		const text = container.textContent ?? "";
		expect(text).toContain("Noto Emoji Animation © Google");
		expect(text).toContain(
			"Fluent Emoji 3D (animated) © Microsoft Corporation",
		);
		// The pack with no `attribution` contributes nothing visible — no bare "Legacy"
		// heading with an empty credit under it.
		expect(text).not.toContain("Legacy");
	});

	it("links a pack's licence when it carries one", async () => {
		await render();

		const links = Array.from(container.querySelectorAll("a")).map((a) =>
			a.getAttribute("href"),
		);
		expect(links).toContain("https://creativecommons.org/licenses/by/4.0/");
		expect(links).toContain(
			"https://github.com/microsoft/fluentui-emoji-animated",
		);
	});

	it("shows a pack's own licence TEXT only where the catalog carries one", async () => {
		await render();

		expect(container.textContent).toContain(
			"Copyright (c) Microsoft Corporation.",
		);
	});

	it("credits the flag font and its loader, static and unconditional", async () => {
		await render();

		const text = container.textContent ?? "";
		expect(text).toContain("Twemoji Country Flags font");
		expect(text).toContain("country-flag-emoji-polyfill © 2022 TalkJS");
		// The MIT text travels with the loader's own entry, verbatim from the installed
		// package's `LICENSE.md`.
		expect(text).toContain("Permission is hereby granted, free of charge");
		expect(text).toContain("THE SOFTWARE IS PROVIDED");
	});

	it("still shows the two static entries when the catalog read fails", async () => {
		globalThis.fetch = (() =>
			Promise.reject(new Error("offline"))) as typeof fetch;
		await render();

		const text = container.textContent ?? "";
		expect(text).toContain("Twemoji Country Flags font");
		expect(text).toContain("country-flag-emoji-polyfill © 2022 TalkJS");
	});

	it("scrolls to the section only when asked (the picker's credit line)", async () => {
		let calls = 0;
		const original = HTMLElement.prototype.scrollIntoView;
		HTMLElement.prototype.scrollIntoView = function scrollIntoView() {
			calls += 1;
		};

		try {
			await render(true);
			expect(calls).toBeGreaterThan(0);

			calls = 0;
			await render(false);
			expect(calls).toBe(0);
		} finally {
			HTMLElement.prototype.scrollIntoView = original;
		}
	});
});
