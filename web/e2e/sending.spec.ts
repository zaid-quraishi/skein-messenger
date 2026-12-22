import path from "node:path";
import {
	type BrowserContext,
	expect,
	type Locator,
	type Page,
	test,
} from "@playwright/test";
import {
	confirmPairing,
	type PeerMessage,
	peerMessages,
	type Seeded,
	seed,
	sendAs,
	withClientId,
} from "./fixture";

/**
 * The six send-path properties.
 *
 * `pairing.spec.ts` holds the four that prove a browser can read. These six prove it can send,
 * and every one of them is forced rather than waited for: the response is swallowed, the
 * network is cut, the tab is destroyed, a second tab is opened.
 */
test.describe.configure({ mode: "serial" });

/* -- the routes these properties intercept and count ------------------------ */

/**
 * Regular expressions rather than glob patterns, matched against the whole URL.
 *
 * The browser reaches the API through Vite's same-origin proxy, so every one of these is
 * `http://localhost:5173/api/v1/...` here and `https://…/api/v1/…` in production — the shape a
 * glob would have to guess at and a path-anchored expression states.
 */
const SEND_ROUTE = /\/api\/v1\/conversations\/\d+\/messages(?:\?|$)/;
const REACTION_ROUTE = /\/api\/v1\/messages\/\d+\/reaction(?:\?|$)/;

const FIXTURE_IMAGE = path.resolve(
	import.meta.dirname,
	"fixtures",
	"landscape-exif-6.jpg",
);

const IMAGE_MAX_EDGE = 2048;

/**
 * A real, tiny, two-frame animated GIF — 129 bytes, 8×8, red then blue, `loop=0`. It has to be
 * a real container the server's byte-level parser (`AnimatedImage::strip`) walks and counts
 * frames in, not a renamed still: `animated` on the peer's row is exactly "two or more image
 * descriptors were found", so a fixture this property could pass against a fake would prove
 * nothing about the parser at all.
 */
const FIXTURE_GIF = path.resolve(
	import.meta.dirname,
	"fixtures",
	"tiny-animated.gif",
);

/**
 * How long a peer read is polled for, and how often.
 *
 * The intervals widen deliberately: `throttle:sync` is 30 a minute per user, and a gate that
 * polls the recipient is the one caller able to spend that budget on itself. Eleven polls is
 * the worst case of one wait, the fixture waits out a `429` rather than raising it, and the
 * common case resolves on the first or second.
 */
const PEER_POLL = { intervals: [500, 1_000, 2_000, 3_000], timeout: 40_000 };

/**
 * The window an *absence* is asserted over, and the only place this file sleeps.
 *
 * Properties 8 and 9 assert that a second request did not happen, and no amount of polling
 * proves a negative — a poll that finds one request finds one request, and a poll that finds
 * one request now would have found two a moment later. So the losing drainer is given a window
 * in which its request would unambiguously have landed (the whole exchange it would duplicate
 * completes in well under a second against a local stack) and the count is taken after it.
 */
const ABSENCE_WINDOW_MS = 2_500;

let context: BrowserContext;
let page: Page;
let world: Seeded;

test.beforeAll(async ({ browser }) => {
	world = await seed();
	// A context rather than `browser.newPage()`: `setOffline` is a context-level control and
	// property 8 needs two pages that share one origin, one credential and one store.
	context = await browser.newContext();
	page = await context.newPage();
	await pair(page);
	await openConversation(page);
});

test.afterAll(async () => {
	await page?.unrouteAll({ behavior: "ignoreErrors" });
	await context?.close();
});

/* -- property 5 ------------------------------------------------------------- */

