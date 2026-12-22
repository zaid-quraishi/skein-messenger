import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { applyAck } from "../src/outbox/ack";
import { send } from "../src/outbox/compose";
import { EXPIRY_MS, expireStale, runEffects } from "../src/outbox/effects";
import { dueHeads, type SelectableRow } from "../src/outbox/heads";
import { react } from "../src/outbox/react";
import type { AckSummary, QueuedRow } from "../src/outbox/types";
import { OP } from "../src/outbox/types";
import type { WireMessage } from "../src/protocol/wire";
import type { LocalConversation } from "../src/store/db";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

/* The drainer is stubbed, and that is the point rather than a convenience. */
vi.mock("../src/outbox/drain", () => ({
	wake: vi.fn(),
	retry: vi.fn(),
	trigger: vi.fn(),
	start: vi.fn(),
	stop: vi.fn(),
	drainOnce: vi.fn(async () => {}),
}));

/** The outbox against the real IndexedDB. */

const CID = "91";
const ME = "7";
const SERVER_ID = "1001";

const scheduler = { ensure: async () => {}, cancel: () => {} };

beforeEach(() => {
	session.put({
		token: "t",
		userId: ME,
		deviceId: "d",
		deviceName: "web",
	});
});

afterEach(async () => {
	await store.wipe();
	session.clear();
	vi.clearAllMocks();
});

/**
 * A conversation with this device's user in it, so the acknowledgement path has a participant
 * row to advance.
 */
async function seedConversation(over: Partial<LocalConversation> = {}) {
	const database = await store.db();
	await database.put("conversations", {
		id: CID,
		type: "dm",
		title: null,
		avatar_url: null,
		last_seq: 0,
		last_rev: 0,
		last_message_at: null,
		last_message_preview: null,
		last_message_sender_id: null,
		marked_unread: false,
		pinned: false,
		muted_until: null,
		participants: [
			{
				user_id: ME,
				role: "member",
				joined_at: null,
				last_read_seq: 0,
				last_read_at: null,
				last_delivered_seq: 0,
				last_delivered_at: null,
			},
		],
		member_count: 2,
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
	});
}

/**
 * An acknowledged message, put through the real merge path so it carries exactly what a server
 * row carries.
 */
async function seedMessage(wire: Partial<WireMessage> = {}) {
	await store.applyBatch({
		cid: CID,
		messages: [
			{
				id: Number(SERVER_ID),
				seq: 5,
				rev: 5,
				type: "text",
				body: "hello",
				created_at: "2026-08-23T10:00:00Z",
				...wire,
			} as WireMessage,
		],
		lastRev: 5,
		lastSeq: 5,
		hasMore: false,
	});
}

async function outboxRows(): Promise<store.OutboxRow[]> {
	return (await store.allOutbox()).sort((a, b) => a.id - b.id);
}

/**
 * The reducer's view of a stored row — the shell hands rows straight through with no mapping
 * layer, so this is a cast rather than a conversion.
 */
function asQueued(row: store.OutboxRow): QueuedRow {
	return row;
}

