// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { Composer } from "../src/ui/Composer";

/*
 * The drainer is stubbed for `outbox-store.test.ts`'s reason, verbatim: `send()` commits and
 * then calls `wake()`, which would start a real pass against no server and race every
 * assertion below about the row it just wrote.
 */
vi.mock("../src/outbox/drain", () => ({
	wake: vi.fn(),
	retry: vi.fn(),
	trigger: vi.fn(),
	start: vi.fn(),
	stop: vi.fn(),
	drainOnce: vi.fn(async () => {}),
}));

/** Composing a contact card and a location. */

const ME = "7";
const PEER = "8";
const CID = "91";

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

let container: HTMLDivElement;
let root: Root | null = null;

beforeEach(async () => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	container = document.createElement("div");
	document.body.append(container);
	await store.putUsers([
		{ id: ME, username: "me", display_name: "Me" },
		{ id: PEER, username: "anita", display_name: "Anita" },
	]);
});

afterEach(async () => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
	session.clear();
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

/**
 * Turn the loop: the composer reads its draft and the picker reads the `users` store, and both
 * complete across macrotasks rather than microtasks.
 */
async function settle(turns = 4): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

async function click(node: Element | null | undefined): Promise<void> {
	if (!node) throw new Error("nothing to click");
	await act(async () => {
		(node as HTMLElement).click();
	});
	await settle();
}

function byLabel(label: string): HTMLButtonElement {
	const match = container.querySelector<HTMLButtonElement>(
		`button[aria-label="${label}"]`,
	);
	if (!match) throw new Error(`no control labelled ${label}`);
	return match;
}

/**
 * Turn the loop until `predicate` holds. A fixed count passes alone and flakes in a full run —
 * `settings.test.tsx`'s helper, for its reason.
 */
async function until(predicate: () => boolean, turns = 40): Promise<void> {
	for (let index = 0; index < turns && !predicate(); index += 1)
		await settle(1);
	if (!predicate()) throw new Error("the condition never held");
}

/**
 * The queue, once it holds `expected` rows — a send commits across several macrotasks, so
 * reading it once after a fixed settle is a race.
 */
async function outbox(expected: number): Promise<store.OutboxRow[]> {
	for (let index = 0; index < 40; index += 1) {
		const rows = await store.allOutbox();
		if (rows.length >= expected) return rows;
		await settle(1);
	}
	return store.allOutbox();
}

/**
 * How many times the composer was asked to clear the reply banner — the second half of the
 * bargain a send makes with a reply, and the half that made the discard invisible.
 */
let cancelled = 0;

async function composer(
	replyTo: { serverId: string; preview: string } | null = null,
): Promise<void> {
	cancelled = 0;
	await render(
		<StrictMode>
			<Composer
				cid={CID}
				me={ME}
				replyTo={replyTo}
				onCancelReply={() => {
					cancelled += 1;
				}}
				editing={null}
				onCancelEdit={() => {}}
				mentionables={[]}
			/>
		</StrictMode>,
	);
	await settle();
}

function geolocation(value: unknown): void {
	Object.defineProperty(navigator, "geolocation", {
		value,
		configurable: true,
	});
}

describe("the contact picker", () => {
	it("offers the people this device knows and never the reader", async () => {
		await composer();
		await click(byLabel("Contact"));
		await until(() => container.querySelectorAll(".contact-choice").length > 0);

		const names = [...container.querySelectorAll(".contact-choice")].map(
			(node) => node.textContent ?? "",
		);
		expect(names.some((name) => name.includes("Anita"))).toBe(true);
		// The exclusion is the property: a card naming yourself is not a contact card, and the
		// phone's picker drops the same row.
		expect(names.some((name) => name.includes("@me"))).toBe(false);
		expect(names).toHaveLength(1);
	});

	it("excludes a deleted account WHOLE, never offering it as a card the server would refuse", async () => {
		await store.putUsers([
			{ id: "10", username: null, display_name: null, deleted: true },
		]);
		await composer();
		await click(byLabel("Contact"));
		await until(() => container.querySelectorAll(".contact-choice").length > 0);

		const names = [...container.querySelectorAll(".contact-choice")].map(
			(node) => node.textContent ?? "",
		);
		expect(names.some((name) => name.includes("Deleted account"))).toBe(false);
		// Still just Anita — the deleted row is dropped, not merely unnamed.
		expect(names).toHaveLength(1);
	});

	it("queues one ordinary send carrying the id alone, and shows the card at once", async () => {
		await composer();
		await click(byLabel("Contact"));
		await until(() => container.querySelectorAll(".contact-choice").length > 0);
		await click(container.querySelector(".contact-choice"));

		const rows = await outbox(1);
		expect(rows).toHaveLength(1);
		expect(rows[0]?.op).toBe("msg.send");
		const payload = JSON.parse(rows[0]?.payload ?? "{}") as {
			type: string;
			contact?: { user_id: string };
			body?: unknown;
		};
		expect(payload.type).toBe("contact");
		// The REFERENCE and nothing else. A name or an avatar on the wire would be this client
		// asserting a profile the server owns and may already have renamed.
		expect(payload.contact).toEqual({ user_id: PEER });
		expect("body" in payload).toBe(false);

		// The optimistic row renders the card in the frame the reader pressed send in — the
		// sticker's rule, one kind along — and carries the local profile to render it with.
		const message = await (await store.db()).get(
			"messages",
			rows[0]?.client_id ?? "",
		);
		expect(message?.type).toBe("contact");
		expect(message?.body).toBeNull();
		expect(message?.contact?.user_id).toBe(PEER);
		expect(message?.contact?.display_name).toBe("Anita");
	});
});

describe("sharing a location", () => {
	it("sends nothing and says one line when the browser refuses", async () => {
		geolocation({
			getCurrentPosition: (
				_ok: PositionCallback,
				fail?: PositionErrorCallback | null,
			) => fail?.({ code: 1, message: "denied" } as GeolocationPositionError),
		});
		await composer();
		await click(byLabel("Location"));

		expect(container.querySelector(".composer-refusal")?.textContent).toContain(
			"Location unavailable",
		);
		// The property the specification names: no message enters the outbox.
		expect(await store.allOutbox()).toEqual([]);
	});

	it("sends nothing when the browser has no geolocation at all", async () => {
		// A non-secure origin, an embedded view, a policy that removed the API: the same
		// refusal rather than a click that does nothing.
		geolocation(undefined);
		await composer();
		await click(byLabel("Location"));

		expect(container.querySelector(".composer-refusal")?.textContent).toContain(
			"Location unavailable",
		);
		expect(await store.allOutbox()).toEqual([]);
	});

	it("queues one ordinary send with the coordinate when the browser answers", async () => {
		geolocation({
			getCurrentPosition: (ok: PositionCallback) =>
				ok({
					coords: { latitude: 19.076, longitude: 72.8777 },
				} as GeolocationPosition),
		});
		await composer();
		await click(byLabel("Location"));

		const rows = await outbox(1);
		expect(rows).toHaveLength(1);
		const payload = JSON.parse(rows[0]?.payload ?? "{}") as {
			type: string;
			location?: { lat: number; lng: number; label?: string };
			body?: unknown;
		};
		expect(payload.type).toBe("location");
		expect(payload.location).toEqual({ lat: 19.076, lng: 72.8777 });
		// No body on a bodyless kind: the server refuses one, so sending an empty string would
		// be a 422 on a field that should not have been there.
		expect("body" in payload).toBe(false);
		// And no label: this client asks the browser for a coordinate and never for a place
		// name, because a name would be a third-party request the reader did not agree to.
		expect(payload.location && "label" in payload.location).toBe(false);
	});
});

describe("a card and a place answer a reply, exactly as a sentence does", () => {
	/* The reply target is CARRIED, and only then is the banner cleared. */
	const PARENT = { serverId: "5501", preview: "where are you?" };

	it("carries the parent on a location and clears the banner after", async () => {
		geolocation({
			getCurrentPosition: (ok: PositionCallback) =>
				ok({
					coords: { latitude: 19.076, longitude: 72.8777 },
				} as GeolocationPosition),
		});
		await composer(PARENT);
		await click(byLabel("Location"));

		const rows = await outbox(1);
		const payload = JSON.parse(rows[0]?.payload ?? "{}") as {
			parent_message_id?: string;
		};
		expect(payload.parent_message_id).toBe(PARENT.serverId);
		expect(cancelled).toBe(1);
	});

	it("carries the parent on a contact card and clears the banner after", async () => {
		await composer(PARENT);
		await click(byLabel("Contact"));
		await until(() => container.querySelectorAll(".contact-choice").length > 0);
		await click(container.querySelector(".contact-choice"));

		const rows = await outbox(1);
		const payload = JSON.parse(rows[0]?.payload ?? "{}") as {
			parent_message_id?: string;
		};
		expect(payload.parent_message_id).toBe(PARENT.serverId);
		expect(cancelled).toBe(1);
	});

	it("carries the parent on a poll and clears the banner after", async () => {
		await composer(PARENT);
		await click(byLabel("New poll"));
		await type('input[aria-label="Question"]', "Which day?");
		await type('input[aria-label="Option 1"]', "Friday");
		await type('input[aria-label="Option 2"]', "Saturday");
		await click(
			[...container.querySelectorAll(".poll-form-actions button")].find(
				(button) => button.textContent === "Create",
			),
		);

		const rows = await outbox(1);
		const payload = JSON.parse(rows[0]?.payload ?? "{}") as {
			type?: string;
			parent_message_id?: string;
		};
		expect(payload.type).toBe("poll");
		expect(payload.parent_message_id).toBe(PARENT.serverId);
		expect(cancelled).toBe(1);
	});
});

/**
 * Type into the field `selector` names, through the native setter a keystroke goes through —
 * React swallows a direct assignment (`join-flow.test.tsx`'s helper).
 */
async function type(selector: string, value: string): Promise<void> {
	const field = container.querySelector<HTMLInputElement>(selector);
	if (!field) throw new Error(`no field ${selector}`);
	const setter = Object.getOwnPropertyDescriptor(
		HTMLInputElement.prototype,
		"value",
	)?.set;
	await act(async () => {
		setter?.call(field, value);
		field.dispatchEvent(new Event("input", { bubbles: true }));
	});
}
