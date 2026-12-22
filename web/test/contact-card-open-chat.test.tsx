// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import type { WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import type {
	LocalConversation,
	LocalMessage,
	LocalUser,
} from "../src/store/map";
import { MessageRow } from "../src/ui/conversation/MessageRow";

const ME = "7";
const PEER = "9";
const CID = "91";
const DM_WITH_PEER = "50";

let container: HTMLDivElement;
let root: Root | null = null;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	container = document.createElement("div");
	document.body.append(container);
});

afterEach(async () => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
});

/**
 * Seeds a group (`CID`) holding one contact-card message naming `PEER`, and a SEPARATE DM with
 * `PEER` (`DM_WITH_PEER`) — the condition that makes `openContact` offer anything at all: a
 * subject with no DM here renders inert regardless of the fix under test, so the case worth
 * asserting is the one where the control would otherwise be live. Returns the real
 * `LocalMessage`, `LocalConversation` and `users` map `MessageRow` is rendered with.
 */
async function seed(peerDeleted: boolean): Promise<{
	message: LocalMessage;
	conversation: LocalConversation;
	users: Map<string, LocalUser>;
}> {
	await store.putUsers([
		{ id: ME, username: "me", display_name: "Me" },
		{
			id: PEER,
			username: peerDeleted ? null : "asha",
			display_name: peerDeleted ? null : "Asha",
			deleted: peerDeleted,
		},
	]);
	await store.applyConversationDelta({
		conversations: [
			{
				id: Number(CID),
				type: "group",
				title: "Roasting club",
				last_seq: 0,
				last_rev: 1,
				participants: [{ user_id: Number(ME), role: "member" }],
			},
			{
				id: Number(DM_WITH_PEER),
				type: "dm",
				last_seq: 0,
				last_rev: 1,
				participants: [
					{ user_id: Number(ME), role: "member" },
					{ user_id: Number(PEER), role: "member" },
				],
			},
		],
		users: [],
		removed: [],
		nextSince: null,
	});
	await store.applyBatch({
		cid: CID,
		messages: [
			{
				id: 1,
				sender_id: Number(ME),
				seq: 1,
				rev: 1,
				type: "contact",
				contact: { user_id: PEER },
				created_at: "2026-09-01T09:00:00Z",
			} as WireMessage,
		],
		lastRev: 1,
		lastSeq: 1,
		hasMore: false,
	});

	const [message] = await store.messagesOf(CID);
	const conversation = await store.conversation(CID);
	const users = new Map((await store.allUsers()).map((u) => [u.id, u]));
	if (!message || !conversation) throw new Error("seed did not land");
	return { message, conversation, users };
}

function row(
	fixture: Awaited<ReturnType<typeof seed>>,
	onOpen: (cid: string) => void,
): void {
	act(() => {
		root = createRoot(container);
		root.render(
			<MessageRow
				message={fixture.message}
				conversation={fixture.conversation}
				me={ME}
				users={fixture.users}
				sendState="sent"
				parent={undefined}
				onReply={() => {}}
				onEdit={() => {}}
				onReport={() => {}}
				canPin={false}
				starred={false}
				dmByPeer={new Map([[PEER, DM_WITH_PEER]])}
				onOpen={onOpen}
			/>,
		);
	});
}

function buttonLabels(): string[] {
	return [...container.querySelectorAll("button")].map(
		(node) => node.textContent ?? "",
	);
}

describe("a contact card naming a deleted account", () => {
	it("offers no Open chat, even though a DM with the subject exists", async () => {
		const fixture = await seed(true);
		row(fixture, () => {});

		expect(buttonLabels()).not.toContain("Open chat");
	});

	it("control: the same message, a LIVE subject, offers Open chat and opens the DM", async () => {
		const fixture = await seed(false);
		const opened: string[] = [];
		row(fixture, (cid) => opened.push(cid));

		const button = [...container.querySelectorAll("button")].find(
			(node) => node.textContent === "Open chat",
		);
		expect(button).not.toBeUndefined();
		button?.click();
		expect(opened).toEqual([DM_WITH_PEER]);
	});
});
