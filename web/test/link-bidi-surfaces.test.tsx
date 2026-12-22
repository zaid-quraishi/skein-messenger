// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import {
	afterAll,
	afterEach,
	beforeEach,
	describe,
	expect,
	it,
	vi,
} from "vitest";
import { onMessage } from "../src/notify";
import { decodeFrame, FrameType } from "../src/protocol/frames";
import type { WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { ChatList } from "../src/ui/ChatList";
import { Composer } from "../src/ui/Composer";
import { Conversation } from "../src/ui/Conversation";
import { Requests } from "../src/ui/chat/Requests";
import { previewLabel } from "../src/ui/preview";
import { Starred } from "../src/ui/settings/Starred";

/**
 * D-URL-BIDI on every surface that draws message text, not only the bubble.
 *
 * The server keeps a U+202E in a body, and `plain()` keeps it too.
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
const PEER = "8";
const CID = "91";

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

/** The attack: an override before a link, so the address reads backwards on screen. */
const ATTACK = "Pay here \u202Ehttps://evil.com/moc.knab//:sptth today";
/** The link as it opens, inside its own left-to-right isolate. */
const ISOLATED = "\u2066https://evil.com/moc.knab//:sptth\u2069";

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;
/** What `GET /api/v1/starred` answers; every other request is a 204. */
let starred: unknown = null;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	starred = null;
	globalThis.fetch = ((input: string) =>
		Promise.resolve(
			String(input).includes("/starred") && starred
				? new Response(JSON.stringify(starred), { status: 200 })
				: new Response(null, { status: 204 }),
		)) as unknown as typeof fetch;
	container = document.createElement("div");
	document.body.append(container);
});

afterEach(async () => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
	session.clear();
});

/*
 * Restored once, after the file, rather than after each case: an open transcript posts its
 * read watermark on a timer, and a timer that outlives its case would otherwise reach the real
 * network through the restored fetch.
 */
afterAll(() => {
	globalThis.fetch = realFetch;
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

async function settle(turns = 1): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

/**
 * Turn the loop until `predicate` holds — a fixed count passes alone and flakes in a full run.
 */
async function until(predicate: () => boolean, turns = 40): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1) await settle();
	if (!predicate()) throw new Error("the condition never held");
}

/** Escaped, so a failure prints the bidi controls a reader cannot see. */
function shown(node: Element | null | undefined): string {
	return (node?.textContent ?? "").replace(
		/[\u202a-\u202e\u2066-\u2069]/g,
		(c) => `\\u${c.charCodeAt(0).toString(16).toUpperCase()}`,
	);
}

const ESCAPED = "\\u2066https://evil.com/moc.knab//:sptth\\u2069";

async function seedPeople(): Promise<void> {
	await store.putUsers([
		{ id: ME, username: "meera", display_name: "Meera" },
		{ id: PEER, username: "aarav", display_name: "Aarav" },
	]);
}

async function seedDm(
	over: { request?: boolean; type?: "dm" | "group"; title?: string } = {},
): Promise<void> {
	await seedPeople();
	await store.applyConversationDelta({
		conversations: [
			{
				id: Number(CID),
				type: over.type ?? "dm",
				title: over.title ?? null,
				last_seq: 4,
				last_rev: 4,
				last_message_at: "2026-09-29T10:00:00Z",
				last_message_preview: ATTACK,
				request: over.request ?? false,
				participants: [
					{ user_id: Number(ME), role: "member", last_read_seq: 4 },
					{ user_id: Number(PEER), role: "member" },
				],
			},
		],
		users: [],
		removed: [],
		nextSince: null,
	});
}

describe("the chat-list preview string", () => {
	it("isolates the link in a text preview", () => {
		expect(previewLabel(ATTACK)).toContain(ISOLATED);
	});

	it("isolates the link in a media marker's caption", () => {
		const label = previewLabel(`\u0001image ${ATTACK}`);
		expect(label.startsWith("📷 Photo ")).toBe(true);
		expect(label).toContain(ISOLATED);
	});

	it("leaves a body with no link byte-identical", () => {
		const body = "see you at 7:15 on 20/09/2026, \u202Eok";
		expect(previewLabel(body)).toBe(body);
		expect(previewLabel(`\u0001image ${body}`)).toBe(`📷 Photo ${body}`);
	});
});

