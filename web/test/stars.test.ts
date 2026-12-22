import { afterEach, describe, expect, it, vi } from "vitest";
import { EXPIRY_MS, expireStale, runEffects } from "../src/outbox/effects";
import { pendingStars, star } from "../src/outbox/star";
import { OP } from "../src/outbox/types";
import type { WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

/**
 * Stars on the web client — the store, the queued op, the withdraw, and the reconcile.
 *
 * `pin.test.ts` proves the pin op's coalescing and its refusals one by one, and a star is that
 * op with the mark moved off the message. So what is proven here is what is genuinely different
 * rather than the queue again: that the mark lives in its own store and the message row is
 * untouched, that a terminally failed star withdraws its mark while a failed unstar
 * deliberately does not, and that the reconcile against `GET /starred` adds, protects and
 * prunes in the three cases that decide whether a star made on the phone ever reaches this
 * browser.
 */

/**
 * The drainer is stubbed for `outbox-store.test.ts`'s stated reason: `star()` commits and then
 * calls `wake()`, which would start a real pass against no server and rewrite the two queue
 * fields these assertions read.
 */
vi.mock("../src/outbox/drain", () => ({
	wake: vi.fn(),
	retry: vi.fn(),
	trigger: vi.fn(),
	start: vi.fn(),
	stop: vi.fn(),
	drainOnce: vi.fn(async () => {}),
}));

const CID = "91";
const SERVER_ID = "1001";

/**
 * A message put through the REAL merge path, so the row carries exactly what a server row
 * carries — including the local identity rule this store is keyed on.
 */
async function seed(over: Partial<WireMessage> = {}): Promise<void> {
	await store.applyBatch({
		cid: CID,
		messages: [
			{
				id: Number(SERVER_ID),
				seq: 5,
				rev: 5,
				type: "text",
				body: "the one worth keeping",
				created_at: "2026-09-01T09:00:00Z",
				...over,
			} as WireMessage,
		],
		lastRev: 5,
		lastSeq: 5,
		hasMore: false,
	});
}

async function outboxRows() {
	return (await store.allOutbox()).filter((row) => row.op === OP.STAR);
}

const noScheduler = { ensure: async () => {}, cancel: () => {} };

afterEach(async () => {
	await store.wipe();
	session.clear();
});

describe("the mark is a store of its own, and the message row never learns about it", () => {
	it("writes the star and the queue row in one gesture", async () => {
		await seed();

		expect(await star(SERVER_ID, true)).toBe(true);

		expect([...(await store.starredIds())]).toEqual([SERVER_ID]);
		const queued = await outboxRows();
		expect(queued).toHaveLength(1);
		expect(JSON.parse(queued[0]?.payload ?? "{}")).toEqual({ starred: true });

		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message).not.toHaveProperty("starred");
		expect(message?.rev).toBe(5);
	});

	it("collapses star-then-unstar to the last intent, in one row", async () => {
		await seed();

		await star(SERVER_ID, true);
		await star(SERVER_ID, false);

		// One request reaches the server rather than two, which is what the `(client_id, op)`
		// unique index buys — and the mark is gone locally already.
		const queued = await outboxRows();
		expect(queued).toHaveLength(1);
		expect(JSON.parse(queued[0]?.payload ?? "{}")).toEqual({ starred: false });
		expect([...(await store.starredIds())]).toEqual([]);
	});

	it("refuses a message the server has not named, a tombstone and a system row", async () => {
		// No server id: the route is `/messages/{id}/star`, so there is nothing to name.
		await store.enqueue({
			op: "msg.send",
			client_id: "pending-1",
			conversation_id: CID,
			payload: "{}",
			created_at: Date.now(),
		});
		expect(await star("pending-1", true)).toBe(false);

		await seed({ deleted_at: "2026-09-01T09:30:00Z" });
		expect(await star(SERVER_ID, true)).toBe(false);

		await store.wipe();
		await seed({ type: "system", sender_id: null });
		expect(await star(SERVER_ID, true)).toBe(false);

		expect([...(await store.starredIds())]).toEqual([]);
	});
});

