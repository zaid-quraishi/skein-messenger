// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { selectedCid } from "../src/App";
import type { WireConversation } from "../src/protocol/wire";
import * as store from "../src/store/db";
import { bump } from "../src/store/notify";
import * as session from "../src/store/session";
import { ChatList } from "../src/ui/ChatList";
import { ChatInfo } from "../src/ui/chat/Info";
import { setPinned } from "../src/ui/chat/perChat";

/** The chat-info pane's behaviour. */

const ME = "7";
const PEER = "8";
const CID = "91";

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

type Handler = (init: RequestInit | undefined) => Response | Promise<Response>;

let routes: Record<string, Handler>;
let calls: { key: string; body: unknown }[];
let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

function ok(body: unknown): Handler {
	return () => new Response(JSON.stringify(body), { status: 200 });
}

function noContent(): Handler {
	return () => new Response(null, { status: 204 });
}

/**
 * A refusal in the shape this API emits, so `toApiError` parses the envelope rather than
 * falling back to a status-derived code.
 */
function refuse(status = 422): Handler {
	return () =>
		new Response(
			JSON.stringify({ error: { code: "validation_failed", message: "no" } }),
			{ status },
		);
}

function abortError(): DOMException {
	return new DOMException("The operation was aborted.", "AbortError");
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
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		const method = init?.method ?? "GET";
		const key = `${method} ${String(input)}`;
		calls.push({
			key,
			body: typeof init?.body === "string" ? JSON.parse(init.body) : init?.body,
		});
		const handler = routes[key];
		// An unrouted request is a test asking a question it did not set up.
		if (!handler) return Promise.reject(new Error(`unrouted ${key}`));
		const signal = init?.signal;
		if (signal?.aborted) return Promise.reject(abortError());
		const answered = Promise.resolve(handler(init));
		if (!signal) return answered;
		return Promise.race([
			answered,
			new Promise<Response>((_, reject) => {
				signal.addEventListener("abort", () => reject(abortError()));
			}),
		]);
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
 * A fixed number of turns is enough for a page that awaits one request; it is not enough for
 * one that awaits a request, then an IndexedDB write of the profiles it carried, then a
 * re-render — a chain whose length in macrotasks depends on how loaded the machine is. A fixed
 * `settle()` there passes alone and fails inside a full run, which is the definition of a
 * flake; `settings.test.tsx` carries the same helper for the same reason.
 */
async function until(predicate: () => boolean, turns = 40): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1)
		await settle(1);
	if (!predicate()) throw new Error("the condition never held");
}

function buttons(): string[] {
	return [...container.querySelectorAll("button")].map(
		(node) => node.textContent ?? "",
	);
}

/** The roster has landed when a member the reader is not appears on the page. */
function rosterRendered(): boolean {
	return container.textContent?.includes("Anita") === true;
}

function findButton(text: string): HTMLButtonElement {
	const match = [...container.querySelectorAll("button")].find((button) =>
		(button.textContent ?? "").includes(text),
	);
	if (!match) throw new Error(`no button matching ${text}`);
	return match;
}

/**
 * The text input of the field whose visible label is `label`. The pane draws several
 * `input[type="text"]` — the group name, the description, the add-member handle — so a case
 * about one of them has to name which, or it asserts about whichever comes first.
 */
function describedBy(label: string): HTMLInputElement {
	const field = [
		...container.querySelectorAll<HTMLLabelElement>("label.settings-field"),
	].find((node) => (node.querySelector("span")?.textContent ?? "") === label);
	const input = field?.querySelector("input");
	if (!input) throw new Error(`no field labelled ${label}`);
	return input;
}

/**
 * That field's own Save: the `.settings-actions` row that follows it, for the same reason.
 */
function saveBeside(field: HTMLInputElement): HTMLButtonElement {
	const button = field
		.closest("label.settings-field")
		?.nextElementSibling?.querySelector<HTMLButtonElement>("button");
	if (!button) throw new Error("no Save beside that field");
	return button;
}

