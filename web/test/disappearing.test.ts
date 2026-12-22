import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { WireConversation, WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import { mergeConversation } from "../src/store/map";
import * as session from "../src/store/session";
import { canAdminister } from "../src/ui/conversation/permissions";

/** The disappearing timer on the web client. */

const CID = "91";
const ME = "7";

/**
 * A delta row as the serialiser emits it: `disappear_seconds` is always present and null when
 * unset, never omitted.
 */
function wire(over: Partial<WireConversation> = {}): WireConversation {
	return {
		id: Number(CID),
		type: "dm",
		last_seq: 0,
		last_rev: 1,
		disappear_seconds: null,
		participants: [{ user_id: Number(ME), role: "member" }],
		...over,
	};
}

async function applyDelta(over: Partial<WireConversation> = {}) {
	await store.applyConversationDelta({
		conversations: [wire(over)],
		users: [],
		removed: [],
		nextSince: null,
	});
}

beforeEach(() => {
	session.put({ token: "t", userId: ME, deviceId: "d1", deviceName: "web" });
});

afterEach(async () => {
	await store.wipe();
	session.clear();
	vi.unstubAllGlobals();
});

describe("the timer reaches the conversation row", () => {
	it("arrives on the delta and clears on the delta, VERBATIM", async () => {
		await applyDelta({ disappear_seconds: 604_800 });
		expect((await store.conversation(CID))?.disappear_seconds).toBe(604_800);

		/*
		 * The clear is the half that a guard would break. `folder_id`'s rule applies: the
		 * delta is authoritative for this column, so a null means OFF and must overwrite — `??
		 * existing` here would make "somebody turned the timer off on their phone" an
		 * instruction this client could receive and never apply, forever.
		 */
		await applyDelta({ disappear_seconds: null, last_rev: 2 });
		expect((await store.conversation(CID))?.disappear_seconds).toBeNull();
	});

	it("keeps the badge's own predicate honest either way", () => {
		expect(
			mergeConversation(wire({ disappear_seconds: 86_400 }), undefined)
				.disappear_seconds,
		).toBe(86_400);
		expect(mergeConversation(wire(), undefined).disappear_seconds).toBeNull();
	});
});

describe("the optimistic write the menu makes", () => {
	it("shows the picked value immediately and lets the delta correct it", async () => {
		await applyDelta();
		await store.setDisappearSeconds(CID, 7_776_000);
		expect((await store.conversation(CID))?.disappear_seconds).toBe(7_776_000);

		// The call never landed — the server still holds 24 hours — and the next delta says
		// so. No rollback path exists here because none is needed: the column is the delta's.
		await applyDelta({ disappear_seconds: 86_400, last_rev: 3 });
		expect((await store.conversation(CID))?.disappear_seconds).toBe(86_400);
	});

	it("is a no-op for a conversation this client does not hold", async () => {
		// A write that invented a row would create a conversation out of a menu tap.
		await store.setDisappearSeconds("does-not-exist", 86_400);
		expect(await store.conversation("does-not-exist")).toBeUndefined();
	});
});

describe("the gate on setting it", () => {
	/*
	 * The server's own predicate, mirrored: either side of a DM, admins only in a group.
	 * `SetDisappearTimer` folds every refusal into the same 404 a stranger gets, so a menu that
	 * offered the control to a group member would offer an action whose only possible outcome
	 * is a client error charged against the budget that revokes the device.
	 *
	 * It is asserted through `canAdminister` because that is the one predicate both this and
	 * the pin affordance read — the server carries one authorisation for both operations, and
	 * two mirrors of one rule is the drift this arrangement exists to prevent.
	 */
	const participants = (role: string) => [
		{
			user_id: ME,
			role,
			joined_at: null,
			last_read_seq: 0,
			last_read_at: null,
			last_delivered_seq: 0,
			last_delivered_at: null,
		},
	];
	const row = (type: string, role: string) => ({
		...mergeConversation(wire({ type }), undefined),
		participants: participants(role),
	});

	it("permits either side of a DM", () => {
		expect(canAdminister(row("dm", "member"), ME)).toBe(true);
	});

	it("refuses a member of a group and permits its admins", () => {
		expect(canAdminister(row("group", "member"), ME)).toBe(false);
		expect(canAdminister(row("group", "admin"), ME)).toBe(true);
	});

	it("refuses a conversation this client has not loaded", () => {
		// Not "permit optimistically": an unknown conversation authorises nothing, and the row
		// arrives a moment later carrying the answer.
		expect(canAdminister(undefined, ME)).toBe(false);
	});
});

describe("the per-message expiry stamp", () => {
	it("survives the real merge path and is a number, never a clock", async () => {
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 1001,
					seq: 5,
					rev: 5,
					type: "text",
					body: "this one goes",
					created_at: "2026-08-30T10:00:00Z",
					expires_at: "2026-09-06T10:00:00Z",
				} as unknown as WireMessage,
			],
			lastRev: 5,
			lastSeq: 5,
			hasMore: false,
		});

		const row = (await store.messagesOf(CID))[0];
		expect(row?.expires_at).toBe(Date.parse("2026-09-06T10:00:00Z"));

		/*
		 * And a message with no stamp carries null rather than a guess. The glyph is drawn
		 * from this and from nothing else, so a defaulted value would put "this disappears" on
		 * every bubble in a conversation with no timer at all.
		 */
		await store.applyBatch({
			cid: CID,
			messages: [
				{
					id: 1002,
					seq: 6,
					rev: 6,
					type: "text",
					body: "this one stays",
					created_at: "2026-08-30T10:01:00Z",
				} as unknown as WireMessage,
			],
			lastRev: 6,
			lastSeq: 6,
			hasMore: false,
		});
		expect((await store.messagesOf(CID))[1]?.expires_at).toBeNull();
	});
});
