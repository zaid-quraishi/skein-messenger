// @vitest-environment happy-dom
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, expect, it } from "vitest";
import { Settings } from "../src/ui/settings/Settings";

/** The settings pane's navigation, asserted by driving it. */

let container: HTMLDivElement;
let root: Root | null = null;
const realFetch = globalThis.fetch;

beforeEach(() => {
	container = document.createElement("div");
	document.body.append(container);
	// Refused rather than left to reach the network. Without this the reads resolve their
	// relative URLs against the test document's origin and genuinely dial localhost, which
	// prints a connection error per request into the suite's output — noise that makes a green
	// run look like a failing one.
	globalThis.fetch = () => Promise.reject(new Error("no server in this test"));
});

afterEach(() => {
	globalThis.fetch = realFetch;
	act(() => root?.unmount());
	root = null;
	container.remove();
});

/**
 * The rows currently on screen, in document order — the card counts as one, because it is the
 * profile's row however it is drawn.
 */
function rows(): HTMLButtonElement[] {
	return [...container.querySelectorAll(".settings-row, .settings-card")].map(
		(row) => row as HTMLButtonElement,
	);
}

function labels(): string[] {
	return rows().map((row) => row.textContent ?? "");
}

async function click(match: string): Promise<void> {
	const row = rows().find((each) => (each.textContent ?? "").includes(match));
	if (!row) throw new Error(`no row matching ${match}`);
	await act(async () => {
		row.click();
	});
}

async function back(): Promise<void> {
	await act(async () => {
		container.querySelector<HTMLButtonElement>(".settings-back")?.click();
	});
}

it("opens every hub row and comes back from it", async () => {
	await act(async () => {
		root = createRoot(container);
		root.render(<Settings me="1" onBack={() => {}} />);
	});

	const hub = labels();
	/* Every row that leads somewhere, driven one by one. */
	const opens = [
		"Profile",
		"Starred messages",
		"Notifications",
		"Privacy",
		"Linked devices",
		"Help",
	];
	expect(opens.every((label) => hub.some((each) => each.includes(label)))).toBe(
		true,
	);

	for (const label of opens) {
		await click(label);
		// A page, not the hub: the hub has no `.settings-back` (its back leaves the pane).
		expect(container.querySelector(".settings-back")).not.toBeNull();
		await back();
		expect(labels()).toEqual(hub);
	}
});

it("returns Privacy's children to Privacy and not to the hub", async () => {
	await act(async () => {
		root = createRoot(container);
		root.render(<Settings me="1" onBack={() => {}} />);
	});

	await click("Privacy");
	const privacy = labels();
	expect(privacy.some((each) => each.includes("Two-step PIN"))).toBe(true);
	expect(privacy.some((each) => each.includes("Blocked contacts"))).toBe(true);

	for (const label of ["Two-step PIN", "Blocked contacts"]) {
		await click(label);
		await back();
		expect(labels()).toEqual(privacy);
	}
});

it("renders the profile's two editable fields", async () => {
	await act(async () => {
		root = createRoot(container);
		root.render(<Settings me="1" onBack={() => {}} />);
	});

	await click("Profile");
	// Display name and About, and no third: the username is immutable and is not a field of
	// `PATCH /me/profile`, so a page offering to edit it would offer a request that does not
	// exist.
	expect(container.querySelectorAll(".settings-field input").length).toBe(2);
});
