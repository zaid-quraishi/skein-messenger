import { unwrap } from "idb";
import { afterEach, describe, expect, it } from "vitest";
import { decodeFrame } from "../src/protocol/frames";
import type { WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import type { LocalMessage } from "../src/store/map";
import { applyFrame } from "../src/sync/engine";

const SERVER_TRUTH: WireMessage[] = [
	{
		id: 1,
		seq: 1,
		rev: 1,
		type: "text",
		body: "first",
		created_at: "2026-08-13T10:00:00Z",
	},
	{
		id: 2,
		seq: 2,
		rev: 7,
		type: "text",
		body: "second, edited",
		created_at: "2026-08-13T10:00:05Z",
		edited_at: "2026-08-13T10:02:00Z",
	},
	{
		id: 3,
		seq: 3,
		rev: 9,
		type: "text",
		body: "third",
		created_at: "2026-08-13T10:00:09Z",
		reactions: [{ user_id: 42, emoji: "👍" }],
	},
];

const CID = "91";

/**
 * What the assertions compare. Deliberately the RENDERED facts — identity, order, body,
 * revision, reactions — rather than a whole-object equality, so a future field addition does
 * not turn every case red without changing any behaviour.
 */
function shape(rows: LocalMessage[]) {
	return rows.map((row) => ({
		id: row.id,
		seq: row.seq,
		rev: row.rev,
		body: row.body,
		deleted: row.deleted_at !== null,
		reactions: row.reactions.map((r) => `${r.user_id}:${r.emoji}`).sort(),
	}));
}

async function expected() {
	await store.applyBatch({
		cid: CID,
		messages: SERVER_TRUTH,
		lastRev: 9,
		lastSeq: 3,
		hasMore: false,
	});
	const rows = shape(await store.messagesOf(CID));
	await store.wipe();
	return rows;
}

afterEach(async () => {
	await store.wipe();
});

describe("batch application", () => {
	it("is an upsert keyed on message identity, so a replayed batch is not a duplicate", async () => {
		const truth = await expected();

		await store.applyBatch({
			cid: CID,
			messages: SERVER_TRUTH,
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});
		await store.applyBatch({
			cid: CID,
			messages: SERVER_TRUTH,
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});

		expect(shape(await store.messagesOf(CID))).toEqual(truth);
		expect(await store.messagesOf(CID)).toHaveLength(3);
	});

	it("replaces a held row in place when a later batch carries a new body", async () => {
		await store.applyBatch({
			cid: CID,
			messages: [{ id: 2, seq: 2, rev: 2, type: "text", body: "second" }],
			lastRev: 2,
			lastSeq: 2,
			hasMore: false,
		});
		await store.applyBatch({
			cid: CID,
			messages: [
				{ id: 2, seq: 2, rev: 7, type: "text", body: "second, edited" },
			],
			lastRev: 7,
			lastSeq: 2,
			hasMore: false,
		});

		const rows = await store.messagesOf(CID);
		expect(rows).toHaveLength(1);
		expect(rows[0]?.body).toBe("second, edited");
		// The seq and therefore the position are unchanged by an edit.
		expect(rows[0]?.seq).toBe(2);
	});

	it("orders by seq and not by batch order, because batches are ordered by rev", async () => {
		await store.applyBatch({
			cid: CID,
			messages: [
				{ id: 500, seq: 500, rev: 20, type: "text", body: "b" },
				{ id: 12, seq: 12, rev: 21, type: "text", body: "a" },
				{ id: 501, seq: 501, rev: 22, type: "text", body: "c" },
			],
			lastRev: 22,
			lastSeq: 501,
			hasMore: false,
		});

		expect((await store.messagesOf(CID)).map((row) => row.seq)).toEqual([
			12, 500, 501,
		]);
	});

	it("advances the cursor to the batch's reported last_rev and never past it", async () => {
		await store.applyBatch({
			cid: CID,
			// Sparse revisions: 907, 912, 941, with 904–940 abandoned by later mutations.
			messages: [
				{ id: 1, seq: 1, rev: 907, type: "text", body: "a" },
				{ id: 2, seq: 2, rev: 912, type: "text", body: "b" },
				{ id: 3, seq: 3, rev: 941, type: "text", body: "c" },
			],
			lastRev: 941,
			lastSeq: 3,
			hasMore: true,
		});

		const row = await store.conversation(CID);
		expect(row?.last_synced_rev).toBe(941);
		expect(row?.partially_synced).toBe(true);
	});

	it("never advances the cursor for a batch it did not apply", async () => {
		// An empty batch is terminal: last_rev equals the conversation's current revision,
		// has_more is false, and the cursor is left unchanged.
		await store.applyBatch({
			cid: CID,
			messages: SERVER_TRUTH,
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});
		const before = (await store.conversation(CID))?.last_synced_rev;

		await store.applyBatch({
			cid: CID,
			messages: [],
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});

		expect((await store.conversation(CID))?.last_synced_rev).toBe(before);
	});
});

describe("frames and batches converge on the same truth", () => {
	/**
	 * Frames are constructed through the REAL decoder, so a decode that silently discards a
	 * frame fails these tests rather than passing them by never applying anything.
	 */
	function frame(event: string, d: Record<string, unknown>) {
		const decoded = decodeFrame(event, d, CID);
		expect(
			decoded,
			`frame ${event} was discarded by the decoder`,
		).not.toBeNull();
		return decoded;
	}

	it("converges when every frame arrives", async () => {
		const truth = await expected();

		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 1,
					seq: 1,
					rev: 1,
					type: "text",
					body: "first",
					created_at: "2026-08-13T10:00:00Z",
				},
				{
					id: 2,
					seq: 2,
					rev: 2,
					type: "text",
					body: "second",
					created_at: "2026-08-13T10:00:05Z",
				},
			],
			lastRev: 2,
			lastSeq: 2,
			hasMore: false,
		});
		await applyFrame(
			frame("msg.new", {
				id: 3,
				seq: 3,
				rev: 3,
				type: "text",
				body: "third",
				created_at: "2026-08-13T10:00:09Z",
			}) as never,
		);
		await applyFrame(
			frame("msg.edit", {
				message_id: 2,
				seq: 2,
				rev: 7,
				body: "second, edited",
				edited_at: "2026-08-13T10:02:00Z",
			}) as never,
		);
		await applyFrame(
			frame("reaction.update", {
				message_id: 3,
				rev: 9,
				reactions: [{ user_id: 42, emoji: "👍" }],
			}) as never,
		);

		expect(shape(await store.messagesOf(CID))).toEqual(truth);
	});

	it("CONVERGES WITH EVERY FRAME DROPPED — correctness does not depend on the socket", async () => {
		const truth = await expected();

		// Not one frame is applied. The delta alone carries every row at its current revision,
		// because the mutation that would have produced each frame advanced that message's rev
		// — which is the whole reason a discarded frame is recoverable.
		await store.applyBatch({
			cid: CID,
			messages: SERVER_TRUTH,
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});

		expect(shape(await store.messagesOf(CID))).toEqual(truth);
	});

	it("absorbs an out-of-order arrival without resurrecting a stale body", async () => {
		const truth = await expected();

		// The live edit lands FIRST, then a stale batch carrying the pre-edit row arrives
		// behind it. The revision guard is what stops the batch undoing the edit.
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 2,
					seq: 2,
					rev: 7,
					type: "text",
					body: "second, edited",
					edited_at: "2026-08-13T10:02:00Z",
					created_at: "2026-08-13T10:00:05Z",
				},
			],
			lastRev: 7,
			lastSeq: 2,
			hasMore: false,
		});
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 2,
					seq: 2,
					rev: 2,
					type: "text",
					body: "second",
					created_at: "2026-08-13T10:00:05Z",
				},
			],
			lastRev: 7,
			lastSeq: 2,
			hasMore: false,
		});
		await store.applyBatch({
			cid: CID,
			messages: [
				SERVER_TRUTH[0] as WireMessage,
				SERVER_TRUTH[2] as WireMessage,
			],
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});

		expect(shape(await store.messagesOf(CID))).toEqual(truth);
	});

	it("ignores a mutation frame for a message it does not hold", async () => {
		// A patch on a missing row is a no-op: the row arrives on the next delta at its
		// current revision, carrying the same mutation. Nothing is reconstructed and nothing
		// is guessed.
		await applyFrame(
			frame("msg.edit", {
				message_id: 999,
				seq: 9,
				rev: 9,
				body: "ghost",
			}) as never,
		);

		expect(await store.messagesOf(CID)).toHaveLength(0);
	});

	it("clears reactions and content on a tombstone", async () => {
		await store.applyBatch({
			cid: CID,
			messages: SERVER_TRUTH,
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});

		await applyFrame(
			frame("msg.delete", {
				message_id: 3,
				seq: 3,
				rev: 11,
				deleted_at: "2026-08-13T10:05:00Z",
			}) as never,
		);

		const row = (await store.messagesOf(CID)).find((m) => m.id === "3");
		expect(row?.deleted_at).not.toBeNull();
		expect(row?.body).toBeNull();
		expect(row?.reactions).toEqual([]);
	});

	it("treats an absent reactions list as a clear, not as 'leave alone'", async () => {
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 3,
					seq: 3,
					rev: 9,
					type: "text",
					body: "third",
					reactions: [{ user_id: 42, emoji: "👍" }],
				},
			],
			lastRev: 9,
			lastSeq: 3,
			hasMore: false,
		});
		expect((await store.messagesOf(CID))[0]?.reactions).toHaveLength(1);

		await store.applyBatch({
			cid: CID,
			messages: [{ id: 3, seq: 3, rev: 10, type: "text", body: "third" }],
			lastRev: 10,
			lastSeq: 3,
			hasMore: false,
		});

		expect((await store.messagesOf(CID))[0]?.reactions).toEqual([]);
	});
});

