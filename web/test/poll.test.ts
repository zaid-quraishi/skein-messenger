import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { vote } from "../src/outbox/vote";
import type { WireMessage, WirePoll } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

/**
 * Polls on the web client: the vote op's coalescing and refusals, and the frame-shaped patch
 * the sync engine applies.
 *
 * `outbox-store.test.ts` proves the react op's properties one by one; a vote is that op with a
 * set in place of an emoji, so this file proves the same properties hold rather than re-proving
 * the queue — plus the refusals that are new because a poll has state a reaction does not
 * (closed, out-of-range, single-choice).
 */

const CID = "91";
const ME = "7";
const SERVER_ID = "1001";

const POLL: WirePoll = {
	options: [
		{ label: "Chai", voters: ["3"] },
		{ label: "Coffee", voters: [] },
	],
	multi: false,
	closed_at: null,
};

/**
 * The poll's message row, put through the REAL merge path so it carries exactly what a server
 * row carries. `over` reshapes the poll for the closed/multi cases.
 */
async function seedPoll(over: Partial<WirePoll> = {}, rev = 5) {
	await store.applyBatch({
		cid: CID,
		messages: [
			{
				id: Number(SERVER_ID),
				seq: 5,
				rev,
				type: "poll",
				body: "Chai or coffee?",
				created_at: "2026-08-30T10:00:00Z",
				poll: { ...POLL, ...over },
			} as unknown as WireMessage,
		],
		lastRev: rev,
		lastSeq: 5,
		hasMore: false,
	});
}

beforeEach(async () => {
	session.put({ token: "t", userId: ME, deviceId: "d", deviceName: "web" });
	await seedPoll();
});

afterEach(async () => {
	await store.wipe();
	session.clear();
});

async function outboxRows(): Promise<store.OutboxRow[]> {
	return (await store.allOutbox()).sort((a, b) => a.id - b.id);
}

async function storedPoll(): Promise<WirePoll | null> {
	const message = await (await store.db()).get("messages", SERVER_ID);
	return message?.poll ?? null;
}

describe("the vote op", () => {
	it("queues one row and moves the bar in the same commit", async () => {
		expect(await vote(SERVER_ID, [1])).toBe(true);

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(rows[0]?.op).toBe("msg.vote");
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({ options: [1] });

		// The optimistic write edits the voters in place; the message's rev is NOT touched,
		// because the server allocates revisions and the next frame replaces this guess.
		const poll = await storedPoll();
		expect(poll?.options[1]?.voters).toEqual([ME]);
		expect(poll?.options[0]?.voters).toEqual(["3"]);
		const message = await (await store.db()).get("messages", SERVER_ID);
		expect(message?.rev).toBe(5);
	});

	it("collapses vote-change-retract to the last intent on one row", async () => {
		await vote(SERVER_ID, [0]);
		await vote(SERVER_ID, [1]);
		await vote(SERVER_ID, []);

		const rows = await outboxRows();
		expect(rows).toHaveLength(1);
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({ options: [] });
		// …and the bar agrees: the retraction removed this user from every option.
		const poll = await storedPoll();
		expect(poll?.options.every((o) => !o.voters.includes(ME))).toBe(true);
	});

	it("canonicalises the option set, so [1,0,1] and [0,1] are one vote", async () => {
		// A multi poll for this one — the single-choice guard would refuse two options.
		await seedPoll({ multi: true }, 6);

		expect(await vote(SERVER_ID, [1, 0, 1])).toBe(true);
		const rows = await outboxRows();
		expect(JSON.parse(rows[0]?.payload as string)).toEqual({
			options: [0, 1],
		});
	});

	it("refuses locally what the server would refuse", async () => {
		// Out of range: the poll has two options.
		expect(await vote(SERVER_ID, [7])).toBe(false);
		// Two options on a single-choice poll is a client bug, not a truncation.
		expect(await vote(SERVER_ID, [0, 1])).toBe(false);

		// A closed poll refuses every vote.
		await seedPoll({ closed_at: "2026-08-30T11:00:00Z" }, 6);
		expect(await vote(SERVER_ID, [0])).toBe(false);

		expect(await outboxRows()).toHaveLength(0);
	});
});

describe("the poll.update patch", () => {
	it("replaces the tally under the rev gate, in both directions", async () => {
		// The frame's whole-state replace, at a higher rev: applied.
		await store.patchMessage(SERVER_ID, 6, (row) => ({
			...row,
			rev: 6,
			poll: {
				...POLL,
				options: [
					{ label: "Chai", voters: ["3", "9"] },
					{ label: "Coffee", voters: [ME] },
				],
			},
		}));
		expect((await storedPoll())?.options[0]?.voters).toEqual(["3", "9"]);

		// A stale frame carrying an EMPTY tally — the dangerous direction, because applying it
		// reads as a mass retraction: discarded whole.
		await store.patchMessage(SERVER_ID, 5, (row) => ({
			...row,
			rev: 5,
			poll: {
				...POLL,
				options: POLL.options.map((o) => ({ ...o, voters: [] })),
			},
		}));
		expect((await storedPoll())?.options[0]?.voters).toEqual(["3", "9"]);
	});
});