async function seed(over: Partial<WireConversation> = {}): Promise<void> {
	await store.putUsers([
		{ id: ME, username: "me", display_name: "Me" },
		{ id: PEER, username: "anita", display_name: "Anita" },
	]);
	await store.applyConversationDelta({
		conversations: [
			{
				id: Number(CID),
				type: "group",
				title: "Roasting club",
				last_seq: 0,
				last_rev: 1,
				participants: [{ user_id: Number(ME), role: "member" }],
				...over,
			},
		],
		users: [],
		removed: [],
		nextSince: null,
	});
}

/**
 * The roster response, whose `participants[me].role` is the ONE place this pane reads the
 * reader's own role from — never the stored conversation row, which for a group carries the
 * requester's entry and nothing else.
 */
function roster(myRole: "admin" | "member") {
	return {
		participants: [
			{ user_id: Number(ME), role: myRole },
			{ user_id: Number(PEER), role: "member" },
		],
		users: [
			{ id: Number(ME), username: "me", display_name: "Me" },
			{ id: Number(PEER), username: "anita", display_name: "Anita" },
		],
		description: "the room",
	};
}

const ROSTER = `GET /api/v1/conversations/${CID}/participants`;

async function openInfo(ready: () => boolean = rosterRendered): Promise<void> {
	await render(
		<StrictMode>
			<ChatInfo cid={CID} me={ME} onBack={() => {}} onLeft={() => {}} />
		</StrictMode>,
	);
	// Waited on rather than counted out: the pane fetches, writes the profiles the answer
	// carried, and re-renders from the store, and asserting mid-chain is how a suite acquires
	// a case that passes alone and fails in a full run.
	await until(ready);
}

describe("the role gate, as a table", () => {
	/*
	 * Three readers, one group, and the question is which controls exist. Exact rather than
	 * "contains", because the failure this defends against is ADDITIVE: a control drawn for
	 * somebody the server will refuse.
	 */
	it("shows a plain member the description, the members and the way out — and nothing else", async () => {
		routes[ROSTER] = ok(roster("member"));
		await seed();
		await openInfo();

		expect(container.textContent).toContain("the room");
		expect(container.textContent).toContain("Anita");
		expect(buttons().some((label) => label.includes("Leave group"))).toBe(true);
		// The whole admin half: the name field, the permission switches, the invite section
		// and the two per-member controls.
		expect(container.textContent).not.toContain("Group name");
		expect(container.textContent).not.toContain("Permissions");
		expect(container.textContent).not.toContain("Invite link");
		expect(buttons().some((label) => label.includes("Promote"))).toBe(false);
		expect(buttons().some((label) => label.includes("Remove"))).toBe(false);
		// And the photo, which is the title's gate: this group has `members_can_edit_info`
		// closed, so a plain member may change neither.
		expect(buttons().some((label) => label.includes("Change photo"))).toBe(
			false,
		);
		// No Save anywhere: the description is a paragraph for this reader, and the two fields
		// a Save would belong to are not drawn at all.
		expect(buttons().some((label) => label.includes("Save"))).toBe(false);
		/*
		 * Exactly one text field, and it is the handle box. Add is offered to EVERY member —
		 * the server's own gate, and deliberately not the admin gate beside it — so the
		 * assertion is not "no inputs" but "only that one", which is what would fail if the
		 * title or the description quietly became editable.
		 */
		const fields = [...container.querySelectorAll('input[type="text"]')];
		expect(fields.map((node) => node.getAttribute("placeholder"))).toEqual([
			"@username",
		]);
		expect(buttons().some((label) => label.includes("Add"))).toBe(true);
	});

	it("shows an admin the whole tree", async () => {
		routes[ROSTER] = ok(roster("admin"));
		await seed();
		await openInfo();

		expect(container.textContent).toContain("Group name");
		expect(container.textContent).toContain("Permissions");
		expect(container.textContent).toContain("Invite link");
		expect(buttons().some((label) => label.includes("Change photo"))).toBe(
			true,
		);
		expect(buttons().some((label) => label.includes("Promote"))).toBe(true);
		expect(buttons().some((label) => label.includes("Remove"))).toBe(true);
	});

	it("gives an edit-info member the name, the photo and the description — and still no permissions or invite", async () => {
		routes[ROSTER] = ok(roster("member"));
		await seed({ members_can_edit_info: true });
		await openInfo();

		// Two editable fields now — the name and the description — plus the handle box.
		const fields = [...container.querySelectorAll('input[type="text"]')].map(
			(node) => node.getAttribute("placeholder"),
		);
		expect(fields).toContain("Add a group description");
		expect(container.textContent).toContain("Group name");
		expect(buttons().some((label) => label.includes("Change photo"))).toBe(
			true,
		);
		expect(buttons().some((label) => label.includes("Save"))).toBe(true);
		// The admin half is still the admin's.
		expect(container.textContent).not.toContain("Permissions");
		expect(container.textContent).not.toContain("Invite link");
		expect(buttons().some((label) => label.includes("Promote"))).toBe(false);
	});
});