describe("the wire's numeric ids", () => {
	it('are coerced to strings, so a row keyed 91 is found under "91"', async () => {
		// The failure this pins: the server emits several ids as bare JSON numbers, and a
		// client that assumed strings would write a row nothing ever reads back.
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 4471,
					conversation_id: 91,
					seq: 1,
					rev: 1,
					type: "text",
					body: "x",
				},
			],
			lastRev: 1,
			lastSeq: 1,
			hasMore: false,
		});

		const rows = await store.messagesOf("91");
		expect(rows).toHaveLength(1);
		expect(rows[0]?.id).toBe("4471");
		expect(rows[0]?.conversation_id).toBe("91");
	});
});

describe("the store holds the user's unsent work, in exactly one place", () => {
	it("has exactly six stores, and exactly one of them is authoring state", async () => {
		const database = await store.db();
		expect([...database.objectStoreNames].sort()).toEqual([
			"conversations",
			"messages",
			"meta",
			"outbox",
			"stars",
			"users",
		]);

		const raw = unwrap(database);
		const names = [...raw.objectStoreNames];
		const inspect = raw.transaction(names, "readonly");
		const authoring = names.filter(
			(name) => inspect.objectStore(name).autoIncrement,
		);
		expect(authoring).toEqual(["outbox"]);
	});
});
