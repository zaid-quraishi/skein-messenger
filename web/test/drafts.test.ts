import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { WireConversation } from "../src/protocol/wire";
import * as store from "../src/store/db";
import {
	applyServedDrafts,
	composerFocused,
	DRAFT_PUSH_MS,
	draftSentIn,
	loadDraft,
	saveDraft,
} from "../src/ui/drafts";

/**
 * The cross-device draft, from the browser's side.
 *
 * A draft is now a value two devices can disagree about, and every way of resolving that
 * disagreement except one destroys somebody's words. The one is stamp against stamp: the client
 * mints a stamp beside the text it stores, sends that stamp with the text, and the server
 * writes only what is newer than what it already holds.
 */

const realFetch = globalThis.fetch;

interface Recorded {
	url: string;
	method: string;
	body: { draft: string | null; updated_at: string } | null;
}

let requests: Recorded[] = [];

/**
 * The endpoint's answer, in the shape the server actually gives it: `200 {"stored": …}`, never
 * a bare `204`.
 *
 * A refusal is not an error — an older stamp is what typing on two devices looks like, and a
 * 4xx would spend the client-error budget that revokes this device — so the ONLY thing that
 * separates "the server kept my text" from "the server dropped it" is this bit. Answering
 * every push `stored: true` in a test would hide the whole of the case below.
 */
function answers(stored: boolean): Response {
	return new Response(JSON.stringify({ stored }), {
		status: 200,
		headers: { "Content-Type": "application/json" },
	});
}

beforeEach(() => {
	requests = [];
	globalThis.fetch = ((input: string, init?: RequestInit) => {
		requests.push({
			url: String(input),
			method: init?.method ?? "GET",
			body: init?.body ? JSON.parse(String(init.body)) : null,
		});
		return Promise.resolve(answers(true));
	}) as typeof fetch;
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	composerFocused(null);
	vi.useRealTimers();
	await store.wipe();
});

/**
 * A delta row carrying a draft, or — with no third argument — one carrying none, which is how
 * the serialiser spells "there is no draft": both keys absent rather than null.
 */
function served(cid: string, draft?: string, at?: string): WireConversation {
	return draft === undefined
		? { id: cid }
		: { id: cid, draft, draft_updated_at: at };
}

/**
 * Put a draft in the store as the SERVER's, with a stamp of this test's choosing — the only
 * way to seed a known local stamp, since a keystroke stamps itself from the clock.
 */
async function seedSynced(
	cid: string,
	text: string,
	at: string,
): Promise<void> {
	await applyServedDrafts([served(cid, text, at)]);
}

/**
 * Advance the composer's silence by `ms`, then let the store catch up.
 *
 * The second half is not decoration. The push is a chain that begins with an IndexedDB read,
 * and an IndexedDB request completes on an event-loop turn rather than on a microtask — so
 * `advanceTimersByTimeAsync`, which drains microtasks, returns with the read still in flight
 * and every assertion about the request would be a race the test usually loses. Only
 * `setTimeout` is faked (`settings.test.tsx`'s rule), so `setImmediate` is still the real one
 * and yielding to it is what lets the store finish.
 */
async function quiet(ms: number): Promise<void> {
	await vi.advanceTimersByTimeAsync(ms);
	for (let turn = 0; turn < 5; turn += 1)
		await new Promise((resolve) => setImmediate(resolve));
}

const T2020 = "2020-01-01T00:00:00.000Z";
const T2021 = "2021-01-01T00:00:00.000Z";
const T2098 = "2098-01-01T00:00:00.000Z";
const T2099 = "2099-01-01T00:00:00.000Z";

