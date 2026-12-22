import { expect, type Page, test } from "@playwright/test";
import {
	apiRaw,
	confirmPairing,
	listDevices,
	revokeDevice,
	type Seeded,
	seed,
	sendAs,
} from "./fixture";

/**
 * The four properties.
 *
 * Each is a property that would ACTUALLY BREAK, which is the only reason it is here.
 */
test.describe.configure({ mode: "serial" });

let page: Page;
let world: Seeded;

test.beforeAll(async ({ browser }) => {
	world = await seed({ phoneVia: "http" });
	page = await browser.newPage();
});

test.afterAll(async () => {
	await page?.close();
});

/**
 * The credential the browser is holding, read from where `store/session.ts` puts it. Used to
 * prove the session is authenticated by USING it, rather than by observing that a screen
 * rendered.
 */
async function heldToken(): Promise<string | null> {
	return page.evaluate(() => {
		const raw = globalThis.localStorage.getItem("skein.session");
		if (!raw) return null;
		return (JSON.parse(raw) as { token?: string }).token ?? null;
	});
}

test("property 1 — a pairing completes", async () => {
	await page.goto("/");

	const codeElement = page.locator("output.code");
	await expect(codeElement).toBeVisible();
	const code = (await codeElement.innerText()).trim();

	// Crockford Base32, eight characters (the migration's docblock owns the arithmetic). A
	// shape assertion rather than a value one: it is what makes a failure here say "the code
	// is wrong" instead of "the confirm was refused".
	expect(code).toMatch(/^[0-9A-HJKMNP-TV-Z]{8}$/);

	// The secret is never displayed, and the QR carries the bare code and nothing else. Both
	// are asserted properly in `test/pairing.test.tsx`; what this checks is that the rendered
	// page does not leak it, which is a different question from what the component returns.
	expect(await page.content()).not.toContain("secret");

	// The phone confirms, through the authenticated route, with its own credential.
	await confirmPairing(world.phone.token, code);

	// The client is polling `GET /link` at a two-second cadence, so the paired surface appears
	// on its own — nothing here reloads or clicks.
	await expect(page.locator("nav.chat-list")).toBeVisible();

	/*
	 * "An authenticated session results" — proved by USING the credential rather than by
	 * inferring it from a rendered screen. A browser that painted a chat list from a stale
	 * store while holding a dead token would pass the visual assertion and fail this one.
	 */
	const token = await heldToken();
	expect(token).toBeTruthy();
	const probe = await apiRaw("GET", "/conversations", {
		token: token as string,
	});
	expect(probe.status).toBe(200);

	// And the device is a first-class device on the account, on the same list Settings >
	// Devices renders and `DELETE /devices/{id}` acts on.
	const devices = await listDevices(world.phone.token);
	expect(devices.filter((d) => d.platform === "web")).toHaveLength(1);
});

test("property 2 — server truth renders", async () => {
	/*
	 * These three messages were sent BEFORE the browser existed as a device, so no frame was
	 * ever broadcast to it and they can only have arrived through the sync delta. Property 2
	 * is therefore the sync loop's assertion and property 3 is the socket's, which is why they
	 * are separate properties rather than one.
	 */
	const row = page.locator("button.row", { hasText: world.peer.displayName });
	await expect(row).toBeVisible();
	await row.click();

	/*
	 * In `seq` order, asserted as a SEQUENCE rather than as three independent presence checks.
	 * The whole content of the property is the ordering: three `toBeVisible()` calls would
	 * pass against a client that rendered them backwards.
	 */
	await expect(page.locator("p.body")).toHaveText(world.seeded);
});

test("property 3 — live arrives, without a reload", async () => {
	const live = `live arrival ${Date.now()}`;

	/*
	 * The one ASSERTION that PROVES four THINGS AT once — the socket connected, the channel
	 * authorised through `POST /api/v1/broadcasting/auth`, the envelope parsed, and the frame
	 * merged into the same store the sync loop writes.
	 */
	await sendAs(world.peer.token, world.cid, live);

	await expect(page.locator("p.body")).toHaveText([...world.seeded, live]);
});

test("property 4 — revocation closes the session", async () => {
	const web = (await listDevices(world.phone.token)).find(
		(d) => d.platform === "web",
	);
	expect(web).toBeDefined();

	await revokeDevice(world.phone.token, (web as { id: number | string }).id);

	// The unpaired state returns without the user acting.
	await expect(page.locator("output.code")).toBeVisible();
	await expect(page.locator("nav.chat-list")).toHaveCount(0);

	// The credential is gone.
	expect(await heldToken()).toBeNull();

	await expect
		.poll(async () =>
			page.evaluate(async () =>
				(await indexedDB.databases()).some((d) => d.name === "skein"),
			),
		)
		.toBe(false);
});
