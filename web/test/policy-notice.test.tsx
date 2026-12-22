// @vitest-environment happy-dom

import { readFileSync } from "node:fs";
import path from "node:path";
import type { ReactElement } from "react";
import { act, useState } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { endSession } from "../src/session/runtime";
import * as store from "../src/store/db";
import * as session from "../src/store/session";
import {
	conversationDelta,
	forgetPolicyNotice,
	getPolicyVersion,
} from "../src/sync/engine";
import { PolicyNotice } from "../src/ui/PolicyNotice";

/**
 * The one-time policy-change notice, and when it records agreement.
 *
 * `chat-info.test.tsx`'s arrangement: every case answers real `Response` objects from a route
 * table, and `conversationDelta()` is the real function from `sync/engine.ts` — so this
 * exercises `wire.ts`'s `policy_version`, the engine's state and `recordConsent` together.
 *
 * - Drawing the notice records nothing; the first use of the page while it is on screen does,
 *   once. A hidden tab, or a notice under `display: none` (the ≤760px layout with a
 *   conversation open), cannot be seen, so a use there records nothing.
 */

const SESSION = {
	token: "t",
	userId: "7",
	deviceId: "d1",
	deviceName: "this browser",
};

type Handler = (init: RequestInit | undefined) => Response | Promise<Response>;

let routes: Record<string, Handler>;
let calls: { key: string; body: unknown }[];
let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

function ok(body: unknown): Handler {
	return () => new Response(JSON.stringify(body), { status: 200 });
}

const RECORDED = ok({
	consent_version: 2,
	consented_at: "2026-09-22T00:00:00.000Z",
});

/** `GET /conversations`'s answer, with or without `policy_version`. */
function deltaAnswer(policyVersion?: number): Handler {
	return () =>
		new Response(
			JSON.stringify({
				conversations: [],
				users: [],
				next_since: null,
				has_more: false,
				...(policyVersion === undefined
					? {}
					: { policy_version: policyVersion }),
			}),
			{ status: 200 },
		);
}

function setVisibility(state: DocumentVisibilityState): void {
	Object.defineProperty(document, "visibilityState", {
		configurable: true,
		get: () => state,
	});
}

beforeEach(() => {
	(
		globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
	).IS_REACT_ACT_ENVIRONMENT = true;
	session.put(SESSION);
	forgetPolicyNotice();
	setVisibility("visible");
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
		// An unrouted request is a test asking a question it did not set up.
		if (!handler) return Promise.reject(new Error(`unrouted ${key}`));
		return Promise.resolve(handler(init));
	}) as unknown as typeof fetch;
});

afterEach(async () => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
	await store.wipe();
	session.clear();
	forgetPolicyNotice();
	setVisibility("visible");
});

async function render(element: ReactElement): Promise<void> {
	await act(async () => {
		root = createRoot(container);
		root.render(element);
	});
}

async function settle(turns = 3): Promise<void> {
	for (let index = 0; index < turns; index += 1)
		await act(async () => {
			await new Promise((resolve) => setTimeout(resolve, 0));
		});
}

/** A use of the page: what the notice's listener is waiting for. */
async function use(type: "pointerdown" | "keydown" = "pointerdown") {
	await act(async () => {
		document.body.dispatchEvent(new Event(type, { bubbles: true }));
	});
	await settle();
}

function consentPosts(): { key: string; body: unknown }[] {
	return calls.filter((call) => call.key === "POST /api/v1/me/consent");
}

it("shows the notice, its link and its status role, and records nothing for drawing it", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	routes["POST /api/v1/me/consent"] = RECORDED;

	await conversationDelta();
	await render(<PolicyNotice />);
	await settle();

	const notice = container.querySelector(".policy-notice");
	expect(notice?.getAttribute("role")).toBe("status");
	expect(container.textContent).toContain("We've updated our");
	const link = container.querySelector<HTMLAnchorElement>("a.policy-link");
	if (!link) throw new Error("no privacy policy link in the notice");
	expect(link.getAttribute("href")).toBe("/privacy?lang=en");
	expect(link.textContent).toBe("Privacy Policy");

	expect(consentPosts()).toHaveLength(0);
});

it("records on the first use of the page while the notice is on screen, once, whatever follows", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	routes["POST /api/v1/me/consent"] = RECORDED;
	await conversationDelta();

	// `ChatList` re-rendering for a reason unrelated to the notice.
	function Host() {
		const [n, setN] = useState(0);
		return (
			<>
				<button type="button" className="host-bump" onClick={() => setN(n + 1)}>
					{n}
				</button>
				<PolicyNotice />
			</>
		);
	}
	await render(<Host />);
	await settle();

	await use("keydown");
	expect(consentPosts()).toHaveLength(1);
	expect(consentPosts()[0]?.body).toEqual({ version: 2 });

	for (let index = 0; index < 3; index += 1) {
		await act(async () => {
			container.querySelector<HTMLButtonElement>(".host-bump")?.click();
		});
		await use();
	}
	// A later delta still naming 2 (it raced the write) does not re-arm it either.
	await conversationDelta();
	await use();

	expect(consentPosts()).toHaveLength(1);
});

