import { expect, type Page, test } from "@playwright/test";
import {
	confirmPairing,
	conversationRow,
	conversationsOf,
	peerMessages,
	type Seeded,
	seed,
} from "./fixture";

/**
 * Property 17.
 *
 * `pairing.spec.ts` holds 1-4, `sending.spec.ts` 5-10, `settings.spec.ts` 11,
 * `chat-info.spec.ts` 12, 13 and 15, `status.spec.ts` 14, `safety.spec.ts` 16. A number here is
 * an identity rather than a position, so this is the next one free.
 *
 * The unit suite drives {@link saveDraft}/{@link pushDraft} and `DraftSync.decide` directly, so
 * it proves the RULES: newer wins, never under your fingers, a send clears. What it cannot
 * prove is that the rules are ever reached — every one of those tests calls the module by hand.
 */

/**
 * The push is debounced by `DRAFT_PUSH_MS` (1.5 s) and then has a request to make, so the
 * first poll interval is longer than the debounce: polling sooner only measures the debounce.
 */
const SERVER_POLL = { intervals: [2_000, 1_000, 2_000], timeout: 20_000 };

const DRAFT = "half a sentence I have not decided to send";

let page: Page;
let world: Seeded;

test.beforeAll(async ({ browser }) => {
	world = await seed();
	page = await browser.newPage();
	await pair(page);
});

test.afterAll(async () => {
	await page?.close();
});

test("property 17 — a draft typed in the browser reaches the other device, and sending it takes it back", async () => {
	await page.locator("button.row", { hasText: world.peer.displayName }).click();
	const input = page.getByRole("textbox", { name: "Message" });
	await expect(input).toBeVisible();

	/*
	 * TYPE, DO NOT SEND. `fill` is the wrong tool here — it sets the value in one shot, and
	 * what the debounce is watching is keystrokes. `pressSequentially` is what a user's thumbs
	 * are.
	 */
	await input.pressSequentially(DRAFT, { delay: 20 });

	/*
	 * Read as the phone, from the phone's own endpoint, so this fails if the PUT never fires,
	 * if the column is written but not serialised, or if the serialiser hands the draft to the
	 * wrong participant's row.
	 */
	await expect
		.poll(async () => {
			const row = conversationRow(
				await conversationsOf(world.phone.token),
				world.cid,
			);
			return row?.draft ?? null;
		}, SERVER_POLL)
		.toBe(DRAFT);

	/*
	 * AND IT CARRIES ITS STAMP. The stamp is the whole tie-break: a draft served without one
	 * is a draft the receiving device cannot compare against its own, so `DraftSync.decide`
	 * would have to either always take it or always refuse it. Asserting only the text would
	 * pass against exactly that.
	 */
	const stamped = conversationRow(
		await conversationsOf(world.phone.token),
		world.cid,
	);
	expect(stamped?.draft_updated_at).toBeTruthy();

	/*
	 * SENDING TAKES IT BACK. A draft that outlived its own send is the worst failure this
	 * feature has: the phone would show the sentence as unfinished business forever, next to
	 * the message that says it was finished.
	 *
	 * The send is confirmed from the PEER's side first, so the clear is asserted against a
	 * message that demonstrably left — otherwise an empty composer and an absent draft could
	 * both be explained by a send that never happened.
	 */
	await input.press("Enter");
	await expect(input).toHaveValue("");

	await expect
		.poll(async () => {
			const rows = await peerMessages(world.peer.token, world.cid);
			return rows.filter((row) => row.body === DRAFT).length;
		}, SERVER_POLL)
		.toBe(1);

	/*
	 * The server omits both keys when there is no draft, so absence and an explicit null are
	 * the same answer and the property accepts either — pinning one would be pinning a wire
	 * detail the change deliberately left to the "absent when false" rule.
	 */
	await expect
		.poll(async () => {
			const row = conversationRow(
				await conversationsOf(world.phone.token),
				world.cid,
			);
			return row?.draft ?? null;
		}, SERVER_POLL)
		.toBeNull();
});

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