describe("a per-chat setting is a direct write with a revert", () => {
	it("keeps the flip when the server takes it", async () => {
		routes[`PUT /api/v1/conversations/${CID}/pinned`] = noContent();
		await seed();
		const row = await store.conversation(CID);
		if (!row) throw new Error("no conversation");

		expect(await setPinned(row, true)).toBe(true);
		expect(calls.at(-1)?.body).toEqual({ pinned: true });
		expect((await store.conversation(CID))?.pinned).toBe(true);
	});

	it("puts the previous value back when the server refuses", async () => {
		/* The half that is easy to forget and impossible to notice. */
		routes[`PUT /api/v1/conversations/${CID}/pinned`] = refuse();
		await seed();
		const row = await store.conversation(CID);
		if (!row) throw new Error("no conversation");

		expect(await setPinned(row, true)).toBe(false);
		expect((await store.conversation(CID))?.pinned).toBe(false);
	});
});

describe("the folder strip", () => {
	it("renders a tab per folder and filters the list by it", async () => {
		/*
		 * The folders come from the delta — the array rides every response whole — and the
		 * strip is rendered from the `meta` row it is stored in. The filter applies to the
		 * LIVE pool only, which is the phone's arrangement: "what have I archived" is asked of
		 * the account rather than of a folder.
		 */
		await store.putUsers([{ id: PEER, username: "anita" }]);
		await store.applyConversationDelta({
			conversations: [
				{
					id: 1,
					type: "group",
					title: "Work chat",
					folder_id: 3,
					last_message_at: "2026-09-02T10:00:00Z",
				},
				{
					id: 2,
					type: "group",
					title: "Home chat",
					folder_id: null,
					last_message_at: "2026-09-02T09:00:00Z",
				},
			],
			users: [],
			removed: [],
			nextSince: null,
			folders: [{ id: 3, name: "Work", position: 0 }],
		});

		await render(
			<StrictMode>
				<ChatList
					me={ME}
					selected={null}
					onSelect={() => {}}
					onOpenSettings={() => {}}
					onJoin={() => {}}
					onFind={() => {}}
				/>
			</StrictMode>,
		);
		await until(() => container.querySelectorAll(".folder-tab").length === 2);

		const tabs = [...container.querySelectorAll(".folder-tab")].map(
			(node) => node.textContent ?? "",
		);
		expect(tabs).toEqual(["All", "Work"]);
		expect(container.textContent).toContain("Work chat");
		expect(container.textContent).toContain("Home chat");

		await click(container.querySelectorAll(".folder-tab")[1]);
		expect(container.textContent).toContain("Work chat");
		// The filter is the whole point of the tab: a chat filed nowhere is not in "Work".
		expect(container.textContent).not.toContain("Home chat");
	});

	it("falls back to All when the folder it was filtering by is deleted", async () => {
		/*
		 * The delta replaces the whole `folders` array on every response, so deleting "Work"
		 * on the phone empties it here — while the tab state still names the folder that is
		 * gone. Filtering by it matched nothing, and because the strip is only rendered when
		 * there are folders, the control that could have cleared the filter was gone too: a
		 * permanently blank list, no empty-state line (there ARE conversations), and no way
		 * back short of reloading the tab.
		 */
		await store.applyConversationDelta({
			conversations: [
				{ id: 1, type: "group", title: "Work chat", folder_id: 3 },
				{ id: 2, type: "group", title: "Home chat", folder_id: null },
			],
			users: [],
			removed: [],
			nextSince: null,
			folders: [{ id: 3, name: "Work", position: 0 }],
		});
		await render(
			<StrictMode>
				<ChatList
					me={ME}
					selected={null}
					onSelect={() => {}}
					onOpenSettings={() => {}}
					onJoin={() => {}}
					onFind={() => {}}
				/>
			</StrictMode>,
		);
		await until(() => container.querySelectorAll(".folder-tab").length === 2);
		await click(container.querySelectorAll(".folder-tab")[1]);
		expect(container.textContent).not.toContain("Home chat");

		// The phone deletes the folder. The next delta says so by serving an empty array.
		await act(async () => {
			await store.applyConversationDelta({
				conversations: [],
				users: [],
				removed: [],
				nextSince: null,
				folders: [],
			});
			bump();
		});
		await until(() => container.querySelectorAll(".folder-tab").length === 0);

		// Both chats are back, which is the property: a selection is only as live as the set
		// it is read against.
		expect(container.textContent).toContain("Work chat");
		expect(container.textContent).toContain("Home chat");
	});
});