describe("a star that dies terminally withdraws its mark", () => {
	it("clears the mark when the parked operation asked for a star", async () => {
		await seed();
		await star(SERVER_ID, true);
		const queued = await outboxRows();

		await runEffects(
			[
				{
					type: "MarkFailed",
					id: queued[0]?.id ?? 0,
					reason: "http_404",
					clientId: SERVER_ID,
					conversationId: CID,
					op: OP.STAR,
				},
			],
			noScheduler,
		);

		// The mark goes because nothing else would ever remove it: a star is on no wire at
		// all, so unlike a pin there is not even a frame that could disagree with it.
		expect([...(await store.starredIds())]).toEqual([]);
		expect((await outboxRows())[0]?.state).toBe("failed");
	});

	it("leaves a failed UNSTAR alone, which is the pin's own asymmetry", async () => {
		await seed();
		await star(SERVER_ID, true);
		// A second gesture, coalesced onto the same row: the desired end state is now "not
		// starred" and the mark is already gone.
		await star(SERVER_ID, false);
		const queued = await outboxRows();

		await runEffects(
			[
				{
					type: "MarkFailed",
					id: queued[0]?.id ?? 0,
					reason: "http_404",
					clientId: SERVER_ID,
					conversationId: CID,
					op: OP.STAR,
				},
			],
			noScheduler,
		);

		expect([...(await store.starredIds())]).toEqual([]);
	});
});

