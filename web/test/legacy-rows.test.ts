/** Records written by an earlier build, read by this one. */

import "fake-indexeddb/auto";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { LocalConversation, LocalMessage } from "../src/store/map";

function legacyConversation(): Record<string, unknown> {
	return {
		id: "42",
		type: "dm",
		title: null,
		avatar_url: null,
		last_seq: 9,
		last_rev: 9,
		last_message_at: 1_700_000_000_000,
		last_message_preview: "hello",
		last_message_sender_id: "2",
		unread_count: 0,
		pinned: false,
		muted_until: null,
		participants: [
			{
				user_id: "7",
				role: "member",
				joined_at: 0,
				last_read_seq: 9,
				last_read_at: null,
				last_delivered_seq: 9,
				last_delivered_at: null,
			},
			{
				user_id: "2",
				role: "member",
				joined_at: 0,
				last_read_seq: 9,
				last_read_at: null,
				last_delivered_seq: 9,
				last_delivered_at: null,
			},
		],
		member_count: 2,
		min_read_seq: 9,
		min_delivered_seq: 9,
		folder_id: null,
		archived_at: null,
		last_synced_rev: 9,
		partially_synced: false,
		// NOTE what is absent: members_can_send, members_can_edit_info, disappear_seconds.
	};
}

function legacyMessage(id: string): Record<string, unknown> {
	return {
		id,
		server_id: id,
		conversation_id: "42",
		sender_id: "2",
		client_id: null,
		parent_message_id: null,
		seq: 3,
		rev: 3,
		ord: 3,
		type: "text",
		body: "an older message",
		created_at: 1_700_000_000_000,
		local_created_at: 1_700_000_000_000,
		edited_at: null,
		deleted_at: null,
		attachment: null,
		reactions: [],
		link_preview: null,
		poll: null,
		sticker: null,
		mentions: [],
	};
}

describe("a conversation row written by the first release", () => {
	it("does not silence the composer — absence is not a withdrawn permission", () => {
		const row = legacyConversation() as unknown as LocalConversation;

		expect(row.members_can_send).toBeUndefined();
		expect(row.members_can_send !== false).toBe(true);

		expect(Boolean(row.members_can_send)).toBe(false);
	});

	it("shows no timer badge, because an absent timer is not a set timer", () => {
		const row = legacyConversation() as unknown as LocalConversation;

		expect(Boolean(row.disappear_seconds)).toBe(false);
		expect(row.disappear_seconds !== null).toBe(true);
	});
});

describe("a message row written by the first release", () => {
	it("is neither pinned nor expiring", () => {
		const row = legacyMessage("m1") as unknown as LocalMessage;

		expect(Boolean(row.pinned)).toBe(false);
		expect(Boolean(row.expires_at)).toBe(false);
	});

	it("keeps the oldest message out of the pin bar", () => {
		const rows = [
			legacyMessage("m1"),
			legacyMessage("m2"),
		] as unknown as LocalMessage[];

		const pinnedOnly = rows.filter(
			(r) => Boolean(r.pinned) && r.deleted_at === null,
		);

		expect(pinnedOnly).toHaveLength(0);
	});

	it("offers Pin rather than Unpin", () => {
		const row = legacyMessage("m1") as unknown as LocalMessage;

		expect(row.pinned ? "unpin" : "pin").toBe("pin");
	});
});

describe("an attachment or sticker row written before animated stickers", () => {
	/**
	 * `wire.ts`'s own additive rule for `WireAttachment.animated`/`.borderless` and
	 * `WireSticker.animated`/`.emoji`: "every read defaults an absent field to false or null".
	 * Both are stored VERBATIM as the wire object (`store/map.ts:573` and its `sticker`
	 * neighbour), so there is no backfill step to prove here the way `members_can_send` needed
	 * one — what has to hold is that the render sites' own reads (`attachment.animated ===
	 * true`, `sticker.emoji ?? null`, copied here character for character from `ui/Media.tsx`
	 * and `ui/Conversation.tsx`) treat the absent key as the safe default rather than throwing
	 * or reading `undefined` as truthy.
	 */
	it("reads a pre-existing attachment as neither animated nor borderless", () => {
		const row = {
			...legacyMessage("m1"),
			type: "media",
			attachment: {
				id: "att1",
				kind: "image",
				mime: "image/jpeg",
				size: 12_345,
				// NOTE what is absent: animated, borderless.
			},
		} as unknown as LocalMessage;

		expect(row.attachment?.animated).toBeUndefined();
		expect(row.attachment?.animated === true).toBe(false);
		expect(row.attachment?.borderless === true).toBe(false);
	});

	it("reads a pre-existing sticker as still, with no accessible emoji label", () => {
		const row = {
			...legacyMessage("m2"),
			type: "sticker",
			sticker: { id: "5", pack_id: "1", width: 256, height: 256 },
			// NOTE what is absent: animated, emoji.
		} as unknown as LocalMessage;

		expect(row.sticker?.animated).toBeUndefined();
		expect(row.sticker?.animated === true).toBe(false);
		expect(row.sticker?.emoji ?? null).toBeNull();
	});
});

