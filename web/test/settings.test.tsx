// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { install, report, reset } from "../src/diagnostics/ring";
import { t } from "../src/i18n";
import { problemReport } from "../src/protocol/client";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { Blocked } from "../src/ui/settings/Blocked";
import { Devices } from "../src/ui/settings/Devices";
import { Privacy } from "../src/ui/settings/Privacy";
import { Profile } from "../src/ui/settings/Profile";
import { Settings } from "../src/ui/settings/Settings";
import { Starred } from "../src/ui/settings/Starred";

/**
 * The session, seeded before ANY import runs.
 *
 * `store/session.ts` reads `localStorage` once at module scope, so a value written in a
 * `beforeEach` would be written after the module had already decided there was no session.
 * `vi.hoisted` is the one hook that runs before the import graph is evaluated.
 */
const SESSION = vi.hoisted(() => {
	const value = {
		token: "t",
		userId: "7",
		deviceId: "d1",
		deviceName: "this browser",
	};
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

type Handler = (init: RequestInit | undefined) => Response | Promise<Response>;

let routes: Record<string, Handler>;
let calls: { key: string; body: unknown }[];
let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

function ok(body: unknown): Handler {
	return () => new Response(JSON.stringify(body), { status: 200 });
}

function noContent(): Handler {
	return () => new Response(null, { status: 204 });
}

/**
 * The same answer, one macrotask later — a request that is genuinely IN FLIGHT.
 *
 * `ok` resolves on a microtask, so a signal aborted immediately afterwards never wins the race
 * and an abort is unobservable. Every real fetch is a network round trip, so anything
 * asserting what happens when a request is CANCELLED has to be driven against one that had not
 * answered yet.
 */
function okLater(body: unknown): Handler {
	return () =>
		new Promise<Response>((resolve) => {
			setTimeout(
				() => resolve(new Response(JSON.stringify(body), { status: 200 })),
				0,
			);
		});
}

/**
 * A request that never answers at all: a captive portal, a black-holed connection, a server
 * that accepted the socket and stopped. Only an abort ends it.
 */
function never(): Handler {
	return () => new Promise<Response>(() => {});
}

function abortError(): DOMException {
	return new DOMException("The operation was aborted.", "AbortError");
}

/**
 * A refusal in the shape this API actually emits, so `toApiError` parses the envelope rather
 * than falling back to a status-derived code.
 */
function refuse(status = 422): Handler {
	return () =>
		new Response(
			JSON.stringify({ error: { code: "validation_failed", message: "no" } }),
			{ status },
		);
}

beforeEach(() => {
	// React 19 reads this global to decide whether `act` is legitimate here; without it every
	// `act` prints a warning that makes a green run look like a failing one.
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	container = document.createElement("div");
	document.body.append(container);
	routes = {};
	calls = [];
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		const method = init?.method ?? "GET";
		const key = `${method} ${String(input)}`;
		calls.push({
			key,
			body: typeof init?.body === "string" ? JSON.parse(init.body) : init?.body,
		});
		const handler = routes[key];
		// An unrouted request is a test asking a question it did not set up. Refusing rather
		// than reaching the network keeps a green run green and a wrong one loud.
		if (!handler) return Promise.reject(new Error(`unrouted ${key}`));
		/*
		 * The signal is honoured, because a stub that ignores it makes abort untestable. A
		 * real `fetch` rejects with an `AbortError` the moment its signal fires, and two of
		 * the properties below are entirely about what this client does when that happens: a
		 * page discarding its own first fetch under StrictMode, and sign-out refusing to wait
		 * for a revoke that never answers. A stub that always resolved would pass both while
		 * the browser failed.
		 */
		const signal = init?.signal;
		if (signal?.aborted) return Promise.reject(abortError());
		const answered = Promise.resolve(handler(init));
		if (!signal) return answered;
		return Promise.race([
			answered,
			new Promise<Response>((_, reject) => {
				signal.addEventListener("abort", () => reject(abortError()));
			}),
		]);
	}) as unknown as typeof fetch;
});

