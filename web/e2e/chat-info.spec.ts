import { expect, type Page, test } from "@playwright/test";
import {
	confirmPairing,
	createGroup,
	mintInvite,
	participantsOf,
	peerMessages,
	type Seeded,
	seed,
	trySendAs,
} from "./fixture";

/**
 * The three properties in this file.
 *
 * `pairing.spec.ts` holds properties 1-4, `sending.spec.ts` 5-10, `settings.spec.ts` 11 and
 * `status.spec.ts` 14. These are the twelfth, thirteenth and fifteenth — a number is an
 * identity here rather than a position, so 15 is the next one free and not a renumbering of 14.
 */
test.describe.configure({ mode: "serial" });

/**
 * How long a read made as another account is polled for.
 *
 * Wider than `settings.spec.ts`'s, and the reason is the client-error budget rather than
 * politeness: `ThrottleClientErrors` revokes a device after sixty 4xx answers, and property 12
 * asserts a refusal — so a poll that hammered the send route would spend a real budget on the
 * fixture's own impatience. Everything polled here is a single local request behind no queue.
 */
const SERVER_POLL = { intervals: [500, 1_000, 2_000], timeout: 20_000 };

let page: Page;
let world: Seeded;

/**
 * The group the browser ADMINISTERS. Made by the phone, which is the same account the browser
 * pairs into, so the browser inherits the creator's admin role — a role is the account's.
 */
let administered: string;
const ADMINISTERED_TITLE = `Gate Admin Group ${stamp()}`;

/**
 * The group the browser JOINS. Made by the PEER and containing only the peer, because a join
 * is only a join for an account that is not already a member.
 */
let joinable: string;
const JOINABLE_TITLE = `Gate Invite Group ${stamp()}`;
let inviteCode: string;

test.beforeAll(async ({ browser }) => {
	world = await seed();

	administered = await createGroup(world.phone.token, ADMINISTERED_TITLE, [
		world.peer.username,
	]);
	joinable = await createGroup(world.peer.token, JOINABLE_TITLE, []);
	inviteCode = await mintInvite(world.peer.token, joinable);

	page = await browser.newPage();
	await pair(page);
});

test.afterAll(async () => {
	await page?.close();
});

/* -- property 12 ------------------------------------------------------------ */

test("property 12 — a permission an admin sets in the browser is the rule the server applies to another member", async () => {
	/*
	 * THE BASELINE, and it is not ceremony. Without it the refusal below would pass just as
	 * well against a group the peer had never been able to send to — a seeding mistake, a
	 * membership that did not take, a `usernames` resolution that silently dropped them — and
	 * the property would be asserting that a stranger cannot post rather than that an admin
	 * turned something off.
	 */
	/*
	 * `toMatchObject` rather than `toEqual` at all three of this property's sends: the answer
	 * also carries the server's raw body, which `sendAs` throws with and which no assertion
	 * here can spell. The two fields named ARE matched exactly, `null` included.
	 */
	expect(
		await trySendAs(world.peer.token, administered, `before ${stamp()}`),
	).toMatchObject({ status: 201, refusal: null });

	await openInfo(ADMINISTERED_TITLE);

	const canSend = page.getByRole("checkbox", { name: "Send messages" });
	await expect(canSend).toBeChecked();

	/*
	 * `click()` rather than `uncheck()`, and the difference is a property rather than a
	 * workaround. `uncheck()` verifies the box moved the instant the click returns; this is a
	 * CONTROLLED input whose `checked` comes from the store, so React restores it to the
	 * stored value for exactly as long as the request is in flight and the box moves when the
	 * answer lands. Asserting on the settled state below is therefore both what a person sees
	 * and the only assertion that can distinguish "the write landed" from "the click was
	 * registered".
	 */
	await canSend.click();

	/*
	 * Two on-screen assertions, and the SECOND is the synchronisation point the line after
	 * them depends on. The pane writes the confirmed value to the store in the `after` of a
	 * call it has already awaited, so a switch sitting at `false` means the `204` has been
	 * received — which is what makes the server read below exact rather than a poll.
	 *
	 * And no refusal line: a refused write would leave the switch where it started with
	 * `.settings-error` beside it, which is a different failure from a write that never
	 * happened and only one of the two is visible on the wire.
	 */
	await expect(canSend).not.toBeChecked();
	await expect(page.locator(".settings-error")).toHaveCount(0);

	/*
	 * The claim, made with the other account's credential against the send path.
	 *
	 * `admins_only` rather than merely 422: an announcement group's refusal is a
	 * `validation_failed` like every other one, and `SendMessage` raises this token from the
	 * one zero-rows cause it does NOT fold into the indistinguishable 404 — so the token is
	 * what says "this member was refused because the group is announcement-only" instead of
	 * "something about this request was wrong".
	 */
	expect(
		await trySendAs(world.peer.token, administered, `refused ${stamp()}`),
	).toMatchObject({ status: 422, refusal: "admins_only" });

	/*
	 * The return trip is a property rather than a courtesy. The switch is a CONTROLLED input
	 * reading the stored `members_can_send`, and this client syncs on edges rather than on a
	 * timer — so with nothing written locally React restores the box to the stored `true`
	 * after the change event, and this second press would send `false` a second time. The
	 * admin would be unable to reopen the group from the surface that closed it, and the pane
	 * would read "All members" over a group where only admins can post.
	 * `test/chat-info.test.tsx` pins the same defect in milliseconds; this line is what proves
	 * the fix against the real server.
	 */
	await canSend.click();
	await expect(canSend).toBeChecked();
	await expect(page.locator(".settings-error")).toHaveCount(0);

	expect(
		await trySendAs(world.peer.token, administered, `allowed ${stamp()}`),
	).toMatchObject({ status: 201, refusal: null });
});