describe("coalescing keeps the latest desired state and the original schedule", () => {
	beforeEach(async () => {
		await seedConversation();
		await seedMessage();
	});

	it("collapses a run of reactions to the last one, on one row", async () => {
		/*
		 * The unique index `by_client_op` on `["client_id","op"]` is the coalescing rule, and
		 * the coalescing key is the target message's local identifier rather than the
		 * reaction's own — a reaction has no identity of its own. What is coalesced is "the
		 * latest desired state for this message".
		 */
		expect(await react(SERVER_ID, "👍")).toBe(true);
		expect(await react(SERVER_ID, "🎉")).toBe(true);
		expect(await react(SERVER_ID, "🚀")).toBe(true);

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({ emoji: "🚀" });

		// …and the optimistic chip agrees with the queue, because both were written in the
		// same transaction.
		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message?.reactions).toEqual([{ user_id: ME, emoji: "🚀" }]);
	});

	it("collapses set-then-clear to the clear, with the set never transmitted", async () => {
		/*
		 * The payload is a desired end state, never a change to apply, which is why the wire
		 * has two verbs rather than one toggle: *"a toggle replayed twice self-cancels and the
		 * user's reaction silently vanishes."* The second rewrite replaces the first before
		 * anything drained, so the set the user changed their mind about is never a request at
		 * all.
		 */
		await react(SERVER_ID, "👍");
		await react(SERVER_ID, null);

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({});
		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message?.reactions).toEqual([]);
	});

	it("resets state and NOTHING else — the assertion that catches a bare put", async () => {
		await react(SERVER_ID, "👍");
		const first = (await outboxRows())[0] as store.OutboxRow;
		await store.reschedule(first.id, 4, 9_999_999, "TypeError");
		await store.markFailed(first.id, "TypeError");

		await react(SERVER_ID, "🎉");

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(rows[0]).toMatchObject({
			id: first.id,
			attempts: 4,
			next_attempt_at: 9_999_999,
			state: "queued",
		});
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({ emoji: "🎉" });
	});

	it("leaves an in-flight attempt's row standing when the user changed their mind", async () => {
		/*
		 * The compare-and-swap delete, and the reason it is not `delete(id)`.
		 *
		 * An in-flight attempt holds a copy of the row it was dispatched with. A coalescing
		 * rewrite lands on the *stored* row while that copy is in the air, so consuming by id
		 * alone would silently discard the newer desired state — the user's last tap, gone,
		 * with the optimistic chip still showing it. Comparing the payload leaves the row in
		 * place when it moved, and it drains again carrying what the user actually asked for.
		 */
		await react(SERVER_ID, "👍");
		const inFlight = asQueued((await outboxRows())[0] as store.OutboxRow);

		await react(SERVER_ID, "🎉"); // the user changes their mind mid-flight

		await applyAck(inFlight, {
			client_id: SERVER_ID,
			rev: 6,
			reactions: [{ user_id: ME, emoji: "👍" }],
		});

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({ emoji: "🎉" });

		// The server's answer for the operation that *did* land is still authoritative for the
		// list — replace, never merge — and the row that has not drained yet will correct it.
		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message?.rev).toBe(6);
		expect(message?.reactions).toEqual([{ user_id: ME, emoji: "👍" }]);
	});

	it("refuses a reaction to a message the server has never named", async () => {
		// Nothing to name — every reaction route is `/messages/{id}/reaction`, and the id is
		// the server's. Queueing one behind the send is technically possible and is
		// deliberately not done: reacting to a message that has not been sent yet is a gesture
		// with no meaning to the person you are reacting to.
		const local = await send(CID, "not yet acknowledged");
		expect(await react(local, "👍")).toBe(false);
		expect((await outboxRows()).filter((r) => r.op === OP.REACT)).toEqual([]);
	});
});

describe("parking an upload takes its send with it", () => {
	/**
	 * The pair, as `media/upload.ts` enqueues it: one `client_id`, two kinds, the upload first
	 * so its generated key is strictly lower.
	 */
	async function seedPair(clientId = "c-media") {
		const database = await store.db();
		const tx = database.transaction("outbox", "readwrite");
		const base = {
			client_id: clientId,
			conversation_id: CID,
			state: "queued" as const,
			attempts: 0,
			next_attempt_at: 0,
			last_error: null,
			created_at: 1_000,
		};
		const upload = (await tx.store.add({
			...base,
			op: OP.UPLOAD,
			payload: '{"upload_key":"u-1"}',
		} as store.OutboxRow)) as number;
		const sendRow = (await tx.store.add({
			...base,
			op: OP.SEND,
			payload: '{"type":"media"}',
		} as store.OutboxRow)) as number;
		await tx.done;
		return { upload, send: sendRow, clientId };
	}

	const selectable = (rows: store.OutboxRow[]): SelectableRow[] => rows;

	it("would otherwise PROMOTE the send — the hazard, made visible first", async () => {
		const pair = await seedPair();
		await store.markFailed(pair.upload, "attachment_too_large");

		const heads = dueHeads(selectable(await outboxRows()), 2_000);
		expect(heads.map((r) => r.id)).toEqual([pair.send]);
	});

	it("parks both rows, in one transaction, from one MarkFailed effect", async () => {
		/*
		 * `failSendFor` marks the paired `msg.send` failed in the same step. Android runs the
		 * two statements as two writes; doing it as one costs nothing here because both rows
		 * are in one store, and it closes the window in which a tab dying between them would
		 * leave exactly the promoted state this exists to prevent.
		 *
		 * It also gives the user one failed bubble with one reason rather than a failed upload
		 * followed a second later by a mysteriously failed send.
		 */
		const pair = await seedPair();
		await runEffects(
			[
				{
					type: "MarkFailed",
					id: pair.upload,
					reason: "attachment_too_large",
					clientId: pair.clientId,
					conversationId: CID,
					op: OP.UPLOAD,
				},
			],
			scheduler,
		);

		const rows = await outboxRows();
		expect(rows.map((r) => [r.op, r.state])).toEqual([
			[OP.UPLOAD, "failed"],
			[OP.SEND, "failed"],
		]);
		expect(dueHeads(selectable(rows), 2_000)).toEqual([]);
	});

	it("takes only its own pair, never another message's send", async () => {
		const mine = await seedPair("c-media");
		const theirs = await seedPair("c-other");
		await runEffects(
			[
				{
					type: "MarkFailed",
					id: mine.upload,
					reason: "attachment_too_large",
					clientId: mine.clientId,
					conversationId: CID,
					op: OP.UPLOAD,
				},
			],
			scheduler,
		);
		const rows = await outboxRows();
		expect(rows.find((r) => r.id === theirs.send)?.state).toBe("queued");
		expect(rows.find((r) => r.id === theirs.upload)?.state).toBe("queued");
	});

	it("drops the optimistic chip when a reaction parks", async () => {
		/*
		 * A reaction has no bubble of its own to carry a failure indicator, so the chip
		 * vanishing IS the failure signal — there is no failed-reaction surface and none is
		 * wanted. Every terminal outcome means the server holds no reaction from me on that
		 * message, so removing my own entry is correct in all of them with no case analysis.
		 */
		await seedConversation();
		await seedMessage();
		await react(SERVER_ID, "👍");
		const queued = (await outboxRows())[0] as store.OutboxRow;

		await runEffects(
			[
				{
					type: "MarkFailed",
					id: queued.id,
					reason: "message_gone",
					clientId: SERVER_ID,
					conversationId: CID,
					op: OP.REACT,
				},
			],
			scheduler,
		);

		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message?.reactions).toEqual([]);
	});
});

