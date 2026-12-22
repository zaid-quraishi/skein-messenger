import { describe, expect, it } from "vitest";
import { type NotifyState, shouldNotify } from "../src/notify/decide";
import {
	decodeFrame,
	FrameType,
	type SocketEvent,
} from "../src/protocol/frames";

/**
 * The notification decision, as a table.
 *
 * The whole reason `shouldNotify` is a pure function of values passed in — rather than a method
 * that reads `document`, the store, `localStorage` and `Notification.permission` for itself —
 * is that its rules can then be walked in milliseconds against no browser and no permission
 * prompt.
 */

const CID = "91";
const ME = "7";
const NOW = 1_700_000_000_000;

function arriving(
	over: Record<string, unknown> = {},
): Extract<SocketEvent, { t: "msg.new" }> {
	// The `msg.new` payload IS the message — the envelope carries the conversation, so the
	// frame's `d` is not a wrapper around one. Getting that wrong is the exact reason the
	// frame is built through the decoder here rather than by hand.
	const decoded = decodeFrame(
		FrameType.MSG_NEW,
		{
			id: 1001,
			sender_id: 3,
			seq: 5,
			rev: 5,
			type: "text",
			body: "are you there",
			created_at: "2026-09-01T09:00:00Z",
			...over,
		},
		CID,
	);
	if (decoded === null || decoded.t !== "msg.new")
		throw new Error("msg.new was discarded by the decoder");
	return decoded;
}

/**
 * Everything permitting, so each case below turns exactly one thing off and the row's name is
 * the whole difference.
 */
function quiet(over: Partial<NotifyState> = {}): NotifyState {
	return {
		pausedUntil: null,
		muted: new Map(),
		requests: new Set(),
		archived: new Set(),
		openCid: null,
		visible: false,
		me: ME,
		now: NOW,
		...over,
	};
}

describe("shouldNotify", () => {
	it("posts for a message from somebody else with nothing suppressing it", () => {
		expect(shouldNotify(arriving(), quiet())).toBe(true);
	});

	it("says nothing while the browser is paused, and speaks again once the pause has passed", () => {
		expect(shouldNotify(arriving(), quiet({ pausedUntil: NOW + 1 }))).toBe(
			false,
		);
		// The boundary is `>`, exactly as the phone's `pausedUntil > now` is: a pause that
		// ended this millisecond has ended.
		expect(shouldNotify(arriving(), quiet({ pausedUntil: NOW }))).toBe(true);
		expect(shouldNotify(arriving(), quiet({ pausedUntil: NOW - 1 }))).toBe(
			true,
		);
	});

	it("says nothing for a muted conversation, and only for THAT conversation", () => {
		const muted = new Map([[CID, NOW + 60_000]]);
		expect(shouldNotify(arriving(), quiet({ muted }))).toBe(false);

		// A mute on somebody else's room silences nothing here — the map is keyed, and the
		// rule is about the conversation the frame names.
		expect(
			shouldNotify(
				arriving(),
				quiet({ muted: new Map([["92", NOW + 60_000]]) }),
			),
		).toBe(true);
		// An expired mute is not a mute.
		expect(
			shouldNotify(arriving(), quiet({ muted: new Map([[CID, NOW - 1]]) })),
		).toBe(true);
	});

	it("never posts for an unaccepted message request, whoever sent it", () => {
		expect(shouldNotify(arriving(), quiet({ requests: new Set([CID]) }))).toBe(
			false,
		);

		// Keyed, exactly as the mute map is: somebody else's request silences nothing here.
		expect(shouldNotify(arriving(), quiet({ requests: new Set(["92"]) }))).toBe(
			true,
		);

		// And it is about the CONVERSATION, not about who sent — the sender of a message in a
		// request is by definition the stranger, and the rule must not depend on that.
		expect(
			shouldNotify(
				arriving({ sender_id: 4 }),
				quiet({ requests: new Set([CID]) }),
			),
		).toBe(false);

		// Once accepted, the row is out of the set and the same frame wakes the browser. That
		// is the transition the delta performs, and there is nothing else to clear.
		expect(shouldNotify(arriving(), quiet({ requests: new Set() }))).toBe(true);
	});

	it("never posts for the reader's own message, however it arrives", () => {
		// This device's own send comes back as a frame like any other; a notification for it
		// would be the browser telling the reader what they just typed.
		expect(shouldNotify(arriving({ sender_id: Number(ME) }), quiet())).toBe(
			false,
		);
		// Ids arrive as bare JSON numbers as well as strings, so the comparison is on the
		// decoded string — the whole reason `store/map.ts` exists.
		expect(shouldNotify(arriving({ sender_id: ME }), quiet())).toBe(false);
	});

	it("never posts for a system row, which has neither a sender nor a body to show", () => {
		// Its body is machine-readable JSON the reading client words for itself, so posting
		// one would put a wire descriptor on somebody's desktop.
		expect(
			shouldNotify(
				arriving({
					sender_id: null,
					type: "system",
					body: '{"kind":"member_added","actor":"3"}',
				}),
				quiet(),
			),
		).toBe(false);
	});

	it("stays quiet for the open conversation only while the tab is visible", () => {
		// Both halves are load-bearing. Looking at it: no notification.
		expect(
			shouldNotify(arriving(), quiet({ openCid: CID, visible: true })),
		).toBe(false);
		// Open, but the tab is behind something — the reader is not looking, so the message
		// would otherwise arrive in silence.
		expect(
			shouldNotify(arriving(), quiet({ openCid: CID, visible: false })),
		).toBe(true);
		// A different conversation open, visible or not.
		expect(
			shouldNotify(arriving(), quiet({ openCid: "92", visible: true })),
		).toBe(true);
	});

	it("does NOT let a mention pierce a mute, unlike the phone", () => {
		/* Recorded as a decision rather than left to be discovered. */
		const mentioning = arriving({ mentions: [Number(ME)] });
		const muted = new Map([[CID, NOW + 60_000]]);
		expect(shouldNotify(mentioning, quiet({ muted }))).toBe(false);
	});

	it("says nothing for an archived conversation that does not mention me", () => {
		expect(shouldNotify(arriving(), quiet({ archived: new Set([CID]) }))).toBe(
			false,
		);
		// Only THAT conversation: another archived chat silences nothing here.
		expect(shouldNotify(arriving(), quiet({ archived: new Set(["92"]) }))).toBe(
			true,
		);
	});

	it("lets a mention through an archive, as a string id or a number", () => {
		const archived = new Set([CID]);
		expect(
			shouldNotify(arriving({ mentions: [Number(ME)] }), quiet({ archived })),
		).toBe(true);
		expect(
			shouldNotify(arriving({ mentions: [ME] }), quiet({ archived })),
		).toBe(true);
		// A mention of somebody else is not a mention of me.
		expect(
			shouldNotify(arriving({ mentions: [42] }), quiet({ archived })),
		).toBe(false);
	});

	it("still does not let a mention pierce a mute when the chat is also archived", () => {
		const mentioning = arriving({ mentions: [Number(ME)] });
		expect(
			shouldNotify(
				mentioning,
				quiet({
					archived: new Set([CID]),
					muted: new Map([[CID, NOW + 60_000]]),
				}),
			),
		).toBe(false);
	});

	it("applies the pause above everything, including a conversation nobody muted", () => {
		// Order matters only in that the pause is checked first; the assertion is that a
		// paused browser is silent whatever else is true.
		expect(
			shouldNotify(
				arriving(),
				quiet({ pausedUntil: NOW + 1, openCid: "92", visible: false }),
			),
		).toBe(false);
	});
});