afterEach(async () => {
	vi.useRealTimers();
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	// The store is shared across this file, and the Starred cases below seed conversations and
	// users into it. Wiping keeps each case's assertions about its own rows.
	await store.wipe();
	// And the relay preference, which is the one key here that deliberately outlives a sign-out
	// — so unlike `skein.notify` no case clears it as a side effect, and one that turns it on
	// would otherwise hand the next case a switch already flipped.
	localStorage.removeItem("skein.calls.relay");
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

/**
 * Let the store settle.
 *
 * A page that writes to IndexedDB before it renders — the blocked list writes the users it was
 * handed so the rows have names — completes across macrotasks rather than microtasks, so `act`
 * alone returns before the write lands. Three turns of the event loop is enough for the one
 * write and the re-read the version counter triggers.
 */
async function settle(turns = 3): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

/**
 * Turn the loop until `predicate` holds, or give up.
 *
 * A fixed number of turns is enough for a page that awaits one request; it is NOT enough for
 * sign-out, which awaits a request, then an IndexedDB wipe, then a re-render — a chain whose
 * length in macrotasks depends on how loaded the machine is. A fixed `settle()` there passed
 * alone and failed inside a full run, which is the definition of a flake.
 */
async function until(predicate: () => boolean, turns = 40): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1)
		await settle(1);
	if (!predicate()) throw new Error("the condition never held");
}

function labels(selector: string): string[] {
	return [...container.querySelectorAll(selector)].map(
		(node) => node.textContent ?? "",
	);
}

async function click(node: Element | null | undefined): Promise<void> {
	if (!node) throw new Error("nothing to click");
	await act(async () => {
		(node as HTMLElement).click();
	});
}

function findButton(text: string): HTMLButtonElement {
	const match = [...container.querySelectorAll("button")].find((button) =>
		(button.textContent ?? "").includes(text),
	);
	if (!match) throw new Error(`no button matching ${text}`);
	return match;
}

