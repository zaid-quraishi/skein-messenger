// @vitest-environment happy-dom
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, expect, it, vi } from "vitest";

/** What the unpaired browser says. */

vi.mock("qrcode.react", () => ({
	QRCodeSVG: ({ value }: { value: string }) => (
		<span data-testid="qr" data-value={value} />
	),
}));

/**
 * Collecting a pairing starts a socket, a drainer and a sync against no server. None of that
 * is what this file is about, and `test/pairing.test.tsx` stubs it for the same reason.
 */
vi.mock("../src/session/runtime", () => ({
	startSession: vi.fn(),
	endSession: vi.fn(async () => {}),
	socketState: () => "disconnected" as const,
	subscribeSocketState: () => () => {},
}));

const CODE = "K7MPX4QZ";

let container: HTMLDivElement;
let root: Root | null = null;
let requested: string[] = [];

beforeEach(() => {
	requested = [];
	container = document.createElement("div");
	document.body.append(container);
	vi.stubGlobal(
		"fetch",
		vi.fn(async (input: string, init?: RequestInit) => {
			requested.push(`${init?.method ?? "GET"} ${String(input)}`);
			if (
				String(input).endsWith("/api/v1/link") &&
				(init?.method ?? "GET") === "POST"
			) {
				return new Response(
					JSON.stringify({
						code: CODE,
						secret: "a-secret-this-file-never-looks-at",
						expires_at: new Date(Date.now() + 120_000).toISOString(),
					}),
					{ status: 200, headers: { "Content-Type": "application/json" } },
				);
			}
			return new Response(JSON.stringify({ status: "pending" }), {
				status: 200,
				headers: { "Content-Type": "application/json" },
			});
		}),
	);
});

afterEach(() => {
	act(() => root?.unmount());
	root = null;
	container.remove();
	vi.unstubAllGlobals();
});

async function render(): Promise<void> {
	const { Pairing } = await import("../src/ui/Pairing");
	await act(async () => {
		root = createRoot(container);
		root.render(<Pairing />);
	});
	// The establish resolves on a microtask; let it land so the code is on screen.
	await act(async () => {
		await Promise.resolve();
	});
}

it("shows the three claims beside the code, in order, displacing nothing", async () => {
	await render();

	// The pairing panel is intact: the code twice from one value, and the expiry.
	expect(container.querySelector("output.code")?.textContent).toBe(CODE);
	expect(
		container.querySelector("[data-testid='qr']")?.getAttribute("data-value"),
	).toBe(CODE);
	expect(container.textContent).toContain("Expires in");

	const text = container.textContent ?? "";
	const search = text.indexOf("Find anything you have ever said");
	const threads = text.indexOf("Replies that do not bury the room");
	const organise = text.indexOf(
		"Built for two hundred conversations, not twenty",
	);
	expect(search).toBeGreaterThan(-1);
	expect(threads).toBeGreaterThan(search);
	expect(organise).toBeGreaterThan(threads);

	const panel = container.querySelector(".pairing-panel");
	const intro = container.querySelector(".intro");
	if (!panel || !intro) throw new Error("the unpaired screen lost a half");
	expect(
		panel.compareDocumentPosition(intro) & Node.DOCUMENT_POSITION_FOLLOWING,
	).toBeTruthy();
});

it("links the privacy policy and nothing more, and records no agreement", async () => {
	await render();

	expect(container.querySelector(".disclosure-details")).toBeNull();
	expect(
		container.textContent?.includes(
			"stored on our server in a form the server can read",
		),
	).toBe(false);

	// A plain link to the policy stands where it stood.
	const policy = container.querySelector<HTMLAnchorElement>(
		'a[href="/privacy?lang=en"]',
	);
	if (!policy) throw new Error("no privacy policy link on the pairing screen");
	expect(policy.textContent).toBe("Privacy Policy");
	// In a new tab, with `noopener`: this tab holds a live pairing attempt, and navigating it
	// away ends the pairing session and burns the code — `Disclosure.tsx`'s old reasoning,
	// unchanged by the panel's removal.
	expect(policy.getAttribute("target")).toBe("_blank");
	expect(policy.getAttribute("rel")?.split(/\s+/)).toContain("noopener");

	/*
	 * No agreement is asked and none is recorded. A browser session comes into existence only
	 * by pairing with a phone that has already been asked, so there is no account here for a
	 * second answer to belong to. Every request this screen makes is still the pairing
	 * exchange.
	 */
	expect(requested.length).toBeGreaterThan(0);
	expect(requested.every((call) => call.includes("/api/v1/link"))).toBe(true);
	expect(requested.some((call) => call.includes("consent"))).toBe(false);

	// Quiet, and never untrue: cheap insurance against a future addition to this screen, even
	// though nothing on it claims this any more.
	const text = (container.textContent ?? "").toLowerCase();
	for (const banned of [
		"end-to-end",
		"end to end",
		"encrypted at rest",
		"cannot read",
		"can't read",
	]) {
		expect(text).not.toContain(banned);
	}
});

it("says which of the features it names are only in the phone app", async () => {
	await render();
	const intro = container.querySelector(".intro")?.textContent ?? "";
	expect(intro).toContain("Search every message");
	expect(intro).toContain("without message search, threads or locked chats");
});
