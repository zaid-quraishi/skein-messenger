import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
	decodeFrame,
	FrameType,
	KNOWN,
	type SocketEvent,
} from "../src/protocol/frames";
import type { WireConversation } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import {
	applyFrame,
	cancelConversationDeltaRequest,
	conversationDeltaOnce,
	syncOnce,
} from "../src/sync/engine";

/**
 * `conv.changed`: a content-free "pull the delta now".
 *
 * The server sends it after the reader pins, mutes, archives, files, marks or reads-away a
 * mark on another device, and to every member after a group's title, picture, permissions or
 * timer change. It carries nothing. The client runs its ordinary conversation delta — after a
 * random wait of up to a second, so a rename in a 500-member group does not bring 500 deltas
 * to the server in the same instant, and coalesced, so a burst of frames costs one pull.
 */

const ME = "7";
const CID = "91";

let gets: number;
const realFetch = globalThis.fetch;

beforeEach(() => {
	session.put({ token: "t", userId: ME, deviceId: "d1", deviceName: "web" });
	gets = 0;
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		if (
			(init?.method ?? "GET") === "GET" &&
			String(input).includes("/conversations")
		)
			gets += 1;
		return Promise.resolve(
			new Response(JSON.stringify({ conversations: [], has_more: false }), {
				status: 200,
				headers: { "Content-Type": "application/json" },
			}),
		);
	}) as unknown as typeof fetch;
	// Only the timers: fake-indexeddb schedules on `setImmediate`, which must stay real.
	vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
	vi.spyOn(Math, "random").mockReturnValue(0.5);
});

afterEach(async () => {
	vi.useRealTimers();
	vi.restoreAllMocks();
	globalThis.fetch = realFetch;
	await store.wipe();
	session.clear();
});

/**
 * Lets the pull that a fired timer started reach `fetch`: it awaits a store read first.
 */
async function settle(): Promise<void> {
	for (let turn = 0; turn < 10; turn += 1)
		await new Promise<void>((resolve) => setImmediate(resolve));
}

const changed = (): SocketEvent => {
	const decoded = decodeFrame(FrameType.CONV_CHANGED, {}, CID);
	if (!decoded) throw new Error("conv.changed did not decode");
	return decoded;
};

describe("the conv.changed frame", () => {
	it("is in the vocabulary and parses with an empty payload", () => {
		expect(KNOWN.has("conv.changed")).toBe(true);
		expect(decodeFrame("conv.changed", {}, CID)).toEqual({
			t: "conv.changed",
			cid: CID,
		});
	});

	it("is discarded without a conversation id, like every other scoped frame", () => {
		expect(decodeFrame("conv.changed", {}, null)).toBeNull();
	});

	it("waits its jitter, then pulls the conversation delta", async () => {
		await applyFrame(changed());

		// Math.random() is 0.5, so the pull is due at 500 ms and not a moment before.
		await vi.advanceTimersByTimeAsync(499);
		await settle();
		expect(gets).toBe(0);

		await vi.advanceTimersByTimeAsync(1);
		await settle();
		expect(gets).toBe(1);
	});

	it("never waits longer than a second", async () => {
		vi.spyOn(Math, "random").mockReturnValue(0.999);
		await applyFrame(changed());

		await vi.advanceTimersByTimeAsync(1000);
		await settle();
		expect(gets).toBe(1);
	});

	it("pulls nothing once the session that asked has ended", async () => {
		await applyFrame(changed());
		cancelConversationDeltaRequest();

		await vi.advanceTimersByTimeAsync(1000);
		await settle();
		expect(gets).toBe(0);
	});

	it("coalesces: two frames in the same window cost one pull", async () => {
		await applyFrame(changed());
		await applyFrame(changed());

		await vi.advanceTimersByTimeAsync(1000);
		await settle();
		expect(gets).toBe(1);
	});
});

describe("R6: a message into a request or pending conversation pulls the delta", () => {
	async function hold(fields: Partial<WireConversation>): Promise<void> {
		await store.applyConversationDelta({
			conversations: [{ id: CID, type: "dm", last_seq: 1, ...fields }],
			users: [],
			removed: [],
			nextSince: null,
		});
	}

	const arrives = (): SocketEvent => {
		const decoded = decodeFrame(
			FrameType.MSG_NEW,
			{ id: 501, seq: 2, rev: 2, sender_id: "8", type: "text", body: "hi" },
			CID,
		);
		if (!decoded) throw new Error("msg.new did not decode");
		return decoded;
	};

	it.each([
		["held as pending (they answered me)", { pending: true }],
		["held as a request (answered from another device)", { request: true }],
	])("pulls when %s", async (_, fields) => {
		await hold(fields);

		await applyFrame(arrives());
		await vi.advanceTimersByTimeAsync(1000);
		await settle();

		expect(gets).toBe(1);
	});

	it("does not pull for an ordinary conversation", async () => {
		await hold({});

		await applyFrame(arrives());
		await vi.advanceTimersByTimeAsync(1000);
		await settle();

		expect(gets).toBe(0);
	});
});

describe("one conversation delta at a time", () => {
	/*
	 * Every delta run writes its rows AND its cursor in one transaction, with no check that
	 * the answer is newer than what is held. Two runs in flight at once can therefore commit
	 * in the wrong order, and the older answer's `marked_unread`, `archived_at`, `pinned` or
	 * `folder_id` wins until something pulls again. So a reconnect's sync must share the one
	 * single-flight path the frames use, not start a second delta beside it.
	 */
	it("a sync and a conv.changed pull never overlap", async () => {
		vi.useRealTimers();
		let inFlight = 0;
		let most = 0;
		globalThis.fetch = (async (input: string, init?: RequestInit) => {
			const deltaGet =
				(init?.method ?? "GET") === "GET" &&
				String(input).includes("/conversations");
			if (deltaGet) {
				inFlight += 1;
				most = Math.max(most, inFlight);
				await new Promise((resolve) => setTimeout(resolve, 50));
				inFlight -= 1;
			}
			return new Response(
				JSON.stringify({ conversations: [], has_more: false, batches: [] }),
				{ status: 200, headers: { "Content-Type": "application/json" } },
			);
		}) as unknown as typeof fetch;

		await Promise.all([syncOnce(), conversationDeltaOnce()]);

		expect(most).toBe(1);
	});
});
