import { expect, type Page, test } from "@playwright/test";
import {
	apiRaw,
	confirmPairing,
	listDevices,
	readReceiptsOf,
	type Seeded,
	seed,
	setReadReceiptsAs,
} from "./fixture";

/**
 * The settings property.
 *
 * `pairing.spec.ts` holds properties 1-4 and `sending.spec.ts` holds 5-10.
 */
test.describe.configure({ mode: "serial" });

/**
 * The two reads that go to the server after the browser has changed something.
 *
 * Polled rather than read once: the browser's write and this gate's read are two independent
 * clients of one API, and the assertion is about what the server ended up holding rather than
 * about which of the two got there first. Short intervals because both requests are local and
 * neither is behind a queue — nothing here waits on a worker.
 */
const SERVER_POLL = { intervals: [200, 500, 1_000], timeout: 15_000 };

let page: Page;
let world: Seeded;

test.beforeAll(async ({ browser }) => {
	world = await seed();
	page = await browser.newPage();
});

test.afterAll(async () => {
	await page?.close();
});

/**
 * The credential the tab is holding, from where `store/session.ts` puts it —
 * `pairing.spec.ts`'s reader, for its reason: a session is proved dead by USING its token, not
 * by observing that a screen changed.
 */
async function heldToken(): Promise<string | null> {
	return page.evaluate(() => {
		const raw = globalThis.localStorage.getItem("skein.session");
		if (!raw) return null;
		return (JSON.parse(raw) as { token?: string }).token ?? null;
	});
}

test("property 11 — a setting flipped in the browser is what the server holds, and signing out ends the session", async () => {
	const before = await readReceiptsOf(world.phone.token);
	await setReadReceiptsAs(world.phone.token, !before);

	await pair(page);

	await page.locator("button.settings-entry").click();
	await page.getByRole("button", { name: "Privacy", exact: true }).click();

	const receipts = page.getByRole("checkbox", { name: "Read receipts" });

	/*
	 * Enabled means the read answered: the control is disabled until it does, because a switch
	 * drawn before its value is known is a switch showing a guess. So this line is the
	 * synchronisation point and the next line is the assertion.
	 */
	await expect(receipts).toBeEnabled();
	await expect(receipts).toBeChecked({ checked: !before });

	// And back the other way, from the browser this time.
	await receipts.click();

	/*
	 * Two assertions about the flip, and the second is the one worth having: a refused write
	 * reverts the switch and raises the refusal, so the switch sitting at the new value with
	 * NO `.settings-error` beside it is the difference between "the write landed" and "the
	 * write was refused and put the switch back so quickly nothing noticed".
	 */
	await expect(receipts).toBeChecked({ checked: before });
	await expect(page.locator(".settings-error")).toHaveCount(0);

	/*
	 * The claim, read as the PHONE. A browser reading its own write back proves only that it
	 * decoded a response.
	 */
	await expect
		.poll(() => readReceiptsOf(world.phone.token), SERVER_POLL)
		.toBe(before);

	/* -- and out ------------------------------------------------------------ */

	// Back to the hub. `.settings-back` rather than the pane's own back: a sub-page's back is
	// a move WITHIN the pane and is the control at every width.
	await page.locator("button.settings-back").click();

	// Captured before the sign-out, because afterwards there is nothing to read it from —
	// which is itself half of what is being asserted.
	const token = await heldToken();
	expect(token).toBeTruthy();

	const signOut = page.getByRole("button", { name: "Sign out", exact: true });
	await signOut.click();
	// The confirmation is a block ON THE PAGE, not a `window.confirm`: this client draws no
	// browser dialogs, so it is a locator rather than a dialog handler.
	await expect(page.locator(".settings-confirm")).toBeVisible();
	await signOut.click();

	// The pairing screen returns with nothing reloading and nobody acting — the same
	// `endSession()` a `conn.close` frame runs, reached from the button instead.
	await expect(page.locator("output.code")).toBeVisible();
	await expect(page.locator("nav.chat-list")).toHaveCount(0);
	expect(await heldToken()).toBeNull();

	/* The token is dead ON the SERVER. */
	const probe = await apiRaw("GET", "/conversations", {
		token: token as string,
	});
	expect(probe.status).toBe(401);

	await expect
		.poll(
			async () =>
				(await listDevices(world.phone.token)).filter(
					(device) => device.platform === "web",
				).length,
			SERVER_POLL,
		)
		.toBe(0);
});

/**
 * Pair this tab through the typed code and the phone's authenticated confirmation —
 * `sending.spec.ts`'s helper and its reasoning: property 1 asserts this flow, so here it is a
 * precondition that asserts only enough to fail legibly when the pairing is what broke.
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