test("property 5 — exactly-once across a reload with the response swallowed", async () => {
	const body = `swallowed ${tag()}`;
	const sends: string[] = [];

	/*
	 * `route.fetch()` performs the request from Playwright's own stack, carrying the page's
	 * headers and body — so the server authenticates it, allocates `seq`, commits, and fans it
	 * out. The handler then never fulfils, so the tab is never told. That is the
	 * lost-acknowledgement case forced rather than waited for, and it is the exact state a
	 * halt point can only approximate: the message exists at the server and the sender's
	 * outbox still holds an operation for it.
	 */
	let swallowing = true;
	let releaseSwallowed = () => {};
	const swallowed = new Promise<void>((resolve) => {
		releaseSwallowed = resolve;
	});
	await page.route(SEND_ROUTE, async (route) => {
		sends.push(route.request().postData() ?? "");
		if (!swallowing) return route.continue();
		await route.fetch();
		await swallowed;
		// Reached only after the reload, when the request's frame is already gone. Aborting a
		// dead route throws; the throw is the expected outcome and is not a failure.
		await route.abort().catch(() => {});
	});

	await compose(page, body);

	// The peer holds it. Nothing in the browser knows that, which is the point.
	await expect
		.poll(async () => (await peerBodies(body)).length, PEER_POLL)
		.toBe(1);

	const clientId = clientIdOf(sends[0]);

	/*
	 * The heap dies. Stronger than `Runtime.halt(0)`, which leaves the process image behind for
	 * the OS to reap; a reload discards every object, every timer, every in-flight promise and
	 * the whole module graph, and the only thing that survives is what was written to IndexedDB
	 * before it.
	 *
	 * The swallow is disarmed and released while the navigation is in flight, not after it: the
	 * replay must go straight through, and a handler still armed when the new document's outbox
	 * starts would swallow that one too and prove a slower version of the same thing.
	 */
	const reloading = page.reload();
	swallowing = false;
	releaseSwallowed();
	await reloading;
	await page.unroute(SEND_ROUTE);
	await openConversation(page);

	/*
	 * The ASSERTION. The replayed send carries the identifier minted at compose time — never a
	 * fresh one — so the server's deduplication probe answers `200` with the body it answered
	 * `201` with, and the peer holds one message rather than two.
	 */
	await expect
		.poll(
			async () => withClientId(await peerRows(), clientId).length,
			PEER_POLL,
		)
		.toBe(1);

	expect(
		(await peerRows()).filter((message) => message.body === body),
	).toHaveLength(1);

	// One bubble, and — the half a duplicate at the peer would not show — an empty queue. A
	// row still standing here is an acknowledgement that was never applied.
	await expect(page.locator("p.body", { hasText: body })).toHaveCount(1);
	await expect
		.poll(async () => (await outboxRows(page)).length, PEER_POLL)
		.toBe(0);
});

/* -- property 6 ------------------------------------------------------------- */

test("property 6 — exactly-once across a lost acknowledgement, with no reload", async () => {
	const body = `lost ack ${tag()}`;
	const sends: string[] = [];

	/*
	 * The same interception, first response only. The first attempt reaches the server and
	 * commits; the tab sees a transport failure, classifies it transient, backs off and
	 * retries — and the retry is let through, so the tab receives the deduplication answer for
	 * a message it does not know exists.
	 *
	 * `abort()` rather than a hang, and the difference is honest rather than cosmetic: the
	 * page never receives the response either way, and an abort makes the retry happen on the
	 * backoff schedule the property is about instead of thirty seconds later on the attempt
	 * deadline, which would be asserting the timeout rather than the queue.
	 */
	let first = true;
	await page.route(SEND_ROUTE, async (route) => {
		sends.push(route.request().postData() ?? "");
		if (!first) return route.continue();
		first = false;
		await route.fetch();
		await route.abort();
	});

	await compose(page, body);

	await expect
		.poll(async () => (await peerBodies(body)).length, PEER_POLL)
		.toBe(1);
	await expect
		.poll(async () => (await outboxRows(page)).length, PEER_POLL)
		.toBe(0);
	await page.unroute(SEND_ROUTE);

	/*
	 * The ASSERTION that MAKES this different FROM PROPERTY 5: the retry carried the same
	 * identifier, read off the requests that actually went on the wire rather than inferred
	 * from the outcome. One message at the peer would also be true of a client that gave up.
	 */
	expect(sends.length).toBeGreaterThanOrEqual(2);
	const identifiers = [...new Set(sends.map(clientIdOf))];
	expect(identifiers).toHaveLength(1);
	expect(withClientId(await peerRows(), identifiers[0] as string)).toHaveLength(
		1,
	);

	await expect(page.locator("p.body", { hasText: body })).toHaveCount(1);
	await expect(bubbleFor(page, body).locator("span.tick-failed")).toHaveCount(
		0,
	);
	await expect(bubbleFor(page, body).locator("span.tick-pending")).toHaveCount(
		0,
	);
});

