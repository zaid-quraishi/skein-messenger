import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { send } from "../src/outbox/compose";
import type { WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

/**
 * Stickers on the web client: the compose half and the apply half.
 *
 * The queue's properties are `outbox-store.test.ts`'s and a sticker send is the ordinary send
 * op with one payload field, so nothing about retry, coalescing or acks is re-proven here. What
 * IS this file's to prove: the pending row renders a sticker before any acknowledgement (typed,
 * sized, bodyless), the payload carries the REFERENCE and nothing else, and a server row's
 * sticker survives the real merge path.
 */

const CID = "91";
const ME = "7";

beforeEach(() => {
	session.put({ token: "t", userId: ME, deviceId: "d1", deviceName: "web" });
});

afterEach(async () => {
	await store.wipe();
	session.clear();
});

describe("a sticker send", () => {
	it("lands a bodyless, sized pending row and queues the reference alone", async () => {
		const localId = await send(CID, "", null, {
			kind: "sticker",
			id: "42",
			width: 512,
			height: 256,
		});

		const row = await (await store.db()).get("messages", localId);
		expect(row?.type).toBe("sticker");
		expect(row?.body).toBeNull();
		expect(row?.sticker).toEqual({ id: "42", width: 512, height: 256 });

		const ops = (await store.allOutbox()).sort((a, b) => a.id - b.id);
		const payload = JSON.parse(ops[0]?.payload ?? "{}") as {
			type: string;
			sticker?: { id: string };
			body?: unknown;
		};
		expect(payload.type).toBe("sticker");
		expect(payload.sticker).toEqual({ id: "42" });
		// The reference is all that goes on the wire — dimensions are the server's to resolve,
		// and a body on a sticker is refused there.
		expect("body" in payload).toBe(false);
	});
});

describe("a sticker row from the server", () => {
	it("carries its reference through the real merge path", async () => {
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 1001,
					seq: 5,
					rev: 5,
					type: "sticker",
					body: null,
					sender_id: Number(ME),
					created_at: "2026-08-31T10:00:00.000Z",
					sticker: { id: "42", pack_id: "1", width: 512, height: 512 },
				} as unknown as WireMessage,
			],
			lastRev: 5,
			lastSeq: 5,
			hasMore: false,
		});

		const rows = await store.messagesOf(CID);
		const sticker = rows.find((row) => row.type === "sticker");
		expect(sticker?.sticker?.id).toBe("42");
		expect(sticker?.sticker?.width).toBe(512);
	});
});