/* -- property 13 ------------------------------------------------------------ */

test("property 13 — the browser boots at an invite link, previews the group, and joins only when told to", async () => {
	// Nobody but its maker, before the browser has seen the link.
	expect(await participantsOf(world.peer.token, joinable)).toHaveLength(1);

	await page.goto(`/app/join/${inviteCode}`);

	/*
	 * `captureBootPath()` reads `location.pathname` once and `history.replaceState`s to `/app`
	 * before `install()`, before a store opens and before React renders, so the code is in
	 * memory only: a reload does not re-trigger it and the tab carries no history entry naming
	 * it.
	 */
	await expect
		.poll(() => page.evaluate(() => globalThis.location.pathname))
		.toBe("/app");

	/*
	 * THE PREVIEW NAMES THE GROUP, AND NOTHING HAS HAPPENED YET — the two halves of "a code
	 * that arrived from a link is non-actionable on its own". A one-step join would put a
	 * reader into a room of strangers because they opened a link; the roster read below is
	 * what says this client does not.
	 */
	await expect(page.getByText(JOINABLE_TITLE)).toBeVisible();
	expect(await participantsOf(world.peer.token, joinable)).toHaveLength(1);

	await page.getByRole("button", { name: "Join group", exact: true }).click();

	/*
	 * The reader lands IN the conversation rather than back on the list: the join's answer
	 * carries the conversation and the profiles it names, and the pane writes both to the
	 * store before handing over — so the composer below is rendering a group the store learned
	 * from the join itself, with no delta in between.
	 */
	await expect(page.locator("textarea.composer-input")).toBeVisible();
	await expect(
		page.locator("button.row", { hasText: JOINABLE_TITLE }),
	).toBeVisible();

	/*
	 * AND the ACCOUNT IS A member, read as the group's own admin — the same shape as property
	 * 11's "read it back as the phone". A browser confirming its own join would only be
	 * confirming that it decoded a response.
	 */
	await expect
		.poll(
			async () =>
				(await participantsOf(world.peer.token, joinable)).map((row) =>
					String(row.user_id),
				),
			SERVER_POLL,
		)
		.toContain(world.phone.userId);
});

/* -- property 15 ------------------------------------------------------------ */

test("property 15 — the browser boots at a profile link, previews the person, and opens a chat only when told to", async () => {
	await page.goto(`/app/u/${world.peer.username}`);

	/*
	 * The URL IS ALREADY gone, on the allowlist's other entry — the assertion property 13 makes
	 * about `/app/join/<code>`, made here about `/app/u/<handle>` because `captureBootPath()`
	 * treats the two as one branch and a claim about one arm is not a claim about the other.
	 * `bootPath()` reads `location.pathname` once and `history.replaceState`s to `/app` before
	 * `install()`, before a store opens and before React renders, so the handle is in memory
	 * only: a reload lands on a plain `/app` with nothing pending, and the tab carries no
	 * history entry naming the person the reader looked up.
	 */
	await expect
		.poll(() => page.evaluate(() => globalThis.location.pathname))
		.toBe("/app");

	const identity = page.locator(".info-identity");
	await expect(identity).toContainText(world.peer.displayName);
	await expect(identity).toContainText(`@${world.peer.username}`);
	await expect(page.locator("textarea.composer-input")).toHaveCount(0);

	await page.getByRole("button", { name: "Message", exact: true }).click();
	await expect(page.locator("textarea.composer-input")).toBeVisible();

	/*
	 * The message is a PROBE for the conversation's identity rather than an assertion about
	 * sending — properties 5-10 own the send path — because a composer on screen proves only
	 * that some conversation opened, and `POST /conversations` is a find-or-create whose answer
	 * this pane writes to a store that has never heard of the row in the ordinary case. Reading
	 * the body back as the peer, out of the DM the fixture itself created, is what says the
	 * pane opened that one.
	 */
	const body = `from a profile link ${stamp()}`;
	const composer = page.getByRole("textbox", { name: "Message" });
	await composer.fill(body);
	await composer.press("Enter");
	await expect(composer).toHaveValue("");

	await expect
		.poll(
			async () =>
				(await peerMessages(world.peer.token, world.cid)).filter(
					(row) => row.body === body,
				).length,
			SERVER_POLL,
		)
		.toBe(1);
});

/* -- the page, driven the way a person drives it ---------------------------- */

/**
 * Pair this tab through the typed code and the phone's authenticated confirmation —
 * `settings.spec.ts`'s helper and its reasoning: property 1 asserts this flow, so here it is a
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

/**
 * Open a conversation's info pane the way the product offers it: the row, then the header's
 * identity block — which is the affordance the phone uses too, and the only one on the wide
 * layout that does not go through a menu.
 */
async function openInfo(title: string): Promise<void> {
	await page.locator("button.row", { hasText: title }).click();
	await expect(page.locator("textarea.composer-input")).toBeVisible();
	await page.locator("button.head-identity").click();
	// The permissions block is admin-only and is drawn from the ROSTER response, so waiting
	// for it is waiting for `GET …/participants` to have landed and the gates to have rebuilt.
	await expect(
		page.getByRole("checkbox", { name: "Send messages" }),
	).toBeVisible();
}

/** A per-run tag, so titles and bodies are unique across runs against one dev database. */
function stamp(): string {
	return `${Date.now().toString(36)}${Math.floor(Math.random() * 1296)
		.toString(36)
		.padStart(2, "0")}`;
}