describe("the 24-hour sweep is measured from compose time", () => {
	const composedAt = 1_000_000_000_000;

	async function queueAt(op: string, clientId: string, at: number) {
		await store.enqueue({
			op,
			client_id: clientId,
			conversation_id: CID,
			payload: op === OP.REACT ? '{"emoji":"👍"}' : "{}",
			created_at: at,
		});
	}

	it("abandons a row older than the window and keeps one exactly at it", async () => {
		// Strictly less-than, because the rule is *"more than 24 hours in the past"* — an
		// operation composed exactly 24 hours ago is still queued.
		await queueAt(OP.DELETE, "c-old", composedAt - 1);
		await queueAt(OP.DELETE, "c-edge", composedAt);

		await expireStale(composedAt + EXPIRY_MS);

		const byClient = Object.fromEntries(
			(await outboxRows()).map((r) => [r.client_id, r]),
		);
		expect(byClient["c-old"]?.state).toBe("failed");
		expect(byClient["c-old"]?.last_error).toBe("expired");
		expect(byClient["c-edge"]?.state).toBe("queued");
	});

	it("is unaffected by repeated restarts", async () => {
		await queueAt(OP.DELETE, "c-1", composedAt);
		for (let restart = 1; restart <= 20; restart++)
			await expireStale(composedAt + (EXPIRY_MS / 20) * restart);

		expect((await outboxRows())[0]).toMatchObject({
			state: "queued",
			created_at: composedAt,
		});

		await expireStale(composedAt + EXPIRY_MS + 1);
		expect((await outboxRows())[0]?.state).toBe("failed");
	});

	it("never revives a row the user has already parked", async () => {
		await queueAt(OP.DELETE, "c-1", composedAt);
		const row = (await outboxRows())[0] as store.OutboxRow;
		await store.markFailed(row.id, "validation_failed");

		await expireStale(composedAt + EXPIRY_MS + 1);

		// The sweep touches queued rows only, so a parked row keeps the reason it parked with
		// rather than having it overwritten by "expired".
		expect((await outboxRows())[0]?.last_error).toBe("validation_failed");
	});

	it("drops an abandoned reaction's chip, because no delta will ever correct it", async () => {
		/*
		 * The sweep emits no event, exactly as Android's does not, because it is a bulk update
		 * rather than a per-row outcome — so `park` never sees these rows and the rule it
		 * holds would silently not apply.
		 *
		 * Left alone, an abandoned reaction leaves a chip claiming a reaction the server never
		 * received, and no delta corrects it: the reaction never reached the server, so the
		 * message allocated no new revision and appears in no later batch. The chip would
		 * stand until the store was discarded. Hence the sweep returns what it parked and
		 * reconciles it by hand, with no new event, no new effect and no reducer change.
		 */
		await seedConversation();
		await seedMessage({ reactions: [{ user_id: ME, emoji: "👍" }] });
		await queueAt(OP.REACT, SERVER_ID, composedAt);

		await expireStale(composedAt + EXPIRY_MS + 1);

		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message?.reactions).toEqual([]);
	});

	it("expires an upload and its send together, so no send is ever promoted", async () => {
		// The pair is enqueued in one transaction with one compose time, so they fall in the
		// same sweep — which is why the sweep needs no counterpart to `park`'s `failSendFor`.
		await queueAt(OP.UPLOAD, "c-media", composedAt);
		await queueAt(OP.SEND, "c-media", composedAt);

		await expireStale(composedAt + EXPIRY_MS + 1);

		expect((await outboxRows()).map((r) => r.state)).toEqual([
			"failed",
			"failed",
		]);
	});
});

