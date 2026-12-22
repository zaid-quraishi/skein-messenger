import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { edit, send } from "../src/outbox/compose";
import { drainOnce, inFlight, stop, trigger } from "../src/outbox/drain";
import { OP } from "../src/outbox/types";
import * as store from "../src/store/db";
import * as session from "../src/store/session";

const CID = "91";
const realFetch = globalThis.fetch;

interface Sent {
	method: string;
	path: string;
	body: string;
}

/** The messages the server holds, by compose-time identifier. The first body is the one kept. */
let held: Map<string, { id: number; body: string }>;
let sent: Sent[];
/** Runs before the server answers a request, and may replace its answer. */
let before: (request: Sent, turn: number) => Promise<Response | undefined>;

const reply = (status: number, d: unknown) =>
	new Response(JSON.stringify({ v: 1, t: "ack", d }), { status });

beforeEach(() => {
	session.put({ token: "t", userId: "7", deviceId: "d", deviceName: null });
	held = new Map();
	sent = [];
	before = async () => undefined;
	// The longest backoff each time: a short one retries before a case has looked.
	vi.spyOn(Math, "random").mockReturnValue(0.999);
	let rev = 0;

	globalThis.fetch = (async (path: string, init: RequestInit) => {
		const envelope = JSON.parse(String(init.body)) as {
			id: string;
			d: { body: string };
		};
		const request = {
			method: init.method ?? "GET",
			path,
			body: envelope.d.body,
		};
		sent.push(request);
		rev += 1;

		// What the server does happens when the request arrives; `before` decides how and when
		// the answer comes back, or that it never does.
		let response: Response;
		if (request.method === "PATCH") {
			const id = Number(path.split("/").at(-1));
			for (const message of held.values())
				if (message.id === id) message.body = request.body;
			response = reply(200, { message_id: id, seq: 1, rev, edited_at: null });
		} else {
			const known = held.get(envelope.id);
			const message = known ?? { id: 1000 + held.size, body: request.body };
			held.set(envelope.id, message);
			response = reply(known ? 200 : 201, {
				client_id: envelope.id,
				message_id: message.id,
				seq: held.size,
				rev,
				created_at: "2026-01-01T00:00:00Z",
			});
		}
		return (await before(request, sent.length)) ?? response;
	}) as unknown as typeof fetch;
});

afterEach(async () => {
	before = async () => undefined;
	await drainOnce().catch(() => {});
	while (inFlight()) await inFlight()?.catch(() => {});
	stop();
	vi.useRealTimers();
	vi.restoreAllMocks();
	globalThis.fetch = realFetch;
	await store.wipe();
	session.clear();
});

/** Waits until nothing is queued, or fails with what still is. */
async function drained(): Promise<void> {
	await vi.waitFor(async () => {
		expect(await store.allOutbox()).toEqual([]);
		expect(inFlight()).toBeNull();
	});
}

const localBody = async (id: string) =>
	(await store.messagesOf(CID)).find((message) => message.id === id)?.body;

describe("a pass whose time runs out", () => {
	it("goes on with the rest of the queue instead of waiting for the next trigger", async () => {
		// The first request takes longer than the whole budget, as a large upload does.
		before = async (_request, turn) => {
			if (turn === 1) await new Promise((resolve) => setTimeout(resolve, 60));
			return undefined;
		};
		for (const [index, conversation] of [CID, CID, "92"].entries())
			await (await store.db()).add("outbox", {
				id: index + 1,
				op: OP.SEND,
				client_id: `c-${index}`,
				conversation_id: conversation,
				payload: JSON.stringify({ type: "text", body: `m${index}` }),
				state: "queued",
				attempts: 0,
				next_attempt_at: 0,
				last_error: null,
				created_at: Date.now(),
			});

		await drainOnce(20);

		expect(sent.map((request) => request.body)).toEqual(["m0", "m2", "m1"]);
		expect(await store.allOutbox()).toEqual([]);
	});
});

describe("editing a message whose send is not settled yet", () => {
	it("delivers an edit made while the send was in the air", async () => {
		let id = "";
		before = async (_request, turn) => {
			if (turn === 1) await edit(id, "second");
			return undefined;
		};
		id = await send(CID, "first");
		await drained();

		expect(sent.map((r) => `${r.method} ${r.body}`)).toEqual([
			"POST first",
			"PATCH second",
		]);
		expect(held.get(id)?.body).toBe("second");
		expect(await localBody(id)).toBe("second");
	});

	it("delivers an edit made after a send whose answer was lost", async () => {
		// The server stored "first"; this browser never heard.
		before = async (_request, turn) => {
			if (turn === 1) throw new TypeError("Failed to fetch");
			return undefined;
		};
		const id = await send(CID, "first");
		await vi.waitFor(async () =>
			expect((await store.allOutbox())[0]?.attempts).toBe(1),
		);

		await edit(id, "second");
		trigger({ type: "NetworkValidated" });
		await drained();

		expect(held.get(id)?.body).toBe("second");
		expect(await localBody(id)).toBe("second");
	});

	it("does not mark a message as edited when the server never saw the old body", async () => {
		const reachable = globalThis.fetch;
		globalThis.fetch = (async () => {
			throw new TypeError("offline");
		}) as unknown as typeof fetch;
		const id = await send(CID, "first");
		await vi.waitFor(async () =>
			expect((await store.allOutbox())[0]?.attempts).toBe(1),
		);
		await edit(id, "second");
		globalThis.fetch = reachable;
		trigger({ type: "NetworkValidated" });
		await drained();

		expect(sent.map((r) => `${r.method} ${r.body}`)).toEqual(["POST second"]);
	});

	it("keeps the last of two edits, whether the first is queued or in the air", async () => {
		const id = await send(CID, "first");
		await drained();

		before = async (_request, turn) => {
			if (turn === 2) await edit(id, "fourth");
			return undefined;
		};
		// The second call finds the first still queued.
		await Promise.all([edit(id, "second"), edit(id, "third")]);
		await drained();

		expect(held.get(id)?.body).toBe("fourth");
	});
});

it("waits as long as a 429 asks before the next attempt", async () => {
	vi.spyOn(Math, "random").mockReturnValue(0);
	before = async (_request, turn) =>
		turn === 1
			? new Response(
					JSON.stringify({
						error: { code: "rate_limited", retry_after: 40 },
					}),
					{ status: 429 },
				)
			: undefined;

	const from = Date.now();
	await send(CID, "first");
	await vi.waitFor(async () =>
		expect((await store.allOutbox())[0]?.attempts).toBe(1),
	);

	const [row] = await store.allOutbox();
	expect((row?.next_attempt_at ?? 0) - from).toBeGreaterThanOrEqual(40_000);
	expect(sent).toHaveLength(1);
	trigger({ type: "NetworkValidated" });
	await drained();
});
