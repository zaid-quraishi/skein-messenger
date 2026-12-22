// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { WireConversation } from "../src/protocol/wire";
import * as store from "../src/store/db";
import {
	FAR_FUTURE,
	isMarkedUnread,
	type LocalConversation,
	unreadOf,
} from "../src/store/map";
import * as session from "../src/store/session";
import { ChatInfo } from "../src/ui/chat/Info";
import { RowMenu } from "../src/ui/chat/RowMenu";

const ME = "7";
const PEER = "8";
const CID = "91";
const NOW = Date.UTC(2026, 8, 23, 10, 0, 0);
const HOUR = 60 * 60 * 1000;

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

type Handler = () => Response;
let routes: Record<string, Handler>;
let calls: { key: string; body: unknown }[];
let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

const noContent: Handler = () => new Response(null, { status: 204 });
const refuse: Handler = () =>
	new Response(
		JSON.stringify({ error: { code: "forbidden", message: "no" } }),
		{ status: 403 },
	);

const UNREAD = `POST /api/v1/conversations/${CID}/unread`;
const READ = `POST /api/v1/conversations/${CID}/read`;
const MUTED = `PUT /api/v1/conversations/${CID}/muted`;
const ROSTER = `GET /api/v1/conversations/${CID}/participants`;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	vi.spyOn(Date, "now").mockReturnValue(NOW);
	container = document.createElement("div");
	document.body.append(container);
	routes = {};
	calls = [];
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		const key = `${init?.method ?? "GET"} ${String(input)}`;
		calls.push({
			key,
			body: typeof init?.body === "string" ? JSON.parse(init.body) : init?.body,
		});
		const handler = routes[key];
		if (!handler) return Promise.reject(new Error(`unrouted ${key}`));
		return Promise.resolve(handler());
	}) as unknown as typeof fetch;
});

afterEach(async () => {
	vi.restoreAllMocks();
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
	session.clear();
});

async function settle(turns = 4): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

async function until(predicate: () => boolean, turns = 40): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1)
		await settle(1);
	if (!predicate()) throw new Error("the condition never held");
}

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

async function click(node: Element | null | undefined): Promise<void> {
	if (!node) throw new Error("nothing to click");
	await act(async () => {
		(node as HTMLElement).click();
	});
	await settle();
}

function items(): string[] {
	return [...container.querySelectorAll(".menu-item")].map(
		(node) => node.textContent ?? "",
	);
}

function item(text: string): HTMLElement {
	const match = [...container.querySelectorAll<HTMLElement>(".menu-item")].find(
		(node) => node.textContent === text,
	);
	if (!match)
		throw new Error(`no menu item "${text}" in ${items().join(", ")}`);
	return match;
}

/** A DM with `lastSeq` messages, my own record read to `myRead`, and the mark as given. */
async function seed(
	lastSeq: number,
	myRead: number,
	over: Partial<WireConversation> = {},
): Promise<LocalConversation> {
	await store.applyConversationDelta({
		conversations: [
			{
				id: CID,
				type: "dm",
				last_seq: lastSeq,
				last_rev: lastSeq,
				participants: [
					{ user_id: ME, role: "member", last_read_seq: myRead },
					{ user_id: PEER, role: "member", last_read_seq: lastSeq },
				],
				...over,
			},
		],
		users: [],
		removed: [],
		nextSince: null,
	});
	return held();
}

async function held(): Promise<LocalConversation> {
	const row = await store.conversation(CID);
	if (!row) throw new Error("the conversation is not held");
	return row;
}

/** The menu, open, over the row as the store holds it — what the chat list renders. */
async function openMenu(row: LocalConversation): Promise<void> {
	await render(
		<RowMenu
			row={row}
			me={ME}
			folders={[]}
			open={true}
			onOpenChange={() => {}}
		/>,
	);
}