describe("the hub", () => {
	it("draws D1's order exactly, and nothing else", async () => {
		routes["GET /api/v1/devices"] = ok({ devices: [] });
		await render(<Settings me="7" onBack={() => {}} />);

		// The card's TEXT rather than the card, because the card also holds an avatar and the
		// monogram would otherwise be part of the label being asserted.
		expect(labels(".settings-card-text, .settings-row-title")).toEqual([
			"Profile",
			"Starred messages",
			"Notifications",
			"Privacy",
			"Linked devices (0)",
			"Help",
			// Not inside Privacy, which holds four things a reader CHANGES. This is a link to
			// a document they can only read.
			"Privacy Policy",
			"Sign out",
			"Delete account",
		]);
	});

	it("opens the privacy policy as a plain link, in a new tab, with no page behind it", async () => {
		routes["GET /api/v1/devices"] = ok({ devices: [] });
		await render(<Settings me="7" onBack={() => {}} />);

		const row = [...container.querySelectorAll("a.settings-row")].find((node) =>
			(node.textContent ?? "").includes("Privacy Policy"),
		);
		if (!row) throw new Error("no Privacy Policy row in the hub");
		expect(row.getAttribute("href")).toBe("/privacy?lang=en");
		expect(row.getAttribute("target")).toBe("_blank");
		expect(row.getAttribute("rel")?.split(/\s+/)).toContain("noopener");

		expect(container.textContent).not.toContain(
			"stored on our server in a form the server can read",
		);
	});

	it("signs out by revoking THIS device, after a confirmation", async () => {
		routes["GET /api/v1/devices"] = ok({ devices: [] });
		routes[`DELETE /api/v1/devices/${SESSION.deviceId}`] = noContent();
		await render(<Settings me="7" onBack={() => {}} />);

		// The confirmation is on the page, not in a browser dialog: this client draws none,
		// and the sentence about the local copy going with the session does not fit in one.
		await click(findButton("Sign out"));
		expect(container.textContent).toContain("Sign out of this browser?");
		await click(findButton("Sign out"));

		expect(calls.map((call) => call.key)).toContain(
			`DELETE /api/v1/devices/${SESSION.deviceId}`,
		);
	});

	it("LEAVES ANYWAY when the revoke is refused, and takes the notification preference with it", async () => {
		session.put(SESSION);
		localStorage.setItem(
			"skein.notify",
			JSON.stringify({ enabled: true, pausedUntil: null }),
		);
		localStorage.setItem("skein.calls.relay", "on");
		routes["GET /api/v1/devices"] = ok({ devices: [] });
		routes[`DELETE /api/v1/devices/${SESSION.deviceId}`] = refuse(500);
		await render(<Settings me="7" onBack={() => {}} />);

		await click(findButton("Sign out"));
		await click(findButton("Sign out"));
		await until(() => session.peek() === null);

		/* The local clear is not conditional on the server agreeing. */
		expect(session.peek()).toBeNull();
		expect(localStorage.getItem("skein.session")).toBeNull();
		// And no refusal shown, because nothing was refused from the reader's point of view:
		// they asked to leave and they have left.
		expect(container.querySelector(".settings-error")).toBeNull();

		/*
		 * The preference goes too, and this is a disclosure rather than tidiness. It is keyed
		 * per ORIGIN, not per account, so the next person to pair in this browser — a shared
		 * machine, a handover — inherited `enabled: true` from somebody who is gone and
		 * started getting desktop notifications carrying sender names and message bodies.
		 */
		expect(localStorage.getItem("skein.notify")).toBeNull();
		/*
		 * And "Protect my IP in calls" does NOT go with it — the one device preference here
		 * that outlives a sign-out, asserted beside the one that does not because the pair is
		 * the rule.
		 */
		expect(localStorage.getItem("skein.calls.relay")).toBe("on");
	});

	it("does not wait for ever on a revoke that never answers", async () => {
		session.put(SESSION);
		routes["GET /api/v1/devices"] = ok({ devices: [] });
		routes[`DELETE /api/v1/devices/${SESSION.deviceId}`] = never();
		await render(<Settings me="7" onBack={() => {}} />);

		// Faked BEFORE the click, because the bound is armed by the click: a clock installed
		// afterwards would not own the timer it is being asked to advance. Only `setTimeout`
		// is faked, so `fake-indexeddb` and the microtask queue keep running normally and the
		// wipe inside `endSession` still completes.
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		await click(findButton("Sign out"));
		await click(findButton("Sign out"));
		await act(async () => {
			await vi.advanceTimersByTimeAsync(0);
		});
		// Still here: the request is in flight and the bound has not elapsed. This is the
		// state the old code stayed in FOR EVER — `busy` set, the button inert, no error, no
		// sign-out — for any reader whose connection accepted the socket and then stopped.
		expect(session.peek()).not.toBeNull();

		await act(async () => {
			await vi.advanceTimersByTimeAsync(3_000);
		});
		vi.useRealTimers();
		await until(() => session.peek() === null);

		// Three seconds is `DeviceRepository.REVOKE_TIMEOUT_MS` to the millisecond: the same
		// promise on both clients — try to tell the server, never let that stop the user
		// leaving.
		expect(session.peek()).toBeNull();
		expect(localStorage.getItem("skein.session")).toBeNull();
	});
});

