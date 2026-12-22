import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { WireMessage } from "../src/protocol/wire";
import {
	advanceDelivered,
	advanceRead,
	forgetWatermarks,
	isReading,
} from "../src/receipts/watermarks";
import * as store from "../src/store/db";
import { canSignalTyping, TYPING_REFRESH_MS } from "../src/typing";
import { TYPING_TIMEOUT_MS } from "../src/ui/typing";

vi.mock("../src/protocol/client", async (importOriginal) => ({
	...(await importOriginal<typeof import("../src/protocol/client")>()),
	advanceRead: vi.fn(async () => {}),
	advanceDelivered: vi.fn(async () => {}),
	typing: vi.fn(async () => {}),
}));

/**
 * Receipts and typing.
 *
 * This whole file runs in a node environment with no `document` in it, and that is load bearing
 * rather than incidental. Both gates are written to take their facts rather than to read them —
 * `isReading(visible, focused, newestRendered)` and `canSignalTyping(visible, focused)` — which
 * is what makes every combination assertable in an environment that has no visibility state at
 * all, and what makes the rule read as the one rule it is rather than as two conditions that
 * drifted together.
 */

const CID = "91";
const client = await import("../src/protocol/client");

beforeEach(async () => {
	forgetWatermarks();
	vi.clearAllMocks();
	await store.applyBatch({
		cid: CID,
		messages: [
			{ id: 1, seq: 4, rev: 1, type: "text", body: "a" },
			{ id: 2, seq: 7, rev: 2, type: "text", body: "b" },
		] as WireMessage[],
		lastRev: 2,
		lastSeq: 7,
		hasMore: false,
	});
});

afterEach(async () => {
	await store.wipe();
	forgetWatermarks();
});

/**
 * Every combination of the facts a gate is allowed to read, so no case can be reached by a
 * future edit without this file noticing.
 */
const BOOLS = [true, false];

describe("the read-presence gate: all three conjuncts, and the third is the one a naive port drops", () => {
	/*
	 * The phone's trigger is "on resume and when the newest message becomes visible". The
	 * browser's needs a conjunct the phone gets for free, because an Android screen that is not
	 * resumed is not composed at all, while a browser tab sitting behind another application is
	 * still rendering, still receiving frames and still perfectly able to post.
	 *
	 * A read receipt is a claim about a person. A tab left open behind a spreadsheet that
	 * advanced a watermark would tell a correspondent they had been read by a window nobody was
	 * looking at — not a cosmetic inaccuracy, but the client asserting something untrue about
	 * its user to somebody else. A background tab is not a reader.
	 */
	for (const visible of BOOLS)
		for (const focused of BOOLS)
			for (const newestRendered of BOOLS) {
				const all = visible && focused && newestRendered;
				it(`is ${all} when visible=${visible} focused=${focused} newestRendered=${newestRendered}`, () => {
					expect(isReading(visible, focused, newestRendered)).toBe(all);
				});
			}

	it("is false for every combination that is not all three", () => {
		// Stated once as a whole so the loop above cannot be quietly narrowed to the cases
		// somebody happened to think of.
		const truthy = BOOLS.flatMap((v) =>
			BOOLS.flatMap((f) => BOOLS.map((n) => isReading(v, f, n))),
		).filter(Boolean);
		expect(truthy).toHaveLength(1);
	});
});

describe("the typing gate restores the phone's premise exactly", () => {
	for (const visible of BOOLS)
		for (const focused of BOOLS) {
			const both = visible && focused;
			it(`is ${both} when visible=${visible} focused=${focused}`, () => {
				expect(canSignalTyping(visible, focused)).toBe(both);
			});
		}

	it("leaves the receiver two dropped refreshes of headroom", () => {
		// 15 s is 2.5 × 6 s precisely so that two consecutive dropped refreshes still do not
		// clear a live indicator — which is what makes a 429 on typing harmless, since it is
		// excluded from the client-error budget and is never retried or queued.
		expect(TYPING_REFRESH_MS).toBe(6_000);
		expect(TYPING_TIMEOUT_MS / TYPING_REFRESH_MS).toBe(2.5);
	});
});

describe("the delivered advance is not gated, and the asymmetry is the point", () => {
	it("posts where no presence fact exists to consult", async () => {
		/*
		 * The two watermarks assert different things. *Delivered* asserts that at least one of
		 * the user's devices holds the message — and a backgrounded tab that received the
		 * frame does hold it, so withholding the advance would make the claim false in the
		 * safe direction and would leave a correspondent's single tick stuck for as long as
		 * the tab sat behind something. *Read* asserts that a person looked.
		 *
		 * Gating the one and not the other is the distinction between the two facts, not an
		 * inconsistency between two code paths.
		 */
		await advanceDelivered(CID);
		expect(client.advanceDelivered).toHaveBeenCalledWith(CID, 7);
	});

	it("carries the highest seq this device HOLDS, never the conversation's head", async () => {
		/*
		 * Deliberately not the conversation row's `last_seq`: that is the server's head, and
		 * claiming it would assert delivery of messages this device has not fetched. Both
		 * watermarks assert what is held.
		 */
		const conversation = await store.conversation(CID);
		expect(conversation?.last_seq).toBe(7);
		await store.applyBatch({
			cid: CID,
			messages: [],
			// The server has moved on; this device has not fetched the rows.
			lastRev: 40,
			lastSeq: 40,
			hasMore: false,
		});
		await advanceDelivered(CID);
		expect(client.advanceDelivered).toHaveBeenCalledWith(CID, 7);
	});

	it("posts nothing at all for a conversation holding nothing", async () => {
		// Zero is never posted: the server would clamp it into a no-op, and a request whose
		// only outcome can be a no-op is still a request against a per-device budget.
		await advanceDelivered("no-such-conversation");
		expect(client.advanceDelivered).not.toHaveBeenCalled();
	});

	it("suppresses a repeat at an unchanged value, and posts again when it rises", async () => {
		// Recorded on the ATTEMPT rather than on success, which is what keeps a failing
		// advance from being re-posted by every subsequent trigger: a 404 or a 422 re-fired on
		// each scroll would be a client-error loop, and sixty inside a minute is
		// `ThrottleClientErrors`' revocation threshold.
		await advanceRead(CID);
		await advanceRead(CID);
		expect(client.advanceRead).toHaveBeenCalledTimes(1);

		await store.applyBatch({
			cid: CID,
			messages: [
				{ id: 3, seq: 11, rev: 3, type: "text", body: "c" },
			] as WireMessage[],
			lastRev: 3,
			lastSeq: 11,
			hasMore: false,
		});
		await advanceRead(CID);
		expect(client.advanceRead).toHaveBeenLastCalledWith(CID, 11);
	});

	it("leaves NO durable operation behind when an advance fails", async () => {
		vi.mocked(client.advanceRead).mockRejectedValueOnce(
			new Error("network is gone"),
		);
		await expect(advanceRead(CID)).resolves.toBeUndefined();
		expect(await store.allOutbox()).toEqual([]);
	});
});
