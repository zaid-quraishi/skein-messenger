// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { StoryCompose } from "../src/ui/status/Compose";

/**
 * What the composer tells a poster whose post did not land.
 *
 * The draft-preserving behaviour is only a kindness if the words beside it are true.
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

vi.mock("../src/media/prepare", () => ({
	capFor: () => 8 * 1024 * 1024,
	prepare: () =>
		Promise.resolve({
			ok: true,
			media: {
				kind: "image",
				file: new File(["jpeg"], "p.jpg", { type: "image/jpeg" }),
			},
		}),
}));

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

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
	await settle();
}

async function settle(): Promise<void> {
	await act(async () => {
		await new Promise((resolve) => setTimeout(resolve, 0));
	});
}

/** Choose a photograph, which is what puts the sheet into its caption state. */
async function pickPhoto(): Promise<void> {
	const input = container.querySelector<HTMLInputElement>('input[type="file"]');
	if (!input) throw new Error("no file input");
	Object.defineProperty(input, "files", {
		configurable: true,
		value: [new File(["jpeg"], "p.jpg", { type: "image/jpeg" })],
	});
	await act(async () => {
		input.dispatchEvent(new Event("change", { bubbles: true }));
	});
	await settle();
}

async function type(caption: string): Promise<void> {
	const field = container.querySelector<HTMLInputElement>('input[type="text"]');
	if (!field) throw new Error("no caption field");
	await act(async () => {
		const setter = Object.getOwnPropertyDescriptor(
			globalThis.HTMLInputElement.prototype,
			"value",
		)?.set;
		setter?.call(field, caption);
		field.dispatchEvent(new Event("input", { bubbles: true }));
	});
	await settle();
}

function postButton(): HTMLButtonElement {
	const found =
		container.querySelector<HTMLButtonElement>("button.status-post");
	if (!found) throw new Error("no post button");
	return found;
}

function alertText(): string {
	return container.querySelector('[role="alert"]')?.textContent ?? "";
}

describe("the caption is a body, and is measured like one", () => {
	it("refuses one over the body limit before it is ever sent", async () => {
		/*
		 * `BodyNormaliser::caption` is `clean(required: false)` — the message-body validator
		 * minus the empty check — so an over-long caption earns a 422 that no retry can clear.
		 * The text arm has always been checked here; the caption was the one body on this
		 * client that was neither normalised nor counted, which made its only possible refusal
		 * a network one.
		 */
		globalThis.fetch = (() => {
			throw new Error("nothing should be sent");
		}) as unknown as typeof fetch;

		await render(<StoryCompose onPosted={vi.fn()} onClose={vi.fn()} />);
		await pickPhoto();

		await type("a".repeat(4_096));
		expect(postButton().disabled).toBe(false);

		await type("a".repeat(4_097));
		expect(postButton().disabled).toBe(true);
		expect(container.querySelector(".status-count")?.textContent).toContain(
			"4097",
		);
	});
});

describe("a refusal the server will repeat is named as itself", () => {
	it("says what is wrong with the photograph rather than blaming the connection", async () => {
		// `PostStory::image` answers 422 {fields: {file: ["too_large"]}} — a fact about the
		// file, permanent for that file, and the composer already owns the words for it.
		globalThis.fetch = (() =>
			Promise.resolve(
				new Response(
					JSON.stringify({
						error: {
							code: "validation_failed",
							fields: { file: ["too_large"] },
						},
					}),
					{ status: 422 },
				),
			)) as unknown as typeof fetch;

		await render(<StoryCompose onPosted={vi.fn()} onClose={vi.fn()} />);
		await pickPhoto();
		await act(async () => {
			postButton().click();
		});
		await settle();

		expect(alertText()).toContain("Too large");
		expect(alertText()).not.toContain("connection");
	});

	it("keeps the connectivity copy for everything else", async () => {
		// A 500 is not the poster's to understand and is not permanent: "try again" is the
		// whole of the advice, which is what `story_post_failed` says.
		globalThis.fetch = (() =>
			Promise.resolve(
				new Response(JSON.stringify({ error: { code: "server_error" } }), {
					status: 500,
				}),
			)) as unknown as typeof fetch;

		await render(<StoryCompose onPosted={vi.fn()} onClose={vi.fn()} />);
		await pickPhoto();
		await act(async () => {
			postButton().click();
		});
		await settle();

		expect(alertText()).toContain("connection");
	});
});
