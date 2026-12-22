// @vitest-environment happy-dom

import { act, useState } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { type Pane, RightPane } from "../src/App";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

/**
 * The sticker picker's credit line opens Settings > Help FROM a conversation. Its Back must
 * return to that conversation — not to the Settings hub, and not to an empty pane, both of
 * which lose the sticker panel and the reply target the reader had open.
 */
vi.mock("../src/ui/Conversation", () => ({
	Conversation: ({
		cid,
		onOpenHelp,
	}: {
		cid: string;
		onOpenHelp?: () => void;
	}) => (
		<div data-testid="conversation" data-cid={cid}>
			conversation {cid}
			{onOpenHelp && (
				<button type="button" onClick={onOpenHelp}>
					sticker credit
				</button>
			)}
		</div>
	),
}));

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

const CID = "42";

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	container = document.createElement("div");
	document.body.append(container);
	// `Help` reads the sticker catalog for its Acknowledgements section; empty is enough here,
	// since this file is about the pane it returns to, not what it lists.
	globalThis.fetch = (() =>
		Promise.resolve(
			new Response(JSON.stringify({ packs: [] }), { status: 200 }),
		)) as unknown as typeof fetch;
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
	session.clear();
});

async function settle(turns = 5): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

function AppLike() {
	const [pane, setPane] = useState<Pane | null>({
		kind: "conversation",
		cid: CID,
	});
	const open = (cid: string) => setPane({ kind: "conversation", cid });
	return (
		<RightPane
			pane={pane}
			me="7"
			onOpen={open}
			onClose={() => setPane(null)}
			onOpenInfo={() => {}}
			onOpenHelp={(cid) =>
				setPane({ kind: "settings", page: "help", returnTo: cid })
			}
		/>
	);
}

describe("Settings > Help opened from a conversation (ux-parity-R16)", () => {
	it("Back returns to the SAME conversation, not the hub and not an empty pane", async () => {
		await act(async () => {
			root = createRoot(container);
			root.render(<AppLike />);
		});
		await settle();
		expect(
			container
				.querySelector('[data-testid="conversation"]')
				?.getAttribute("data-cid"),
		).toBe(CID);

		const credit = container.querySelector("button");
		expect(credit?.textContent).toContain("sticker credit");
		await act(async () => {
			(credit as HTMLButtonElement).click();
		});
		await settle();

		// Help is on screen now, in place of the conversation.
		expect(container.querySelector('[data-testid="conversation"]')).toBeNull();
		const back = container.querySelector<HTMLButtonElement>(".settings-back");
		expect(back).not.toBeNull();

		await act(async () => {
			back?.click();
		});
		await settle();

		const conversation = container.querySelector(
			'[data-testid="conversation"]',
		);
		expect(conversation).not.toBeNull();
		expect(conversation?.getAttribute("data-cid")).toBe(CID);
	});
});