describe("deleting the account", () => {
	/**
	 * Account deletion.
	 *
	 * Unlike sign-out, this write is never allowed to clear locally on its own: there is no
	 * server-unreachable "leave anyway" here, because a `DELETE` the reader never confirmed
	 * landing would be worse than a `DELETE` that appeared to hang.
	 */

	async function seedSelf(): Promise<void> {
		routes["GET /api/v1/devices"] = ok({ devices: [] });
		await store.putUsers([
			{ id: 7, username: "asha_k", display_name: "Asha K" },
		]);
	}

	async function openConfirm(): Promise<void> {
		await seedSelf();
		await render(<Settings me="7" onBack={() => {}} />);
		await settle();
		await click(findButton("Delete account"));
	}

	/**
	 * The typed-confirmation field, scoped to the delete dialog so a stray text input
	 * elsewhere on the page (there is none today, but the query says so rather than assumes
	 * it) cannot be matched by accident.
	 */
	function field(): HTMLInputElement {
		const input = container.querySelector<HTMLInputElement>(
			".settings-confirm input[type=text]",
		);
		if (!input) throw new Error("no confirmation field");
		return input;
	}

	/**
	 * A real keystroke, `people-preview.test.tsx`'s own helper: React tracks the DOM value it
	 * last wrote, so a direct assignment is swallowed by its change detection, and the native
	 * setter is what an actual keystroke goes through.
	 */
	async function type(value: string): Promise<void> {
		const setter = Object.getOwnPropertyDescriptor(
			HTMLInputElement.prototype,
			"value",
		)?.set;
		await act(async () => {
			setter?.call(field(), value);
			field().dispatchEvent(new Event("input", { bubbles: true }));
		});
	}

	it("waits for the typed username, tolerating case, spaces and a leading @", async () => {
		await openConfirm();
		const confirmButton = () => findButton("Delete account");

		expect(confirmButton().disabled).toBe(true);

		await type("asha");
		expect(confirmButton().disabled).toBe(true);

		await type("  @Asha_K ");
		expect(confirmButton().disabled).toBe(false);
	});

	it("deletes on 204 and runs the SAME departure Sign out runs, with nothing left behind", async () => {
		session.put(SESSION);
		routes["DELETE /api/v1/users/me"] = noContent();
		await openConfirm();
		await type("asha_k");
		await click(findButton("Delete account"));
		await until(() => session.peek() === null);

		// The request that actually reached the route: the confirmation TRIMMED, and never
		// stripped of its `@` or case — that is the server's job.
		expect(
			calls.find((call) => call.key === "DELETE /api/v1/users/me")?.body,
		).toEqual({ confirm: "asha_k" });

		// The same departure `endSession()` gives Sign out: the credential is gone and so is
		// the local copy of the account.
		expect(session.peek()).toBeNull();
		expect(localStorage.getItem("skein.session")).toBeNull();
		expect(await indexedDB.databases()).toEqual([]);
		expect(container.querySelector(".settings-error")).toBeNull();
	});

	it("deletes on 401 too — the ordinary repeat after a lost first response", async () => {
		session.put(SESSION);
		routes["DELETE /api/v1/users/me"] = refuse(401);
		await openConfirm();
		await type("asha_k");
		await click(findButton("Delete account"));
		await until(() => session.peek() === null);

		expect(session.peek()).toBeNull();
		expect(await indexedDB.databases()).toEqual([]);
	});

	it("keeps the account and says so when the call is refused, without running departure", async () => {
		session.put(SESSION);
		routes["DELETE /api/v1/users/me"] = refuse(422);
		await openConfirm();
		await type("asha_k");
		await click(findButton("Delete account"));
		await until(() =>
			(container.textContent ?? "").includes("Your account wasn't deleted"),
		);

		// The confirmation stays OPEN — the account still exists, so there is nothing to leave
		// to and nowhere else on screen for the reader to be.
		expect(container.querySelector(".settings-confirm")).not.toBeNull();
		expect(session.peek()).not.toBeNull();
		expect(await store.user("7")).not.toBeUndefined();
	});

	it("does the same for a network failure, 429 or 5xx — every non-204/401 outcome", async () => {
		session.put(SESSION);
		routes["DELETE /api/v1/users/me"] = () =>
			Promise.reject(new Error("offline"));
		await openConfirm();
		await type("asha_k");
		await click(findButton("Delete account"));
		await until(() =>
			(container.textContent ?? "").includes("Your account wasn't deleted"),
		);

		expect(session.peek()).not.toBeNull();
		expect(await store.user("7")).not.toBeUndefined();
	});

	it("never claims the account wasn't deleted when the departure ITSELF throws", async () => {
		session.put(SESSION);
		routes["DELETE /api/v1/users/me"] = noContent();
		// `endSession()`'s own db.wipe() rejecting — a closed IndexedDB handle, a
		// half-torn-down tab — is the shape of failure named in the finding. The request still
		// answered 204: the account IS gone, so "Your account wasn't deleted" is false
		// regardless of what the LOCAL cleanup that follows does.
		const wipe = vi
			.spyOn(store, "wipe")
			.mockRejectedValueOnce(new Error("boom"));
		await openConfirm();
		await type("asha_k");
		await click(findButton("Delete account"));
		// Several turns rather than `until`: the assertion is that a sentence never appears,
		// and `until` has nothing true to wait for here.
		await settle(6);

		expect(container.textContent ?? "").not.toContain(
			"Your account wasn't deleted",
		);
		wipe.mockRestore();
	});

	it("focuses the confirmation field when it opens", async () => {
		await seedSelf();
		await render(<Settings me="7" onBack={() => {}} />);
		await settle();
		await click(findButton("Delete account"));

		expect(document.activeElement).toBe(field());
	});

	it("bounds a request that never answers, and shows the failure", async () => {
		session.put(SESSION);
		routes["DELETE /api/v1/users/me"] = never();
		await openConfirm();
		await type("asha_k");
		// Faked right before the click, and not a moment sooner — `openConfirm`'s own
		// `settle()` waits on a real `setTimeout(…, 0)`, which a fake clock installed before
		// it would never advance on its own. `settings.test.tsx`'s sign-out case above carries
		// the same rule for the same reason.
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		await click(findButton("Delete account"));
		await act(async () => {
			await vi.advanceTimersByTimeAsync(0);
		});
		// Still waiting: the request is in flight and the bound has not elapsed. This is the
		// state the old code stayed in FOR EVER — `deleting` set, Cancel disabled, no error,
		// no departure — for anybody whose connection accepted the socket and then stopped,
		// exactly like the sign-out case above it mirrors.
		expect(
			(container.textContent ?? "").includes("Your account wasn't deleted"),
		).toBe(false);

		await act(async () => {
			await vi.advanceTimersByTimeAsync(30_000);
		});
		vi.useRealTimers();
		await until(() =>
			(container.textContent ?? "").includes("Your account wasn't deleted"),
		);

		expect(session.peek()).not.toBeNull();
		expect(container.querySelector(".settings-confirm")).not.toBeNull();
	});
});