describe("the archive is a destination you can always leave", () => {
	it("keeps the way back when the last archived chat is unarchived from inside it", async () => {
		await store.applyConversationDelta({
			conversations: [
				{ id: 1, type: "group", title: "Live chat" },
				{
					id: 2,
					type: "group",
					title: "Old chat",
					archived_at: "2026-09-01T10:00:00Z",
				},
			],
			users: [],
			removed: [],
			nextSince: null,
		});
		await render(
			<StrictMode>
				<ChatList
					me={ME}
					selected={null}
					onSelect={() => {}}
					onOpenSettings={() => {}}
					onJoin={() => {}}
					onFind={() => {}}
				/>
			</StrictMode>,
		);
		await until(() => buttons().some((label) => label === "Archived"));
		await click(findButton("Archived"));
		expect(container.textContent).toContain("Old chat");
		expect(container.textContent).not.toContain("Live chat");

		// Unarchived — by the row menu in the product, by the write it performs here.
		await act(async () => {
			await store.patchConversation("2", { archived_at: null });
			bump();
		});
		await until(() => buttons().some((label) => label.includes("Back")));

		// Still in the archived view, and still able to leave it.
		expect(buttons().some((label) => label.includes("Back"))).toBe(true);
		await click(findButton("Back"));
		expect(container.textContent).toContain("Live chat");
		expect(container.textContent).toContain("Old chat");
	});
});

describe("a role write re-reads the roster", () => {
	it("asks the server again rather than guessing the new state", async () => {
		let served = 0;
		routes[ROSTER] = () => {
			served += 1;
			// The second answer is the world after the write: Anita is an admin now.
			const body = roster("admin");
			if (served > 1)
				body.participants = [
					{ user_id: Number(ME), role: "admin" },
					{ user_id: Number(PEER), role: "admin" },
				];
			return new Response(JSON.stringify(body), { status: 200 });
		};
		routes[`PUT /api/v1/conversations/${CID}/participants/${PEER}/role`] =
			noContent();
		await seed();
		await openInfo();

		const before = calls.filter((call) => call.key === ROSTER).length;
		await click(findButton("Promote"));
		await until(() => buttons().some((label) => label.includes("Demote")));

		expect(
			calls.some((call) => call.body && "role" in (call.body as object)),
		).toBe(true);
		// A SECOND read, after the write — not a patched local list.
		expect(calls.filter((call) => call.key === ROSTER).length).toBeGreaterThan(
			before,
		);
		// And the row re-derives from the answer: the verb has flipped.
		expect(buttons().some((label) => label.includes("Demote"))).toBe(true);
	});
});