describe("the reconcile against GET /starred", () => {
	it("marks what the server names, resolving the server id to the local row", async () => {
		// A message THIS device composed: local id is the `client_id`, not the server id, so a
		// reconcile that keyed on what the page returned would mark a row nothing reads.
		await seed({ client_id: "composed-here" });

		await store.reconcileStars([{ serverId: SERVER_ID, cid: CID }], {
			complete: true,
			keep: new Set(),
		});

		expect([...(await store.starredIds())]).toEqual(["composed-here"]);
	});

	it("skips a starred message this device does not hold", async () => {
		await store.reconcileStars([{ serverId: "404404", cid: CID }], {
			complete: true,
			keep: new Set(),
		});

		// No bubble to mark, so no mark — and inventing a row under the server's id would key
		// it where nothing looks.
		expect([...(await store.starredIds())]).toEqual([]);
	});

	it("prunes a mark the completed walk did not name", async () => {
		await seed();
		await star(SERVER_ID, true);
		// The operation drained; nothing is queued, so nothing is protected.
		await store.deleteOutbox((await outboxRows())[0]?.id ?? 0);

		await store.reconcileStars([], { complete: true, keep: new Set() });

		// The star was removed on another device: an empty complete page is the server saying
		// so, and it is the only way this browser could ever learn it.
		expect([...(await store.starredIds())]).toEqual([]);
	});

	it("prunes nothing while the list has more pages", async () => {
		await seed();
		await star(SERVER_ID, true);
		await store.deleteOutbox((await outboxRows())[0]?.id ?? 0);

		await store.reconcileStars([], { complete: false, keep: new Set() });

		// One page is evidence about the ids it names and nothing else; clearing on it would
		// unmark everything below the fold.
		expect([...(await store.starredIds())]).toEqual([SERVER_ID]);
	});

	it("protects a mark whose operation has not drained", async () => {
		await seed();
		await star(SERVER_ID, true);

		const keep = await pendingStars();
		expect([...keep]).toEqual([SERVER_ID]);

		await store.reconcileStars([], { complete: true, keep });

		// The response was fetched before the star reached the server, so it cannot name it.
		// Pruning here would erase a mark whose operation is still going to land.
		expect([...(await store.starredIds())]).toEqual([SERVER_ID]);
	});

	it("does not put back a mark an undrained unstar removed", async () => {
		await seed();
		await star(SERVER_ID, true);
		await store.deleteOutbox((await outboxRows())[0]?.id ?? 0); // it drained
		// The reader unstars. The mark is gone locally; the operation is queued.
		await star(SERVER_ID, false);
		const keep = await pendingStars();

		// The server still holds the star — it has not been told — so the page it built names
		// the message. Writing the mark back here would undo the gesture, and nothing
		// afterwards repairs it: the operation drains, the server forgets, and the resurrected
		// mark sits on the bubble until somebody walks the whole list again.
		await store.reconcileStars([{ serverId: SERVER_ID, cid: CID }], {
			complete: true,
			keep,
		});

		expect([...(await store.starredIds())]).toEqual([]);
	});

	it("does not put it back for a PARKED unstar either, which is the same claim on a row that will never drain", async () => {
		await seed();
		await star(SERVER_ID, true);
		await store.deleteOutbox((await outboxRows())[0]?.id ?? 0); // it drained
		await star(SERVER_ID, false);
		const queued = await outboxRows();
		// The unstar fails terminally. `park` leaves the mark alone here — a failed unstar has
		// nothing to restore (see the asymmetry above) — and the row stays in the queue as
		// `failed` under its original identifier.
		await runEffects(
			[
				{
					type: "MarkFailed",
					id: queued[0]?.id ?? 0,
					reason: "offline",
					clientId: SERVER_ID,
					conversationId: CID,
					op: OP.STAR,
				},
			],
			noScheduler,
		);
		expect((await outboxRows())[0]?.state).toBe("failed");

		/*
		 * `pendingStars` deliberately does not filter on `state`, which is what makes this the
		 * SAME protection rather than a second one: the reader's gesture is still the newest
		 * thing anybody knows about this message, whether the operation is waiting to go out
		 * or has stopped trying. Filtering to `queued` here would put the star back on the
		 * bubble the moment the page was opened, on the strength of a server that was never
		 * told — the exact resurrection the queued case above forbids, reached one state
		 * along.
		 */
		const keep = await pendingStars();
		expect([...keep]).toEqual([SERVER_ID]);

		await store.reconcileStars([{ serverId: SERVER_ID, cid: CID }], {
			complete: true,
			keep,
		});

		expect([...(await store.starredIds())]).toEqual([]);
	});

	it("holds that protection over the 24-hour sweep, which is the other way an unstar dies", async () => {
		await seed();
		await star(SERVER_ID, true);
		await store.deleteOutbox((await outboxRows())[0]?.id ?? 0); // it drained
		await star(SERVER_ID, false);

		/*
		 * The sweep is the terminal path with no event behind it, and the one a reader reaches
		 * without a server answering at all: compose the unstar offline, come back a day
		 * later. `expireOlderThan` PARKS rather than deletes, so the row — and with it the
		 * protection below — survives exactly as a 4xx's does. A sweep that deleted would be a
		 * different story, because an absent row protects no key.
		 */
		await expireStale(Date.now() + EXPIRY_MS + 1);
		const swept = (await outboxRows())[0];
		expect(swept?.state).toBe("failed");
		expect(swept?.last_error).toBe("expired");

		// `starWithdrawn` reads the payload, and this one asked for `{starred: false}`, so the
		// sweep withdraws nothing: the mark went at the gesture and stays gone.
		expect([...(await store.starredIds())]).toEqual([]);

		const keep = await pendingStars();
		expect([...keep]).toEqual([SERVER_ID]);
		await store.reconcileStars([{ serverId: SERVER_ID, cid: CID }], {
			complete: true,
			keep,
		});
		expect([...(await store.starredIds())]).toEqual([]);
	});

	it("ends the divergence when the reader touches the star again, which is the only thing that does", async () => {
		await seed();
		await star(SERVER_ID, true);
		await store.deleteOutbox((await outboxRows())[0]?.id ?? 0); // it drained
		await star(SERVER_ID, false);
		const parked = (await outboxRows())[0];
		await runEffects(
			[
				{
					type: "MarkFailed",
					id: parked?.id ?? 0,
					reason: "http_500",
					clientId: SERVER_ID,
					conversationId: CID,
					op: OP.STAR,
				},
			],
			noScheduler,
		);

		/*
		 * The bubble offers no Retry for this — `ui/sendState.ts` counts only `msg.send` and
		 * `att.upload` — so the reader's next gesture is the whole repair. It coalesces onto
		 * the PARKED row under `(client_id, op)` rather than adding a second one: same `id`,
		 * new payload, `state` back to `queued`. Without that the row would sit failed for
		 * ever while the queue carried a duplicate.
		 */
		await star(SERVER_ID, true);
		const revived = await outboxRows();
		expect(revived).toHaveLength(1);
		expect(revived[0]?.id).toBe(parked?.id);
		expect(revived[0]?.state).toBe("queued");
		expect(JSON.parse(revived[0]?.payload ?? "{}")).toEqual({ starred: true });
		expect([...(await store.starredIds())]).toEqual([SERVER_ID]);

		// And once it drains the two are back in step: the page names the message, this device
		// marks it, and no key is being protected any more.
		await store.deleteOutbox(revived[0]?.id ?? 0);
		const keep = await pendingStars();
		expect([...keep]).toEqual([]);
		await store.reconcileStars([{ serverId: SERVER_ID, cid: CID }], {
			complete: true,
			keep,
		});
		expect([...(await store.starredIds())]).toEqual([SERVER_ID]);
	});
});
