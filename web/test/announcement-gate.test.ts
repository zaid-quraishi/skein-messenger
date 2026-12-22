// @vitest-environment happy-dom
import { describe, expect, it } from "vitest";
import type { WireConversation } from "../src/protocol/wire";
import { mergeConversation } from "../src/store/map";
import { canSend } from "../src/ui/conversation/permissions";

/**
 * The announcement gate.
 *
 * Two reasons, and the second is the one that matters. A literal `LocalConversation` would need
 * every field of a row this test does not care about, and would have to grow a line every time
 * the row does — a test that fails for reasons unrelated to what it asserts.
 */

const ME = "7";

function conversation(wire: Partial<WireConversation>) {
	return mergeConversation({ id: "42", type: "group", ...wire }, undefined);
}

/** The requester's own participant row, which is all a group's delta carries. */
function myRow(role: string) {
	return [{ user_id: Number(ME), role }];
}

describe("who may send", () => {
	it("lets a member send into an open group", () => {
		expect(
			canSend(
				conversation({ members_can_send: true, participants: myRow("member") }),
				ME,
			),
		).toBe(true);
	});

	it("refuses a member of a group whose admins closed sending", () => {
		expect(
			canSend(
				conversation({
					members_can_send: false,
					participants: myRow("member"),
				}),
				ME,
			),
		).toBe(false);
	});

	it("never closes an admin out of their own room", () => {
		expect(
			canSend(
				conversation({ members_can_send: false, participants: myRow("admin") }),
				ME,
			),
		).toBe(true);
	});

	it("does not gate a DM, which the server serves as open", () => {
		expect(
			canSend(
				conversation({
					type: "dm",
					members_can_send: true,
					participants: [{ user_id: Number(ME) }, { user_id: 9 }],
				}),
				ME,
			),
		).toBe(true);
	});

	it("leaves a conversation open when the payload carries no flag at all", () => {
		// The direction a permission gate must not fail in: a payload that predates the flag
		// describes a product with no announcement groups, so it silences nobody.
		expect(canSend(conversation({ participants: myRow("member") }), ME)).toBe(
			true,
		);
	});

	it("refuses while a closed group's own participant row is still missing", () => {
		// Android's `roster.any { … }` over an empty roster answers false, and the same answer
		// is the safe one here: showing the notice for the instant before the delta lands
		// costs a sentence, while offering the composer costs a message parked in the outbox.
		expect(canSend(conversation({ members_can_send: false }), ME)).toBe(false);
	});
});