describe("the block state is read on open", () => {
	/*
	 * This client holds no local blocks mirror and nothing in the delta carries one, so the
	 * pane asks `GET /blocks` when it opens and offers the verb the answer implies. A guess
	 * would offer to block somebody who is already blocked, or the reverse — and the reader
	 * would only find out by pressing it.
	 */
	async function openDm(blocked: boolean): Promise<void> {
		routes["GET /api/v1/blocks"] = ok({
			blocks: blocked ? [{ user_id: Number(PEER) }] : [],
			users: [],
		});
		routes[`GET /api/v1/users/${PEER}/presence`] = ok({
			presence: { state: "hidden" },
		});
		await store.putUsers([
			{ id: ME, username: "me", display_name: "Me" },
			{ id: PEER, username: "anita", display_name: "Anita" },
		]);
		await store.applyConversationDelta({
			conversations: [
				{
					id: Number(CID),
					type: "dm",
					participants: [
						{ user_id: Number(ME), role: "member" },
						{ user_id: Number(PEER), role: "member" },
					],
				},
			],
			users: [],
			removed: [],
			nextSince: null,
		});
		/*
		 * A DM's pane fetches no roster, so what it waits for is the ending row itself — drawn
		 * only once `GET /blocks` has answered, because a guessed verb would be worse than a
		 * moment's blank. The wait is on the ROW rather than on either word: "Unblock" does
		 * not contain "Block", so a predicate written on one verb would sit out the whole
		 * timeout whenever the answer was the other one.
		 */
		await openInfo(() => container.querySelector(".settings-danger") !== null);
	}

	it("offers Block when the server holds none", async () => {
		await openDm(false);
		expect(buttons().some((label) => label.includes("Block"))).toBe(true);
		expect(buttons().some((label) => label.includes("Unblock"))).toBe(false);
	});

	it("offers Unblock when the server names the peer", async () => {
		await openDm(true);
		expect(buttons().some((label) => label.includes("Unblock"))).toBe(true);
	});
});

