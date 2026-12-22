// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { applyAck } from "../src/outbox/ack";
import * as compose from "../src/outbox/compose";
import { OP } from "../src/outbox/types";
import {
	decodeFrame,
	FrameType,
	type SocketEvent,
} from "../src/protocol/frames";
import type { WireConversation, WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import { type LocalConversation, unreadOf } from "../src/store/map";
import * as session from "../src/store/session";
import { applyFrame } from "../src/sync/engine";
import { ChatList, partition } from "../src/ui/ChatList";
import { Conversation } from "../src/ui/Conversation";
import { ReportDialog } from "../src/ui/safety/Report";

/** Message requests and reporting, on the browser. */

const ME = "7";
const PEER = "8";
const CID = "91";
const OTHER = "92";
const MESSAGE = "1001";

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
		const key = `${init?.method ?? "GET"} ${String(input)}`;
		calls.push({
			key,
			body: typeof init?.body === "string" ? JSON.parse(init.body) : init?.body,
		});
		const handler = routes[key];
		/*
		 * A transcript makes incidental requests as it opens — the read watermark once the
		 * newest row is on screen, chiefly — and none of them is this file's subject. An
		 * unrouted one answers `204` rather than rejecting, which is `conversation-focus`'s
		 * arrangement; `calls` still records every one, so an assertion about what was sent
		 * can be exact.
		 */
		return Promise.resolve(
			handler ? handler(init) : new Response(null, { status: 204 }),
		);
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

async function settle(turns = 6): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

/**
 * Turns until a condition holds, for the cases whose SETUP depends on something async having
 * happened — a request being on the wire, say. Gives up rather than hanging, so the failure is
 * the assertion that follows and not a timeout with nothing in it.
 */
async function until(predicate: () => boolean, turns = 50): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

async function render(element: React.ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
	await settle();
}

async function click(node: Element | null | undefined): Promise<void> {
	if (!node) throw new Error("nothing to click");
	await act(async () => {
		(node as HTMLElement).click();
	});
	await settle();
}

function button(text: string): HTMLButtonElement | undefined {
	return [...container.querySelectorAll("button")].find((node) =>
		(node.textContent ?? "").includes(text),
	);
}

/**
 * Type into a controlled field the way React hears it: the native setter, then an `input`
 * event. Assigning `.value` alone is invisible to React, which caches the last value it
 * rendered on the node.
 */
async function type(node: Element | null, value: string): Promise<void> {
	if (!node) throw new Error("nothing to type into");
	await act(async () => {
		const field = node as HTMLTextAreaElement;
		Object.getOwnPropertyDescriptor(
			HTMLTextAreaElement.prototype,
			"value",
		)?.set?.call(field, value);
		field.dispatchEvent(new Event("input", { bubbles: true }));
	});
	await settle();
}

/** The one report request this case made. */
function sentBody(): unknown {
	return calls.find((each) => each.key === "POST /api/v1/reports")?.body;
}

/**
 * A stored row built through the DELTA rather than by hand, so the absent-when-false wire
 * shape is what produces it — a fixture that set `request: false` by hand would never exercise
 * `mergeConversation`, which is where the field's rule lives.
 */
async function seed(over: Partial<WireConversation> = {}): Promise<void> {
	await store.applyConversationDelta({
		conversations: [
			{
				id: Number(CID),
				type: "dm",
				last_seq: 1,
				last_rev: 1,
				unread_count: 2,
				participants: [
					{ user_id: Number(ME), role: "member" },
					{ user_id: Number(PEER), role: "member" },
				],
				...over,
			},
		],
		users: [
			{ id: Number(ME), username: "me", display_name: "Me" },
			{ id: Number(PEER), username: "mara", display_name: "Mara" },
		],
		removed: [],
		nextSince: null,
	});
}

/**
 * A stranger's first message, through the REAL decoder (`notify.test.ts`'s rule): a frame
 * built by hand can disagree with the wire and make an assertion about it vacuously true.
 *
 * Nothing about this conversation is held when it arrives — that is the whole subject.
 */
function strangerFrame(
	cid: string = CID,
	messageId = 2001,
): Extract<SocketEvent, { t: "msg.new" }> {
	const decoded = decodeFrame(
		FrameType.MSG_NEW,
		{
			id: messageId,
			sender_id: Number(PEER),
			seq: 1,
			rev: 1,
			type: "text",
			body: "let me in",
			created_at: "2026-09-01T09:00:00Z",
		},
		cid,
	);
	if (decoded === null || decoded.t !== "msg.new")
		throw new Error("msg.new was discarded by the decoder");
	return decoded;
}

async function seedMessage(): Promise<void> {
	await store.applyBatch({
		cid: CID,
		messages: [
			{
				id: Number(MESSAGE),
				sender_id: Number(PEER),
				seq: 1,
				rev: 1,
				type: "text",
				body: "a message somebody would report",
				created_at: "2026-09-01T09:00:00Z",
			} as WireMessage,
		],
		lastRev: 1,
		lastSeq: 1,
		hasMore: false,
	});
}

/**
 * A local row, for the partition's table. Built from the stored shape rather than the wire,
 * because the partition reads what the store holds.
 */
function row(over: Partial<LocalConversation>): LocalConversation {
	return {
		id: "1",
		type: "dm",
		title: null,
		avatar_url: null,
		last_seq: 0,
		last_rev: 0,
		last_message_at: 1_700_000_000_000,
		last_message_preview: null,
		last_message_sender_id: null,
		marked_unread: false,
		pinned: false,
		muted_until: null,
		participants: [],
		member_count: null,
		min_read_seq: null,
		min_delivered_seq: null,
		folder_id: null,
		archived_at: null,
		disappear_seconds: null,
		members_can_send: true,
		members_can_edit_info: false,
		request: false,
		pending: false,
		last_synced_rev: 0,
		partially_synced: false,
		...over,
	};
}

describe("the chat list's partition", () => {
	it("keeps a request out of the list and out of the badge", () => {
		const rows = [
			// No self record, so all of each is unread: 3 and 4.
			row({ id: "1", last_seq: 3 }),
			row({ id: "2", last_seq: 4, request: true }),
		];
		const { requests, live, archived } = partition(rows);

		expect(requests.map((each) => each.id)).toEqual(["2"]);
		expect(live.map((each) => each.id)).toEqual(["1"]);
		expect(archived).toEqual([]);

		/*
		 * The badge on this client is the per-row count the list draws beside a title, so
		 * "excluded from the badge" IS "not in the pool the list renders". Summed here rather
		 * than asserted as a membership, because the sum is the number a reader actually sees
		 * and it is what would silently include a stranger's four messages.
		 */
		const badge = live.reduce((total, each) => total + unreadOf(each, ME), 0);
		expect(badge).toBe(3);
	});

	it("leaves a request in Requests even when it is also archived", () => {
		// Archiving is something a reader DOES to a conversation they have; being asked is
		// not. A row that fell out of both destinations would be unreachable from any surface.
		const rows = [
			row({ id: "2", request: true, archived_at: 1_800_000_000_000 }),
		];
		const { requests, live, archived } = partition(rows);

		expect(requests.map((each) => each.id)).toEqual(["2"]);
		expect(live).toEqual([]);
		expect(archived).toEqual([]);
	});

	it("reads a row written before the field as neither, not as both", () => {
		const legacy = row({ id: "1" }) as unknown as Record<string, unknown>;
		legacy.request = undefined;
		legacy.pending = undefined;
		const { requests, live } = partition([
			legacy as unknown as LocalConversation,
		]);

		expect(requests).toEqual([]);
		expect(live.map((each) => each.id)).toEqual(["1"]);
	});
});

describe("the chat list", () => {
	it("draws a Requests row with the count, and no row for the request itself", async () => {
		await seed({ request: true });
		await render(
			<ChatList
				me={ME}
				selected={null}
				onSelect={() => {}}
				onOpenSettings={() => {}}
				onJoin={() => {}}
				onFind={() => {}}
				onOpenRequests={() => {}}
			/>,
		);

		expect(container.querySelector(".requests-row")).not.toBeNull();
		expect(container.querySelector(".requests-row .badge")?.textContent).toBe(
			"1",
		);
		// The conversation's own row is not in the list — and neither, therefore, is the count
		// of two unread messages the delta served with it.
		expect(container.querySelectorAll("ul .row-line")).toHaveLength(0);
		expect(container.textContent).not.toContain("Mara");
	});

	it("draws no Requests row when nothing is being asked", async () => {
		await seed();
		await render(
			<ChatList
				me={ME}
				selected={null}
				onSelect={() => {}}
				onOpenSettings={() => {}}
				onJoin={() => {}}
				onFind={() => {}}
				onOpenRequests={() => {}}
			/>,
		);

		// A destination with nothing in it is a control that cannot do anything — the
		// archive's own rule, one row up.
		expect(container.querySelector(".requests-row")).toBeNull();
		expect(container.querySelectorAll("ul .row-line")).toHaveLength(1);
	});

	it("files a stranger's first message under Requests rather than in the list", async () => {
		routes["GET /api/v1/conversations"] = () =>
			new Response(
				JSON.stringify({
					conversations: [
						{
							id: Number(CID),
							type: "dm",
							last_seq: 1,
							last_rev: 1,
							unread_count: 1,
							request: true,
							participants: [
								{ user_id: Number(ME), role: "member" },
								{ user_id: Number(PEER), role: "member" },
							],
						},
					],
					users: [{ id: Number(PEER), username: "mara", display_name: "Mara" }],
					removed: [],
					next_since: null,
				}),
				{ status: 200 },
			);

		await render(
			<ChatList
				me={ME}
				selected={null}
				onSelect={() => {}}
				onOpenSettings={() => {}}
				onJoin={() => {}}
				onFind={() => {}}
				onOpenRequests={() => {}}
			/>,
		);
		expect(container.querySelector(".requests-row")).toBeNull();

		await act(async () => {
			await applyFrame(strangerFrame());
		});
		await settle();

		expect(calls.some((each) => each.key === "GET /api/v1/conversations")).toBe(
			true,
		);
		expect((await store.conversation(CID))?.request).toBe(true);
		// The two halves of the defect, asserted separately: the destination knows about it…
		expect(container.querySelector(".requests-row .badge")?.textContent).toBe(
			"1",
		);
		// …and the main list does not draw it, with its preview or its unread count.
		expect(container.querySelectorAll("ul .row-line")).toHaveLength(0);
		expect(container.textContent).not.toContain("let me in");
	});

	/**
	 * The repair covers the second stranger of a burst too, which sharing an in-flight delta
	 * did not.
	 */
	it("repairs the second stranger of a burst, not only the first", async () => {
		let release: (() => void) | undefined;
		const held = new Promise<void>((resolve) => {
			release = resolve;
		});
		let pulls = 0;
		routes["GET /api/v1/conversations"] = async () => {
			pulls += 1;
			// Only the first stranger in the first response, and the second pull sees both:
			// the snapshot grows because the conversation came into being between the two.
			const carried = pulls === 1 ? [CID] : [CID, OTHER];
			if (pulls === 1) await held;
			return new Response(
				JSON.stringify({
					conversations: carried.map((cid) => ({
						id: Number(cid),
						type: "dm",
						last_seq: 1,
						last_rev: 1,
						unread_count: 1,
						request: true,
						participants: [
							{ user_id: Number(ME), role: "member" },
							{ user_id: Number(PEER), role: "member" },
						],
					})),
					users: [{ id: Number(PEER), username: "mara", display_name: "Mara" }],
					removed: [],
					next_since: null,
				}),
				{ status: 200 },
			);
		};

		await act(async () => {
			await applyFrame(strangerFrame());
		});
		// The first GET has to be ON THE WIRE before the second frame arrives, or the case
		// under test — a caller joining a pull issued before its conversation existed — is not
		// set up.
		await until(() =>
			calls.some((each) => each.key === "GET /api/v1/conversations"),
		);

		await act(async () => {
			await applyFrame(strangerFrame(OTHER, 2002));
		});

		release?.();
		await settle();

		expect(pulls).toBe(2);
		expect((await store.conversation(CID))?.request).toBe(true);
		expect((await store.conversation(OTHER))?.request).toBe(true);
	});
});

describe("an open request", () => {
	it("shows who is asking, and takes the attachments away without taking the composer", async () => {
		await seed({ request: true });
		await seedMessage();
		await render(<Conversation cid={CID} me={ME} />);

		expect(container.querySelector(".request-banner")).not.toBeNull();
		expect(container.textContent).toContain("wants to send you messages");
		expect(container.textContent).toContain("@mara");
		expect(button("Accept")).toBeDefined();
		expect(button("Block")).toBeDefined();

		// The composer STAYS — a reply is the natural accept, and hiding it would take away
		// the one gesture that answers a request from the request itself.
		expect(container.querySelector("textarea.composer-input")).not.toBeNull();
		expect(container.textContent).not.toContain(
			"Only admins can send messages",
		);

		// …and every attach chip goes: the picker, the poll, the sticker, the contact and the
		// location. Absent, not disabled — a disabled row still says "you could attach
		// something here", which is the invitation being withheld.
		expect(container.querySelectorAll("button.attach")).toHaveLength(0);
		expect(container.querySelector('input[type="file"]')).toBeNull();
	});

	it("shows the requester a pending line and nothing to accept", async () => {
		await seed({ pending: true });
		await seedMessage();
		await render(<Conversation cid={CID} me={ME} />);

		expect(container.textContent).toContain(
			"They haven't accepted your request yet",
		);
		expect(container.querySelector(".request-banner")).toBeNull();
		expect(button("Accept")).toBeUndefined();
		// The requester's own composer is untouched: the server refuses them nothing on this
		// path, and hiding a control there would be this client inventing a rule.
		expect(container.querySelectorAll("button.attach").length).toBeGreaterThan(
			0,
		);
	});

	it("shows neither on an ordinary conversation", async () => {
		await seed();
		await seedMessage();
		await render(<Conversation cid={CID} me={ME} />);

		expect(container.querySelector(".request-banner")).toBeNull();
		expect(container.textContent).not.toContain(
			"They haven't accepted your request yet",
		);
		expect(container.querySelectorAll("button.attach").length).toBeGreaterThan(
			0,
		);
	});

	it("accepts through the endpoint, then lets the ROW clear the banner", async () => {
		await seed({ request: true });
		await seedMessage();
		routes[`POST /api/v1/conversations/${CID}/accept`] = () =>
			new Response(null, { status: 204 });
		/*
		 * The delta the accept pulls, answering the row WITHOUT `request` — which is exactly
		 * what the server does once `accepted_at` is set, because the field is absent when
		 * false. The banner has to go on this, not on a local guess.
		 */
		routes["GET /api/v1/conversations"] = () =>
			new Response(
				JSON.stringify({
					conversations: [
						{
							id: Number(CID),
							type: "dm",
							last_seq: 1,
							last_rev: 1,
							unread_count: 2,
							participants: [
								{ user_id: Number(ME), role: "member" },
								{ user_id: Number(PEER), role: "member" },
							],
						},
					],
					users: [],
					removed: [],
					next_since: null,
				}),
				{ status: 200 },
			);

		await render(<Conversation cid={CID} me={ME} />);
		await click(button("Accept"));

		expect(
			calls.some(
				(each) => each.key === `POST /api/v1/conversations/${CID}/accept`,
			),
		).toBe(true);
		// The pull, which is what makes the accept visible NOW: this client syncs on edges and
		// never on a timer, so without it the banner would stand until the socket
		// resubscribed.
		expect(calls.some((each) => each.key === "GET /api/v1/conversations")).toBe(
			true,
		);
		expect(container.querySelector(".request-banner")).toBeNull();
		// And the stored row is what changed — not a component's memory of a button press.
		expect((await store.conversation(CID))?.request).toBe(false);
	});

	/**
	 * Replying is the third answer, and the client has to learn it from the server.
	 *
	 * `SendMessage`'s step 3 folds `accepted_at = COALESCE(accepted_at, now())` into the send
	 * transaction, so a reader who simply writes back has accepted with no button pressed. The
	 * REQUESTER sees it — their pending line clears on their own next delta — and the replier
	 * did not: the banner went on offering Accept and Block, the paperclip stayed hidden, and
	 * the conversation stayed filed under Requests and out of every tab, folder, search and
	 * picker, until an unrelated sync edge happened to fire. On a focused tab there is none.
	 */
	it("learns the accept from the server when the reply is ACKED", async () => {
		await seed({ request: true });
		await seedMessage();
		// The delta the ack pulls, answering the row WITHOUT `request` — the server's own
		// shape for an accepted conversation, since the field is absent when false.
		routes["GET /api/v1/conversations"] = () =>
			new Response(
				JSON.stringify({
					conversations: [
						{
							id: Number(CID),
							type: "dm",
							last_seq: 2,
							last_rev: 2,
							unread_count: 0,
							participants: [
								{ user_id: Number(ME), role: "member" },
								{ user_id: Number(PEER), role: "member" },
							],
						},
					],
					users: [],
					removed: [],
					next_since: null,
				}),
				{ status: 200 },
			);

		await render(<Conversation cid={CID} me={ME} />);
		expect(container.querySelector(".request-banner")).not.toBeNull();
		// Nothing has pulled the delta yet, which is what makes the assertion after the ack
		// mean "the acknowledgement did it" rather than "something did, at some point".
		const pullsBefore = calls.filter(
			(each) => each.key === "GET /api/v1/conversations",
		).length;
		expect(pullsBefore).toBe(0);

		await act(async () => {
			// The real compose transaction, so the pending row and the queue row are the ones
			// a typed reply produces rather than fixtures shaped like them.
			await compose.send(CID, "who is this");
			const queued = (await store.allOutbox()).find(
				(each) => each.op === OP.SEND,
			);
			if (!queued) throw new Error("the reply was never queued");
			await applyAck(queued, {
				client_id: queued.client_id,
				message_id: "2002",
				seq: 2,
				rev: 2,
				created_at: Date.parse("2026-09-01T09:01:00Z"),
			});
		});
		await settle();

		expect(calls.some((each) => each.key === "GET /api/v1/conversations")).toBe(
			true,
		);
		// The row is what changed, and the banner and the paperclip follow it.
		expect((await store.conversation(CID))?.request).toBe(false);
		expect(container.querySelector(".request-banner")).toBeNull();
		expect(container.querySelectorAll("button.attach").length).toBeGreaterThan(
			0,
		);
	});
});

/**
 * The report dialog is driven DIRECTLY rather than through the message menu, and the reason is
 * a limitation worth stating rather than working around.
 *
 * The transcript is virtualised, and a virtualiser measures: in `happy-dom` every rect is zero,
 * so `getVirtualItems()` returns nothing and no bubble — and therefore no per-message control —
 * exists in the document at all. That is why `conversation-focus.test.tsx` asserts the jump's
 * NOTICE rather than the message it lands on, and it is the same wall here.
 */
describe("the report dialog", () => {
	it("sends ids and a reason, and never a body", async () => {
		routes["POST /api/v1/reports"] = () =>
			new Response(JSON.stringify({ report_id: 4242 }), { status: 201 });

		await render(
			<ReportDialog
				userId={PEER}
				name="Mara"
				cid={CID}
				messageId={MESSAGE}
				onClose={() => {}}
			/>,
		);

		// The reason is required — the server's set is closed and there is no default that
		// would be honest for somebody who has not said.
		expect(
			[...container.querySelectorAll("button")].find(
				(node) => node.textContent === "Report",
			)?.disabled,
		).toBe(true);

		await click(container.querySelector('input[type="radio"]'));
		await type(container.querySelector("textarea"), "they keep doing this");
		await click(
			[...container.querySelectorAll("button")].find(
				(node) => node.textContent === "Report" && !node.disabled,
			),
		);

		const sent = calls.find((each) => each.key === "POST /api/v1/reports");
		expect(sent).toBeDefined();
		/*
		 * Key for key, and `toEqual` rather than `toMatchObject`, because the property being
		 * defended is what is ABSENT: a body, a preview, a quoted line. A loose assertion
		 * would pass with the message's text sitting beside the ids.
		 */
		expect(sent?.body).toEqual({
			reported_user_id: Number(PEER),
			conversation_id: Number(CID),
			message_id: Number(MESSAGE),
			reason: "spam",
			note: "they keep doing this",
		});

		// The id is what the panel shows afterwards: it identifies the REPORT and nothing
		// about what was reported, which is why it is shown rather than a tick.
		expect(container.textContent).toContain("4242");
		// …and then Block is offered, which is the gesture people actually make.
		expect(container.textContent).toContain("Block Mara too?");
	});

	it("omits the note, and the message, when the gesture named neither", async () => {
		// The DM info pane's shape: a person and the conversation they are in, and nothing
		// else.
		routes["POST /api/v1/reports"] = () =>
			new Response(JSON.stringify({ report_id: 7 }), { status: 201 });

		await render(
			<ReportDialog userId={PEER} name="@mara" cid={CID} onClose={() => {}} />,
		);
		await click(container.querySelectorAll('input[type="radio"]')[1]);
		await click(
			[...container.querySelectorAll("button")].find(
				(node) => node.textContent === "Report" && !node.disabled,
			),
		);

		/*
		 * Absent keys rather than nulls, twice over. An empty note and no note are the same
		 * statement and only one of them should reach the row; and `conversation_id` is
		 * `required_with:message_id` on the server, so an explicit `message_id: null` beside
		 * it would be a `422` — the one shape of failure this dialog could not explain, since
		 * every other refusal on the route is a deliberate 404.
		 */
		expect(sentBody()).toEqual({
			reported_user_id: Number(PEER),
			conversation_id: Number(CID),
			reason: "harassment",
		});
	});

	it("says so when the report is refused, and offers no id", async () => {
		routes["POST /api/v1/reports"] = () =>
			new Response(
				JSON.stringify({ error: { code: "not_found", message: "no" } }),
				{ status: 404 },
			);

		await render(
			<ReportDialog userId={PEER} name="Mara" cid={CID} onClose={() => {}} />,
		);
		await click(container.querySelector('input[type="radio"]'));
		await click(
			[...container.querySelectorAll("button")].find(
				(node) => node.textContent === "Report" && !node.disabled,
			),
		);

		expect(container.textContent).toContain("That report didn't go through");
		expect(container.textContent).not.toContain("Block Mara too?");
	});

	it("blocks from the offer, and says so rather than closing on its own", async () => {
		routes["POST /api/v1/reports"] = () =>
			new Response(JSON.stringify({ report_id: 9 }), { status: 201 });
		routes[`PUT /api/v1/blocks/${PEER}`] = () =>
			new Response(null, { status: 204 });
		let blocked = false;

		await render(
			<ReportDialog
				userId={PEER}
				name="Mara"
				cid={CID}
				onClose={() => {}}
				onBlocked={() => {
					blocked = true;
				}}
			/>,
		);
		await click(container.querySelector('input[type="radio"]'));
		await click(
			[...container.querySelectorAll("button")].find(
				(node) => node.textContent === "Report" && !node.disabled,
			),
		);
		await click(button("Block"));

		expect(
			calls.some((each) => each.key === `PUT /api/v1/blocks/${PEER}`),
		).toBe(true);
		expect(container.textContent).toContain("Mara is blocked.");
		// The caller is told, because the info pane holds the block state it read on open and
		// would otherwise keep offering to block somebody who now is.
		expect(blocked).toBe(true);
	});

	it("keeps the other conversation's rows out of the partition", async () => {
		// A guard on the fixture rather than on the feature: the partition and the banner are
		// both about ONE row, and a second conversation in the store is what would show a
		// filter that silently matched everything.
		await seed({ request: true });
		await store.applyConversationDelta({
			conversations: [
				{
					id: Number(OTHER),
					type: "dm",
					last_seq: 1,
					last_rev: 1,
					unread_count: 5,
					participants: [{ user_id: Number(ME), role: "member" }],
				},
			],
			users: [],
			removed: [],
			nextSince: null,
		});

		const { requests, live } = partition(await store.allConversations());
		expect(requests.map((each) => each.id)).toEqual([CID]);
		expect(live.map((each) => each.id)).toEqual([OTHER]);
	});
});
