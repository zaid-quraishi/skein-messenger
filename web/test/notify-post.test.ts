// @vitest-environment happy-dom

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
	decodeFrame,
	FrameType,
	type SocketEvent,
} from "../src/protocol/frames";

/**
 * The session, seeded before ANY import runs.
 *
 * `store/session.ts` parses `localStorage` once at module scope, so a value written in a
 * `beforeEach` would land after the module had already decided there was no session — and
 * `onMessage` returns early without one. Same hazard, same fix, as `settings.test.tsx`.
 */
const SESSION = vi.hoisted(() => {
	const value = {
		token: "t",
		userId: "7",
		deviceId: "d1",
		deviceName: "this browser",
	};
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

/**
 * The store, real except for one function that can be told to reject.
 *
 * The last case needs an IndexedDB read that FAILS — a database closing under a concurrent
 * `endSession`, which is the ordinary way this happens — and there is no way to make a real
 * store fail on demand without breaking it for every other case in the file. So the module is
 * re-exported whole with one door that can be shut, and the flag is off for every case but
 * that one.
 */
const failing = { conversation: false };
vi.mock("../src/store/db", async (importOriginal) => {
	const actual = await importOriginal<typeof import("../src/store/db")>();
	return {
		...actual,
		conversation: (cid: string) =>
			failing.conversation
				? Promise.reject(new Error("the database is closing"))
				: actual.conversation(cid),
	};
});

const CID = "91";
const SENDER = "3";

/**
 * What `GET /api/v1/conversations` answers — the server, as a table (`safety.test.tsx`'s
 * arrangement).
 */
let delta: Record<string, unknown>[] | null = null;
const realFetch = globalThis.fetch;

function fakeFetch(input: string): Promise<Response> {
	if (!String(input).includes("/conversations"))
		return Promise.resolve(new Response(null, { status: 204 }));
	return Promise.resolve(
		new Response(
			JSON.stringify({
				conversations: delta ?? [],
				users: [],
				removed: [],
				next_since: null,
			}),
			{ status: 200 },
		),
	);
}

function served(over: Record<string, unknown> = {}): Record<string, unknown> {
	return {
		id: Number(CID),
		type: "dm",
		last_seq: 5,
		last_rev: 5,
		unread_count: 1,
		participants: [
			{ user_id: 7, role: "member" },
			{ user_id: Number(SENDER), role: "member" },
		],
		...over,
	};
}

interface Posted {
	title: string;
	body: string;
	tag: string | undefined;
}

const posted: Posted[] = [];
/**
 * Every `FakeNotification` this file's cases have constructed, in posting order — for
 * asserting what `closeAll()` does to them, which `posted` alone cannot: that array is titles
 * and bodies, not the instances a close has to reach.
 */
const instances: FakeNotification[] = [];

class FakeNotification {
	static permission: NotificationPermission = "granted";
	static requestPermission = async (): Promise<NotificationPermission> =>
		"granted";
	onclick: (() => void) | null = null;
	close = vi.fn();
	constructor(title: string, options?: NotificationOptions) {
		posted.push({
			title,
			body: options?.body ?? "",
			tag: options?.tag,
		});
		instances.push(this);
	}
}

function arriving(
	over: Record<string, unknown> = {},
): Extract<SocketEvent, { t: "msg.new" }> {
	// Through the REAL decoder, `notify.test.ts`'s rule: a frame built by hand is a frame that
	// can disagree with the wire and make every assertion below vacuously true.
	const decoded = decodeFrame(
		FrameType.MSG_NEW,
		{
			id: 1001,
			sender_id: Number(SENDER),
			seq: 5,
			rev: 5,
			type: "text",
			body: "are you there",
			created_at: "2026-09-01T09:00:00Z",
			...over,
		},
		CID,
	);
	if (decoded === null || decoded.t !== "msg.new")
		throw new Error("msg.new was discarded by the decoder");
	return decoded;
}

beforeEach(() => {
	posted.length = 0;
	instances.length = 0;
	failing.conversation = false;
	delta = null;
	globalThis.fetch = fakeFetch as unknown as typeof fetch;
	FakeNotification.permission = "granted";
	vi.stubGlobal("Notification", FakeNotification);
	// Enabled and unpaused: every case here is about what gets SAID, not about whether.
	localStorage.setItem(
		"skein.notify",
		JSON.stringify({ enabled: true, pausedUntil: null }),
	);
	localStorage.setItem("skein.session", JSON.stringify(SESSION));
});

afterEach(async () => {
	const store = await import("../src/store/db");
	await store.wipe();
	globalThis.fetch = realFetch;
	localStorage.removeItem("skein.notify");
	vi.unstubAllGlobals();
});

describe("the line a reader actually sees", () => {
	it("pulls the conversation it does not hold, then names the SENDER for the DM it brings", async () => {
		const store = await import("../src/store/db");
		const { onMessage } = await import("../src/notify");
		// The sender is known — a delta carried the user row — but the CONVERSATION is not.
		// This is the first message of a chat started on the phone: `msg.new` arrives before
		// any delta has brought the conversation down, and it is the notification a reader is
		// most likely to see and least able to explain.
		await store.putUsers([
			{ id: Number(SENDER), username: "mara", display_name: "Mara" },
		]);
		delta = [served()];

		await onMessage(arriving());

		/*
		 * Two fixes meet on this line. The row is now FETCHED rather than guessed at, so the
		 * shape comes from what the server says the conversation is; and before the earlier of
		 * the two, the absent row took the group branch — `conversation?.type === "dm"` is
		 * false for `undefined` exactly as it is for a group — and the reader was told "Group"
		 * / "Mara: are you there": a room that does not exist, and a group's disambiguating
		 * prefix on a message from one person.
		 */
		expect(posted).toEqual([
			{ title: "Mara", body: "are you there", tag: CID },
		]);
		expect(posted[0]?.title).not.toBe("Group");
		// The row landed as a side effect, so the NEXT frame decides without a second request.
		expect((await store.conversation(CID))?.type).toBe("dm");
	});

	it("falls back to the frame's own 'Someone' when the delta names no sender", async () => {
		const { onMessage } = await import("../src/notify");
		delta = [served()];

		await onMessage(arriving());

		// The conversation is held now; what is unknown is the NAME, and a nameless person is
		// still a person rather than a room.
		expect(posted).toEqual([
			{ title: "Someone", body: "are you there", tag: CID },
		]);
	});

	it("still titles a held GROUP by its room and prefixes the sender", async () => {
		const store = await import("../src/store/db");
		const { onMessage } = await import("../src/notify");
		await store.putUsers([
			{ id: Number(SENDER), username: "mara", display_name: "Mara" },
		]);
		await store.applyConversationDelta({
			conversations: [
				{ id: Number(CID), type: "group", title: "Roasting club" },
			],
			users: [],
			removed: [],
			nextSince: null,
		});

		await onMessage(arriving());

		// The half that was always right, asserted so the fix above cannot be over-applied: a
		// group is recognised by its room, and the prefix is what says which member spoke.
		expect(posted).toEqual([
			{ title: "Roasting club", body: "Mara: are you there", tag: CID },
		]);
	});

	it("titles a held DM by the sender, with no prefix", async () => {
		const store = await import("../src/store/db");
		const { onMessage } = await import("../src/notify");
		await store.putUsers([
			{ id: Number(SENDER), username: "mara", display_name: "Mara" },
		]);
		await store.applyConversationDelta({
			conversations: [{ id: Number(CID), type: "dm", title: null }],
			users: [],
			removed: [],
			nextSince: null,
		});

		await onMessage(arriving());

		// In a DM the conversation's own title IS the sender, so naming them twice would be
		// the notification stuttering.
		expect(posted).toEqual([
			{ title: "Mara", body: "are you there", tag: CID },
		]);
	});

	it("titles a DM by the tombstone once the sender has deleted their account", async () => {
		const store = await import("../src/store/db");
		const { onMessage } = await import("../src/notify");
		await store.putUsers([
			{
				id: Number(SENDER),
				username: null,
				display_name: null,
				deleted: true,
			},
		]);
		await store.applyConversationDelta({
			conversations: [{ id: Number(CID), type: "dm", title: null }],
			users: [],
			removed: [],
			nextSince: null,
		});

		await onMessage(arriving());

		expect(posted).toEqual([
			{ title: "Deleted account", body: "are you there", tag: CID },
		]);
	});

	it("strips the formatting markers and keeps the ones that formed no span", async () => {
		const { onMessage } = await import("../src/notify");
		delta = [served()];

		await onMessage(arriving({ body: "*done* and 2*3" }));

		expect(posted).toEqual([
			{ title: "Someone", body: "done and 2*3", tag: CID },
		]);
	});

	it("names the kind for a bodyless message and posts an unpaired marker as typed", async () => {
		const { onMessage } = await import("../src/notify");
		delta = [served()];

		// The fallback tests the RAW body, not the stripped one, so the guard means what it
		// has always meant — "there are no words here" — rather than "the words were markers".
		await onMessage(arriving({ body: "", type: "image" }));
		await onMessage(arriving({ body: "*" }));

		expect(posted.map((p) => p.body)).toEqual(["Attachment", "*"]);
	});
});

/**
 * A row this browser does not hold is fetched, never guessed.
 *
 * The frame is the one carrier the message-request gate does not travel on: `FanOutMessage`
 * withholds the push for an unaccepted conversation and deliberately still broadcasts
 * `msg.new`, "so an open client sees the request arrive". A tab with this module loaded is that
 * client, and the first message of a request is precisely the one for which no row is held yet
 * — so a decision that read absence as "not a request" got wrong the single message the whole
 * gate exists for, while getting every later message in the same request right.
 */
describe("a conversation the frame names and this browser does not hold", () => {
	it("posts nothing for the first message of a message request", async () => {
		const store = await import("../src/store/db");
		const { onMessage } = await import("../src/notify");
		await store.putUsers([
			{ id: Number(SENDER), username: "mara", display_name: "Mara" },
		]);
		// The server's own shape for an unaccepted conversation: `request` present and true.
		delta = [served({ request: true })];

		await onMessage(arriving());

		expect(posted).toEqual([]);
		// The pull is what made the refusal possible, and the row it landed is what makes
		// every later frame in this request cost nothing.
		expect((await store.conversation(CID))?.request).toBe(true);
	});

	it("posts nothing when the conversation is still unknown after the pull", async () => {
		const { onMessage } = await import("../src/notify");
		// The delta answers with no such row — the pull failed, or the server has not served
		// it yet. Silence is the only honest answer: an unknown conversation may be a request,
		// and the direction to be wrong in is the quiet one.
		delta = null;

		await onMessage(arriving());

		expect(posted).toEqual([]);
	});

	it("still announces a genuinely new accepted conversation, one delta later", async () => {
		const { onMessage } = await import("../src/notify");
		// The half that suppress-on-absent would have destroyed: a group the reader was just
		// added to has no local row either, and its first message must still arrive.
		delta = [served({ type: "group", title: "Roasting club" })];

		await onMessage(arriving());

		expect(posted).toEqual([
			{ title: "Roasting club", body: "Someone: are you there", tag: CID },
		]);
	});
});

describe("the promise the docblock makes", () => {
	it("swallows a store read that rejects, rather than leaking it onto the frame path", async () => {
		const { onMessage } = await import("../src/notify");
		failing.conversation = true;

		/*
		 * `session/runtime.ts` calls this as a bare `void notify.onMessage(event)` with no
		 * `.catch`, on the socket's own frame path, because the module says in terms that it
		 * *"swallows everything"*. It did not: an IndexedDB read rejecting — a database
		 * closing under a concurrent `endSession` is the ordinary way — came straight back out
		 * as an unhandled rejection. Awaiting the returned promise is exactly the claim: it
		 * resolves, it does not throw, and nothing was posted.
		 */
		await expect(onMessage(arriving())).resolves.toBeUndefined();
		expect(posted).toEqual([]);
	});
});

describe("closeAll", () => {
	it("closes every notification this tab has posted", async () => {
		const { onMessage, closeAll } = await import("../src/notify");
		delta = [served()];

		await onMessage(arriving({ id: 1001 }));
		await onMessage(arriving({ id: 1002, body: "a second one" }));
		expect(instances).toHaveLength(2);
		for (const notification of instances) {
			expect(notification.close).not.toHaveBeenCalled();
		}

		closeAll();

		for (const notification of instances) {
			expect(notification.close).toHaveBeenCalledOnce();
		}
	});

	it("does nothing, and throws nothing, when nothing was ever posted", async () => {
		const { closeAll } = await import("../src/notify");
		expect(() => closeAll()).not.toThrow();
	});
});