describe("a shared setting the server confirms is written locally", () => {
	/**
	 * The one "Send messages" switch, re-found after every render — React replaces the node.
	 */
	function sendSwitch(): HTMLInputElement {
		const match = [
			...container.querySelectorAll<HTMLInputElement>('input[type="checkbox"]'),
		].find((node) =>
			node.closest("label")?.textContent?.includes("Send messages"),
		);
		if (!match) throw new Error("no members_can_send switch");
		return match;
	}

	it("turns a permission off and straight back on, with no delta in between", async () => {
		/*
		 * The half a 204 hides. `PUT …/permissions` answers no content, so the new state is
		 * knowable only as the value that was sent — and this client syncs on edges, never on a
		 * timer (`session/runtime.ts`), so the conversation delta that would otherwise correct
		 * the row does not arrive until the socket resubscribes or the tab reloads.
		 *
		 * Without a local write the switch is a controlled input whose `checked` still reads
		 * the stored `true`, so React restores it after the change event and the second press
		 * sends `false` a second time.
		 */
		routes[ROSTER] = ok(roster("admin"));
		routes[`PUT /api/v1/conversations/${CID}/permissions`] = noContent();
		await seed();
		await openInfo();

		expect(sendSwitch().checked).toBe(true);

		await click(sendSwitch());
		expect(calls.at(-1)?.body).toEqual({
			setting: "members_can_send",
			value: false,
		});
		expect(sendSwitch().checked).toBe(false);
		expect((await store.conversation(CID))?.members_can_send).toBe(false);

		// THE ASSERTION: the second press is the other direction. It can only be that if the
		// first one settled in the store.
		await click(sendSwitch());
		expect(calls.at(-1)?.body).toEqual({
			setting: "members_can_send",
			value: true,
		});
		expect(sendSwitch().checked).toBe(true);
	});

	it("keeps the saved title on screen, for the same reason", async () => {
		// The gate is now edit-info's, so an admin still has the field: this case is about the
		// settle, not about who may see it.
		routes[ROSTER] = ok(roster("admin"));
		routes[`PUT /api/v1/conversations/${CID}/title`] = noContent();
		await seed();
		await openInfo();

		const field =
			container.querySelector<HTMLInputElement>('input[type="text"]');
		if (!field) throw new Error("no title field");
		await act(async () => {
			const setter = Object.getOwnPropertyDescriptor(
				HTMLInputElement.prototype,
				"value",
			)?.set;
			setter?.call(field, "Roasting club HQ");
			field.dispatchEvent(new Event("input", { bubbles: true }));
		});
		await click(findButton("Save"));

		expect(calls.at(-1)?.body).toEqual({ title: "Roasting club HQ" });
		// The draft is dropped on success, so what is on screen afterwards is the STORE's
		// title — which has to have been written, or the field snaps back to the old name.
		expect((await store.conversation(CID))?.title).toBe("Roasting club HQ");
		expect(
			container.querySelector<HTMLInputElement>('input[type="text"]')?.value,
		).toBe("Roasting club HQ");
	});

	it("keeps the saved description over a roster read that was issued before it", async () => {
		/*
		 * The settle is not enough on its own, and the interleaving that undoes it is two
		 * ordinary presses rather than a millisecond: the pane re-reads the roster after every
		 * membership write, that response carries the description as the server serialised it,
		 * and nothing disables this Save while such a read is out — the member list's latch is
		 * its own and only runs the other way. So: Promote, then Save. The role write's re-read
		 * leaves before the description commits, answers with the old text, lands last, and
		 * repaints the saved description away with no refusal line anywhere.
		 */
		const ROLE = `PUT /api/v1/conversations/${CID}/participants/${PEER}/role`;
		let held = "the room";
		let holdNext = false;
		let release = () => {};
		routes[ROSTER] = () => {
			const answer = () =>
				new Response(
					JSON.stringify({ ...roster("admin"), description: held }),
					{
						status: 200,
					},
				);
			if (!holdNext) return answer();
			holdNext = false;
			// Serialised on release, but from a body captured now — the same thing the server
			// does when it reads inside its own request.
			const body = answer();
			return new Promise<Response>((resolve) => {
				release = () => resolve(body);
			});
		};
		routes[ROLE] = noContent();
		routes[`PUT /api/v1/conversations/${CID}/description`] = (init) => {
			held = String(
				(JSON.parse(String(init?.body)) as { description: string }).description,
			);
			return new Response(null, { status: 204 });
		};
		await seed();
		await openInfo();

		// The stale read: the role write's re-read is held, so it is still in flight when the
		// description is saved — and it already holds "the room".
		holdNext = true;
		await click(findButton("Promote"));

		const field = describedBy("Description");
		await act(async () => {
			const setter = Object.getOwnPropertyDescriptor(
				HTMLInputElement.prototype,
				"value",
			)?.set;
			setter?.call(field, "the tasting room");
			field.dispatchEvent(new Event("input", { bubbles: true }));
		});
		await click(saveBeside(field));
		expect(held).toBe("the tasting room");

		// The stale answer arrives last, which is the whole failure: before the fix it landed
		// on a field that had already settled the new text and put the old one back.
		release();
		await settle(24);

		expect(describedBy("Description").value).toBe("the tasting room");
		// And no refusal was drawn: the write succeeded, and a revert with a refusal line at
		// least tells the reader something. This one told them nothing.
		expect(container.querySelector(".settings-error")).toBeNull();
	});
});

