import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { decodeFrame, type SocketEvent } from "../src/protocol/frames";
import type { WireConversation, WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import { myReadSeq, unreadOf } from "../src/store/map";
import * as session from "../src/store/session";
import { applyFrame } from "../src/sync/engine";

/**
 * A conversation this tab meets first through a `msg.new` is a STUB with no participants
 * (`store/db.ts`'s `stubConversation`), and the reader's watermark is their own participant
 * record — so on a stub there was nowhere for it to go.
 *
 * `applyWatermark` changed only a participant it already held, so a read the reader made on the
 * phone was dropped on the floor here, and the reader's own message counted as unread until the
 * next delta. Android avoids the same hole by keeping its watermark on the conversation row;
 * the browser inserts the self record instead, and the next delta merges over it with `MAX`.
 */

const ME = "7";
const PEER = "8";
const CID = "91";

const realFetch = globalThis.fetch;

beforeEach(() => {
	session.put({ token: "t", userId: ME, deviceId: "d1", deviceName: "web" });
	// First sight pulls a delta; nothing here is about that pull, so it gets an empty page.
	globalThis.fetch = (() =>
		Promise.resolve(
			new Response(JSON.stringify({ conversations: [], has_more: false }), {
				status: 200,
				headers: { "Content-Type": "application/json" },
			}),
		)) as unknown as typeof fetch;
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	await store.wipe();
	session.clear();
});

function frame(event: string, d: Record<string, unknown>): SocketEvent {
	const decoded = decodeFrame(event, d, CID);
	if (!decoded) throw new Error(`fixture frame ${event} did not decode`);
	return decoded;
}

function message(seq: number, sender: string): WireMessage {
	return {
		id: 2000 + seq,
		seq,
		rev: seq,
		sender_id: sender,
		type: "text",
		body: `m${seq}`,
		created_at: "2026-09-23T10:00:00.000Z",
	};
}

async function held() {
	const row = await store.conversation(CID);
	if (!row) throw new Error("the stub was not written");
	return row;
}

describe("a msg.new stub and the reader's own watermark", () => {
	it("counts my own first message as read", async () => {
		await applyFrame(frame("msg.new", message(4, ME) as never));

		const row = await held();
		expect(unreadOf(row, ME)).toBe(0);
		expect(myReadSeq(row, ME)).toBe(4);
	});

	it("keeps a read.update naming me, rather than dropping it", async () => {
		await applyFrame(frame("msg.new", message(3, PEER) as never));
		expect(unreadOf(await held(), ME)).toBe(3);

		await applyFrame(
			frame("read.update", {
				user_id: ME,
				seq: 3,
				at: "2026-09-23T10:01:00.000Z",
			}),
		);

		const row = await held();
		expect(myReadSeq(row, ME)).toBe(3);
		expect(unreadOf(row, ME)).toBe(0);
	});

	it("still drops a peer's read.update, which counts nothing of mine", async () => {
		await applyFrame(frame("msg.new", message(3, PEER) as never));

		await applyFrame(
			frame("read.update", {
				user_id: PEER,
				seq: 3,
				at: "2026-09-23T10:01:00.000Z",
			}),
		);

		expect((await held()).participants).toEqual([]);
	});

	it("lets the next delta merge over the inserted record, never below it", async () => {
		await applyFrame(frame("msg.new", message(3, PEER) as never));
		await applyFrame(
			frame("read.update", {
				user_id: ME,
				seq: 3,
				at: "2026-09-23T10:01:00.000Z",
			}),
		);

		const wire = (myRead: number): WireConversation => ({
			id: CID,
			type: "dm",
			last_seq: 3,
			participants: [
				{ user_id: ME, role: "member", last_read_seq: myRead },
				{ user_id: PEER, role: "member", last_read_seq: 3 },
			],
		});
		// A delta issued before the read, answering after it: MAX keeps what the frame wrote.
		await store.applyConversationDelta({
			conversations: [wire(1)],
			users: [],
			removed: [],
			nextSince: null,
		});

		const row = await held();
		expect(myReadSeq(row, ME)).toBe(3);
		expect(row.participants.map((p) => p.user_id).sort()).toEqual([ME, PEER]);
	});
});
