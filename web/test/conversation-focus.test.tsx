// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import type { WireMessage } from "../src/protocol/wire";
import * as store from "../src/store/db";
import { Conversation } from "../src/ui/Conversation";

/**
 * Opening a conversation AT a message, and what happens when that message is not here.
 *
 * The Starred page's one action hands `Conversation` a server id and asks it to scroll there.
 * That id can name a message this browser has never synced — the star was made on the phone, or
 * a year of transcript sits between here and there — and this client pages backwards on demand
 * rather than holding everything.
 */

const CID = "91";
const ME = "7";
const HELD = "1001";
/**
 * A server id of a message this browser has not synced. It is not in the store; that IS the
 * case under test.
 */
const OLDER = "404404";

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	container = document.createElement("div");
	document.body.append(container);
	/*
	 * A transcript makes incidental requests as it opens — a read watermark once the newest
	 * row is on screen, chiefly — and none of them is this file's subject. Answering every one
	 * with a `204` keeps them from reaching the network without stubbing the client, which
	 * would hide the very requests a future reader would want to see if this test broke.
	 */
	globalThis.fetch = (() =>
		Promise.resolve(new Response(null, { status: 204 }))) as typeof fetch;
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
});

async function seed(): Promise<void> {
	await store.applyConversationDelta({
		conversations: [
			{
				id: Number(CID),
				type: "group",
				title: "Roasting club",
				participants: [{ user_id: Number(ME), role: "member" }],
			},
		],
		users: [{ id: Number(ME), username: "ana", display_name: "Ana" }],
		removed: [],
		nextSince: null,
	});
	await store.applyBatch({
		cid: CID,
		messages: [
			{
				id: Number(HELD),
				sender_id: 3,
				seq: 5,
				rev: 5,
				type: "text",
				body: "the one worth keeping",
				created_at: "2026-09-01T09:00:00Z",
			} as WireMessage,
		],
		lastRev: 5,
		lastSeq: 5,
		hasMore: true,
	});
}

async function open(focus: string): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(<Conversation cid={CID} me={ME} focus={focus} />);
	});
	// The transcript renders from asynchronous store reads, and the jump effect deliberately
	// re-runs as rows arrive. Several turns of the loop is what lets it settle either way.
	for (let turn = 0; turn < 4; turn += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

describe("a starred row's jump", () => {
	it("SAYS SO when the message is older than anything this browser holds", async () => {
		await seed();
		await open(OLDER);

		/*
		 * One line, and deliberately only a line: a drain-to-target — walk `/sync` backwards
		 * until the id appears — is a real feature with real bounds to argue about (how far,
		 * how many requests, what to do when the message was deleted since) and improvising it
		 * here would be the wrong kind of fix. This is the honest minimum, and it is what
		 * makes the absence of that feature visible instead of invisible.
		 */
		expect(container.textContent).toContain(
			"Older message — scroll up to load it",
		);
	});

	it("says nothing at all when the message IS here", async () => {
		await seed();
		await open(HELD);

		// The other half, and the reason this test exists beside the first: a notice that also
		// appeared on the successful jump would be worse than no notice, because it would be
		// wrong on the common path rather than on the rare one.
		expect(container.textContent).not.toContain("Older message");
	});

	it("says nothing when no jump was asked for", async () => {
		await seed();
		await act(async () => {
			root = createRoot(container);
			root.render(<Conversation cid={CID} me={ME} />);
		});
		for (let turn = 0; turn < 4; turn += 1)
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});

		// Opening a conversation from the chat list passes no `focus`, which is every open
		// this client makes except the starred one. Nothing may appear there.
		expect(container.textContent).not.toContain("Older message");
	});
});