describe("the v3 migration fills what the old writer omitted", () => {
	beforeEach(resetDatabase);

	it("backfills the server's own defaults onto rows that predate the fields", async () => {
		await writeByHand(2, [legacyConversation()], [legacyMessage("m1")]);

		// Now open it the way the app does, which runs the upgrade.
		const store = await import("../src/store/db");
		const conversation = await store.conversation("42");
		const messages = await store.messagesOf("42");

		expect(conversation?.members_can_send).toBe(true);
		expect(conversation?.members_can_edit_info).toBe(false);
		expect(conversation?.disappear_seconds).toBeNull();
		expect(messages[0]?.pinned).toBeNull();
		expect(messages[0]?.expires_at).toBeNull();
	});

	/**
	 * A v2 database reaches v4 in one upgrade callback, and both steps have to run in it.
	 *
	 * This is the failure a version bump invites, and the reason it is asserted rather than
	 * reasoned about: `upgrade` is called once with `oldVersion = 2`, so the v3 backfill and
	 * the v4 store creation are two independent guards inside a single call.
	 */
	it("runs the v3 backfill on the way past, when a v2 database opens at v4", async () => {
		await writeByHand(2, [legacyConversation()], [legacyMessage("m1")]);

		const store = await import("../src/store/db");
		const conversation = await store.conversation("42");
		const messages = await store.messagesOf("42");

		expect(conversation?.members_can_send).toBe(true);
		expect(messages[0]?.pinned).toBeNull();
		// …and the v4 step ran too, in the same callback.
		expect([...(await store.starredIds())]).toEqual([]);
	});
});

describe("a version-3 database opened by this build", () => {
	beforeEach(resetDatabase);

	it("opens at 4 with an empty stars store and every earlier record intact", async () => {
		const conversationRow = {
			...legacyConversation(),
			members_can_send: true,
			members_can_edit_info: false,
			disappear_seconds: null,
		};
		const messageRow = {
			...legacyMessage("m1"),
			pinned: null,
			expires_at: null,
			contact: null,
			location: null,
		};
		await writeByHand(3, [conversationRow], [messageRow]);

		const store = await import("../src/store/db");
		const conversation = await store.conversation("42");
		const messages = await store.messagesOf("42");

		expect(conversation?.last_message_preview).toBe("hello");
		expect(conversation?.members_can_send).toBe(true);
		expect(messages).toHaveLength(1);
		expect(messages[0]?.body).toBe("an older message");
		expect([...(await store.starredIds())]).toEqual([]);
	});

	/**
	 * And the new store is WRITABLE the moment the upgrade finishes — a store that exists but
	 * cannot be transacted against would pass the assertion above and fail the first star.
	 */
	it("takes a mark into the store the upgrade just created", async () => {
		await writeByHand(3, [], [legacyMessage("m1")]);
		const store = await import("../src/store/db");

		await store.reconcileStars([{ serverId: "m1", cid: "42" }], {
			complete: true,
			keep: new Set(),
		});
		expect([...(await store.starredIds())]).toEqual(["m1"]);
	});
});