describe("a write whose new value only the SERVER can name pulls the delta", () => {
	/* `settle` covers a write whose outcome the caller already holds. */
	const UPLOAD = `POST /api/v1/conversations/${CID}/avatar`;
	const LEAVE = `DELETE /api/v1/conversations/${CID}/participants/me`;
	const DELTA = "GET /api/v1/conversations";

	function deltaCount(): number {
		return calls.filter((call) => call.key === DELTA).length;
	}

	it("fetches the new photograph after an upload, rather than waiting for an edge", async () => {
		routes[ROSTER] = ok(roster("admin"));
		routes[UPLOAD] = noContent();
		// The world after the upload: the reference the server minted from the bytes, which is
		// the one thing the 204 could not tell the client.
		routes[DELTA] = ok({
			conversations: [
				{
					id: Number(CID),
					type: "group",
					title: "Roasting club",
					avatar_url: "av-new",
					participants: [{ user_id: Number(ME), role: "admin" }],
				},
			],
			users: [],
			removed: [],
			next_since: null,
			has_more: false,
		});
		await seed({ avatar_url: "av-old" });
		await openInfo();
		expect((await store.conversation(CID))?.avatar_url).toBe("av-old");

		const input =
			container.querySelector<HTMLInputElement>('input[type="file"]');
		if (!input) throw new Error("no file input");
		const file = new File([new Uint8Array([1, 2, 3])], "cat.png", {
			type: "image/png",
		});
		Object.defineProperty(input, "files", {
			configurable: true,
			get: () => [file],
		});
		await act(async () => {
			input.dispatchEvent(new Event("change", { bubbles: true }));
		});
		await until(() => deltaCount() > 0);
		await settle(4);

		expect(calls.some((call) => call.key === UPLOAD)).toBe(true);
		expect((await store.conversation(CID))?.avatar_url).toBe("av-new");
	});

	it("fetches the delta after leaving, so the row the reader left goes", async () => {
		routes[ROSTER] = ok(roster("member"));
		routes[LEAVE] = noContent();
		// A leave bumps `delta_at`, so the conversation comes back named in `removed` — the
		// one path that also reaches this account's other devices.
		routes[DELTA] = ok({
			conversations: [],
			users: [],
			removed: [Number(CID)],
			next_since: null,
			has_more: false,
		});
		await seed();
		let left = 0;
		await render(
			<StrictMode>
				<ChatInfo
					cid={CID}
					me={ME}
					onBack={() => {}}
					onLeft={() => {
						left += 1;
					}}
				/>
			</StrictMode>,
		);
		await until(rosterRendered);

		await click(findButton("Leave group"));
		await click(findButton("Leave group"));
		await until(() => deltaCount() > 0);
		await settle(4);

		expect(left).toBe(1);
		expect(await store.conversation(CID)).toBeUndefined();
	});
});

describe("the chat list marks the conversation the open pane is about", () => {
	it("keeps the row highlighted while its info pane is open", () => {
		/*
		 * The info pane is a pane ABOUT a conversation, so the list's selection follows it.
		 * Read from `pane.kind === "conversation"` alone, opening a chat's info cleared every
		 * highlight on the wide layout — where the list is still on screen beside the pane —
		 * so nothing said which chat the pane in front of the reader described, and Back was
		 * the only way to recover the cue.
		 */
		expect(selectedCid({ kind: "conversation", cid: CID })).toBe(CID);
		expect(selectedCid({ kind: "info", cid: CID })).toBe(CID);
		// And the three panes that are about no conversation still select none. `opened` is
		// the per-open identity the two link panes are keyed on (`App.tsx`); it names no
		// conversation, so it changes nothing here.
		expect(selectedCid({ kind: "settings" })).toBeNull();
		expect(selectedCid({ kind: "join", code: null, opened: 1 })).toBeNull();
		expect(selectedCid({ kind: "user", username: null, opened: 2 })).toBeNull();
		expect(selectedCid(null)).toBeNull();
	});
});

describe("the timer picker follows the roster, not the stored row", () => {
	/*
	 * The stored conversation row carries the requester's own participant entry and is
	 * refreshed by the delta on EDGES only, so an admin demoted on another device keeps `role:
	 * "admin"` there until something else happens. The pane already re-reads the roster and
	 * hides the member controls and the permission switches from that answer; the timer was
	 * still gated on the stored row, so it survived a demotion the rest of the pane had
	 * already acted on — and picking a duration wrote locally, took a 403 and reverted with
	 * nothing said. A control that can only fail, failing invisibly.
	 */
	it("hides it when the roster says the reader is no longer an admin", async () => {
		routes[ROSTER] = ok(roster("member"));
		await seed({ participants: [{ user_id: Number(ME), role: "admin" }] });
		await openInfo();

		expect(container.querySelector(".settings-timer")).toBeNull();
		expect(container.textContent).not.toContain("Disappearing messages");
	});

	it("draws it when the roster agrees the reader is one", async () => {
		routes[ROSTER] = ok(roster("admin"));
		await seed({ participants: [{ user_id: Number(ME), role: "member" }] });
		await openInfo();

		expect(container.querySelector(".settings-timer")).not.toBeNull();
	});
});

