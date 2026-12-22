// @vitest-environment happy-dom

import type { ReactElement } from "react";
import { act, StrictMode } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import { Composer } from "../src/ui/Composer";
import { applyServedDrafts, loadDraft } from "../src/ui/drafts";

/*
 * The drainer is stubbed for `compose-cards.test.ts`'s reason, verbatim: `send()` commits and
 * then calls `wake()`, which would start a real pass against no server and race every
 * assertion below — including the one that says NO request was made.
 */
vi.mock("../src/outbox/drain", () => ({
	wake: vi.fn(),
	retry: vi.fn(),
	trigger: vi.fn(),
	start: vi.fn(),
	stop: vi.fn(),
	drainOnce: vi.fn(async () => {}),
}));

/**
 * The composer's half of the cross-device draft.
 *
 * `drafts.test.ts` proves the rule — stamp against stamp, focus, the debounce — against the
 * module that states it.
 */

const ME = "7";
const CID = "91";

const SESSION = vi.hoisted(() => {
	const value = { token: "t", userId: "7", deviceId: "d1", deviceName: "web" };
	globalThis.localStorage?.setItem("skein.session", JSON.stringify(value));
	return value;
});

const T2020 = "2020-01-01T00:00:00.000Z";
const T2021 = "2021-01-01T00:00:00.000Z";
/**
 * Deliberately in the FUTURE, and load-bearing in the focus case: a keystroke stamps itself
 * from the clock, so a served draft stamped in the past would be refused by the stamp rule and
 * the case would pass without the focus rule existing at all.
 */
const T2099 = "2099-01-01T00:00:00.000Z";

let container: HTMLDivElement;
let root: Root | null = null;
let requests: string[] = [];
const realFetch = globalThis.fetch;

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	requests = [];
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		requests.push(`${init?.method ?? "GET"} ${String(input)}`);
		// The draft endpoint's real answer — `200 {"stored": true}`, never a bare `204`.
		// `drafts.ts` records `synced` only when that bit says the server kept the text, so a
		// mock that answered nothing would leave every draft here unsynced.
		return Promise.resolve(
			new Response(JSON.stringify({ stored: true }), {
				status: 200,
				headers: { "Content-Type": "application/json" },
			}),
		);
	}) as typeof fetch;
	container = document.createElement("div");
	document.body.append(container);
});

afterEach(async () => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	globalThis.fetch = realFetch;
	await store.wipe();
	session.clear();
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

/** Turn the loop for `ms` of real time, inside `act` so React applies what resolves. */
async function settle(ms = 0): Promise<void> {
	await act(async () => {
		await new Promise((resolve) => setTimeout(resolve, ms));
	});
}

/**
 * The same wait, in SHORT turns — and it is not a stylistic choice.
 *
 * `fake-indexeddb` runs its request queue on the same task loop, and one long `act` timer
 * starves it: the store's writes were observed finishing two seconds late, after the assertion
 * had already read the old value. Short turns give the queue a slot between each, so "wait
 * past the push interval" means the store has actually caught up by the end of it.
 */
async function wait(ms: number): Promise<void> {
	for (let left = ms; left > 0; left -= 50) await settle(50);
}

async function composer(): Promise<HTMLTextAreaElement> {
	await render(
		<StrictMode>
			<Composer
				cid={CID}
				me={ME}
				replyTo={null}
				onCancelReply={() => {}}
				editing={null}
				onCancelEdit={() => {}}
				mentionables={[]}
			/>
		</StrictMode>,
	);
	await settle();
	const field = container.querySelector("textarea");
	if (!field) throw new Error("no composer field");
	return field;
}

/** A keystroke, through the value setter React's synthetic `change` reads. */
async function type(field: HTMLTextAreaElement, value: string): Promise<void> {
	await act(async () => {
		const setter = Object.getOwnPropertyDescriptor(
			HTMLTextAreaElement.prototype,
			"value",
		)?.set;
		setter?.call(field, value);
		field.dispatchEvent(new Event("input", { bubbles: true }));
	});
}

function findButton(label: string): HTMLButtonElement {
	const match = [...container.querySelectorAll("button")].find(
		(node) => node.textContent === label,
	);
	if (!match) throw new Error(`no button labelled ${label}`);
	return match as HTMLButtonElement;
}

/**
 * The draft PUT, and nothing else — the outbox's own requests are stubbed away above, so this
 * is the whole of what the composer could have spent.
 */
function draftPuts(): string[] {
	return requests.filter((line) => line.includes("/draft"));
}

describe("the composer and its stored draft", () => {
	it("seeds the field from the store without restamping or pushing it", async () => {
		await applyServedDrafts([
			{ id: CID, draft: "half a sentence", draft_updated_at: T2020 },
		]);

		const field = await composer();
		await wait(700);
		expect(field.value).toBe("half a sentence");

		// The property. Opening a conversation is not typing in it, so the stamp is the one
		// the phone minted — and a draft that was never saved can have scheduled no push,
		// which is why the request list is empty as well as the stamp being untouched.
		expect((await loadDraft(CID)).stamp).toBe(T2020);
		expect(draftPuts()).toEqual([]);
	});

	it("empties the field on a send, clears the draft, and spends no request", async () => {
		const field = await composer();
		await type(field, "hello");
		await wait(700);
		expect((await loadDraft(CID)).text).toBe("hello");

		await act(async () => {
			findButton("Send").click();
		});
		// Past the push interval: if the emptying were being treated as the user deleting
		// their draft, the request would have gone out inside this window.
		await wait(2000);

		expect(field.value).toBe("");
		expect((await loadDraft(CID)).text).toBe("");
		// `SendMessage`'s step 3b cleared the server's copy inside the send transaction; a PUT
		// here would be a second request for a clear that has already happened.
		expect(draftPuts()).toEqual([]);
	});

	it("puts a draft that arrived on a delta into the field", async () => {
		const field = await composer();
		expect(field.value).toBe("");

		await act(async () => {
			await applyServedDrafts([
				{ id: CID, draft: "typed on the phone", draft_updated_at: T2021 },
			]);
		});
		await settle();

		// The store alone is not enough: the reader is looking at this field, and a draft that
		// reached only IndexedDB would appear when they next opened the conversation rather
		// than when it arrived.
		expect(field.value).toBe("typed on the phone");
	});

	it("empties the field when the delta serves no draft", async () => {
		await applyServedDrafts([
			{ id: CID, draft: "the message I just sent", draft_updated_at: T2021 },
		]);

		const field = await composer();
		await wait(700);
		expect(field.value).toBe("the message I just sent");

		await act(async () => {
			// A delta row with no draft keys at all — the serialiser's only spelling of "there
			// is none", which is what `SendMessage`'s step 3b leaves behind.
			await applyServedDrafts([{ id: CID }]);
		});
		await settle();

		expect(field.value).toBe("");
		expect((await loadDraft(CID)).text).toBe("");
	});

	it("leaves the field alone while it has focus, and keeps what is in it", async () => {
		const field = await composer();
		await type(field, "what I am writing");
		await wait(700);
		await act(async () => {
			field.focus();
		});

		await act(async () => {
			await applyServedDrafts([
				{ id: CID, draft: "typed on the phone", draft_updated_at: T2099 },
			]);
		});
		await settle();

		// Never under your fingers: the stored draft is refused as well as the field, so the
		// user's own next keystroke still wins by stamp rather than having to beat a value
		// that was already written underneath them.
		expect(field.value).toBe("what I am writing");
		expect((await loadDraft(CID)).text).toBe("what I am writing");
	});
});