describe("privacy", () => {
	function seedReads(): void {
		routes["GET /api/v1/me/read-receipts"] = ok({ enabled: true });
		routes["GET /api/v1/me/presence-visibility"] = ok({
			visibility: "everyone",
		});
		routes["GET /api/v1/me/pin"] = ok({ enabled: false });
		routes["GET /api/v1/blocks"] = ok({ blocks: [], users: [] });
	}

	it("reads all four values when the page opens", async () => {
		seedReads();
		await render(
			<Privacy
				onBack={() => {}}
				onOpenPin={() => {}}
				onOpenBlocked={() => {}}
			/>,
		);

		// Never cached across sessions: the phone may have changed any of them since this tab
		// was loaded, and no frame says so.
		expect(calls.map((call) => call.key).sort()).toEqual([
			"GET /api/v1/blocks",
			"GET /api/v1/me/pin",
			"GET /api/v1/me/presence-visibility",
			"GET /api/v1/me/read-receipts",
		]);
		const toggle = container.querySelector<HTMLInputElement>(
			".settings-toggle input",
		);
		expect(toggle?.checked).toBe(true);
		expect(toggle?.disabled).toBe(false);
		expect(container.textContent).toContain("Blocked contacts (0)");
	});

	it("puts a refused toggle back and says so", async () => {
		seedReads();
		routes["PUT /api/v1/me/read-receipts"] = refuse();
		await render(
			<Privacy
				onBack={() => {}}
				onOpenPin={() => {}}
				onOpenBlocked={() => {}}
			/>,
		);

		const toggle = container.querySelector<HTMLInputElement>(
			".settings-toggle input",
		);
		await act(async () => {
			toggle?.click();
		});

		expect(
			container.querySelector<HTMLInputElement>(".settings-toggle input")
				?.checked,
		).toBe(true);
		expect(container.querySelector(".settings-error")?.textContent).toContain(
			"That didn't save",
		);
	});

	it("keeps the ordering rule: the two toggles, then the PIN, then Blocked", async () => {
		seedReads();
		await render(
			<Privacy
				onBack={() => {}}
				onOpenPin={() => {}}
				onOpenBlocked={() => {}}
			/>,
		);

		expect(
			labels(
				".settings-toggle span, .settings-group legend, .settings-section, .settings-row-title",
			),
		).toEqual([
			"Read receipts",
			"Last seen and online",
			"Two-step PIN",
			"Blocked contacts (0)",
			"Calls",
			"Protect my IP in calls",
		]);
	});

	it("keeps the relay switch alive when every server read is dead", async () => {
		await render(
			<Privacy
				onBack={() => {}}
				onOpenPin={() => {}}
				onOpenBlocked={() => {}}
			/>,
		);

		const relay = [
			...container.querySelectorAll<HTMLInputElement>(".settings-toggle input"),
		].at(-1);
		expect(relay?.disabled).toBe(false);
		expect(relay?.checked).toBe(false);

		await act(async () => {
			relay?.click();
		});

		// Written through to `localStorage` immediately, and nothing was sent: the switch on
		// screen IS the fact, so there is no answer to settle on and nothing to revert.
		expect(localStorage.getItem("skein.calls.relay")).toBe("on");
		expect(calls.map((call) => call.key)).not.toContain(
			"PUT /api/v1/me/read-receipts",
		);
		expect(
			[
				...container.querySelectorAll<HTMLInputElement>(
					".settings-toggle input",
				),
			].at(-1)?.checked,
		).toBe(true);
	});

	it("says a read failed instead of leaving a dead control with no explanation", async () => {
		await render(
			<Privacy
				onBack={() => {}}
				onOpenPin={() => {}}
				onOpenBlocked={() => {}}
			/>,
		);
		expect(container.textContent).toContain("Couldn't load this");
	});
});

