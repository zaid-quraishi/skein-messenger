import { expect, type Page, test } from "@playwright/test";
import {
	confirmPairing,
	openRequestFrom,
	peerMessages,
	type Seeded,
	seed,
} from "./fixture";

/**
 * Property 16.
 *
 * `pairing.spec.ts` holds 1-4, `sending.spec.ts` 5-10, `settings.spec.ts` 11,
 * `chat-info.spec.ts` 12, 13 and 15, `status.spec.ts` 14. A number here is an identity rather
 * than a position, so this is the next one free.
 */

const SERVER_POLL = { intervals: [500, 1_000, 2_000], timeout: 20_000 };

let page: Page;
let world: Seeded;

test.beforeAll(async ({ browser }) => {
	world = await seed();
	page = await browser.newPage();

	/*
	 * The notifier posts only when the device-local preference is on AND the browser has
	 * granted permission, and a Playwright page has neither.
	 */
	await page.addInitScript(() => {
		globalThis.localStorage.setItem(
			"skein.notify",
			JSON.stringify({ enabled: true, pausedUntil: null }),
		);
		/** The `tag` of every notification posted — the client tags each with its conversation. */
		const tags: string[] = [];
		class Stub {
			static permission = "granted";
			static requestPermission() {
				return Promise.resolve("granted");
			}
			onclick: (() => void) | null = null;
			constructor(_title: string, options?: { tag?: string }) {
				tags.push(options?.tag ?? "");
			}
			close() {}
		}
		Object.defineProperty(globalThis, "Notification", {
			value: Stub,
			writable: true,
			configurable: true,
		});
		Object.defineProperty(globalThis, "__skeinNotified", {
			get: () => [...tags],
			configurable: true,
		});
	});

	await pair(page);
});

test.afterAll(async () => {
	await page?.close();
});

test("property 16 — a stranger's first message arrives as a request, silently, and becomes a conversation only when accepted", async () => {
	const { stranger, cid } = await openRequestFrom(world.phone);

	/*
	 * The Requests row is drawn only when something waits in it, so its mere presence is the
	 * assertion; the count says the stranger landed there and not somewhere else.
	 */
	const requestsRow = page.locator(".requests-row");
	await expect(requestsRow).toBeVisible({ timeout: 20_000 });
	await expect(requestsRow).toContainText("1");

	/*
	 * AND IT IS NOT IN THE LIST. `partition()` sends a request to exactly one of three
	 * destinations, so asserting its absence here is what says "held apart" rather than "shown
	 * twice".
	 */
	await expect(
		page.locator("nav.chat-list").getByText(stranger.displayName),
	).toHaveCount(0);

	/*
	 * NOTHING was ANNOUNCED, and the decision was genuinely reached. The preference is on and
	 * the stub reports `granted`, so the only thing standing between this frame and a
	 * notification is `shouldNotify`'s `requests` arm. The stranger's conversation is not the
	 * open one, so the visible-tab rule does not apply and cannot be the reason for the zero.
	 */
	/* Counted for the stranger'S conversation, not across the page. */
	const announced = await page.evaluate(
		() => (globalThis as { __skeinNotified?: string[] }).__skeinNotified ?? [],
	);
	expect(announced.filter((tag) => tag === cid)).toEqual([]);

	/* Opening it shows the banner, and the composer is bare: no attach row, no call. */
	await requestsRow.click();
	await page.getByText(stranger.displayName).first().click();
	await expect(page.locator(".request-banner")).toBeVisible();
	await expect(page.locator("button.attach")).toHaveCount(0);

	/*
	 * ACCEPT MOVES IT — and the proof is the SERVER's, not the banner's. The banner clears
	 * from the conversation row's next delta rather than a local patch, so reading the message
	 * back as the stranger says the conversation is now an ordinary one from both ends.
	 */
	await page.getByRole("button", { name: "Accept", exact: true }).click();
	await expect(page.locator(".request-banner")).toHaveCount(0);
	await expect(page.locator(".requests-row")).toHaveCount(0);

	await expect
		.poll(async () => {
			const rows = await peerMessages(stranger.token, cid);
			return rows.length;
		}, SERVER_POLL)
		.toBeGreaterThan(0);

	/* The composer is a composer again — the attach row returns with acceptance. */
	await expect(page.locator("textarea.composer-input")).toBeVisible();
	await expect(page.locator("button.attach").first()).toBeVisible();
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