describe("applying an acknowledgement", () => {
	/** A pending send, exactly as `compose.send` writes it, plus its queue row. */
	async function pendingSend(body = "hello") {
		await seedConversation();
		const clientId = await send(CID, body);
		const row = asQueued(
			(await outboxRows()).find(
				(r) => r.client_id === clientId,
			) as store.OutboxRow,
		);
		return { clientId, row };
	}

	const ackFor = (
		clientId: string,
		over: Partial<AckSummary> = {},
	): AckSummary => ({
		client_id: clientId,
		message_id: SERVER_ID,
		seq: 9,
		rev: 3,
		created_at: 1_700_000_000_000,
		...over,
	});

	it("promotes the pending row in place and consumes the queue entry", async () => {
		/*
		 * The primary key does not change when a send is acknowledged, because it never was the
		 * server's id: it is `client_id ?? server_id`, so the optimistic row and the acked row
		 * are the same record.
		 */
		const { clientId, row } = await pendingSend();
		const before = await (await store.db()).get("messages", clientId);

		await applyAck(row, ackFor(clientId));

		const rows = await store.messagesOf(CID);
		expect(rows).toHaveLength(1);
		expect(rows[0]).toMatchObject({
			id: clientId,
			server_id: SERVER_ID,
			seq: 9,
			ord: 9,
			rev: 3,
			// Taken from the LOCAL row, never from the acknowledgement, which carries only
			// identifiers: reading a message field off it would write `undefined` over the
			// user's own text.
			body: "hello",
			sender_id: ME,
			// This device's ordering clock is carried forward, or every pending row in the
			// conversation would re-sort under the reader at the instant this one landed.
			local_created_at: before?.local_created_at,
		});
		expect(await outboxRows()).toEqual([]);
	});

	it("is idempotent — a replayed acknowledgement rewrites identical values", async () => {
		/*
		 * The server answers a duplicate `client_id` with `200` and a body byte-identical to
		 * the original `201`, and the client never reads the status code. So a lost
		 * acknowledgement costs exactly one replay, and this is what the replay does.
		 */
		const { clientId, row } = await pendingSend();
		await applyAck(row, ackFor(clientId));
		const once = await store.messagesOf(CID);

		await applyAck(row, ackFor(clientId));

		expect(await store.messagesOf(CID)).toEqual(once);
		expect(await outboxRows()).toEqual([]);
	});

	it("writes NOTHING for an identifier this client does not hold", async () => {
		/*
		 * The `if (existing)` is the whole of it, and it is why a replay after a local delete
		 * cannot resurrect a message. An acknowledgement never creates a row — it has no body
		 * to create one from — so a message the user removed while its response was in the air
		 * stays removed.
		 */
		await seedConversation();
		await store.enqueue({
			op: OP.SEND,
			client_id: "c-ghost",
			conversation_id: CID,
			payload: '{"type":"text","body":"x"}',
			created_at: 1_000,
		});
		const row = asQueued((await outboxRows())[0] as store.OutboxRow);

		await applyAck(row, ackFor("c-ghost"));

		expect(await store.messagesOf(CID)).toEqual([]);
		// …and the queue entry is still consumed, so a settled operation cannot outlive the
		// message it described.
		expect(await outboxRows()).toEqual([]);
	});

	it("does not regress a row a frame or a batch has already carried further", async () => {
		/*
		 * The revision guard, and what it protects: a `msg.new` frame for this device's own
		 * send arrives with the same `client_id` and lands on the same row, so the bubble can
		 * already be promoted — and delivered, and read — by the time the HTTP response
		 * returns. Re-applying the response must not walk it back to merely sent.
		 *
		 * The queue entry is consumed regardless: *"the HTTP response, not the socket echo, is
		 * what clears a pending entry."*
		 */
		const { clientId, row } = await pendingSend();
		// The frame overtakes the response, carrying a higher revision.
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: Number(SERVER_ID),
					client_id: clientId,
					seq: 9,
					rev: 12,
					type: "text",
					body: "hello",
					created_at: "2026-08-23T10:00:00Z",
				} as WireMessage,
			],
			lastRev: 12,
			lastSeq: 9,
			hasMore: false,
		});

		await applyAck(row, ackFor(clientId, { rev: 3 }));

		const rows = await store.messagesOf(CID);
		expect(rows).toHaveLength(1);
		expect(rows[0]?.rev).toBe(12);
		expect(await outboxRows()).toEqual([]);
	});

	it("never lets the sender's own read watermark move backwards", async () => {
		/*
		 * Advancing my own watermark on my own send is the local half of what the server does
		 * atomically inside the send transaction: a message I wrote must never contribute to
		 * my own unread count. It is MAX-guarded throughout, because a socket frame for the
		 * same message may already have bumped it — and a watermark that moved backwards would
		 * un-read a message.
		 */
		await seedConversation();
		const clientId = await send(CID, "hello");
		const row = asQueued((await outboxRows())[0] as store.OutboxRow);

		const database = await store.db();
		const ahead = (await database.get(
			"conversations",
			CID,
		)) as LocalConversation;
		ahead.participants = ahead.participants.map((p) => ({
			...p,
			last_read_seq: 40,
		}));
		await database.put("conversations", ahead);

		await applyAck(row, ackFor(clientId, { seq: 9 }));

		const conversation = await store.conversation(CID);
		expect(conversation?.participants[0]?.last_read_seq).toBe(40);
		expect(conversation?.last_seq).toBe(9);
	});

	it("reconciles an inbound message carrying a known identifier INTO the row, not beside it", async () => {
		await seedConversation();
		const clientId = await send(CID, "hello");
		expect(await store.messagesOf(CID)).toHaveLength(1);

		await store.putLiveMessage(CID, {
			id: Number(SERVER_ID),
			client_id: clientId,
			seq: 9,
			rev: 2,
			type: "text",
			body: "hello",
			created_at: "2026-08-23T10:00:00Z",
		} as WireMessage);

		const rows = await store.messagesOf(CID);
		expect(rows).toHaveLength(1);
		expect(rows[0]).toMatchObject({
			id: clientId,
			server_id: SERVER_ID,
			seq: 9,
		});
		// The queued operation is untouched by the echo: only the HTTP response clears it.
		expect(await outboxRows()).toHaveLength(1);
	});

	it("applies a deletion as a tombstone on the same row", async () => {
		const { clientId, row } = await pendingSend();
		await applyAck(row, ackFor(clientId));
		const deleteRow: QueuedRow = { ...row, op: OP.DELETE, payload: "{}" };

		await applyAck(deleteRow, ackFor(clientId, { rev: 8 }));

		const rows = await store.messagesOf(CID);
		expect(rows[0]?.body).toBeNull();
		expect(rows[0]?.deleted_at).not.toBeNull();
	});
});