describe("the mark verb, as a table", () => {
	it.each([
		["nothing unread, not marked", 5, 5, false, "Mark as unread"],
		["three unread, not marked", 5, 2, false, "Mark as read"],
		["nothing unread, marked", 5, 5, true, "Mark as read"],
		["three unread, marked", 5, 2, true, "Mark as read"],
	])(
		"offers the right verb FIRST: %s",
		async (_, lastSeq, myRead, marked, verb) => {
			await openMenu(await seed(lastSeq, myRead, { marked_unread: marked }));

			expect(items()[0]).toBe(verb);
		},
	);
});

describe("Mark as unread", () => {
	it("draws the mark at once and posts the flag, moving no watermark", async () => {
		routes[UNREAD] = noContent;
		await openMenu(await seed(5, 5));

		await click(item("Mark as unread"));

		const row = await held();
		expect(isMarkedUnread(row)).toBe(true);
		expect(unreadOf(row, ME)).toBe(0);
		expect(calls.map((each) => each.key)).toEqual([UNREAD]);
	});

	it("takes the mark back when the server refuses", async () => {
		routes[UNREAD] = refuse;
		await openMenu(await seed(5, 5));

		await click(item("Mark as unread"));
		await until(() => calls.length === 1);
		await settle();

		expect(isMarkedUnread(await held())).toBe(false);
	});
});

describe("Mark as read", () => {
	it("clears the count and the mark at once, and posts /read at the newest seq", async () => {
		routes[READ] = noContent;
		await openMenu(await seed(5, 2, { marked_unread: true }));

		await click(item("Mark as read"));

		const row = await held();
		expect(unreadOf(row, ME)).toBe(0);
		expect(isMarkedUnread(row)).toBe(false);
		expect(calls).toEqual([
			{ key: READ, body: { v: 1, t: "read", cid: CID, d: { seq: 5 } } },
		]);
	});

	it("puts the count and the mark back when the server refuses", async () => {
		routes[READ] = refuse;
		await openMenu(await seed(5, 2, { marked_unread: true }));

		await click(item("Mark as read"));
		await until(() => calls.length === 1);
		await settle();

		const row = await held();
		expect(unreadOf(row, ME)).toBe(3);
		expect(isMarkedUnread(row)).toBe(true);
	});
});

describe("Mute asks how long", () => {
	it.each([
		["8 hours", NOW + 8 * HOUR],
		["1 week", NOW + 7 * 24 * HOUR],
		["Always", FAR_FUTURE],
	])(
		"writes %s as the right instant, from the row menu",
		async (label, until) => {
			routes[MUTED] = noContent;
			await openMenu(await seed(5, 5));

			await click(item("Mute"));
			// The second panel names the question and offers the three, and nothing is written
			// yet.
			expect(container.textContent).toContain("Mute notifications for…");
			expect(items()).toEqual(["8 hours", "1 week", "Always"]);
			expect(calls).toEqual([]);

			await click(item(label));

			expect(calls).toEqual([
				{ key: MUTED, body: { muted_until: new Date(until).toISOString() } },
			]);
			expect((await held()).muted_until).toBe(until);
		},
	);

	it("unmutes with one tap", async () => {
		routes[MUTED] = noContent;
		await openMenu(await seed(5, 5, { muted_until: "2100-01-01T00:00:00Z" }));

		await click(item("Unmute"));

		expect(calls).toEqual([{ key: MUTED, body: { muted_until: null } }]);
		expect((await held()).muted_until).toBeNull();
	});
});

describe("keyboard focus through the menu's second panels", () => {
	/*
	 * Choosing Mute or Move to folder swaps the panel, which unmounts the focused button. With
	 * nothing moving focus it fell to <body>: the next Tab went to the top of the page, and
	 * Escape — handled on the buttons — stopped working.
	 */
	function menuButton(): HTMLElement {
		const button = container.querySelector<HTMLElement>(".head-menu-button");
		if (!button) throw new Error("no menu button");
		return button;
	}

	it.each([
		["Mute", "8 hours"],
		["Move to folder", "None"],
	])("%s moves focus to its first choice", async (opener, first) => {
		await openMenu(await seed(5, 5));

		item(opener).focus();
		await click(item(opener));

		expect(document.activeElement).toBe(item(first));
	});

	it("choosing returns focus to the menu button", async () => {
		routes[MUTED] = noContent;
		await openMenu(await seed(5, 5));
		item("Mute").focus();
		await click(item("Mute"));

		await click(item("8 hours"));

		expect(document.activeElement).toBe(menuButton());
	});
});

