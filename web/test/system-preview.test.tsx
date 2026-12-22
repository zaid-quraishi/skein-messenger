// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { decodeFrame, type SocketEvent } from "../src/protocol/frames";
import type { WireConversation } from "../src/protocol/wire";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { applyFrame } from "../src/sync/engine";
import { ChatList } from "../src/ui/ChatList";

/**
 * A live system message in the chat list reads as a sentence with names.
 *
 * A `msg.new` for a system row carries the JSON body the transcript words for itself
 * (`ui/systemLine.tsx`), and `putLiveMessage` copied that body into the list preview verbatim:
 * the list showed `{"k":"member_promoted",...}` after an admin promotion. The list now words
 * it the way the transcript does, naming whoever the users store can name — and a later delta
 * that serves the same row with the server's bare marker does not take the names away.
 */

const ME = "7";
const CHETAN = "8";
const CID = "91";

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

async function settle(): Promise<void> {
	for (let turn = 0; turn < 20; turn += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

function group(over: Partial<WireConversation> = {}): WireConversation {
	return {
		id: CID,
		type: "group",
		title: "Work",
		last_seq: 4,
		last_message_at: "2026-09-23T10:00:00Z",
		last_message_preview: "earlier words",
		participants: [{ user_id: ME, role: "member", last_read_seq: 4 }],
		...over,
	};
}

async function delta(row: WireConversation): Promise<void> {
	await store.applyConversationDelta({
		conversations: [row],
		users: [],
		removed: [],
		nextSince: null,
	});
}

const PROMOTED = JSON.stringify({
	k: "member_promoted",
	a: Number(CHETAN),
	t: [Number(ME)],
});

function promotion(): SocketEvent {
	const decoded = decodeFrame(
		"msg.new",
		{
			id: 501,
			seq: 5,
			rev: 5,
			sender_id: null,
			type: "system",
			body: PROMOTED,
			created_at: "2026-09-23T10:01:00Z",
		},
		CID,
	);
	if (!decoded) throw new Error("msg.new did not decode");
	return decoded;
}

function preview(): string {
	return container.querySelector(".row-preview")?.textContent ?? "";
}

async function show(): Promise<void> {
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
	await settle();
}

describe("a live system message in the chat list", () => {
	beforeEach(async () => {
		await store.putUsers([
			{ id: ME, username: "meera", display_name: "Meera" },
			{ id: CHETAN, username: "chetan", display_name: "Chetan" },
		]);
		await delta(group());
	});

	it("reads as the transcript's sentence, with names, never as JSON", async () => {
		await applyFrame(promotion());
		await show();

		expect(preview()).toBe("Chetan made Meera an admin");
		expect(preview()).not.toContain('"k"');
	});

	it("keeps its names when a delta serves the same row with the bare marker", async () => {
		await applyFrame(promotion());
		// The server's own preview for a system row is its marker and nothing else.
		await delta(
			group({ last_seq: 5, last_message_preview: "\u0001member_promoted" }),
		);
		await show();

		expect(preview()).toBe("Chetan made Meera an admin");
	});

	it("gives way to a newer message's preview", async () => {
		await applyFrame(promotion());
		await delta(group({ last_seq: 6, last_message_preview: "next words" }));
		await show();

		expect(preview()).toBe("next words");
	});
});
