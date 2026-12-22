import { afterEach, describe, expect, it } from "vitest";
import * as store from "../src/store/db";

describe("a connection this module holds, when another one asks to delete the database", () => {
	afterEach(async () => {
		await store.wipe();
	});

	it("closes itself, so the delete completes rather than hanging in onblocked forever", async () => {
		// This tab's own connection, held open exactly as it would be mid-session.
		await store.db();

		// `onblocked` may or may not fire first — a `blocking` handler that closes fast enough
		// can beat it entirely, which is a BETTER outcome than this test requires, not a
		// different one. The one outcome that matters is that the delete completes rather than
		// hanging in `onblocked` for as long as this connection stays open.
		const outcome = await new Promise<string>((resolve, reject) => {
			const request = indexedDB.deleteDatabase("skein");
			request.onblocked = () => {};
			request.onsuccess = () => resolve("success");
			request.onerror = () => reject(request.error);
		});

		expect(outcome).toBe("success");
	});
});
