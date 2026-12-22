import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { decodeFrame, type SocketEvent } from "../src/protocol/frames";
import type { WireConversation, WireMessage } from "../src/protocol/wire";
import { advanceRead, forgetWatermarks } from "../src/receipts/watermarks";
import * as store from "../src/store/db";
import { isMarkedUnread, unreadOf } from "../src/store/map";
import * as session from "../src/store/session";
import { applyFrame } from "../src/sync/engine";
import { markRead } from "../src/ui/chat/perChat";

/**
 * Unread is worked out when it is drawn, from one read watermark that only moves forward.
 *
 * The badge investigation found that the browser drew `unread_count` straight off the delta
 * and nothing else ever touched it: a live message never raised a badge and a read on any
 * device never cleared one, until the next reload. The fix is the one Android makes — the
 * count is `max(0, last_seq − myRead)`, computed by the reader, and myRead is the reader's own
 * participant row, moved forward by every piece of evidence that the reader has read.
 */

const ME = "7";
const PEER = "8";
const CID = "91";

let posted: string[] = [];
const realFetch = globalThis.fetch;

beforeEach(() => {
	session.put({ token: "t", userId: ME, deviceId: "d1", deviceName: "web" });
	posted = [];
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		posted.push(`${init?.method ?? "GET"} ${String(input)}`);
		return Promise.resolve(new Response(null, { status: 204 }));
	}) as unknown as typeof fetch;
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	forgetWatermarks();
	await store.wipe();
	session.clear();
});

/**
 * A DM row as the delta serves it. `unread_count` is the SERVER's number, and it is set
 * deliberately wrong-looking in the cases below so a client that still drew it would fail.
 */
function wireRow(
	fields: { lastSeq: number; myRead: number; unreadCount?: number },
	extra: Partial<WireConversation> = {},
): WireConversation {
	return {
		id: CID,
		type: "dm",
		title: null,
		last_seq: fields.lastSeq,
		last_rev: fields.lastSeq,
		last_message_at: "2026-09-23T10:00:00.000Z",
		last_message_preview: "hi",
		last_message_sender_id: PEER,
		unread_count: fields.unreadCount ?? fields.lastSeq - fields.myRead,
		pinned: false,
		muted_until: null,
		folder_id: null,
		archived_at: null,
		participants: [
			{
				user_id: ME,
				role: "member",
				last_read_seq: fields.myRead,
				last_delivered_seq: fields.lastSeq,
			},
			{
				user_id: PEER,
				role: "member",
				last_read_seq: fields.lastSeq,
				last_delivered_seq: fields.lastSeq,
			},
		],
		...extra,
	} as WireConversation;
}

async function delta(row: WireConversation): Promise<void> {
	await store.applyConversationDelta({
		conversations: [row],
		users: [],
		removed: [],
		nextSince: null,
	});
}

function message(seq: number, sender: string, body = `m${seq}`): WireMessage {
	return {
		id: 1000 + seq,
		seq,
		rev: seq,
		sender_id: sender,
		type: "text",
		body,
		created_at: new Date(Date.UTC(2026, 8, 23, 10, 0, seq)).toISOString(),
	};
}

function frame(event: string, d: Record<string, unknown>): SocketEvent {
	const decoded = decodeFrame(event, d, CID);
	if (!decoded) throw new Error(`fixture frame ${event} did not decode`);
	return decoded;
}

async function unread(): Promise<number> {
	const row = await store.conversation(CID);
	if (!row) throw new Error("the conversation is not held");
	return unreadOf(row, ME);
}

/**
 * Holds messages 1..n in the store, as a sync batch would, so this tab has something to have
 * read — `advanceRead` asserts only what the device holds.
 */
async function hold(n: number, sender = PEER): Promise<void> {
	await store.applyBatch({
		cid: CID,
		messages: Array.from({ length: n }, (_, index) =>
			message(index + 1, sender),
		),
		lastRev: n,
		lastSeq: n,
		hasMore: false,
	});
}

describe("R2: unread is last_seq minus my own read watermark, worked out when drawn", () => {
	it("a live message from a peer raises the count by one, with no reload", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 5 }));
		expect(await unread()).toBe(0);

		await applyFrame(frame("msg.new", message(6, PEER) as never));

		expect(await unread()).toBe(1);
	});

	it("is never negative", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 9, unreadCount: 0 }));
		expect(await unread()).toBe(0);
	});
});