describe("blocked contacts", () => {
	it("restores the row when an unblock is refused", async () => {
		routes["GET /api/v1/blocks"] = ok({
			blocks: [{ user_id: 3, created_at: "2026-09-01T09:00:00Z" }],
			users: [{ id: 3, username: "mara", display_name: "Mara" }],
		});
		routes["DELETE /api/v1/blocks/3"] = refuse(500);
		await render(<Blocked onBack={() => {}} />);

		/*
		 * `until` rather than a fixed `settle()`, for the reason stated on `until` itself.
		 *
		 * This page awaits the request, writes the users it was handed to IndexedDB so the rows
		 * have names, and re-renders off the version counter that write bumps — a chain whose
		 * length in macrotasks depends on how loaded the machine is.
		 */
		await until(() => (container.textContent ?? "").includes("Mara"));
		await click(findButton("Unblock"));

		await until(
			() =>
				container.querySelector(".settings-error") !== null &&
				(container.textContent ?? "").includes("Mara"),
		);
		expect(container.textContent).toContain("Mara");
		expect(container.querySelector(".settings-error")).not.toBeNull();
	});

	it("names a deleted blocked account by the tombstone", async () => {
		routes["GET /api/v1/blocks"] = ok({
			blocks: [{ user_id: 3, created_at: "2026-09-01T09:00:00Z" }],
			users: [{ id: 3, username: null, display_name: null, deleted: true }],
		});
		await render(<Blocked onBack={() => {}} />);
		await until(() =>
			(container.textContent ?? "").includes(t("deleted_account")),
		);

		expect(container.textContent).not.toContain("Mara");
		const monogram = container.querySelector(".avatar-fallback")?.textContent;
		expect(monogram).toBe("?");
	});
});

describe("linked devices", () => {
	it("tags the current row and offers it no revoke", async () => {
		routes["GET /api/v1/devices"] = ok({
			devices: [
				{ id: 1, name: "Pixel", platform: "android", current: false },
				{ id: 2, name: "Chrome", platform: "web", current: true },
			],
		});
		await render(<Devices onBack={() => {}} />);

		// The tag is the SERVER's `current`, never an id compared here: comparing would be a
		// second answer to a question the server already answered.
		expect(container.querySelectorAll(".settings-tag")).toHaveLength(1);
		expect(container.textContent).toContain("This browser");

		// One revoke control, on the other device. Signing out is this row's version of the
		// action and it lives on the hub, so there is one control per request.
		expect(
			[...container.querySelectorAll("button")].filter((button) =>
				(button.textContent ?? "").includes("Revoke"),
			),
		).toHaveLength(1);
	});
});

