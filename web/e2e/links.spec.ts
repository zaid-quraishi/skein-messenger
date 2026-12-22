import { expect, type Locator, type Page, test } from "@playwright/test";
import { confirmPairing, type Seeded, seed, sendAs } from "./fixture";

/** A link in a message is never under a control. */

const SHORT = "https://example.com/a";
const LONG = "https://en.wikipedia.org/wiki/Palolem_Beach";

let page: Page;
let world: Seeded;

test.beforeAll(async ({ browser }) => {
	world = await seed();
	// The peer's short link, one line; and the reader's own longer one, in the sent bubble.
	await sendAs(world.peer.token, world.cid, SHORT);
	await sendAs(world.phone.token, world.cid, `see ${LONG}`);

	page = await browser.newPage();
	// The opened tab is answered locally, so the proof does not depend on the internet.
	await page
		.context()
		.route(/^https:\/\/(example\.com|en\.wikipedia\.org)\//, (route) =>
			route.fulfill({ status: 200, contentType: "text/html", body: "opened" }),
		);
	await page.goto("/");
	const code = page.locator("output.code");
	await expect(code).toBeVisible();
	await confirmPairing(world.phone.token, (await code.innerText()).trim());
	await expect(page.locator("nav.chat-list")).toBeVisible();
	await page.locator("button.row", { hasText: world.peer.displayName }).click();
	await expect(page.locator("textarea.composer-input")).toBeVisible();
});

test.afterAll(async () => {
	await page?.close();
});

function linkTo(href: string): Locator {
	return page.locator(`article.message a:not(.preview)[href="${href}"]`);
}

/**
 * What is under the pointer at five points along the link, with the pointer ON the link (so
 * anything revealed by hovering the bubble is revealed). Each answer is "link" when the
 * topmost element there is the link or inside it, and the covering element's text otherwise.
 */
async function underPointer(link: Locator): Promise<string[]> {
	await link.scrollIntoViewIfNeeded();
	const box = await link.boundingBox();
	if (!box) throw new Error("the link has no box");
	await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
	await page.waitForTimeout(300); // the reveal's opacity transition
	return link.evaluate(
		(anchor, points) => {
			const rect = anchor.getBoundingClientRect();
			return points.map((fraction) => {
				const hit = document.elementFromPoint(
					rect.left + rect.width * fraction,
					rect.top + rect.height / 2,
				);
				return hit && anchor.contains(hit)
					? "link"
					: `${hit?.tagName} "${hit?.textContent?.trim().slice(0, 20)}"`;
			});
		},
		[0.05, 0.25, 0.5, 0.75, 0.95],
	);
}

test("no control covers a link in either bubble while the pointer is on it", async () => {
	await expect(linkTo(SHORT)).toBeVisible();
	await expect(linkTo(LONG)).toBeVisible();

	expect(await underPointer(linkTo(SHORT))).toEqual(Array(5).fill("link"));
	expect(await underPointer(linkTo(LONG))).toEqual(Array(5).fill("link"));
});

test("clicking a short link opens it in a new tab, with no opener, and pins nothing", async () => {
	const pins: string[] = [];
	page.on("request", (request) => {
		if (/\/messages\/[^/]+\/pin$/.test(request.url())) pins.push(request.url());
	});
	const link = linkTo(SHORT);
	await link.scrollIntoViewIfNeeded();
	const box = await link.boundingBox();
	if (!box) throw new Error("the link has no box");

	const [opened] = await Promise.all([
		page.context().waitForEvent("page", { timeout: 10_000 }),
		page.mouse.click(box.x + box.width / 2, box.y + box.height / 2),
	]);
	await opened.waitForURL(SHORT);
	expect(await opened.evaluate(() => window.opener)).toBeNull();
	await opened.close();

	await page.waitForTimeout(500);
	expect(pins).toEqual([]);
	await expect(
		page
			.locator("article.message", { hasText: SHORT })
			.getByRole("img", { name: "Pinned" }),
	).toHaveCount(0);
});

test("Reply from the message menu leaves the cursor in the composer", async () => {
	/*
	 * The actions moved behind the `⋯` beside the bubble, and choosing from a menu hands focus
	 * back to its button — except for an action that goes somewhere itself. Reply goes to the
	 * composer, so the reader can type at once.
	 */
	const bubble = page.locator("article.message", { hasText: SHORT });
	await bubble.hover();
	await bubble.getByRole("button", { name: "Message actions" }).click();
	await bubble.getByRole("button", { name: "Reply", exact: true }).click();

	await expect(page.locator("textarea.composer-input")).toBeFocused();
	await expect(bubble.getByRole("button", { name: "Pin" })).toHaveCount(0);
});
