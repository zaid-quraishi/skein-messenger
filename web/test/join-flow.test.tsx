// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { type Pane, RightPane } from "../src/App";
import {
	captureBootPath,
	clearBootPath,
	pendingBootPath,
} from "../src/boot/capture";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { Join } from "../src/ui/chat/Join";

/**
 * Joining by link, end to end inside the client, and the boot-time read that now serves two
 * paths.
 *
 * `boot-paths.test.ts` is the fence around the PARSERS — every shape they must refuse. This
 * file is the two things built on them: the boot-time read, which must happen once and leave
 * nothing behind whichever path matched, and the join pane, which must preview before it joins
 * and must have the group in the store before it hands over to the conversation. The profile
 * pane the second path opens is `people-preview.test.tsx`.
 */

const CODE = "abcd1234";
const CID = "91";

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

type Handler = (init: RequestInit | undefined) => Response | Promise<Response>;

let routes: Record<string, Handler>;
let calls: string[];
let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

function ok(body: unknown): Handler {
	return () => new Response(JSON.stringify(body), { status: 200 });
}

function refuse(status = 404): Handler {
	return () =>
		new Response(
			JSON.stringify({ error: { code: "not_found", message: "no" } }),
			{ status },
		);
}

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	clearBootPath();
	history.replaceState(null, "", "/app");
	container = document.createElement("div");
	document.body.append(container);
	routes = {};
	calls = [];
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		const key = `${init?.method ?? "GET"} ${String(input)}`;
		calls.push(key);
		const handler = routes[key];
		if (!handler) return Promise.reject(new Error(`unrouted ${key}`));
		return Promise.resolve(handler(init));
	}) as unknown as typeof fetch;
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	clearBootPath();
	await store.wipe();
	session.clear();
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

async function settle(turns = 4): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

async function click(node: Element | null | undefined): Promise<void> {
	if (!node) throw new Error("nothing to click");
	await act(async () => {
		(node as HTMLElement).click();
	});
	await settle();
}

/**
 * Turn the loop until `predicate` holds, or give up.
 *
 * A fixed `settle()` is enough for a step that awaits one request; it is NOT enough for the
 * join, which awaits a request, then an IndexedDB write of the conversation and its users,
 * then a re-render — a chain whose length in macrotasks depends on how loaded the machine is.
 * A fixed count there passed alone and failed inside a full run, which is the definition of a
 * flake; `settings.test.tsx` carries the same helper for the same reason.
 */
async function until(predicate: () => boolean, turns = 40): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1)
		await settle(1);
	if (!predicate()) throw new Error("the condition never held");
}

function findButton(text: string): HTMLButtonElement {
	const match = [...container.querySelectorAll("button")].find((button) =>
		(button.textContent ?? "").includes(text),
	);
	if (!match) throw new Error(`no button matching ${text}`);
	return match;
}

async function type(value: string): Promise<void> {
	const field = container.querySelector<HTMLInputElement>('input[type="text"]');
	if (!field) throw new Error("no field");
	// React tracks the DOM value it last wrote, so a direct assignment is swallowed by its
	// change detection. The native setter is what a real keystroke goes through.
	const setter = Object.getOwnPropertyDescriptor(
		HTMLInputElement.prototype,
		"value",
	)?.set;
	await act(async () => {
		setter?.call(field, value);
		field.dispatchEvent(new Event("input", { bubbles: true }));
	});
}

describe("the boot-time read", () => {
	it("takes the code once and replaces the URL before anything renders", async () => {
		history.replaceState(null, "", `/app/join/${CODE}`);
		captureBootPath();

		expect(pendingBootPath()).toEqual({ kind: "join", code: CODE });
		// In memory only, and out of the address bar. A reload must land on a plain `/app`
		// with nothing pending — which is what stops a shared machine's next user inheriting
		// an invitation from the tab's history.
		expect(location.pathname).toBe("/app");
		// Idempotent: the getter does not empty itself, because StrictMode reads it twice and
		// which of the two React keeps is not a caller's business.
		expect(pendingBootPath()).toEqual({ kind: "join", code: CODE });
		clearBootPath();
		expect(pendingBootPath()).toBeNull();
	});

	it("takes a handle from the second path on identical terms", async () => {
		history.replaceState(null, "", "/app/u/asha");
		captureBootPath();

		expect(pendingBootPath()).toEqual({ kind: "user", username: "asha" });
		expect(location.pathname).toBe("/app");
		clearBootPath();
		expect(pendingBootPath()).toBeNull();
	});

	it("reads nothing from a malformed handle, and leaves the URL alone", async () => {
		history.replaceState(null, "", "/app/u/a__b");
		captureBootPath();

		expect(pendingBootPath()).toBeNull();
		expect(location.pathname).toBe("/app/u/a__b");
	});

	it("reads nothing from a pairing-shaped URL and leaves it alone", async () => {
		history.replaceState(null, "", "/app/link?code=123456");
		captureBootPath();

		expect(pendingBootPath()).toBeNull();
		expect(location.pathname).toBe("/app/link");
		expect(location.search).toBe("?code=123456");
	});
});