/* -- property 7 ------------------------------------------------------------- */

test("property 7 — an offline queue drains in compose order on reconnect", async () => {
	const stamp = tag();
	const bodies = [1, 2, 3].map((n) => `queued ${n} of 3 ${stamp}`);

	/*
	 * `context.setOffline(true)` fires the browser's own `offline` event and fails every
	 * request at the network stack, so the client's real connectivity trigger drives this
	 * rather than a simulation of it. That is what makes the reconnect half of the property an
	 * assertion about `navigator.onLine` and the `online` listener the outbox actually
	 * registers.
	 */
	await context.setOffline(true);
	for (const body of bodies) await compose(page, body);

	// Durable before rendered: three bubbles exist, and nothing reached the server.
	await expect(page.locator("span.tick-pending")).toHaveCount(3);
	expect(await peerBodies(...bodies)).toHaveLength(0);

	await context.setOffline(false);

	await expect
		.poll(async () => (await peerBodies(...bodies)).length, PEER_POLL)
		.toBe(3);

	const drained = [...(await peerBodies(...bodies))].sort(
		(a, b) => (a.seq ?? 0) - (b.seq ?? 0),
	);
	expect(drained.map((row) => row.body)).toEqual(bodies);

	await expect(page.locator("span.tick-pending")).toHaveCount(0);
	for (const body of bodies) {
		await expect(page.locator("p.body", { hasText: body })).toHaveCount(1);
	}
});

/* -- property 8 ------------------------------------------------------------- */

test("property 8 — one drainer across two tabs", async () => {
	const body = `two tabs ${tag()}`;

	/*
	 * A second page in the same context: same origin, so the same `localStorage` credential,
	 * the same IndexedDB, and — the thing under test — the same `navigator.locks` namespace.
	 */
	const second = await context.newPage();
	await second.goto("/");
	await expect(second.locator("nav.chat-list")).toBeVisible();
	await openConversation(second);

	const finished: string[] = [];
	const record = (request: { url(): string; method(): string }) => {
		if (request.method() === "POST" && SEND_ROUTE.test(request.url())) {
			finished.push(request.url());
		}
	};
	// Context-level, so it hears both pages. `requestfinished` rather than `request`: an
	// attempt made while offline is emitted as a request and then fails at the network stack,
	// and counting those would count the outage rather than the election.
	context.on("requestfinished", record);

	try {
		await context.setOffline(true);
		await compose(page, body);
		await expect(page.locator("span.tick-pending")).toHaveCount(1);

		// Both tabs receive `online`, both wake, and both read the same queued row.
		await context.setOffline(false);

		await expect
			.poll(async () => (await peerBodies(body)).length, PEER_POLL)
			.toBe(1);
		await expect
			.poll(async () => (await outboxRows(page)).length, PEER_POLL)
			.toBe(0);
		await page.waitForTimeout(ABSENCE_WINDOW_MS);

		/*
		 * "This is an optimisation with a correctness fallback, not a correctness mechanism."
		 * If two drainers ran, the server would still create one message — it deduplicates on
		 * `(sender_id, client_id)`, the second acknowledgement would find no outbox row and
		 * no-op, and the compare-and-swap delete would still protect a coalesced payload. So
		 * the message count passes with the election removed, which would make an assertion on
		 * it prove nothing. What two drainers actually cost is duplicate requests, against
		 * `throttle:send` at 120/min and — far more importantly — against the
		 * sixty-client-error budget that revokes the device.
		 */
		expect(finished).toHaveLength(1);
		expect(await outboxRows(second)).toHaveLength(0);
	} finally {
		context.off("requestfinished", record);
		await second.close();
	}
});

