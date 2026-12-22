import { expect, type Page, test } from "@playwright/test";
import {
	confirmPairing,
	type Seeded,
	seed,
	storiesFrom,
	storiesOf,
} from "./fixture";

/**
 * The status property — the fourteenth.
 *
 * `pairing.spec.ts` holds 1-4, `sending.spec.ts` 5-10, `settings.spec.ts` 11 and
 * `chat-info.spec.ts` 12, 13 and 15 — the last of which was written after this one, so the
 * numbers ascend across the suite rather than down this list. This is the first property that
 * drives a surface which touches two browsers, and it has to: the whole claim is a round trip
 * between two people.
 */
test.describe.configure({ mode: "serial" });

/**
 * The browser's write and this gate's read are two independent clients of one API, so what the
 * server ended up holding is polled rather than read once — `settings.spec.ts`'s constant and
 * its reasoning.
 */
const SERVER_POLL = { intervals: [200, 500, 1_000], timeout: 15_000 };

const PALETTE = 7;

const BODY = "posted from the browser";

let poster: Page;
let reader: Page;
let world: Seeded;

test.beforeAll(async ({ browser }) => {
	world = await seed();
	// Two contexts rather than two pages of one, because each holds its own credential in its
	// own `localStorage` — one context would have the second pairing overwrite the first.
	poster = await (await browser.newContext()).newPage();
	reader = await (await browser.newContext()).newPage();
});

test.afterAll(async () => {
	await poster?.close();
	await reader?.close();
});

test("property 14 — a status posted in one browser is seen, viewed and counted in the other", async () => {
	await pair(poster, world.phone.token);

	/* -- post ---------------------------------------------------------------- */

	// The strip's first cell is My status, and with nothing posted it IS the composer's door —
	// there is no other way in, which is the affordance being exercised.
	await poster.locator("button.status-cell").first().click();
	await expect(poster.locator(".status-compose")).toBeVisible();

	await poster.getByRole("textbox", { name: "Type a status" }).fill(BODY);
	await poster
		.getByRole("button", { name: `Colour ${PALETTE + 1}`, exact: true })
		.click();
	await poster.locator("button.status-post").click();

	// The sheet closes on success and stays open on failure with the draft intact, so its
	// disappearance is the browser's own claim that the post landed.
	await expect(poster.locator(".status-compose")).toHaveCount(0);

	/* The claim, read as the PEER. */
	await expect
		.poll(
			async () =>
				storiesFrom(await storiesOf(world.peer.token), world.phone.userId).map(
					(story) => `${story.kind}:${story.body}:${story.palette}`,
				),
			SERVER_POLL,
		)
		.toEqual([`text:${BODY}:${PALETTE}`]);

	/* -- and viewed from the other browser ----------------------------------- */

	await pair(reader, world.peer.token);

	// The poster's ring — the second cell, since My status is always first. Its presence is
	// already an assertion: the reader's snapshot has the story in it.
	const ring = reader.locator("button.status-cell").nth(1);
	await expect(ring).toBeVisible();
	await expect(ring.locator(".status-ring-unviewed")).toHaveCount(1);
	await ring.click();

	await expect(reader.locator(".status-viewer")).toBeVisible();
	// The story itself, not merely the overlay: a viewer that opened on nothing would satisfy
	// the line above.
	await expect(reader.locator(".status-text")).toHaveText(BODY);

	/*
	 * The overlay covers the VIEWPORT.
	 *
	 * It declares `aria-modal="true"`, which instructs assistive technology that everything
	 * outside it does not exist. A backdrop that stopped at the chat list's right edge made
	 * that a lie in the direction that matters: a sighted reader could click a conversation row
	 * and change the app underneath an open dialog, while a screen-reader user could not reach
	 * the same row at all.
	 */
	const overlay = await reader.locator(".status-viewer").boundingBox();
	const viewport = reader.viewportSize();
	expect(overlay?.x).toBe(0);
	expect(overlay?.width).toBe(viewport?.width);

	/* The view, on the wire, from both ends. */
	await expect
		.poll(
			async () =>
				storiesFrom(await storiesOf(world.peer.token), world.phone.userId)[0]
					?.viewed,
			SERVER_POLL,
		)
		.toBe(true);

	await expect
		.poll(
			async () => (await storiesOf(world.phone.token)).mine?.[0]?.view_count,
			SERVER_POLL,
		)
		.toBe(1);
});

test("the strip is still there when the chat list is taller than the window", async () => {
	/*
	 * Not a property — a layout regression guard, and it earns a real browser because a layout
	 * engine is the only thing that can answer it.
	 */
	// The viewer property 14 left open closes ITSELF: one story, five seconds, and a
	// single-story reel has nowhere to advance to. Waiting for that here costs nothing and
	// asserts the clock re-arms and terminates in a real browser, which
	// `status-viewer.test.tsx` can only assert against fake timers.
	await expect(reader.locator(".status-viewer")).toHaveCount(0);

	const strip = reader.locator(".status-strip");
	const heightOf = () =>
		strip.evaluate((node) => node.getBoundingClientRect().height);

	const roomy = await heightOf();
	expect(roomy).toBeGreaterThan(40);

	const viewport = reader.viewportSize();
	await reader.setViewportSize({ width: viewport?.width ?? 1280, height: 150 });
	// The list now overflows several times over. The strip keeps its size, because it is not a
	// shrinkable flex item.
	expect(await heightOf()).toBe(roomy);

	await reader.setViewportSize({
		width: viewport?.width ?? 1280,
		height: viewport?.height ?? 720,
	});
});

/**
 * Pair one tab through the typed code and the named account's authenticated confirmation —
 * `sending.spec.ts`'s helper, generalised over the token because this property pairs twice.
 */
async function pair(target: Page, token: string): Promise<void> {
	await target.goto("/");
	const codeElement = target.locator("output.code");
	await expect(codeElement).toBeVisible();
	await confirmPairing(token, (await codeElement.innerText()).trim());
	await expect(target.locator("nav.chat-list")).toBeVisible();
}
