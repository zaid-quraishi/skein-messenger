// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { type Pane, RightPane } from "../src/App";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { Preview } from "../src/ui/people/Preview";

/**
 * The profile preview, end to end inside the client.
 *
 * `boot-paths.test.ts` is the fence around the parsers. This file is what the second boot path
 * opens: a lookup, a profile, and one press that opens a DM with somebody this browser has
 * never held a row for — which is the case a handle exists to create and the one no other pane
 * in this client has to handle.
 *
 * The refusals are as load-bearing as the success.
 */

const CID = "91";

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

type Handler = (init: RequestInit | undefined) => Response | Promise<Response>;

let routes: Record<string, Handler>;
let calls: string[];
let bodies: string[];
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
	container = document.createElement("div");
	document.body.append(container);
	routes = {};
	calls = [];
	bodies = [];
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		const key = `${init?.method ?? "GET"} ${String(input)}`;
		calls.push(key);
		if (typeof init?.body === "string") bodies.push(init.body);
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

/**
 * Re-render the SAME root, which is what `App` does when a pane replaces another: the root is
 * not torn down, so whether the pane inside it remounts is decided entirely by its `key`.
 */
async function reopen(element: ReactElement): Promise<void> {
	await act(async () => {
		root?.render(element);
	});
	await settle();
}

/**
 * `join-flow.test.tsx`'s helper, for its reason: a fixed settle is enough for one request and
 * is not enough for a request followed by an IndexedDB write and a re-render.
 */
async function until(predicate: () => boolean, turns = 40): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1)
		await settle(1);
	if (!predicate()) throw new Error("the condition never held");
}