/* -- property 9 ------------------------------------------------------------- */

test("property 9 — a reaction set, changed and cleared while offline produces one request", async () => {
	const marker = `react target ${tag()}`;
	// The peer's message, so it arrives with a server identifier — a reaction names one, and
	// the client refuses one locally against a message that has none.
	await sendAs(world.peer.token, world.cid, marker);
	await expect(page.locator("p.body", { hasText: marker })).toHaveCount(1);
	const bubble = bubbleFor(page, marker);

	const reactions: string[] = [];
	const record = (request: { url(): string; method(): string }) => {
		if (REACTION_ROUTE.test(request.url())) reactions.push(request.method());
	};
	context.on("requestfinished", record);

	try {
		await context.setOffline(true);

		await setReaction(bubble, "👍");
		await expect(bubble.locator("span.chip")).toHaveText("👍");
		await setReaction(bubble, "🎉");
		await expect(bubble.locator("span.chip")).toHaveText("🎉");
		await clearReaction(bubble);
		await expect(bubble.locator("span.chip")).toHaveCount(0);

		await context.setOffline(false);

		await expect
			.poll(
				async () =>
					(await outboxRows(page)).filter((row) => row.op === "msg.react")
						.length,
				PEER_POLL,
			)
			.toBe(0);
		await page.waitForTimeout(ABSENCE_WINDOW_MS);

		/*
		 * The coalescing rule is the unique `(client_id, op)` index plus a read-modify-write:
		 * the second and third intents rewrite the payload of the one row the index permits, so
		 * "a set followed by a clear collapses to the clear, with no set ever transmitted". And
		 * the verb is the operation — `DELETE` names no emoji — which is what makes a replayed
		 * clear idempotent where a replayed toggle self-cancels.
		 */
		expect(reactions).toEqual(["DELETE"]);

		const row = (await peerRows()).find((message) => message.body === marker);
		expect(row?.reactions ?? []).toHaveLength(0);
	} finally {
		context.off("requestfinished", record);
	}
});

/* -- property 10 ------------------------------------------------------------ */

test("property 10 — an image chosen in the browser uploads, binds and renders for the peer", async () => {
	const caption = `photo ${tag()}`;

	// The composer's text is the caption: choosing a file prepares it and commits the media
	// send in the same gesture, because there is no staging tray to hold it in.
	await page.getByRole("textbox", { name: "Message" }).fill(caption);
	await page.setInputFiles('.composer input[type="file"]', FIXTURE_IMAGE);

	// A refusal is rendered where the picker is, so asserting its absence is what makes a
	// preparation failure say "the file was refused" instead of "no message ever appeared".
	await expect(page.locator("p.composer-refusal")).toHaveCount(0);
	/*
	 * The upload, the bind and the send are three operations over one queue in strict FIFO
	 * order, so an attachment of kind `image` on the recipient's row means every one of them
	 * completed and the send named an identifier the server had in fact created. `kind` is the
	 * server's, derived from the bytes rather than from anything the client declared — "the
	 * server decides what was uploaded, never the client".
	 */
	await expect
		.poll(
			async () =>
				(await peerRows()).find((message) => message.body === caption)
					?.attachment?.kind ?? null,
			PEER_POLL,
		)
		.toBe("image");

	const attachment = (await peerRows()).find(
		(message) => message.body === caption,
	)?.attachment;
	expect(attachment).toBeTruthy();
	if (!attachment) return;

	/*
	 * The BlurHash is client-computed, and the server refuses an upload without one; it
	 * generates none. A non-empty hash on the recipient's row therefore proves the browser
	 * decoded the file, drew it, read its pixels back and encoded a hash — none of which the
	 * node test environment can prove, because it has no canvas. This is the half of the media
	 * pipeline that only an end-to-end property can reach.
	 */
	expect((attachment.blurhash ?? "").length).toBeGreaterThan(0);

	const width = attachment.width ?? 0;
	const height = attachment.height ?? 0;

	// Bounded, and the fixture is 2400 on its long edge precisely so this is an assertion
	// rather than a tautology.
	expect(Math.max(width, height)).toBeLessThanOrEqual(IMAGE_MAX_EDGE);
	expect(Math.min(width, height)).toBeGreaterThan(0);

	/*
	 * DIMENSIONS CONSISTENT WITH the ORIENTATION HAVING been APPLIED, which is the property
	 * that needed a fixture rather than any image.
	 */
	expect(height).toBeGreaterThan(width);

	// And it renders where the sender is looking. The provisional attachment carries an empty
	// id and paints from the staged bytes; the bound one paints from the server. Either way a
	// picture is on screen, which is the claim.
	await expect(
		bubbleFor(page, caption).locator("figure.bubble-media img"),
	).toBeVisible();
});

