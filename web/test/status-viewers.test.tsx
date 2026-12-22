// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { t } from "../src/i18n";
import { StoryViewers } from "../src/ui/status/Viewers";

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

function ok(body: unknown): typeof fetch {
	return (() =>
		Promise.resolve(
			new Response(JSON.stringify(body), { status: 200 }),
		)) as unknown as typeof fetch;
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
	await act(async () => {
		await new Promise((resolve) => setTimeout(resolve, 0));
	});
}

describe("the story viewers panel", () => {
	it("names a deleted viewer by the tombstone, and gives them the bare-? monogram", async () => {
		globalThis.fetch = ok({
			viewers: [
				{
					user_id: 9,
					username: null,
					display_name: null,
					avatar_url: null,
					deleted: true,
					viewed_at: "2026-09-02T12:00:00Z",
				},
			],
		});

		await render(<StoryViewers storyId="30" onClose={() => {}} />);

		expect(container.textContent).toContain(t("deleted_account"));
		expect(container.querySelector(".avatar-fallback")?.textContent).toBe("?");
	});

	it("still names a LIVE viewer by their own display name, as the control", async () => {
		globalThis.fetch = ok({
			viewers: [
				{
					user_id: 9,
					username: "zubin",
					display_name: "Zubin",
					avatar_url: null,
					viewed_at: "2026-09-02T12:00:00Z",
				},
			],
		});

		await render(<StoryViewers storyId="30" onClose={() => {}} />);

		expect(container.textContent).toContain("Zubin");
		expect(container.textContent).not.toContain(t("deleted_account"));
	});
});
