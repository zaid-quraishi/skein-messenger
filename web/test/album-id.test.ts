import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { decodeFrame, FrameType } from "../src/protocol/frames";
import type { StarredEntry, WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import { toLocalMessage } from "../src/store/map";
import * as session from "../src/store/session";
import { applyFrame } from "../src/sync/engine";

const CID = "91";
const ME = "7";
const ALBUM = "0b6f3c1e-9d7a-4c2b-8e1f-5a4d3c2b1a09";

function row(id: number, over: Partial<WireMessage> = {}): WireMessage {
	return {
		id,
		client_id: null,
		sender_id: 3,
		seq: id,
		rev: id,
		type: "media",
		body: null,
		created_at: "2026-09-25T10:00:00Z",
		edited_at: null,
		deleted_at: null,
		parent_message_id: null,
		...over,
	};
}

async function stored(serverId: string) {
	return (await store.db()).get("messages", serverId);
}

beforeEach(() => {
	session.put({ token: "t", userId: ME, deviceId: "d", deviceName: "web" });
});

afterEach(async () => {
	await store.wipe();
	session.clear();
});

describe("album_id on the web client", () => {
	it("maps the id, an explicit null and an absent key", () => {
		expect(toLocalMessage(row(1, { album_id: ALBUM }), CID).album_id).toBe(
			ALBUM,
		);
		expect(toLocalMessage(row(2, { album_id: null }), CID).album_id).toBeNull();
		// An older server's row has no key at all: null, never undefined.
		expect(toLocalMessage(row(3), CID).album_id).toBeNull();
	});

	it("carries it through a /sync batch into the store", async () => {
		await store.applyBatch({
			cid: CID,
			messages: [
				row(1, { album_id: ALBUM }),
				row(2, { album_id: ALBUM }),
				row(3),
			],
			lastRev: 3,
			lastSeq: 3,
			hasMore: false,
		});

		expect((await stored("1"))?.album_id).toBe(ALBUM);
		expect((await stored("2"))?.album_id).toBe(ALBUM);
		expect((await stored("3"))?.album_id).toBeNull();
	});

	it("carries it through a msg.new frame into the store", async () => {
		const withAlbum = decodeFrame(
			FrameType.MSG_NEW,
			{ ...row(4, { album_id: ALBUM }) },
			CID,
		);
		const without = decodeFrame(FrameType.MSG_NEW, { ...row(5) }, CID);
		if (withAlbum === null || without === null)
			throw new Error("msg.new was discarded by the decoder");

		await applyFrame(withAlbum);
		await applyFrame(without);

		expect((await stored("4"))?.album_id).toBe(ALBUM);
		expect((await stored("5"))?.album_id).toBeNull();
	});

	it("reads it off a starred entry, which is a /sync row verbatim", () => {
		const entry: StarredEntry = {
			cid: CID,
			message: row(6, { album_id: ALBUM }),
		};

		expect(toLocalMessage(entry.message, String(entry.cid)).album_id).toBe(
			ALBUM,
		);
	});
});