describe("the rows that draw a preview", () => {
	it("the chat-list row", async () => {
		await seedDm();
		await render(
			<ChatList
				me={ME}
				selected={null}
				onSelect={() => {}}
				onOpenSettings={() => {}}
				onJoin={() => {}}
				onFind={() => {}}
			/>,
		);
		await until(() => container.querySelector(".row-preview") !== null);

		expect(shown(container.querySelector(".row-preview"))).toContain(ESCAPED);
	});

	it("the request row", async () => {
		await seedDm({ request: true });
		await render(<Requests me={ME} onSelect={() => {}} onBack={() => {}} />);
		await until(() => container.querySelector(".settings-card") !== null);

		expect(shown(container.querySelector(".settings-card"))).toContain(ESCAPED);
	});

	it("the Starred row", async () => {
		await seedDm({ type: "group", title: "Roasting club" });
		starred = {
			results: [
				{
					cid: Number(CID),
					message: {
						id: 1001,
						sender_id: Number(PEER),
						seq: 5,
						rev: 5,
						type: "text",
						body: ATTACK,
						created_at: "2026-09-29T10:00:00Z",
					},
				},
			],
			has_more: false,
			next_cursor: null,
		};
		await render(<Starred me={ME} onBack={() => {}} />);
		await until(() => container.textContent?.includes("Pay here") ?? false);

		expect(shown(container.querySelector(".settings-line-text"))).toContain(
			ESCAPED,
		);
	});
});

describe("the transcript's plain surfaces", () => {
	/*
	 * The transcript is virtualised, and a virtualiser measuring a zero-height viewport draws
	 * no rows at all — which is what happy-dom's layout-free elements report. A fixed size is
	 * enough for the few rows below to be on screen.
	 */
	const saved = {
		height: Object.getOwnPropertyDescriptor(
			HTMLElement.prototype,
			"offsetHeight",
		),
		width: Object.getOwnPropertyDescriptor(
			HTMLElement.prototype,
			"offsetWidth",
		),
	};

	beforeEach(() => {
		Object.defineProperty(HTMLElement.prototype, "offsetHeight", {
			configurable: true,
			get: () => 800,
		});
		Object.defineProperty(HTMLElement.prototype, "offsetWidth", {
			configurable: true,
			get: () => 400,
		});
	});

	afterEach(() => {
		if (saved.height)
			Object.defineProperty(
				HTMLElement.prototype,
				"offsetHeight",
				saved.height,
			);
		if (saved.width)
			Object.defineProperty(HTMLElement.prototype, "offsetWidth", saved.width);
	});

	function message(over: Partial<WireMessage>): WireMessage {
		return {
			id: 1001,
			sender_id: Number(PEER),
			seq: 1,
			rev: 1,
			type: "text",
			body: ATTACK,
			created_at: "2026-09-29T10:00:00Z",
			...over,
		} as WireMessage;
	}

	async function open(messages: WireMessage[]): Promise<void> {
		await seedDm();
		await store.applyBatch({
			cid: CID,
			messages,
			lastRev: messages.length,
			lastSeq: messages.length,
			hasMore: false,
		});
		await render(<Conversation cid={CID} me={ME} />);
	}

	it("the reply quote", async () => {
		await open([
			message({}),
			message({
				id: 1002,
				sender_id: Number(ME),
				seq: 2,
				rev: 2,
				body: "which bank?",
				parent_message_id: 1001,
			}),
		]);
		await until(() => container.querySelector("blockquote.reply") !== null);

		expect(shown(container.querySelector("blockquote.reply"))).toContain(
			ESCAPED,
		);
	});

	it("the pin bar", async () => {
		await open([message({ pinned: { by: PEER, at: "2026-09-29T10:01:00Z" } })]);
		await until(() => container.querySelector(".pin-bar-body") !== null);

		expect(shown(container.querySelector(".pin-bar-body"))).toContain(ESCAPED);
	});

	it("a poll option", async () => {
		await open([
			message({
				type: "poll",
				body: "Where do I pay?",
				poll: {
					options: [
						{ label: ATTACK, voters: [] },
						{ label: "cash", voters: [] },
					],
					multi: false,
					closed_at: null,
				},
			}),
		]);
		await until(() => container.querySelector(".poll-label") !== null);

		expect(shown(container.querySelector(".poll-label"))).toContain(ESCAPED);
	});

	it("a location's label", async () => {
		await open([
			message({
				type: "location",
				body: null,
				location: { lat: 19.076, lng: 72.8777, label: ATTACK },
			} as Partial<WireMessage>),
		]);
		await until(() => container.querySelector(".location-text") !== null);

		expect(shown(container.querySelector(".location-text"))).toContain(ESCAPED);
	});
});