describe("starred messages", () => {
	const PAGE = {
		results: [
			{
				cid: 91,
				message: {
					id: 1001,
					sender_id: 3,
					seq: 5,
					rev: 5,
					type: "text",
					body: "the one worth keeping",
					created_at: "2026-09-01T09:00:00Z",
				},
			},
		],
		has_more: false,
		next_cursor: null,
	};

	async function seedRows(): Promise<void> {
		await store.putUsers([{ id: 3, username: "mara", display_name: "Mara" }]);
		await store.applyConversationDelta({
			conversations: [{ id: 91, type: "group", title: "Roasting club" }],
			users: [],
			removed: [],
			nextSince: null,
		});
	}

	it("lists the server's rows and opens the conversation AT the message", async () => {
		routes["GET /api/v1/starred"] = ok(PAGE);
		await seedRows();
		const opened: [string, string][] = [];
		await render(
			<Starred
				me="7"
				onBack={() => {}}
				onOpen={(cid, messageId) => opened.push([cid, messageId])}
			/>,
		);
		// The list is the server's, but every name on it is resolved from this browser's own
		// store through a live query, so the row is complete only after a fetch AND two
		// IndexedDB reads have landed — waited on, for the reason `until` gives.
		await until(
			() => container.textContent?.includes("the one worth keeping") ?? false,
		);

		expect(container.textContent).toContain("Roasting club");
		expect(container.textContent).toContain("Mara");
		expect(container.textContent).toContain("the one worth keeping");

		await click(container.querySelector(".settings-list .settings-row"));
		/*
		 * The SERVER id in the second position, not the local one, and that is the whole
		 * contract with `Conversation.tsx`'s `focus`: a starred row can name a message this
		 * device has never synced, and a server id is the only name such a message has.
		 * `jumpTo` matches either identity so the pin bar keeps passing a local one.
		 */
		expect(opened).toEqual([["91", "1001"]]);
	});

	it("shows the body without its formatting markers, keeping the ones that formed no span", async () => {
		routes["GET /api/v1/starred"] = ok({
			...PAGE,
			results: PAGE.results.map((row) => ({
				...row,
				message: { ...row.message, body: "*done* and 2*3" },
			})),
		});
		await seedRows();
		await render(<Starred me="7" onBack={() => {}} />);
		await settle();

		expect(container.textContent).toContain("done and 2*3");
		expect(container.textContent).not.toContain("*done*");
	});

	it("does not report a failure for the fetch its OWN cleanup aborted", async () => {
		// In flight rather than instant, so the abort below can actually win — see `okLater`.
		routes["GET /api/v1/starred"] = okLater(PAGE);
		await seedRows();
		await render(
			<StrictMode>
				<Starred me="7" onBack={() => {}} />
			</StrictMode>,
		);
		// The load is what this waits for, and the negative assertion keeps its teeth either
		// way: if the discarded first attempt reported its own abort, the notice would be on
		// the page BESIDE the list, which is exactly the defect this case was written for.
		await until(
			() => container.textContent?.includes("the one worth keeping") ?? false,
		);

		expect(container.textContent).not.toContain("Couldn't load this");
		expect(container.textContent).toContain("the one worth keeping");
	});

	it("names a deleted sender by the tombstone", async () => {
		routes["GET /api/v1/starred"] = ok(PAGE);
		await store.putUsers([
			{ id: 3, username: null, display_name: null, deleted: true },
		]);
		await store.applyConversationDelta({
			conversations: [{ id: 91, type: "group", title: "Roasting club" }],
			users: [],
			removed: [],
			nextSince: null,
		});
		await render(<Starred me="7" onBack={() => {}} />);
		await until(
			() => container.textContent?.includes("the one worth keeping") ?? false,
		);

		expect(container.textContent).toContain(t("deleted_account"));
		expect(container.textContent).not.toContain("Mara");
	});
});