describe("the info page's Muted checkbox asks how long too", () => {
	function mutedBox(): HTMLInputElement {
		const label = [
			...container.querySelectorAll<HTMLLabelElement>("label.settings-toggle"),
		].find((node) => node.textContent?.includes("Muted"));
		const input = label?.querySelector("input");
		if (!input) throw new Error("no Muted checkbox");
		return input;
	}

	function choice(text: string): HTMLInputElement {
		const label = [
			...container.querySelectorAll<HTMLLabelElement>("label.settings-option"),
		].find((node) => node.textContent === text);
		const input = label?.querySelector("input");
		if (!input) throw new Error(`no choice "${text}"`);
		return input;
	}

	async function openInfo(over: Partial<WireConversation> = {}): Promise<void> {
		routes[ROSTER] = () =>
			new Response(
				JSON.stringify({
					participants: [
						{ user_id: Number(ME), role: "member" },
						{ user_id: Number(PEER), role: "member" },
					],
					users: [
						{ id: Number(PEER), username: "anita", display_name: "Anita" },
					],
					description: null,
				}),
				{ status: 200 },
			);
		await seed(5, 5, { type: "group", title: "Roasting club", ...over });
		await render(
			<StrictMode>
				<ChatInfo cid={CID} me={ME} onBack={() => {}} onLeft={() => {}} />
			</StrictMode>,
		);
		await until(() => container.textContent?.includes("Anita") === true);
		calls = [];
	}

	function button(text: string): HTMLButtonElement {
		const match = [
			...container.querySelectorAll<HTMLButtonElement>("fieldset button"),
		].find((node) => node.textContent === text);
		if (!match) throw new Error(`no "${text}" button beside the choices`);
		return match;
	}

	it.each([
		["8 hours", NOW + 8 * HOUR],
		["1 week", NOW + 7 * 24 * HOUR],
		["Always", FAR_FUTURE],
	])(
		"ticking it offers the three, and %s then Mute writes its instant",
		async (label, until) => {
			routes[MUTED] = noContent;
			await openInfo();

			await click(mutedBox());
			// Ticking asks; it does not mute for ever on its own any more.
			expect(calls).toEqual([]);

			await click(choice(label));
			await click(button("Mute"));

			expect(calls).toEqual([
				{ key: MUTED, body: { muted_until: new Date(until).toISOString() } },
			]);
			expect((await held()).muted_until).toBe(until);
		},
	);

	it("choosing a duration (what an arrow key does) mutes nothing yet", async () => {
		routes[MUTED] = noContent;
		await openInfo();
		await click(mutedBox());

		await click(choice("1 week"));

		expect(calls).toEqual([]);
		expect(choice("1 week").checked).toBe(true);
		expect(choice("Always")).toBeTruthy();
	});

	it("Cancel stops asking and writes nothing", async () => {
		await openInfo();
		await click(mutedBox());

		await click(button("Cancel"));

		expect(calls).toEqual([]);
		expect(mutedBox().checked).toBe(false);
		expect(container.textContent).not.toContain("Mute notifications for…");
	});

	it("unticking unmutes at once", async () => {
		routes[MUTED] = noContent;
		await openInfo({ muted_until: new Date(NOW + 8 * HOUR).toISOString() });

		expect(mutedBox().checked).toBe(true);
		await click(mutedBox());

		expect(calls).toEqual([{ key: MUTED, body: { muted_until: null } }]);
		expect((await held()).muted_until).toBeNull();
	});
});