test("property 11 — a GIF attached from disk arrives as animated on the peer's server row", async () => {
	const caption = `gif ${tag()}`;

	await page.getByRole("textbox", { name: "Message" }).fill(caption);
	await page.setInputFiles('.composer input[type="file"]', FIXTURE_GIF);

	await expect(page.locator("p.composer-refusal")).toHaveCount(0);

	await expect
		.poll(
			async () =>
				(await peerRows()).find((message) => message.body === caption)
					?.attachment?.kind ?? null,
			PEER_POLL,
		)
		.toBe("image");

	const attachment = (await peerRows()).find(
		(message) => message.body === caption,
	)?.attachment;
	expect(attachment).toBeTruthy();
	if (!attachment) return;

	// The claim this property exists for: the server's byte-level parser walked the container
	// and counted two image descriptors, not merely "this decoded as an image".
	expect(attachment.animated).toBe(true);
	// A file chosen from disk is never frameless — only keyboard-inserted, sticker-shaped
	// content earns that hint; the file picker and the document chip never set it on either
	// client.
	expect(attachment.borderless ?? false).toBe(false);
	// The passthrough branch still produces a BlurHash from frame 0, the ordinary rule.
	expect((attachment.blurhash ?? "").length).toBeGreaterThan(0);

	// And it renders where the sender is looking — the pending bubble already played the raw
	// staged bytes (an ordinary `<img>`), and the bound one plays because it is small enough
	// to auto-fetch.
	await expect(
		bubbleFor(page, caption).locator("figure.bubble-media img"),
	).toBeVisible();
});

/* -- the page, driven the way a person drives it ---------------------------- */

/**
 * Pair this tab, through the typed code and the phone's own authenticated confirmation.
 *
 * The same flow `pairing.spec.ts` asserts as property 1; here it is a precondition rather than
 * a property, so it asserts only enough to fail legibly when the thing that broke is the
 * pairing rather than the send path.
 */
async function pair(target: Page): Promise<void> {
	await target.goto("/");
	const codeElement = target.locator("output.code");
	await expect(codeElement).toBeVisible();
	await confirmPairing(
		world.phone.token,
		(await codeElement.innerText()).trim(),
	);
	await expect(target.locator("nav.chat-list")).toBeVisible();
}

/**
 * Open the seeded DM. There is no router, so which conversation is open is component state and
 * a reload closes it — which is why property 5 calls this again after one.
 */
async function openConversation(target: Page): Promise<void> {
	await target
		.locator("button.row", { hasText: world.peer.displayName })
		.click();
	await expect(target.locator("textarea.composer-input")).toBeVisible();
}

/**
 * Compose and send one message the way the product asks for it: type, then Enter.
 *
 * Waiting for the composer to clear is the synchronisation point and it is the right one —
 * `send()` returns only after the transaction that wrote the message row, the queue row and the
 * conversation bump has committed, and the composer is cleared after that. So a cleared
 * composer means durable, not rendered, which is what the ordering properties need.
 */