async function click(text: string): Promise<void> {
	const match = [...container.querySelectorAll("button")].find((button) =>
		(button.textContent ?? "").includes(text),
	);
	if (!match) throw new Error(`no button matching ${text}`);
	await act(async () => {
		match.click();
	});
	await settle();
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

const ASHA = {
	id: 8,
	username: "asha",
	display_name: "Asha Rao",
	about: "Roasts on Sundays",
};

describe("the preview a link opens", () => {
	it("renders the profile and opens a DM only when the reader says so", async () => {
		routes["GET /api/v1/users?username=asha"] = ok({ user: ASHA });
		routes["POST /api/v1/conversations"] = ok({
			conversation: { id: Number(CID), type: "dm" },
			users: [ASHA],
		});
		const opened: string[] = [];
		await render(
			<StrictMode>
				<Preview
					username="asha"
					onOpen={(cid) => opened.push(cid)}
					onClose={() => {}}
				/>
			</StrictMode>,
		);
		await until(() => container.textContent?.includes("Asha Rao") === true);

		expect(container.textContent).toContain("Asha Rao");
		expect(container.textContent).toContain("@asha");
		expect(container.textContent).toContain("Roasts on Sundays");
		expect(container.textContent).not.toContain("last seen");
		expect(container.textContent).not.toContain("online");
		// Nothing has been opened yet — the whole point of a preview, and what makes acting on
		// a handle that arrived in a URL defensible.
		expect(calls.filter((key) => key.startsWith("POST"))).toEqual([]);
		expect(opened).toEqual([]);

		await click("Message");
		await until(() => opened.length > 0);

		// The peer is sent as a NUMBER under `peer_user_id`, which is what the server
		// validates.
		expect(bodies).toContain(JSON.stringify({ type: "dm", peer_user_id: 8 }));
		expect(opened).toEqual([CID]);
		// The answer's rows are in the store BEFORE the conversation opens. This is the
		// ordinary case here rather than an edge one: a handle reaches somebody this browser
		// has never held a row for, so without the write the reader lands on an unnamed chat.
		expect(await store.conversation(CID)).toBeTruthy();
		expect((await store.allUsers()).some((user) => user.id === "8")).toBe(true);
	});

	it("shows the lookup's own refusal for a 404, and never invents another", async () => {
		routes["GET /api/v1/users?username=nobody"] = refuse(404);
		await render(
			<StrictMode>
				<Preview username="nobody" onOpen={() => {}} onClose={() => {}} />
			</StrictMode>,
		);
		await until(() => container.querySelector(".settings-error") !== null);

		expect(container.querySelector(".settings-error")?.textContent).toBe(
			"No one by that name",
		);
		// No Retry: a 404 is an answer, and asking again would give the same one.
		expect(
			[...container.querySelectorAll("button")].some((button) =>
				(button.textContent ?? "").includes("Retry"),
			),
		).toBe(false);
	});

	it("says something different when it never got an answer, and offers Retry", async () => {
		/*
		 * The other half of the same rule, and the bug it exists to prevent: a timeout, a 5xx
		 * and the endpoint's own 60-per-minute 429 are not answers about a person.
		 */
		routes["GET /api/v1/users?username=asha"] = refuse(429);
		await render(
			<StrictMode>
				<Preview username="asha" onOpen={() => {}} onClose={() => {}} />
			</StrictMode>,
		);
		await until(() => container.querySelector(".settings-error") !== null);

		expect(container.querySelector(".settings-error")?.textContent).toContain(
			"Couldn't load this profile",
		);

		// Retry asks again, and the second answer is the profile — so the sentence really was
		// about the network and not about Asha.
		routes["GET /api/v1/users?username=asha"] = ok({ user: ASHA });
		await click("Retry");
		await until(() => container.textContent?.includes("Asha Rao") === true);
	});

	it("renders the tombstone rather than a blank if the lookup ever named a deleted row", async () => {
		routes["GET /api/v1/users?username=asha"] = ok({
			user: { ...ASHA, display_name: null, username: null, deleted: true },
		});
		await render(
			<StrictMode>
				<Preview username="asha" onOpen={() => {}} onClose={() => {}} />
			</StrictMode>,
		);
		await until(
			() => container.textContent?.includes("Deleted account") === true,
		);

		expect(container.textContent).not.toContain("Asha Rao");
		expect(container.textContent).not.toContain("@asha");
		expect(container.querySelector(".avatar-fallback")?.textContent).toBe("?");
	});
});

describe("Find someone", () => {
	it("takes a handle, a sigil or a link through the same parser", async () => {
		/*
		 * The pane opened from the `+` menu with nothing held. What the reader pastes is what
		 * somebody else's client gave them, so all three forms must reach one request — and
		 * the request must name the HANDLE rather than whatever was pasted around it.
		 */
		routes["GET /api/v1/users?username=asha"] = ok({ user: ASHA });
		await render(
			<StrictMode>
				<Preview username={null} onOpen={() => {}} onClose={() => {}} />
			</StrictMode>,
		);
		await settle();

		await type("https://skein.example/app/u/asha?from=sms");
		await click("Find someone");
		await until(() => container.textContent?.includes("Asha Rao") === true);

		expect(calls).toContain("GET /api/v1/users?username=asha");
	});

	it("makes no request at all for a string that cannot name anybody", async () => {
		/*
		 * The structural refusal: the button is disabled while the field holds something the
		 * `users` CHECK would reject, so a malformed handle spends none of the lookup's sixty
		 * requests a minute and no sentence has to be invented about it.
		 *
		 * The pairing deep link is the row that matters. Pasted here it resolves to nothing —
		 * it is neither of the two link shapes, and the `://` guard is what stops it being
		 * read as a bare name.
		 */
		await render(
			<StrictMode>
				<Preview username={null} onOpen={() => {}} onClose={() => {}} />
			</StrictMode>,
		);
		await settle();

		const find = () =>
			[...container.querySelectorAll("button")].find((button) =>
				(button.textContent ?? "").includes("Find someone"),
			) as HTMLButtonElement;

		for (const bad of ["a__b", "ab", "skein://link?code=123456", ""]) {
			await type(bad);
			expect([bad, find().disabled]).toEqual([bad, true]);
		}

		await type("@asha");
		expect(find().disabled).toBe(false);
		// Nothing was ever requested: every refusal above happened without a fetch.
		expect(calls).toEqual([]);
	});

	/**
	 * `Preview` seeds its whole state from its prop in a `useState` initialiser, which runs on
	 * MOUNT — and React does not remount a component whose type and position in the tree are
	 * unchanged. So "Find someone" pressed while Asha was on screen replaced the pane's props
	 * and nothing else: `user` was still Asha, the handle field only renders in the `!user`
	 * branch, and the row was a dead control until the reader happened to press Cancel first.
	 *
	 * `App.RightPane` is driven directly because that is where the fix lives — the `key` — and
	 * a missing one neither throws nor warns nor changes a prop.
	 */
	it("starts fresh every time it is opened, over a profile or over itself", async () => {
		routes["GET /api/v1/users?username=asha"] = ok({ user: ASHA });
		/*
		 * The SAME element shape every time, StrictMode included. Changing the wrapper between
		 * renders would remount the whole tree and the assertions below would hold with no
		 * `key` at all — which is the one way this test could quietly stop testing anything.
		 */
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
		const field = () =>
			container.querySelector<HTMLInputElement>('input[type="text"]');

		await render(show({ kind: "user", username: "asha", opened: 1 }));
		await until(() => container.textContent?.includes("Asha Rao") === true);
		// A profile is on screen, so there is no field to type into.
		expect(field()).toBeNull();

		await reopen(show({ kind: "user", username: null, opened: 2 }));

		expect(container.textContent).not.toContain("Asha Rao");
		expect(field()).not.toBeNull();

		await type("nobody");
		expect(field()?.value).toBe("nobody");

		await reopen(show({ kind: "user", username: null, opened: 3 }));

		expect(field()?.value).toBe("");
	});
});