describe("R1: my read watermark moves forward on every evidence of reading", () => {
	it("(d) my own message, arriving live, is never unread", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 5 }));

		await applyFrame(frame("msg.new", message(6, ME) as never));

		expect(await unread()).toBe(0);
	});

	it("(d) my own message, arriving in a sync batch, is never unread", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 5 }));

		// Sent from the phone while this tab was closed: the batch carries it.
		await store.applyBatch({
			cid: CID,
			messages: [message(6, PEER), message(7, ME)],
			lastRev: 7,
			lastSeq: 7,
			hasMore: false,
		});

		expect(await unread()).toBe(0);
	});

	it("(b) a read.update naming me clears the count", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 2, unreadCount: 3 }));
		expect(await unread()).toBe(3);

		await applyFrame(
			frame("read.update", {
				user_id: ME,
				seq: 5,
				at: "2026-09-23T10:01:00.000Z",
			}),
		);

		expect(await unread()).toBe(0);
	});

	it("(b) a read.update naming a peer moves nothing of mine", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 2, unreadCount: 3 }));

		await applyFrame(
			frame("read.update", {
				user_id: PEER,
				seq: 5,
				at: "2026-09-23T10:01:00.000Z",
			}),
		);

		expect(await unread()).toBe(3);
	});

	it("(c) my own row in a delta page clears the count", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 2, unreadCount: 3 }));
		expect(await unread()).toBe(3);

		// Read on the phone: the next delta carries my row at 5. The server's own count on the
		// row is left stale on purpose — the browser must not prefer it over its derivation.
		await delta(wireRow({ lastSeq: 5, myRead: 5, unreadCount: 3 }));

		expect(await unread()).toBe(0);
	});

	it("(c) a delta carrying a LOWER value of mine never lowers the watermark", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 2 }));
		await applyFrame(
			frame("read.update", {
				user_id: ME,
				seq: 5,
				at: "2026-09-23T10:01:00.000Z",
			}),
		);

		// A delta issued before that read, answering after it.
		await delta(wireRow({ lastSeq: 5, myRead: 2, unreadCount: 3 }));

		expect(await unread()).toBe(0);
	});

	it("(a) this tab's own read advance clears the count before the request lands", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 2, unreadCount: 3 }));
		await hold(5);

		await advanceRead(CID);

		expect(await unread()).toBe(0);
		expect(posted).toContain(`POST /api/v1/conversations/${CID}/read`);
	});
});

describe("R3: the mark-as-unread flag", () => {
	async function marked(): Promise<boolean> {
		return isMarkedUnread((await store.conversation(CID)) ?? {});
	}

	it("is written verbatim from the delta, both ways", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 5 }, { marked_unread: true }));
		expect(await marked()).toBe(true);

		await delta(wireRow({ lastSeq: 5, myRead: 5 }, { marked_unread: false }));
		expect(await marked()).toBe(false);
	});

	it("is cleared by my own new message", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 5 }, { marked_unread: true }));

		await applyFrame(frame("msg.new", message(6, ME) as never));

		expect(await marked()).toBe(false);
	});

	it("is NOT cleared by an older message of mine served again", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 5 }, { marked_unread: true }));

		// An edit raises the message's rev, so the batch re-serves seq 4 — not a new send.
		await store.applyBatch({
			cid: CID,
			messages: [{ ...message(4, ME), rev: 40 }],
			lastRev: 40,
			lastSeq: 5,
			hasMore: false,
		});

		expect(await marked()).toBe(true);
	});

	it("is cleared by this tab's read, which posts even an already-posted seq", async () => {
		await delta(wireRow({ lastSeq: 5, myRead: 5 }));
		await hold(5);
		await advanceRead(CID);
		expect(posted).toHaveLength(1);

		// Marked on the phone afterwards; the reader opens it here again at the same position.
		await delta(wireRow({ lastSeq: 5, myRead: 5 }, { marked_unread: true }));
		await advanceRead(CID);

		expect(await marked()).toBe(false);
		// The second post is the one that clears the mark on the server.
		expect(posted).toEqual([
			`POST /api/v1/conversations/${CID}/read`,
			`POST /api/v1/conversations/${CID}/read`,
		]);
	});
});

describe("R1 holds through a refused Mark as read", () => {
	/*
	 * "Mark as read" clears the count before the server answers, and has to take that back if
	 * the server refuses. Taking it back must not lower the watermark below anything learned
	 * while the request was out: a read on the phone, arriving as a read.update, is real, and
	 * the server will not send it again.
	 */
	it("a refused Mark as read never lowers a watermark raised while it was in flight", async () => {
		await delta(wireRow({ lastSeq: 9, myRead: 5 }));
		globalThis.fetch = (async (input: string, init?: RequestInit) => {
			posted.push(`${init?.method ?? "GET"} ${String(input)}`);
			if (String(input).endsWith("/read")) {
				// The phone reads to 8 while this request is out…
				await store.applyWatermark(
					CID,
					ME,
					8,
					"2026-09-23T10:02:00.000Z",
					"read",
				);
				// …and then the server refuses this one.
				return new Response(
					JSON.stringify({ error: { code: "forbidden", message: "no" } }),
					{ status: 403 },
				);
			}
			return new Response(null, { status: 204 });
		}) as unknown as typeof fetch;
		const row = await store.conversation(CID);
		if (!row) throw new Error("the conversation is not held");

		expect(await markRead(row, ME)).toBe(false);

		expect(await unread()).toBe(1);
	});
});