describe("the reader's own link and its QR", () => {
	async function seedSelf(): Promise<void> {
		await store.putUsers([
			{ id: 7, username: "asha", display_name: "Asha Rao" },
		]);
	}

	it("draws one link, from /config's web_url, as text and as a QR", async () => {
		await seedSelf();
		routes["GET /api/v1/config"] = ok({ web_url: "https://skein.example/" });
		await render(<Profile me="7" onBack={() => {}} />);
		await settle();

		// The trailing slash on `APP_URL` is trimmed by the builder — a hand-edited deployment
		// is one character away from a link that reads as a typo.
		const link = container.querySelector(".invite-link")?.textContent;
		expect(link).toBe("https://skein.example/app/u/asha");
		// The QR is drawn, and it encodes the string beside it rather than a second one: the
		// component is given `link` and nothing else, so this asserts the element exists and
		// the builder above asserts what went into it.
		expect(container.querySelector(".qr svg")).not.toBeNull();
		expect(container.textContent).toContain("My link and QR");
	});

	it("shows nothing at all when the server names no origin", async () => {
		/*
		 * A server too old to send `web_url`, or a `/config` read that failed. Unlike an
		 * invite code — which is still usable typed into a paste field — a bare handle is not
		 * a link, so the section hides rather than putting half an answer on screen. The
		 * page's own form must be unaffected: a reader who came to change their name does not
		 * lose it to an unrelated read.
		 */
		await seedSelf();
		routes["GET /api/v1/config"] = refuse(500);
		await render(<Profile me="7" onBack={() => {}} />);
		await settle();

		expect(container.querySelector(".qr")).toBeNull();
		expect(container.textContent).not.toContain("My link and QR");
		expect(container.querySelectorAll(".settings-field input").length).toBe(2);
	});

	/**
	 * `writeText` rejects on an insecure origin, inside some embedded webviews, and in Firefox
	 * and Safari whenever the document is not focused — `navigator.clipboard` itself is present
	 * in all three, so the `?.` guard does not short-circuit.
	 */
	it("blames the clipboard for a clipboard failure, and not the form", async () => {
		await seedSelf();
		routes["GET /api/v1/config"] = ok({ web_url: "https://skein.example" });
		const writeText = vi
			.fn<(value: string) => Promise<void>>()
			.mockRejectedValue(new DOMException("denied", "NotAllowedError"));
		Object.defineProperty(navigator, "clipboard", {
			configurable: true,
			value: { writeText },
		});

		await render(<Profile me="7" onBack={() => {}} />);
		await settle();
		await click(findButton("Copy"));
		await until(
			() => container.textContent?.includes("Couldn't copy") ?? false,
		);

		expect(writeText).toHaveBeenCalledWith("https://skein.example/app/u/asha");
		expect(container.querySelector("[role=alert]")).toBeNull();
		expect(container.textContent).not.toContain("That didn't save");
		// And the button has not claimed success either.
		expect(findButton("Copy").textContent).toBe("Copy");

		// A success afterwards clears the sentence, rather than leaving it under a button that
		// now says "Copied".
		writeText.mockResolvedValue(undefined);
		await click(findButton("Copy"));
		await until(() => container.textContent?.includes("Copied") ?? false);

		expect(container.textContent).not.toContain("Couldn't copy");

		// The own property is removed rather than left standing, so nothing later in this file
		// inherits a stubbed clipboard.
		Reflect.deleteProperty(navigator, "clipboard");
	});
});

describe("a problem report", () => {
	it("never carries a forbidden key, and never an empty entry list", async () => {
		reset();
		routes["POST /api/v1/problem-reports"] = ok({ report_id: 12 });
		// Silenced first, then tapped: `install` wraps whatever `console.error` is, so the spy
		// keeps the line out of the suite's output while the ring still records it.
		const silenced = vi.spyOn(console, "error").mockImplementation(() => {});
		install();
		console.error("send failed", { body: "the secret" });
		silenced.mockRestore();

		await problemReport({
			entries: report(),
			note: "it didn't send",
			app_version: "abc1234",
			platform: "web",
			os_version: "happy-dom",
		});

		const sent = calls[0]?.body as {
			entries: Record<string, unknown>[];
			note: string;
		};
		expect(sent.entries.length).toBeGreaterThan(0);
		/*
		 * `ProblemReportController` refuses any entry with one of these keys,
		 * case-insensitive. That refusal is the door; this asserts the client cannot reach it
		 * — the ring records a level, a label and a time, and the object passed as a second
		 * console argument is discarded entirely rather than sanitised.
		 */
		const forbidden = ["body", "preview", "text", "message", "content"];
		for (const entry of sent.entries) {
			expect(Object.keys(entry).sort()).toEqual(["at", "event", "level"]);
			for (const key of Object.keys(entry))
				expect(forbidden).not.toContain(key.toLowerCase());
			expect(JSON.stringify(entry)).not.toContain("the secret");
		}
	});

	it("sends one synthetic entry when this browser has logged nothing", () => {
		reset();
		// `entries` is `required`, and Laravel's `required` fails a countable of length zero,
		// so `[]` is a 422 exactly as an absent key is. A clean session must still be able to
		// report a problem.
		const entries = report();
		expect(entries).toHaveLength(1);
		expect(entries[0]?.event).toBe("problem.report");
	});
});