describe("the join pane", () => {
	it("previews a code from the URL and joins only when the reader says so", async () => {
		routes[`GET /api/v1/invites/${CODE}`] = ok({
			title: "Roasting club",
			member_count: 12,
		});
		routes[`POST /api/v1/invites/${CODE}`] = ok({
			conversation: { id: Number(CID), type: "group", title: "Roasting club" },
			users: [{ id: 8, username: "anita", display_name: "Anita" }],
		});
		const opened: string[] = [];
		await render(
			<StrictMode>
				<Join
					code={CODE}
					onOpen={(cid) => opened.push(cid)}
					onClose={() => {}}
				/>
			</StrictMode>,
		);
		await settle();

		// The preview names the group and nothing has been joined yet — the whole point of two
		// steps, and what makes acting on a code that arrived in a URL defensible.
		expect(container.textContent).toContain("Roasting club");
		expect(container.textContent).toContain("12 members");
		expect(calls.filter((key) => key.startsWith("POST"))).toEqual([]);
		expect(opened).toEqual([]);

		await click(findButton("Join group"));
		await until(() => opened.length > 0);

		expect(calls).toContain(`POST /api/v1/invites/${CODE}`);
		expect(opened).toEqual([CID]);
		// The answer's rows are in the store BEFORE the conversation opens, so the reader
		// lands on a named group rather than waiting a poll to learn what they joined.
		expect((await store.conversation(CID))?.title).toBe("Roasting club");
		expect((await store.allUsers()).some((user) => user.id === "8")).toBe(true);
	});

	it("takes a pasted link through the same parser", async () => {
		routes[`GET /api/v1/invites/${CODE}`] = ok({
			title: "Roasting club",
			member_count: 3,
		});
		await render(
			<StrictMode>
				<Join code={null} onOpen={() => {}} onClose={() => {}} />
			</StrictMode>,
		);
		await settle();

		await type(`https://skein.example/app/join/${CODE}?from=sms`);
		await click(findButton("Join with link"));
		await until(
			() => container.textContent?.includes("Roasting club") === true,
		);

		// The code was lifted out of the URL, so the request names the code and not the link.
		expect(calls).toContain(`GET /api/v1/invites/${CODE}`);
	});

	it("distinguishes a dead code from a failed join", async () => {
		/*
		 * Two refusals rather than one, which is Android's choice for its reason: a preview
		 * that came back empty is a dead code, a join that failed afterwards is not, and one
		 * message for both sends a reader hunting for a new link when their connection was the
		 * problem.
		 */
		routes[`GET /api/v1/invites/${CODE}`] = refuse();
		await render(
			<StrictMode>
				<Join code={CODE} onOpen={() => {}} onClose={() => {}} />
			</StrictMode>,
		);
		await until(
			() =>
				container
					.querySelector(".settings-error")
					?.textContent?.includes("That link didn't work") === true,
		);

		routes[`GET /api/v1/invites/${CODE}`] = ok({ title: "Roasting club" });
		routes[`POST /api/v1/invites/${CODE}`] = refuse(500);
		await click(findButton("Join with link"));
		await until(() => container.textContent?.includes("Join group") === true);
		await click(findButton("Join group"));
		await until(
			() =>
				container
					.querySelector(".settings-error")
					?.textContent?.includes("Couldn't join") === true,
		);
	});

	it("re-opens empty when the menu row is pressed over a preview", async () => {
		routes[`GET /api/v1/invites/${CODE}`] = ok({
			title: "Roasting club",
			member_count: 12,
		});
		// The identical element shape both times, StrictMode included: changing the wrapper
		// would remount the tree and this would pass with no `key` at all.
		const show = (pane: Pane) => (
			<StrictMode>
				<RightPane
					pane={pane}
					me="7"
					onOpen={() => {}}
					onClose={() => {}}
					onOpenInfo={() => {}}
					onOpenHelp={() => {}}
				/>
			</StrictMode>
		);

		await render(show({ kind: "join", code: CODE, opened: 1 }));
		await until(
			() => container.textContent?.includes("Roasting club") === true,
		);

		await act(async () => {
			root?.render(show({ kind: "join", code: null, opened: 2 }));
		});
		await settle();

		expect(container.textContent).not.toContain("Roasting club");
		expect(
			container.querySelector<HTMLInputElement>('input[type="text"]')?.value,
		).toBe("");
	});
});