describe("the apply rule, as a table", () => {
	it("takes a served draft that is NEWER than the local one", async () => {
		await seedSynced("1", "half a sentence", T2020);
		await applyServedDrafts([served("1", "a whole one", T2021)]);
		expect(await loadDraft("1")).toEqual({
			text: "a whole one",
			stamp: T2021,
			synced: true,
		});
	});

	it("refuses one that is older, and one stamped identically", async () => {
		await seedSynced("2", "what the phone has", T2021);
		await applyServedDrafts([served("2", "yesterday's", T2020)]);
		expect((await loadDraft("2")).text).toBe("what the phone has");
		// Equal is a refusal, not a rewrite: the same stamp is the same draft, and the pair
		// the server holds is already what this device holds.
		await applyServedDrafts([served("2", "a redelivery", T2021)]);
		expect((await loadDraft("2")).text).toBe("what the phone has");
	});

	it("refuses a newer one while THAT conversation's composer has focus", async () => {
		await seedSynced("3", "what I am writing", T2020);
		composerFocused("3");
		await applyServedDrafts([served("3", "from the phone", T2021)]);
		expect((await loadDraft("3")).text).toBe("what I am writing");

		// Focus in ANOTHER conversation shields nothing here — the rule is per composer, and a
		// global "somebody is typing somewhere" flag would freeze every other chat's draft.
		composerFocused("other");
		await applyServedDrafts([served("3", "from the phone", T2021)]);
		expect((await loadDraft("3")).text).toBe("from the phone");
	});

	it("clears a previously synced draft when the delta serves none", async () => {
		await seedSynced("4", "sent from the phone a moment ago", T2020);
		await applyServedDrafts([served("4")]);
		expect(await loadDraft("4")).toEqual({
			text: "",
			stamp: null,
			synced: false,
		});
	});

	it("refuses the CLEAR too while that composer has focus", async () => {
		// Focus short-circuits EVERYTHING, which is Android's `DraftSync.decide` first clause
		// and the sharper half of the rule: a composer under somebody's thumb is never
		// emptied, and it loses nothing, because its own next write carries a newer stamp.
		// Clearing the store under a field that still shows the words would be the same rule
		// half-applied — on screen, gone from the database, lost the moment they blur.
		await seedSynced("8", "still writing this", T2020);
		composerFocused("8");
		await applyServedDrafts([served("8")]);
		expect((await loadDraft("8")).text).toBe("still writing this");

		composerFocused(null);
		await applyServedDrafts([served("8")]);
		expect((await loadDraft("8")).text).toBe("");
	});

	it("keeps a draft the server was never told about when the delta serves none", async () => {
		// Typed offline, or inside the push debounce. Absence can only mean "the server
		// dropped it" for a draft the server was told about; here it means the server has
		// never heard of this conversation's draft, and clearing would eat the user's words.
		await saveDraft("5", "typed while offline");
		await applyServedDrafts([served("5")]);
		expect((await loadDraft("5")).text).toBe("typed while offline");
	});

	it("compares the two stamps and never this device's clock", async () => {
		// Both stamps are in the PAST. An implementation that asked "is this newer than now"
		// would refuse this, and every draft the user typed a minute ago with it.
		await seedSynced("6", "older", T2020);
		await applyServedDrafts([served("6", "newer", T2021)]);
		expect((await loadDraft("6")).text).toBe("newer");

		// Both are in the FUTURE, and the served one is newer than the clock but older than
		// what is held. An implementation that asked the same question the other way round
		// would take it and lose the newer draft.
		await seedSynced("7", "held", T2099);
		await applyServedDrafts([served("7", "stale", T2098)]);
		expect((await loadDraft("7")).text).toBe("held");
	});
});