describe("pair property: one commit, or the tear is visible", () => {
	/**
	 * What an observer standing outside the acknowledgement can see: whether the message has
	 * been promoted, and whether its queue entry is gone. Both reads in one readonly
	 * transaction, so the observation is itself atomic and cannot manufacture a tear it did not
	 * witness.
	 */
	async function pairState(localId: string, outboxId: number): Promise<string> {
		const database = await store.db();
		const tx = database.transaction(["messages", "outbox"], "readonly");
		const message = await tx.objectStore("messages").get(localId);
		const queued = await tx.objectStore("outbox").get(outboxId);
		await tx.done;
		return `${message?.seq === null ? "pending" : "promoted"}:${queued ? "queued" : "consumed"}`;
	}

	/** Every state the store passes through while `work` runs, sampled between macrotasks. */
	async function observe(
		work: () => Promise<void>,
		localId: string,
		outboxId: number,
	): Promise<string[]> {
		const seen: string[] = [];
		let finished = false;
		const running = work().finally(() => {
			finished = true;
		});
		while (!finished) {
			seen.push(await pairState(localId, outboxId));
			await new Promise((resolve) => setTimeout(resolve, 0));
		}
		await running;
		seen.push(await pairState(localId, outboxId));
		return seen;
	}

	async function subject() {
		await seedConversation();
		const clientId = await send(CID, "hello");
		const row = asQueued((await outboxRows())[0] as store.OutboxRow);
		return { clientId, row };
	}

	const TORN = ["promoted:queued", "pending:consumed"];

	it("is never observed half-applied — the store holds both writes or neither", async () => {
		/*
		 * This assertion stands in for a whole class the browser gate cannot force, and it must
		 * be read as that rather than as a routine unit test.
		 */
		const { clientId, row } = await subject();
		const seen = await observe(
			() =>
				applyAck(row, {
					client_id: clientId,
					message_id: SERVER_ID,
					seq: 9,
					rev: 3,
				}),
			clientId,
			row.id,
		);

		expect(seen.filter((state) => TORN.includes(state))).toEqual([]);
		// The observer really ran, and the commit really happened. Without these two an
		// observer that sampled nothing would satisfy the line above and prove nothing — which
		// is the failure mode the case below exists to rule out for good.
		expect(seen.length).toBeGreaterThan(1);
		expect(seen.at(-1)).toBe("promoted:consumed");
	});

	it("CATCHES a split commit, which is the whole reason the assertion is shaped this way", async () => {
		const { clientId, row } = await subject();
		const splitApply = async (): Promise<void> => {
			const database = await store.db();
			const first = database.transaction("messages", "readwrite");
			const existing = await first.store.get(clientId);
			if (existing)
				await first.store.put({ ...existing, seq: 9, ord: 9, rev: 3 });
			await first.done;
			// The await that ends one commit and starts another. Nothing throws.
			await new Promise((resolve) => setTimeout(resolve, 0));
			await (await store.db()).delete("outbox", row.id);
		};

		const seen = await observe(splitApply, clientId, row.id);

		expect(seen).toContain("promoted:queued");
		expect(seen.at(-1)).toBe("promoted:consumed");
	});
});

