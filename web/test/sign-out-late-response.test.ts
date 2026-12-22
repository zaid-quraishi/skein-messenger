import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { endSession } from "../src/session/runtime";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { conversationDelta } from "../src/sync/engine";

/**
 * Signing out while a request is in the air.
 *
 * The response arrives after the store was deleted.
 */

const realFetch = globalThis.fetch;
/** Answers the request that is waiting. */
let answer: () => void = () => {};
let asked: Promise<void>;

const delta = () =>
	new Response(
		JSON.stringify({
			conversations: [
				{ id: 91, type: "dm", last_seq: 1, last_message_preview: "secret" },
			],
			users: [{ id: 8, username: "asha", display_name: "Asha" }],
			removed: [],
			next_since: "2026-01-01T00:00:00Z",
			has_more: false,
		}),
		{ status: 200 },
	);

const signIn = (token: string) =>
	session.put({ token, userId: "7", deviceId: "d", deviceName: null });

beforeEach(() => {
	signIn("first");
	asked = new Promise((noticed) => {
		globalThis.fetch = (() => {
			noticed();
			return new Promise<Response>((resolve) => {
				answer = () => resolve(delta());
			});
		}) as typeof fetch;
	});
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	await store.wipe();
	session.clear();
});

const databases = async () =>
	(await indexedDB.databases()).map((database) => database.name);

describe("a response that arrives after signing out", () => {
	it("does not bring the deleted store back", async () => {
		const pull = conversationDelta().catch((error: Error) => error);
		await asked;

		await endSession();
		answer();
		await pull;

		expect(session.peek()).toBeNull();
		expect(await databases()).toEqual([]);
	});

	it("does not reach the store while the sign-out is still deleting it", async () => {
		await store.db();
		const pull = conversationDelta().catch((error: Error) => error);
		await asked;

		// No await: the credential is still held until the deletion is over.
		const leaving = endSession();
		answer();
		await pull;
		await leaving;

		expect(await databases()).toEqual([]);
	});

	it("is not written into the next account's store", async () => {
		const pull = conversationDelta().catch((error: Error) => error);
		await asked;
		await endSession();

		signIn("second");
		await store.putUsers([{ id: 7, username: "ravi", display_name: "Ravi" }]);
		answer();
		await pull;

		expect(await store.allConversations()).toEqual([]);
		expect(await store.meta(store.CONVERSATIONS_SINCE)).toBeNull();
		expect(await store.user("8")).toBeUndefined();
		expect((await store.user("7"))?.username).toBe("ravi");
	});

	it("opens the store again for whoever signs in next", async () => {
		await endSession();
		await expect(store.allConversations()).rejects.toThrow();

		signIn("second");
		expect(await store.allConversations()).toEqual([]);
	});
});

it("sends a vote as an object, not as a string holding JSON", async () => {
	const { votePoll } = await import("../src/protocol/client");
	const sent = vi.fn(
		async (_path: string, _init: RequestInit) =>
			new Response(JSON.stringify({ v: 1, t: "msg.vote", d: {} })),
	);
	globalThis.fetch = sent as unknown as typeof fetch;

	await votePoll("1001", [1]);

	expect(sent.mock.calls[0]?.[1].body).toBe('{"options":[1]}');
});