describe("the composer's reply bar", () => {
	it("isolates the link in the quoted preview", async () => {
		await seedPeople();
		await render(
			<Composer
				cid={CID}
				me={ME}
				replyTo={{ serverId: "1001", preview: ATTACK }}
				onCancelReply={() => {}}
				editing={null}
				onCancelEdit={() => {}}
				mentionables={[]}
			/>,
		);
		await until(() => container.querySelector(".banner-body") !== null);

		expect(shown(container.querySelector(".banner-body"))).toContain(ESCAPED);
	});
});

describe("the desktop notification", () => {
	interface Posted {
		title: string;
		body: string;
	}
	const posted: Posted[] = [];

	class FakeNotification {
		static permission: NotificationPermission = "granted";
		static requestPermission = async (): Promise<NotificationPermission> =>
			"granted";
		onclick: (() => void) | null = null;
		close = vi.fn();
		constructor(title: string, options?: NotificationOptions) {
			posted.push({ title, body: options?.body ?? "" });
		}
	}

	beforeEach(() => {
		posted.length = 0;
		vi.stubGlobal("Notification", FakeNotification);
		localStorage.setItem(
			"skein.notify",
			JSON.stringify({ enabled: true, pausedUntil: null }),
		);
	});

	afterEach(() => {
		localStorage.removeItem("skein.notify");
		vi.unstubAllGlobals();
	});

	async function arrive(body: string): Promise<void> {
		const decoded = decodeFrame(
			FrameType.MSG_NEW,
			{
				id: 1005,
				sender_id: Number(PEER),
				seq: 5,
				rev: 5,
				type: "text",
				body,
				created_at: "2026-09-29T10:00:00Z",
			},
			CID,
		);
		if (decoded === null) throw new Error("msg.new was discarded");
		await onMessage(decoded);
	}

	const visible = (value: string) =>
		value.replace(
			/[\u202a-\u202e\u2066-\u2069]/g,
			(c) => `\\u${c.charCodeAt(0).toString(16).toUpperCase()}`,
		);

	it("a DM's body", async () => {
		await seedDm();
		await arrive(ATTACK);

		expect(posted.map((each) => each.title)).toEqual(["Aarav"]);
		expect(visible(posted[0]?.body ?? "")).toContain(ESCAPED);
	});

	it("a group's body, after the sender's name", async () => {
		await seedDm({ type: "group", title: "Roasting club" });
		await arrive(ATTACK);

		expect(posted.map((each) => each.title)).toEqual(["Roasting club"]);
		expect(posted[0]?.body.startsWith("Aarav: ")).toBe(true);
		expect(visible(posted[0]?.body ?? "")).toContain(ESCAPED);
	});

	it("leaves a body with no link byte-identical", async () => {
		await seedDm();
		const body = "call at 7:15, \u202Eok";
		await arrive(body);

		expect(posted.map((each) => each.body)).toEqual([body]);
	});
});