describe("ordering, without a provisional seq anywhere", () => {
	it("puts pending rows after the highest known seq, in compose order", async () => {
		await seedConversation();
		await store.applyBatch({
			cid: CID,
			messages: [
				{ id: 1, seq: 1, rev: 1, type: "text", body: "one" },
				{ id: 2, seq: 2, rev: 2, type: "text", body: "two" },
			] as WireMessage[],
			lastRev: 2,
			lastSeq: 2,
			hasMore: false,
		});

		const first = await send(CID, "pending one");
		const second = await send(CID, "pending two");

		/*
		 * One ordered range read over `["conversation_id","ord","local_created_at"]`, with no
		 * JavaScript sort at all — the comparator in `heads.ts` exists so the rule can be
		 * asserted as a value, and the index is what actually produces this.
		 */
		expect((await store.messagesOf(CID)).map((m) => m.body)).toEqual([
			"one",
			"two",
			"pending one",
			"pending two",
		]);
		expect((await store.messagesOf(CID)).map((m) => m.id).slice(2)).toEqual([
			first,
			second,
		]);
	});

	it("writes NO provisional seq to any row, ever", async () => {
		await seedConversation();
		await send(CID, "a");
		await send(CID, "b");

		for (const row of await store.messagesOf(CID)) {
			expect(row.seq).toBeNull();
			expect(row.ord).toBe(Number.MAX_SAFE_INTEGER);
		}
	});

	it("keeps a device whose clock went backwards from reordering its own unsent messages", async () => {
		/*
		 * `local_created_at = max(now, highest in this conversation + 1)` — Android's
		 * `insertPending` verbatim. A browser clock is as movable as a phone's, and a user who
		 * rolled theirs back mid-session must not be able to shuffle their own outbox.
		 */
		await seedConversation();
		const at = 2_000_000_000_000;
		vi.spyOn(Date, "now").mockReturnValue(at);
		const first = await send(CID, "a");
		vi.spyOn(Date, "now").mockReturnValue(at - 60_000); // the clock jumps backwards
		const second = await send(CID, "b");
		vi.mocked(Date.now).mockRestore();

		const rows = await store.messagesOf(CID);
		expect(rows.map((m) => m.id)).toEqual([first, second]);
		expect(rows[1]?.local_created_at).toBe(
			(rows[0]?.local_created_at ?? 0) + 1,
		);
	});

	it("leaves the pending window on acknowledgement, by ord and not by re-keying", async () => {
		await seedConversation();
		const clientId = await send(CID, "a");
		const row = asQueued((await outboxRows())[0] as store.OutboxRow);

		await applyAck(row, {
			client_id: clientId,
			message_id: SERVER_ID,
			seq: 4,
			rev: 1,
		});

		const rows = await store.messagesOf(CID);
		expect(rows).toHaveLength(1);
		// `ord` is the sort key and `seq` is the sequence; they are written together and mean
		// different things. The primary key is untouched, which is what keeps the
		// virtualiser's item — and the user's scroll position — exactly where it was.
		expect(rows[0]).toMatchObject({ id: clientId, seq: 4, ord: 4 });
	});
});