async function compose(target: Page, body: string): Promise<void> {
	const input = target.getByRole("textbox", { name: "Message" });
	await input.fill(body);
	await input.press("Enter");
	await expect(input).toHaveValue("");
}

/**
 * One message's bubble. `article.message` is the row; filtering by its text is how a property
 * names the message it composed without knowing any identifier the DOM carries.
 */
function bubbleFor(target: Page, body: string): Locator {
	return target.locator("article.message").filter({ hasText: body });
}

async function openActions(bubble: Locator): Promise<void> {
	await bubble.getByRole("button", { name: "Message actions" }).click();
}

/**
 * Set a reaction through the browser's own text input — the affordance the product ships,
 * rather than a call into the store.
 */
async function setReaction(bubble: Locator, emoji: string): Promise<void> {
	await openActions(bubble);
	await bubble.getByRole("button", { name: "React", exact: true }).click();
	const input = bubble.getByRole("textbox", { name: "Reaction emoji" });
	await input.fill(emoji);
	await input.press("Enter");
	await expect(input).toHaveCount(0);
}

/**
 * Clear it. A verb, not a toggle — which is what makes a replayed clear idempotent where a
 * replayed toggle self-cancels and the user's reaction silently vanishes.
 */
async function clearReaction(bubble: Locator): Promise<void> {
	await openActions(bubble);
	await bubble.getByRole("button", { name: "React", exact: true }).click();
	await bubble.getByRole("button", { name: "Clear", exact: true }).click();
}

/* -- reading the store and the wire ----------------------------------------- */

interface OutboxProjection {
	op: string;
	client_id: string;
	state: string;
}

/** The queue, read out of the browser's own IndexedDB. */
async function outboxRows(target: Page): Promise<OutboxProjection[]> {
	return target.evaluate(
		() =>
			new Promise<OutboxProjection[]>((resolve, reject) => {
				const open = indexedDB.open("skein");
				open.onerror = () => reject(open.error);
				open.onsuccess = () => {
					const database = open.result;
					if (!database.objectStoreNames.contains("outbox")) {
						database.close();
						reject(new Error("the skein database has no outbox store"));
						return;
					}
					const request = database
						.transaction("outbox", "readonly")
						.objectStore("outbox")
						.getAll();
					request.onerror = () => reject(request.error);
					request.onsuccess = () => {
						resolve(
							(request.result as OutboxProjection[]).map((row) => ({
								op: row.op,
								client_id: row.client_id,
								state: row.state,
								...({
									attempts: (row as unknown as Record<string, unknown>)
										.attempts,
									next: (row as unknown as Record<string, unknown>)
										.next_attempt_at,
									err: (row as unknown as Record<string, unknown>).last_error,
								} as object),
							})),
						);
						database.close();
					};
				};
			}),
	);
}

/** The conversation as the peer's device receives it. */
function peerRows(): Promise<PeerMessage[]> {
	return peerMessages(world.peer.token, world.cid);
}

/**
 * The peer's rows for a set of bodies. Exact equality rather than a substring match, so one
 * property's messages can never be counted by another's.
 */
async function peerBodies(...bodies: string[]): Promise<PeerMessage[]> {
	const rows = await peerRows();
	return rows.filter((row) => bodies.includes(row.body ?? ""));
}

/**
 * The compose-time identifier off an observed request body.
 *
 * The envelope names it `id` and the server maps `id` to `client_id` when the field is absent
 * — one codec for the REST carrier and the socket carrier, which is why the request does not
 * spell it the way the column does.
 */
function clientIdOf(postData: string | undefined): string {
	if (!postData) throw new Error("a send request carried no body");
	const identifier = (JSON.parse(postData) as { id?: string }).id;
	if (!identifier) throw new Error(`a send request carried no id: ${postData}`);
	return identifier;
}

/**
 * A per-test tag, so bodies are unique across a run and across runs — the conversation is
 * fresh per run, but a property that matched another's message would be a false pass.
 */
function tag(): string {
	return `${Date.now().toString(36)}${Math.floor(Math.random() * 1296)
		.toString(36)
		.padStart(2, "0")}`;
}
