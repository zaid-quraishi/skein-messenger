// @vitest-environment happy-dom

import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { ChatList } from "../src/ui/ChatList";

/**
 * A timed mute reads as unmuted the moment it ends.
 *
 * `isMuted` compares against the clock, but the list only asks it when something re-renders.
 */

const ME = "7";
const CID = "91";
const NOW = Date.UTC(2026, 8, 23, 12, 0, 0);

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
	// The clock and the timers, not `setImmediate`: fake-indexeddb schedules on it.
	vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout", "Date"] });
	vi.setSystemTime(NOW);
	session.put({ token: "t", userId: ME, deviceId: "d1", deviceName: "web" });
	globalThis.fetch = (() =>
		Promise.resolve(
			new Response(null, { status: 204 }),
		)) as unknown as typeof fetch;
	container = document.createElement("div");
	document.body.append(container);
});

afterEach(async () => {
	vi.useRealTimers();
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
			await new Promise<void>((resolve) => setImmediate(resolve));
		});
}

const muteMark = () => container.querySelector('[aria-label="Muted"]');

describe("a timed mute on the chat list", () => {
	it("loses its mark when it ends, with nothing else redrawing the list", async () => {
		await store.applyConversationDelta({
			conversations: [
				{
					id: CID,
					type: "group",
					title: "Work",
					last_seq: 1,
					last_message_at: new Date(NOW - 60_000).toISOString(),
					muted_until: new Date(NOW + 45_000).toISOString(),
					participants: [{ user_id: ME, role: "member", last_read_seq: 1 }],
				},
			],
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
		await settle();
		expect(container.textContent).toContain("Work");
		expect(muteMark()).not.toBeNull();

		await act(async () => {
			await vi.advanceTimersByTimeAsync(44_000);
		});
		await settle();
		expect(muteMark()).not.toBeNull();

		await act(async () => {
			await vi.advanceTimersByTimeAsync(2_000);
		});
		await settle();
		expect(muteMark()).toBeNull();
	});
});