describe("an immediate-retry trigger clears the delay and preserves attempts", () => {
	it("zeroes next_attempt_at on queued rows and touches nothing else", async () => {
		/*
		 * `next_attempt_at = 0 WHERE state = 'queued'` — and nothing else. The reducer's half
		 * of this rule is asserted in `outbox-machine.test.ts`; this is the handler, and it is
		 * where the rule could actually be broken, because `attempts` and `state` are right
		 * there in the record being rewritten.
		 *
		 * It does not touch `attempts`, because "a network that reappears and immediately fails
		 * again must not restart at a 1 s ceiling" — it probably is not really back. And it
		 * does not touch a `failed` row, because un-parking is the user's decision, not the
		 * network's.
		 */
		await store.enqueue({
			op: OP.DELETE,
			client_id: "c-queued",
			conversation_id: CID,
			payload: "{}",
			created_at: 1_000,
		});
		await store.enqueue({
			op: OP.DELETE,
			client_id: "c-parked",
			conversation_id: CID,
			payload: "{}",
			created_at: 1_000,
		});
		const [queued, parked] = await outboxRows();
		await store.reschedule(
			(queued as store.OutboxRow).id,
			5,
			9_999_999,
			"TypeError",
		);
		await store.reschedule(
			(parked as store.OutboxRow).id,
			2,
			9_999_999,
			"TypeError",
		);
		await store.markFailed((parked as store.OutboxRow).id, "validation_failed");

		await runEffects([{ type: "ClearBackoff" }], scheduler);

		const after = Object.fromEntries(
			(await outboxRows()).map((r) => [r.client_id, r]),
		);
		expect(after["c-queued"]).toMatchObject({
			next_attempt_at: 0,
			attempts: 5,
			state: "queued",
		});
		expect(after["c-parked"]).toMatchObject({
			next_attempt_at: 9_999_999,
			attempts: 2,
			state: "failed",
		});
	});

	it("restores the full schedule on a manual retry, and keeps the payload", async () => {
		/*
		 * Manual retry is the opposite decision from a trigger and both are correct: a tap IS
		 * evidence of intent, so `attempts` and the delay reset and the 24-hour window
		 * restarts from the tap. `payload` is never touched, because the upload key lives in
		 * it and reusing it is what makes the retry idempotent rather than a second upload —
		 * and there is no `op` filter, so one tap revives an upload and the send that names
		 * its attachment together, in key order.
		 */
		const composedAt = 1_000;
		await store.enqueue({
			op: OP.UPLOAD,
			client_id: "c-media",
			conversation_id: CID,
			payload: '{"upload_key":"u-1"}',
			created_at: composedAt,
		});
		await store.enqueue({
			op: OP.SEND,
			client_id: "c-media",
			conversation_id: CID,
			payload: '{"type":"media"}',
			created_at: composedAt,
		});
		for (const row of await outboxRows())
			await store.markFailed(row.id, "attachment_too_large");

		await runEffects([{ type: "Requeue", clientId: "c-media" }], scheduler);

		const rows = await outboxRows();
		expect(rows.map((r) => r.op)).toEqual([OP.UPLOAD, OP.SEND]);
		for (const row of rows)
			expect(row).toMatchObject({
				state: "queued",
				attempts: 0,
				next_attempt_at: 0,
				last_error: null,
			});
		expect(rows[0]?.created_at).toBeGreaterThan(composedAt);
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({
			upload_key: "u-1",
		});
	});
});
