// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { WireConversation } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { ChatList } from "../src/ui/ChatList";

/**
 * The Archived toggle counts the archived chats that NEED READING.
 *
 * A chat now stays archived when a message arrives, so this label is the one place a reader
 * learns something in there is waiting.
 */

const ME = "7";
const PEER = "8";

vi.hoisted(() => {
	globalThis.localStorage?.setItem(
		"skein.session",
		JSON.stringify({
			token: "t",
			userId: "7",
			deviceId: "d1",
			deviceName: "web",
		}),
	);
});

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put({ token: "t", userId: ME, deviceId: "d1", deviceName: "web" });
	// The status strip asks for its snapshot; nothing here is about it.
	globalThis.fetch = (() =>
		Promise.resolve(
			new Response(null, { status: 204 }),
		)) as unknown as typeof fetch;
	container = document.createElement("div");
	document.body.append(container);
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
	session.clear();
});

/** A DM archived an hour ago, holding `unread` messages I have not read. */
function archivedChat(
	id: number,
	unread: number,
	over: Partial<WireConversation> = {},
): WireConversation {
	return {
		id,
		type: "dm",
		last_seq: 10,
		last_rev: 10,
		last_message_at: "2026-09-23T10:00:00Z",
		// Archived BEFORE the newest message: under the old rule every one of these would have
		// been un-archived by arithmetic and the toggle would not be drawn at all.
		archived_at: "2026-09-23T09:00:00Z",
		participants: [
			{ user_id: ME, role: "member", last_read_seq: 10 - unread },
			{ user_id: PEER, role: "member", last_read_seq: 10 },
		],
		...over,
	};
}

async function show(conversations: WireConversation[]): Promise<string[]> {
	await store.applyConversationDelta({
		conversations,
		users: [],
		removed: [],
		nextSince: null,
	});
	await act(async () => {
		root = createRoot(container);
		root.render(
			<ChatList
				me={ME}
				selected={null}
				onSelect={() => {}}
				onOpenSettings={() => {}}
				onJoin={() => {}}
				onFind={() => {}}
			/>,
		);
	});
	for (let turn = 0; turn < 20; turn += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
	return [...container.querySelectorAll("button.link")].map(
		(node) => node.textContent ?? "",
	);
}

describe("the Archived toggle", () => {
	it("counts two unread archived chats and not the read one: Archived (2)", async () => {
		expect(
			await show([archivedChat(1, 2), archivedChat(2, 5), archivedChat(3, 0)]),
		).toEqual(["Archived (2)"]);
	});

	it("reads plain Archived when nothing in there is unread", async () => {
		expect(await show([archivedChat(1, 0), archivedChat(2, 0)])).toEqual([
			"Archived",
		]);
	});

	it("counts a chat marked as unread with nothing unread in it", async () => {
		expect(
			await show([
				archivedChat(1, 0, { marked_unread: true }),
				archivedChat(2, 0),
			]),
		).toEqual(["Archived (1)"]);
	});

	it("never counts a request, which is not behind it", async () => {
		expect(
			await show([archivedChat(1, 0), archivedChat(2, 4, { request: true })]),
		).toEqual(["Archived"]);
	});
});