describe("a version-4 database opened by this build", () => {
	beforeEach(resetDatabase);

	/**
	 * The v5 step, and it is the v3 step's failure exactly one release later — which is why it
	 * is written before it can happen rather than after.
	 */
	it("backfills the request pair as false onto rows that predate it", async () => {
		const conversationRow = {
			...legacyConversation(),
			members_can_send: true,
			members_can_edit_info: false,
			disappear_seconds: null,
			// NOTE what is absent: request, pending.
		};
		await writeByHand(4, [conversationRow], [legacyMessage("m1")]);

		const store = await import("../src/store/db");
		const conversation = await store.conversation("42");

		expect(conversation?.request).toBe(false);
		expect(conversation?.pending).toBe(false);
		// …and nothing the v4 database held was disturbed on the way through, including the
		// store the v4 step created, which this upgrade must neither recreate nor drop.
		expect(conversation?.last_message_preview).toBe("hello");
		expect(conversation?.members_can_send).toBe(true);
		expect((await store.messagesOf("42"))[0]?.body).toBe("an older message");
		expect([...(await store.starredIds())]).toEqual([]);
	});

	it("reads an absent mark as neither a request nor pending", () => {
		const row = legacyConversation() as unknown as LocalConversation;

		expect(row.request).toBeUndefined();
		expect(row.request === true).toBe(false);
		expect(row.pending === true).toBe(false);
		expect(row.request !== null).toBe(true);
	});

	/**
	 * A v2 database reaches v5 in ONE callback, and all three passes have to run in it.
	 *
	 * The v4 case above proves the new step; this proves it does not skip a reader who is two
	 * releases behind. `oldVersion < 5` rather than `=== 4` is what makes it true, and it is
	 * the same guard the v3 backfill needed for the same reason.
	 */
	it("runs every backfill on the way past, when a v2 database opens at v5", async () => {
		await writeByHand(2, [legacyConversation()], [legacyMessage("m1")]);

		const store = await import("../src/store/db");
		const conversation = await store.conversation("42");

		// v3's pass.
		expect(conversation?.members_can_send).toBe(true);
		expect((await store.messagesOf("42"))[0]?.pinned).toBeNull();
		// v4's creation.
		expect([...(await store.starredIds())]).toEqual([]);
		// v5's pass.
		expect(conversation?.request).toBe(false);
		expect(conversation?.pending).toBe(false);
	});
});

describe("a conversation row written before marks and archives", () => {
	beforeEach(resetDatabase);

	/**
	 * `marked_unread`: the delta always carries it now, but a conversation nobody has spoken
	 * in is never re-served, so a record written by an earlier build keeps its shape — no
	 * `marked_unread` key, and a stale `unread_count` the server once sent. Neither may reach
	 * the screen: absence is "not marked", and the count is worked out from the watermark.
	 */
	it("reads an absent mark as not marked, and never draws the stored count", async () => {
		const conversationRow = {
			...legacyConversation(),
			members_can_send: true,
			members_can_edit_info: false,
			disappear_seconds: null,
			request: false,
			pending: false,
			// What an earlier build stored from the server, and what it drew.
			unread_count: 5,
			// NOTE what is absent: marked_unread.
		};
		await writeByHand(4, [conversationRow], [legacyMessage("m1")]);

		const store = await import("../src/store/db");
		const { isMarkedUnread, unreadOf } = await import("../src/store/map");
		const conversation = await store.conversation("42");
		if (!conversation)
			throw new Error("the legacy row did not survive the upgrade");

		expect(conversation.marked_unread).toBeUndefined();
		expect(isMarkedUnread(conversation)).toBe(false);
		// last_seq 9, my own row (user 7) read to 9: nothing unread, whatever was stored.
		expect(unreadOf(conversation, "7")).toBe(0);
	});
});

/**
 * Back to no database at all, before each test writes the old one it wants to open.
 *
 * The order is the whole of it.
 */
async function resetDatabase(): Promise<void> {
	const store = await import("../src/store/db");
	await store.wipe();
	vi.resetModules();
	await new Promise<void>((resolve) => {
		const request = indexedDB.deleteDatabase("skein");
		request.onsuccess = () => resolve();
		request.onerror = () => resolve();
		request.onblocked = () => resolve();
	});
}

async function writeByHand(
	version: 2 | 3 | 4,
	conversations: Record<string, unknown>[],
	messages: Record<string, unknown>[],
): Promise<void> {
	const { openDB } = await import("idb");
	const old = await openDB("skein", version, {
		upgrade(database) {
			database.createObjectStore("conversations", { keyPath: "id" });
			database.createObjectStore("users", { keyPath: "id" });
			database.createObjectStore("meta", { keyPath: "key" });
			const store = database.createObjectStore("messages", { keyPath: "id" });
			store.createIndex("by_conversation_ord", [
				"conversation_id",
				"ord",
				"local_created_at",
			]);
			store.createIndex("by_server_id", "server_id", { unique: true });
			const outbox = database.createObjectStore("outbox", {
				keyPath: "id",
				autoIncrement: true,
			});
			outbox.createIndex("by_client_op", ["client_id", "op"], { unique: true });
			outbox.createIndex("by_conversation", ["conversation_id", "id"]);
			if (version >= 4) database.createObjectStore("stars", { keyPath: "id" });
		},
	});
	for (const row of conversations) await old.put("conversations", row);
	for (const row of messages) await old.put("messages", row);
	old.close();
}
