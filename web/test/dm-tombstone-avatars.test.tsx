// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import * as store from "../src/store/db";
import { ChatList } from "../src/ui/ChatList";
import { Conversation } from "../src/ui/Conversation";
import { Requests } from "../src/ui/chat/Requests";
import { RequestBanner } from "../src/ui/safety/RequestBanner";

const ME = "7";
const PEER = "8";
const CID = "91";

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	container = document.createElement("div");
	document.body.append(container);
	// Neither ChatList nor Requests fetches; Conversation does (a read watermark, chiefly),
	// none of which is this file's subject — `conversation-focus.test.tsx`'s blanket stub.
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

async function render(element: React.ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

async function settle(turns = 3): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

async function seedDm(request = false): Promise<void> {
	await store.putUsers([
		{ id: ME, username: "me", display_name: "Me" },
		{ id: PEER, username: null, display_name: null, deleted: true },
	]);
	await store.applyConversationDelta({
		conversations: [
			{
				id: Number(CID),
				type: "dm",
				last_seq: 0,
				last_rev: 1,
				request,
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
}

describe("the chat list row", () => {
	it('draws "?" for a DM whose peer has deleted their account', async () => {
		await seedDm();
		await render(
			<ChatList
				me={ME}
				selected={null}
				onSelect={() => {}}
				onOpenSettings={() => {}}
				onJoin={() => {}}
				onFind={() => {}}
			/>,
		);
		await settle();

		const avatar = container.querySelector(".row-line .avatar-fallback");
		expect(avatar?.textContent).toBe("?");
	});
});

describe("the conversation pane's own header", () => {
	it('draws "?" for a DM whose peer has deleted their account', async () => {
		await seedDm();
		await render(<Conversation cid={CID} me={ME} />);
		await settle();

		const avatar = container.querySelector(".head-identity .avatar-fallback");
		expect(avatar?.textContent).toBe("?");
	});
});

describe("the Requests pane", () => {
	it('draws "?" for a request whose sender has deleted their account', async () => {
		await seedDm(true);
		await render(<Requests me={ME} onSelect={() => {}} onBack={() => {}} />);
		await settle();

		const avatar = container.querySelector(".settings-card .avatar-fallback");
		expect(avatar?.textContent).toBe("?");
	});
});

describe("the request banner", () => {
	it('draws "?" when the requester has deleted their account', async () => {
		await render(
			<RequestBanner
				cid={CID}
				peerId={PEER}
				name="Deleted account"
				handle={null}
				avatarUrl={null}
				deleted
			/>,
		);

		const avatar = container.querySelector(".request-who .avatar-fallback");
		expect(avatar?.textContent).toBe("?");
	});
});
