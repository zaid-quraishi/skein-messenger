import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

describe("the credential vanishing without endSession() being the cause", () => {
	const realFetch = globalThis.fetch;

	beforeEach(async () => {
		// `startSession()`'s socket opens against `/config`, which this tab need not reach for
		// this file's subject — a 204 makes `config()` resolve to `{}`, `open()`'s own
		// missing-endpoint guard throws into its catch, and nothing here ever touches
		// `WebSocket`, which this test environment does not have.
		globalThis.fetch = (() =>
			Promise.resolve(new Response(null, { status: 204 }))) as typeof fetch;
		session.put({
			token: "t",
			userId: "7",
			deviceId: "d1",
			deviceName: "another tab",
		});
		await store.putUsers([{ id: "7", username: "me", display_name: "Me" }]);
	});

	afterEach(async () => {
		const { endSession } = await import("../src/session/runtime");
		await endSession();
		globalThis.fetch = realFetch;
	});

	it("still wipes the local store, in THIS tab, exactly as endSession() would", async () => {
		const { startSession } = await import("../src/session/runtime");
		// The moment `App.tsx` starts the runtime for a tab that already holds a credential —
		// a reload that found one stored, exactly like "another tab" in the header above.
		startSession();

		session.clear();

		await vi.waitFor(async () => {
			expect(await indexedDB.databases()).toEqual([]);
		});
		expect(session.peek()).toBeNull();
	});
});