describe("the member list", () => {
	/** The `<li>` whose text names `who`. */
	function line(who: string): HTMLElement {
		const match = [
			...container.querySelectorAll<HTMLElement>(
				".settings-list .settings-line",
			),
		].find((node) => (node.textContent ?? "").includes(who));
		if (!match) throw new Error(`no member row for ${who}`);
		return match;
	}

	it("draws no Remove on the reader's own row, and keeps Demote there", async () => {
		/*
		 * `DELETE …/participants/{me}` is refused unconditionally — `422 use_leave`, raised
		 * before the transaction opens — so the control could never do anything but flash the
		 * pane's refusal line and spend a client-error budget that revokes devices. It is the
		 * one row this component's own rule had not been applied to.
		 *
		 * Demote stays, and that is the other half: the server ALLOWS a self-demotion once
		 * somebody else is an admin ("promote someone, then demote yourself"), so hiding it
		 * would hide a write that works.
		 */
		routes[ROSTER] = ok(roster("admin"));
		await seed();
		await openInfo();

		const mine = line("Me");
		expect(
			[...mine.querySelectorAll("button")].map((node) => node.textContent),
		).toEqual(["Demote"]);
		const theirs = line("Anita");
		expect(
			[...theirs.querySelectorAll("button")].map((node) => node.textContent),
		).toEqual(["Promote", "Remove", "Report"]);
	});

	it("takes one write per press, however fast the presses come", async () => {
		/*
		 * Without a latch, a double-press on Promote issues two role writes and two roster
		 * re-reads, and a double-press on Remove issues a DELETE for somebody already gone —
		 * whose 4xx draws the pane's refusal line over a removal that in fact succeeded. Every
		 * one of those 4xx also spends the budget `ThrottleClientErrors` counts toward
		 * revoking this device, which is why a double-press is a defect rather than a waste.
		 */
		const ROLE = `PUT /api/v1/conversations/${CID}/participants/${PEER}/role`;
		const gate = { release: () => {} };
		routes[ROSTER] = ok(roster("admin"));
		routes[ROLE] = () =>
			new Promise<Response>((resolve) => {
				gate.release = () => resolve(new Response(null, { status: 204 }));
			});
		await seed();
		await openInfo();

		await click(findButton("Promote"));
		await click(findButton("Promote"));
		expect(calls.filter((call) => call.key === ROLE)).toHaveLength(1);

		gate.release();
		await settle(8);
		expect(calls.filter((call) => call.key === ROLE)).toHaveLength(1);
	});

	it("names a deleted member by the tombstone, not the blank a null name would leave", async () => {
		routes[ROSTER] = ok({
			...roster("admin"),
			users: [
				{ id: Number(ME), username: "me", display_name: "Me" },
				{
					id: Number(PEER),
					username: null,
					display_name: null,
					deleted: true,
				},
			],
		});
		await seed();
		await openInfo(
			() => container.textContent?.includes("Deleted account") === true,
		);

		expect(container.textContent).not.toContain("Anita");
		const tombstoned = line("Deleted account");
		// The monogram is a bare "?" — `Media.tsx`'s `deleted` prop threaded through, never an
		// initial of "Deleted account" or of the row's own carried handle.
		expect(tombstoned.querySelector(".avatar-fallback")?.textContent).toBe("?");
	});
});

describe("a DM with a deleted peer", () => {
	it('draws the tombstone "?" on the header, not an initial of its own name', async () => {
		await store.putUsers([
			{ id: ME, username: "me", display_name: "Me" },
			{ id: PEER, username: null, display_name: null, deleted: true },
		]);
		await store.applyConversationDelta({
			conversations: [
				{
					id: Number(CID),
					type: "dm",
					last_seq: 0,
					last_rev: 1,
					participants: [
						{ user_id: Number(ME), role: "member" },
						{ user_id: Number(PEER), role: "member" },
					],
				},
			],
			users: [],
			removed: [],
			nextSince: null,
		});
		routes["GET /api/v1/blocks"] = ok({ blocks: [] });
		await openInfo(
			() => container.textContent?.includes("Deleted account") === true,
		);

		const avatar = container.querySelector(".settings-avatar .avatar-fallback");
		expect(avatar?.textContent).toBe("?");
	});
});
