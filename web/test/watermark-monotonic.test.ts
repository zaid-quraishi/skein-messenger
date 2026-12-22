/** The delta path's monotonic guard. */

import { describe, expect, it } from "vitest";
import type { WireConversation } from "../src/protocol/wire";
import { mergeConversation } from "../src/store/map";

const PEER = "2";
const ME = "1";

function wire(
	readSeq: number,
	readAt: string | null,
	minRead: number,
): WireConversation {
	return {
		id: "4",
		type: "dm",
		title: null,
		avatar_url: null,
		last_seq: 500,
		last_rev: 500,
		last_message_at: "2026-09-01T00:00:00.000Z",
		last_message_preview: "hi",
		last_message_sender_id: ME,
		unread_count: 0,
		pinned: false,
		muted_until: null,
		member_count: 2,
		min_read_seq: minRead,
		min_delivered_seq: 500,
		folder_id: null,
		archived_at: null,
		participants: [
			{
				user_id: ME,
				role: "member",
				joined_at: "2026-08-01T00:00:00.000Z",
				last_read_seq: 500,
				last_read_at: "2026-09-01T00:00:00.000Z",
				last_delivered_seq: 500,
				last_delivered_at: "2026-09-01T00:00:00.000Z",
			},
			{
				user_id: PEER,
				role: "member",
				joined_at: "2026-08-01T00:00:00.000Z",
				last_read_seq: readSeq,
				last_read_at: readAt,
				last_delivered_seq: 500,
				last_delivered_at: "2026-09-01T00:00:00.000Z",
			},
		],
	} as WireConversation;
}

const peerOf = (row: ReturnType<typeof mergeConversation>) =>
	row.participants.find((p) => p.user_id === PEER);

describe("the conversation delta is monotonic in both watermarks", () => {
	it("keeps a held read watermark when the server withholds the peer's", () => {
		// Disclosed: the peer has read to 500 and the client stores it.
		const disclosed = mergeConversation(
			wire(500, "2026-09-01T00:00:00.000Z", 500),
			undefined,
		);
		expect(peerOf(disclosed)?.last_read_seq).toBe(500);

		// The peer turns receipts off. The next delta masks their read state to 0/null.
		const withheld = mergeConversation(wire(0, null, 0), disclosed);

		// What was already seen SURVIVES — this is the whole property.
		expect(peerOf(withheld)?.last_read_seq).toBe(500);
		expect(peerOf(withheld)?.last_read_at).not.toBeNull();
		expect(withheld.min_read_seq).toBe(500);
	});

	it("still advances when the server serves a HIGHER value", () => {
		const held = mergeConversation(
			wire(100, "2026-09-01T00:00:00.000Z", 100),
			undefined,
		);
		const advanced = mergeConversation(
			wire(400, "2026-09-01T00:01:00.000Z", 400),
			held,
		);

		expect(peerOf(advanced)?.last_read_seq).toBe(400);
		expect(advanced.min_read_seq).toBe(400);
	});

	it("guards delivered on the same terms, though the server never withholds it", () => {
		const held = mergeConversation(
			wire(500, "2026-09-01T00:00:00.000Z", 500),
			undefined,
		);
		const regressed = mergeConversation(
			{
				...wire(500, "2026-09-01T00:00:00.000Z", 500),
				min_delivered_seq: 0,
			} as WireConversation,
			held,
		);

		expect(regressed.min_delivered_seq).toBe(500);
	});

	it("takes the wire's value when nothing is held", () => {
		const first = mergeConversation(wire(0, null, 0), undefined);

		expect(peerOf(first)?.last_read_seq).toBe(0);
		expect(first.min_read_seq).toBe(0);
	});
});
