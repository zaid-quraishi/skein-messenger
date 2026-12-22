// @vitest-environment happy-dom
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

/**
 * The pairing screen's security properties.
 *
 * "The QR payload must not contain the secret" cannot be asserted by searching the rendered
 * SVG, and the reason is the point of the assertion: a QR encodes its payload into path
 * geometry, so a secret placed inside one would not appear as a substring anywhere in the
 * document.
 */

const captured: { value: string | null } = { value: null };

vi.mock("qrcode.react", () => ({
	QRCodeSVG: ({ value }: { value: string }) => {
		captured.value = value;
		return null;
	},
}));

/**
 * The session runtime is stubbed, and only its `startSession`.
 *
 * Collecting a pairing starts a socket, a drainer and a sync — none of which this file is
 * about, all of which would run against no server for the life of the suite. What IS about
 * this file is everything that happens on the way there, which is where the profile row below
 * is written.
 */
vi.mock("../src/session/runtime", () => ({
	startSession: vi.fn(),
	endSession: vi.fn(async () => {}),
	socketState: () => "disconnected" as const,
	subscribeSocketState: () => () => {},
}));

const CODE = "K7MPX4";
const SECRET = "s3cr3t-a-very-long-high-entropy-value-0123456789";

let container: HTMLDivElement;
let root: Root;

/**
 * Milliseconds from now that the stubbed establish reports as the session's expiry. A negative
 * value hands the client a session that is already dead, which is how the stop-at-expiry case
 * is driven without waiting two minutes.
 */
let expiresInMs = 120_000;

function stubFetch() {
	return vi.fn(async (input: string, init?: RequestInit) => {
		if (
			String(input).endsWith("/api/v1/link") &&
			(init?.method ?? "GET") === "POST"
		) {
			return new Response(
				JSON.stringify({
					code: CODE,
					secret: SECRET,
					expires_at: new Date(Date.now() + expiresInMs).toISOString(),
				}),
				{ status: 200, headers: { "Content-Type": "application/json" } },
			);
		}
		return new Response(JSON.stringify({ status: "pending" }), {
			status: 200,
			headers: { "Content-Type": "application/json" },
		});
	});
}

beforeEach(() => {
	captured.value = null;
	expiresInMs = 120_000;
	localStorage.clear();
	container = document.createElement("div");
	document.body.append(container);
	vi.stubGlobal("fetch", stubFetch());
});

afterEach(() => {
	act(() => root?.unmount());
	container.remove();
	vi.unstubAllGlobals();
	vi.useRealTimers();
});

async function render() {
	const { Pairing } = await import("../src/ui/Pairing");
	await act(async () => {
		root = createRoot(container);
		root.render(<Pairing />);
	});
	// The establish request resolves on a microtask; let it land before asserting.
	await act(async () => {
		await Promise.resolve();
	});
}

describe("the pairing screen", () => {
	it("puts the CODE in the QR, and nothing else", async () => {
		await render();
		// Exact equality, not a containment check: the payload is the bare pairing code — no
		// URL, no `skein://` scheme, no wrapper. A QR carrying a link is a link, and a pairing
		// code must never be actionable from one.
		expect(captured.value).toBe(CODE);
	});

	it("NEVER renders the secret", async () => {
		await render();
		expect(document.body.innerHTML).toContain(CODE);
		expect(document.body.innerHTML).not.toContain(SECRET);
		// Belt and braces on the sharpest edge: not in an attribute either, however the markup
		// was assembled.
		expect(document.body.outerHTML).not.toContain(SECRET);
	});

	it("NEVER writes the secret to storage", async () => {
		await render();
		const stored = Object.keys(localStorage)
			.map((key) => `${key}=${localStorage.getItem(key)}`)
			.join("\n");
		expect(stored).not.toContain(SECRET);
		// And no session either: a pairing that has not been collected has produced no
		// credential, because the token is minted at collection and never before it.
		expect(localStorage.getItem("skein.session")).toBeNull();
	});

	it("renders the typed code beside the QR, so a camera is never required", async () => {
		await render();
		expect(document.body.textContent).toContain(CODE);
	});

	it("offers no field that accepts an email address or a login code", async () => {
		await render();
		// A web session comes into existence ONLY through pairing. There is no email-code path
		// to a browser session, and this screen must not become a second one.
		expect(container.querySelectorAll("input")).toHaveLength(0);
		expect(container.querySelectorAll("form")).toHaveLength(0);
	});

	it("writes the collected USER into the store, before the paired screen renders", async () => {
		const store = await import("../src/store/db");
		await store.wipe();
		// The collection answers for real this time: a token, the device row, and the `user`
		// the socket's own `private-user.{id}` channel is derived from.
		vi.stubGlobal(
			"fetch",
			vi.fn(async (input: string, init?: RequestInit) => {
				if (
					String(input).endsWith("/api/v1/link") &&
					(init?.method ?? "GET") === "POST"
				) {
					return new Response(
						JSON.stringify({
							code: CODE,
							secret: SECRET,
							expires_at: new Date(Date.now() + 120_000).toISOString(),
						}),
						{ status: 200 },
					);
				}
				return new Response(
					JSON.stringify({
						token: "tok",
						user: {
							id: 7,
							username: "ana",
							display_name: "Ana",
							about: "in a meeting",
						},
						device: { id: 42, name: "this browser" },
					}),
					{ status: 200 },
				);
			}),
		);

		// Only `setTimeout` is faked, so `Date` stays real (the screen computes its own
		// deadline from the establish response) and `fake-indexeddb` keeps working.
		vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
		await render();
		// The first poll is two seconds after the code appears: a collection is a thing the
		// user does on their phone, not something to hammer the endpoint for.
		await act(async () => {
			await vi.advanceTimersByTimeAsync(2_100);
		});
		vi.useRealTimers();
		// The store write the collect awaits settles across macrotasks rather than microtasks,
		// so the loop is what the assertion synchronises on.
		for (let turn = 0; turn < 4; turn += 1)
			await act(async () => {
				await new Promise((resolve) => setTimeout(resolve, 0));
			});

		const self = await store.user("7");
		expect(self?.display_name).toBe("Ana");
		expect(self?.username).toBe("ana");
		expect(self?.about).toBe("in a meeting");
		await store.wipe();
	});

	it("STOPS POLLING at expiry without waiting to be refused", async () => {
		/*
		 * The client knows its own deadline, so it stops on its own. Left to the server's
		 * refusal, a poll would keep running against any endpoint that kept answering
		 * "pending" — and sixty client errors inside a minute REVOKES THE DEVICE, whose only
		 * recovery is walking back to the phone and pairing again. This is the single most
		 * expensive way for a browser client to fail, and this test is what keeps the guard.
		 */
		vi.useFakeTimers();
		expiresInMs = -1_000;
		await render();

		const before = (globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls
			.length;
		await act(async () => {
			await vi.advanceTimersByTimeAsync(30_000);
		});

		// Not one further request: the first poll tick found the deadline passed and stopped.
		expect(
			(globalThis.fetch as ReturnType<typeof vi.fn>).mock.calls.length,
		).toBe(before);
		// And the user is offered a NEW session rather than the dead one.
		expect(container.textContent).toContain("Show a new code");
	});
});