describe("the push, and what it waits for", () => {
	it("stores the keystroke at once and sends nothing until the quiet has elapsed", async () => {
		// Faked before the save, because the save is what arms the timer being advanced.
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		await saveDraft("10", "half a sentence");

		// Local first, always: a tab closing in this window loses nothing.
		expect((await loadDraft("10")).text).toBe("half a sentence");
		expect(requests).toEqual([]);

		await quiet(DRAFT_PUSH_MS - 1);
		expect(requests).toEqual([]);

		await quiet(1);
		const stored = await loadDraft("10");
		expect(requests).toHaveLength(1);
		expect(requests[0]?.method).toBe("PUT");
		expect(requests[0]?.url).toBe("/api/v1/conversations/10/draft");
		// The stamp on the wire is the stamp in the store, minted when the text was written
		// and not when the timer fired. The server compares it against what it holds, so a
		// stamp read at push time would describe an instant the user had stopped typing at.
		expect(requests[0]?.body).toEqual({
			draft: "half a sentence",
			updated_at: stored.stamp,
		});
		expect((await loadDraft("10")).synced).toBe(true);
	});

	it("coalesces a burst into one request carrying the last text", async () => {
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		await saveDraft("11", "one");
		await quiet(DRAFT_PUSH_MS - 100);
		await saveDraft("11", "one two");
		await quiet(DRAFT_PUSH_MS - 100);
		// Two saves, more than 2 × the interval of wall time, and nothing sent: the timer is a
		// quiet period rather than a schedule. Sixty keystrokes a minute against a
		// `throttle:draft` of 60/min is the failure this prevents.
		expect(requests).toEqual([]);

		await quiet(100);
		expect(requests).toHaveLength(1);
		expect(requests[0]?.body?.draft).toBe("one two");
	});

	it("sends nothing for a save that changes nothing, and keeps the stamp it had", async () => {
		// The composer re-saves the draft it seeded itself with on entry, and re-saves one
		// this module applied from a delta. Restamping either would let merely OPENING a
		// conversation beat a newer draft on the phone.
		await seedSynced("12", "from the phone", T2020);
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		await saveDraft("12", "from the phone");
		await quiet(DRAFT_PUSH_MS * 2);
		expect(requests).toEqual([]);
		expect((await loadDraft("12")).stamp).toBe(T2020);
	});

	it("does not mark a draft synced when the store moved while the request was in flight", async () => {
		// `Date` is faked here as well as the timers, and it is load-bearing rather than tidy:
		// the stamp IS the draft's identity, so the save that lands mid-flight has to happen
		// at a different instant to be a different draft. Advancing the push interval moves
		// the clock with it, which is the same instant the real second keystroke would carry.
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout", "Date"] });
		await saveDraft("13", "see you at six");

		// A keystroke lands while the PUT is on the wire. `synced` is a claim about the
		// SERVER's copy, so it belongs to the text that was pushed: written onto this newer
		// sentence it says the server holds words it has never been told about, and the clear
		// arm below is what then deletes them. A send does the same thing in its harsher form,
		// through `draftSentIn` and the empty save that follows it.
		globalThis.fetch = (async (input: string, init?: RequestInit) => {
			requests.push({
				url: String(input),
				method: init?.method ?? "GET",
				body: init?.body ? JSON.parse(String(init.body)) : null,
			});
			await saveDraft("13", "see you at six, at the usual place");
			return answers(true);
		}) as typeof fetch;

		await quiet(DRAFT_PUSH_MS);

		expect(requests).toHaveLength(1);
		expect(requests[0]?.body?.draft).toBe("see you at six");
		expect((await loadDraft("13")).synced).toBe(false);

		// The harm, stated where the user would feel it: a delta serving no draft — the peer
		// replying, or this user sending from the phone — reaches the clear arm, which is
		// gated on `synced` alone. A sync this request did not earn deletes the sentence.
		await applyServedDrafts([served("13")]);

		expect((await loadDraft("13")).text).toBe(
			"see you at six, at the usual place",
		);
	});

	it("does not mark a draft synced when the server refused to store it", async () => {
		// The other way a `synced` can be unearned, and the one the request itself reports.
		// `SetDraft` refuses two kinds of write and keeps nothing either time: a stamp older
		// than what it holds, and — the case that costs a user words — a stamp from a device
		// whose clock runs ahead, inside the five seconds after that user's own send, where the
		// server cannot tell a genuinely new draft from the in-flight PUT carrying the sentence
		// it has just sent.
		globalThis.fetch = ((input: string, init?: RequestInit) => {
			requests.push({
				url: String(input),
				method: init?.method ?? "GET",
				body: init?.body ? JSON.parse(String(init.body)) : null,
			});
			return Promise.resolve(answers(false));
		}) as typeof fetch;
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });

		await saveDraft("14", "be there in ten");
		await quiet(DRAFT_PUSH_MS);

		expect(requests).toHaveLength(1);
		expect((await loadDraft("14")).synced).toBe(false);

		await applyServedDrafts([served("14")]);

		expect((await loadDraft("14")).text).toBe("be there in ten");
	});
});

describe("a send empties the composer, and the server has already been told", () => {
	it("clears the draft locally and spends no request", async () => {
		await seedSynced("20", "the message I just sent", T2020);
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });

		// What `Composer.tsx` does on submit: declare the send, then empty the field.
		draftSentIn("20");
		await saveDraft("20", "");
		await quiet(DRAFT_PUSH_MS * 2);

		expect((await loadDraft("20")).text).toBe("");
		// `SendMessage`'s step 3b cleared the row inside the send transaction. A PUT here
		// would be a second request for a clear that has already happened — and one whose
		// stamp the server would refuse anyway.
		expect(requests).toEqual([]);
		// And the server is known to hold none, so the next delta that serves none has nothing
		// left to clear.
		expect((await loadDraft("20")).synced).toBe(false);
	});

	it("pushes a null draft when the USER empties the composer instead", async () => {
		await seedSynced("21", "changed my mind", T2020);
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		await saveDraft("21", "");
		await quiet(DRAFT_PUSH_MS);

		// The contrast that proves the suppression above is scoped to a send: deleting a draft
		// must reach the other devices, or the phone would keep offering a sentence its owner
		// threw away.
		expect(requests).toHaveLength(1);
		expect(requests[0]?.body?.draft).toBeNull();
	});

	it("suppresses the send's own emptying and nothing after it", async () => {
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		draftSentIn("22");
		// The first save after the send consumes the marker whatever it is, so a send that
		// never produced an empty save cannot leave one behind to swallow a real clear later.
		await saveDraft("22", "the next sentence");
		await quiet(DRAFT_PUSH_MS);
		expect(requests).toHaveLength(1);

		await saveDraft("22", "");
		await quiet(DRAFT_PUSH_MS);
		expect(requests).toHaveLength(2);
		expect(requests[1]?.body?.draft).toBeNull();
	});
});