it("records nothing from a hidden tab, and records on the first use once it is visible", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	routes["POST /api/v1/me/consent"] = RECORDED;
	setVisibility("hidden");
	// The background tab's reconnect: a delta lands and the notice renders unseen.
	await conversationDelta();
	await render(<PolicyNotice />);
	await use("keydown");
	expect(consentPosts()).toHaveLength(0);

	setVisibility("visible");
	await act(async () => {
		document.dispatchEvent(new Event("visibilitychange"));
	});
	await settle();
	expect(consentPosts(), "becoming visible is not use").toHaveLength(0);

	await use();
	expect(consentPosts()).toHaveLength(1);
});

it("records nothing while the notice is under display: none, as at 760px with a conversation open", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	routes["POST /api/v1/me/consent"] = RECORDED;
	await conversationDelta();
	container.style.display = "none";
	await render(<PolicyNotice />);

	// Typing in the open conversation while the list, and the notice in it, is hidden.
	await use("keydown");
	expect(consentPosts()).toHaveLength(0);

	container.style.display = "";
	await use();
	expect(consentPosts()).toHaveLength(1);
});

it("the close button says what it does, hides the notice, and records once and nothing further", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	routes["POST /api/v1/me/consent"] = RECORDED;
	await conversationDelta();
	await render(<PolicyNotice />);
	await settle();

	const dismiss = container.querySelector<HTMLButtonElement>(
		".policy-notice button",
	);
	if (!dismiss) throw new Error("no dismiss button on the notice");
	expect(dismiss.textContent).toBe("Dismiss");
	// A click is use (a screen reader's activation arrives as a click alone).
	await act(async () => {
		dismiss.click();
	});
	await settle();

	expect(container.querySelector(".policy-notice")).toBeNull();
	expect(consentPosts()).toHaveLength(1);
	await use();
	expect(consentPosts()).toHaveLength(1);
});

it("a delta without policy_version renders nothing, and clears a notice another device recorded", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	await conversationDelta();
	await render(<PolicyNotice />);
	await settle();
	expect(container.querySelector(".policy-notice")).not.toBeNull();

	// The phone recorded: the server stops naming the version, on every page.
	routes["GET /api/v1/conversations"] = deltaAnswer();
	await act(async () => {
		await conversationDelta();
	});
	await use();

	expect(container.querySelector(".policy-notice")).toBeNull();
	expect(consentPosts()).toHaveLength(0);
});

it("a failed post hides the notice, and the next delta naming the version brings it back for one more post", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	routes["POST /api/v1/me/consent"] = () =>
		new Response(JSON.stringify({ error: { code: "server_error" } }), {
			status: 500,
		});
	await conversationDelta();
	await render(<PolicyNotice />);
	await use();
	expect(consentPosts()).toHaveLength(1);
	expect(getPolicyVersion()).toBeNull();

	await use("keydown");
	expect(
		consentPosts(),
		"a failing server is not asked on every key",
	).toHaveLength(1);

	routes["POST /api/v1/me/consent"] = RECORDED;
	await act(async () => {
		await conversationDelta();
	});
	expect(getPolicyVersion()).toBe(2);
	await use();
	expect(consentPosts()).toHaveLength(2);
});

it("endSession forgets the notice, so the next account in this tab does not inherit it", async () => {
	routes["GET /api/v1/conversations"] = deltaAnswer(2);
	await conversationDelta();
	expect(getPolicyVersion()).toBe(2);

	await endSession();

	expect(getPolicyVersion()).toBeNull();
});

describe("the notice's place in the chat list", () => {
	it("mounts above the header, so it reads as an announcement rather than a header control", () => {
		// Asserted over the SOURCE, `status-strip.test.tsx`'s own precedent for exactly this
		// question: standing up the whole chat list to look at one banner's position would be
		// a great deal of arrangement for a fact a text search already answers precisely.
		const source = readFileSync(
			path.resolve(import.meta.dirname, "../src/ui/ChatList.tsx"),
			"utf8",
		);
		const notice = source.indexOf("<PolicyNotice />");
		const header = source.indexOf("<header");
		expect(
			notice,
			"<PolicyNotice /> is missing from ChatList.tsx",
		).toBeGreaterThan(-1);
		expect(header, "<header is missing from ChatList.tsx").toBeGreaterThan(-1);
		expect(notice).toBeLessThan(header);
	});
});
