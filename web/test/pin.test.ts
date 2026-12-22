import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { pin } from "../src/outbox/pin";
import {
	decodeFrame,
	FrameType,
	KNOWN,
	type SocketEvent,
} from "../src/protocol/frames";
import type { WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { applyFrame } from "../src/sync/engine";

/**
 * Pins on the web client — the fifteenth frame, the three arrival paths, and the queued op.
 *
 * `poll.test.ts` proves the vote op's coalescing and refusals one by one; a pin is that op with
 * a boolean in place of an option set, so this file proves the same properties hold rather than
 * re-proving the queue.
 */

const CID = "91";
const ME = "7";
const SERVER_ID = "1001";
const PIN = { by: "3", at: "2026-09-01T10:00:00Z" };

/**
 * The message, put through the REAL merge path so it carries exactly what a server row
 * carries. `over` reshapes the row per case.
 */
async function seed(over: Partial<WireMessage> = {}, rev = 5) {
	await store.applyBatch({
		cid: CID,
		messages: [
			{
				id: Number(SERVER_ID),
				seq: 5,
				rev,
				type: "text",
				body: "the one worth keeping",
				created_at: "2026-09-01T09:00:00Z",
				...over,
			} as WireMessage,
		],
		lastRev: rev,
		lastSeq: 5,
		hasMore: false,
	});
}

async function storedPin() {
	const message = await (await store.db()).get("messages", SERVER_ID);
	return message?.pinned ?? null;
}

function frame(event: string, d: Record<string, unknown>): SocketEvent {
	const decoded = decodeFrame(event, d, CID);
	if (decoded === null)
		throw new Error(`frame ${event} was discarded by the decoder`);
	return decoded;
}

beforeEach(() => {
	session.put({ token: "t", userId: ME, deviceId: "d", deviceName: "web" });
});

afterEach(async () => {
	await store.wipe();
	session.clear();
});

describe("the frame vocabulary", () => {
	it("is sixteen, and names pin.update", () => {
		expect([...KNOWN].sort()).toEqual([
			"call.answer",
			"call.end",
			"call.ice",
			"call.offer",
			"conn.close",
			"conv.changed",
			"delivered.update",
			"msg.delete",
			"msg.edit",
			"msg.new",
			"pin.update",
			"poll.update",
			"reaction.update",
			"read.update",
			"ticks.update",
			"typing",
		]);
		expect(KNOWN.size).toBe(16);
	});

	it("decodes a pin and an unpin, and discards a payload that states neither", () => {
		expect(
			decodeFrame(
				FrameType.PIN_UPDATE,
				{ message_id: 1001, rev: 6, pinned: PIN },
				CID,
			),
		).toEqual({
			t: "pin.update",
			cid: CID,
			messageId: SERVER_ID,
			rev: 6,
			pinned: PIN,
		});

		// `null` is the UNPIN and is a value the frame states, so it decodes.
		expect(
			decodeFrame(
				FrameType.PIN_UPDATE,
				{ message_id: 1001, rev: 7, pinned: null },
				CID,
			),
		).toMatchObject({ t: "pin.update", pinned: null });

		// A MISSING key is not an unpin. `FanOutPin` always carries it precisely so the two
		// cannot be confused, so a payload without it is a frame this client does not
		// understand — discarded whole rather than applied as a clear.
		expect(
			decodeFrame(FrameType.PIN_UPDATE, { message_id: 1001, rev: 8 }, CID),
		).toBeNull();
		// …and the ordinary discards: no conversation, no id, no revision.
		expect(
			decodeFrame(
				FrameType.PIN_UPDATE,
				{ message_id: 1001, rev: 6, pinned: PIN },
				null,
			),
		).toBeNull();
		expect(
			decodeFrame(FrameType.PIN_UPDATE, { rev: 6, pinned: PIN }, CID),
		).toBeNull();
		expect(
			decodeFrame(FrameType.PIN_UPDATE, { message_id: 1001, pinned: PIN }, CID),
		).toBeNull();
	});
});

describe("a pin arrives on all three paths", () => {
	it("lands from a sync batch", async () => {
		await seed({ pinned: PIN });
		expect(await storedPin()).toEqual(PIN);
	});

	it("lands from msg.new", async () => {
		await applyFrame(
			frame("msg.new", {
				id: 1001,
				seq: 5,
				rev: 5,
				type: "text",
				body: "the one worth keeping",
				created_at: "2026-09-01T09:00:00Z",
				pinned: PIN,
			}),
		);
		expect(await storedPin()).toEqual(PIN);
	});

	it("lands from pin.update", async () => {
		await seed();
		expect(await storedPin()).toBeNull();

		await applyFrame(
			frame(FrameType.PIN_UPDATE, {
				message_id: 1001,
				rev: 6,
				pinned: PIN,
			}),
		);
		expect(await storedPin()).toEqual(PIN);
	});
});

describe("a pin goes away by the same three paths", () => {
	it("is cleared by an unpin frame", async () => {
		await seed({ pinned: PIN });
		await applyFrame(
			frame(FrameType.PIN_UPDATE, { message_id: 1001, rev: 6, pinned: null }),
		);
		expect(await storedPin()).toBeNull();
	});

	it("is cleared by a batch row that carries no pin, because absence is authoritative", async () => {
		await seed({ pinned: PIN });
		// The same row at a higher revision with the key simply gone — which is exactly what
		// the serialiser emits for a message nobody has pinned. Reading that as "unknown,
		// leave alone" would make an unpin performed on another device unapplyable for ever.
		await seed({}, 6);
		expect(await storedPin()).toBeNull();
	});
});

describe("the revision gate", () => {
	it("ignores a pin.update that arrives behind newer state", async () => {
		await seed({ pinned: PIN }, 6);

		// A stale UNPIN is the dangerous direction: applying it reads as the user's pin
		// silently disappearing. `patchMessage` drops it on the same comparison that drops a
		// stale tally, so the frame needs no ordering rule of its own.
		await applyFrame(
			frame(FrameType.PIN_UPDATE, { message_id: 1001, rev: 5, pinned: null }),
		);
		expect(await storedPin()).toEqual(PIN);
	});

	it("is a no-op for a message this client does not hold", async () => {
		await applyFrame(
			frame(FrameType.PIN_UPDATE, { message_id: 1001, rev: 6, pinned: PIN }),
		);
		expect(await store.messagesOf(CID)).toHaveLength(0);
	});
});

describe("the pin op", () => {
	async function outboxRows(): Promise<store.OutboxRow[]> {
		return (await store.allOutbox()).sort((a, b) => a.id - b.id);
	}

	it("queues one row and marks the message in the same commit", async () => {
		await seed();
		expect(await pin(SERVER_ID, true)).toBe(true);

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(rows[0]?.op).toBe("msg.pin");
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({ pinned: true });

		// The optimistic pin names THIS user, and the message's rev is NOT touched: the server
		// allocates revisions and the frame replaces this guess wholesale.
		expect((await storedPin())?.by).toBe(ME);
		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message?.rev).toBe(5);
	});

	it("collapses pin-then-unpin to the last intent on one row", async () => {
		await seed();
		await pin(SERVER_ID, true);
		await pin(SERVER_ID, false);

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({ pinned: false });
		// …and the mark agrees, so the bar the user is looking at matches what will be sent.
		expect(await storedPin()).toBeNull();
	});

	it("refuses locally what the server would refuse", async () => {
		// A row the server has not named: the route is `/messages/{id}/pin` and there is no id
		// to put in it.
		await store.applyBatch({
			cid: CID,
			messages: [],
			lastRev: 0,
			lastSeq: 0,
			hasMore: false,
		});
		expect(await pin("not-a-message", true)).toBe(false);

		// A tombstone and a system row are both a 404 from `PinMessage`.
		await seed({ deleted_at: "2026-09-01T11:00:00Z" });
		expect(await pin(SERVER_ID, true)).toBe(false);
		await seed({ type: "system", body: "{}" }, 6);
		expect(await pin(SERVER_ID, true)).toBe(false);

		expect(await outboxRows()).toHaveLength(0);
	});
});
