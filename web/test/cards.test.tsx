// @vitest-environment happy-dom
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { t } from "../src/i18n";
import type { WireContact, WireLocation } from "../src/protocol/wire";
import type { LocalUser } from "../src/store/map";
import {
	ContactCard,
	formatCoordinate,
	geoUri,
	LocationCard,
} from "../src/ui/Cards";

/**
 * The two bubble cards, asserted in a real document.
 *
 * These are rendering properties rather than store properties, so they are asserted by
 * rendering — the same rig `pairing.test.tsx` established, minus the virtualiser, because a
 * card is a renderer of one wire object and needs no transcript around it.
 */

let container: HTMLDivElement;
let root: Root | null = null;

beforeEach(() => {
	container = document.createElement("div");
	document.body.append(container);
});

afterEach(() => {
	act(() => root?.unmount());
	root = null;
	container.remove();
});

function render(node: React.ReactNode) {
	act(() => {
		root = createRoot(container);
		root.render(node);
	});
}

function user(over: Partial<LocalUser> = {}): LocalUser {
	return {
		id: "42",
		username: "priya",
		display_name: "Priya",
		avatar_url: null,
		about: null,
		deleted: false,
		...over,
	};
}

const CARRIED: WireContact = {
	user_id: "42",
	username: "priya_old",
	display_name: "Priya Old-Name",
	avatar_url: null,
};

describe("a contact card", () => {
	it("renders the CURRENT profile when the store holds one", () => {
		// The card is a reference, not a copy: the person renamed after this message was
		// serialised, and the local `users` row is by construction the later answer.
		render(
			<ContactCard contact={CARRIED} users={new Map([[user().id, user()]])} />,
		);
		expect(container.textContent).toContain("Priya");
		expect(container.textContent).toContain("@priya");
		expect(container.textContent).not.toContain("Old-Name");
		expect(container.textContent).not.toContain("priya_old");
	});

	it("falls back to the carried values for a user it has never synced", () => {
		render(<ContactCard contact={CARRIED} users={new Map()} />);
		expect(container.textContent).toContain("Priya Old-Name");
		expect(container.textContent).toContain("@priya_old");
	});

	it("prefers the local row WHOLE, so a dropped display name stays dropped", () => {
		/*
		 * The all-or-nothing rule, and the one case that distinguishes it from a
		 * field-by-field `??` chain: the person still exists locally and has deliberately no
		 * display name, so the handle is what they answer to. Filling the hole from the
		 * carried copy would put a name they have dropped back on the screen — the exact
		 * staleness the preference exists to remove.
		 */
		render(
			<ContactCard
				contact={CARRIED}
				users={new Map([["42", user({ display_name: null })]])}
			/>,
		);
		expect(container.textContent).toContain("@priya");
		expect(container.textContent).not.toContain("Priya Old-Name");
	});

	it("renders the tombstone for a deleted account, name and monogram both, over the carried copy", () => {
		render(
			<ContactCard
				contact={CARRIED}
				users={
					new Map([
						["42", user({ deleted: true, display_name: null, username: null })],
					])
				}
			/>,
		);
		expect(container.textContent).toContain(t("deleted_account"));
		expect(container.textContent).not.toContain("Priya");
		expect(container.textContent).not.toContain("@priya");
		// The monogram is a bare "?", never an initial of "Deleted account" or the carried
		// handle — `Media.tsx`'s `deleted` prop, threaded through from here.
		expect(container.querySelector(".avatar-fallback")?.textContent).toBe("?");
	});

	it("names the subject 'Contact' when nothing at all identifies them", () => {
		render(
			<ContactCard
				contact={{ user_id: "42", username: null, display_name: null }}
				users={new Map()}
			/>,
		);
		expect(container.textContent).toContain("Contact");
	});

	it("offers the conversation only when the caller supplies one to open", () => {
		render(<ContactCard contact={CARRIED} users={new Map()} />);
		expect(container.querySelector("button")).toBeNull();

		act(() => root?.unmount());
		root = null;
		let opened = 0;
		render(
			<ContactCard
				contact={CARRIED}
				users={new Map()}
				onOpen={() => {
					opened += 1;
				}}
			/>,
		);
		const button = container.querySelector("button");
		expect(button).not.toBeNull();
		act(() => button?.click());
		expect(opened).toBe(1);
	});
});

describe("a location card", () => {
	const AT: WireLocation = {
		lat: 19.076,
		lng: 72.8777,
		label: "Gateway of India",
	};

	it("renders its label and its coordinates, and links to a geo: URI", () => {
		render(<LocationCard location={AT} />);
		expect(container.textContent).toContain("Gateway of India");
		expect(container.textContent).toContain("19.076, 72.8777");
		expect(container.querySelector("a")?.getAttribute("href")).toBe(
			"geo:19.076,72.8777?q=19.076,72.8777(Gateway%20of%20India)",
		);
	});

	it("still renders when there is no label", () => {
		// The coordinate IS the content. A card that vanished for want of a caption would drop
		// the whole message.
		render(<LocationCard location={{ lat: 19.076, lng: 72.8777 }} />);
		expect(container.textContent).toContain("19.076, 72.8777");
		expect(container.querySelector("a")?.getAttribute("href")).toBe(
			"geo:19.076,72.8777?q=19.076,72.8777",
		);
	});

	it("requests NO third-party image of any kind", () => {
		render(<LocationCard location={AT} />);
		expect(container.querySelectorAll("img")).toHaveLength(0);
		expect(container.innerHTML).not.toContain("http");
	});
});

describe("both objects reach the store at all", () => {
	/* The half of this that was actually broken. */
	it("survives the real merge path", async () => {
		const store = await import("../src/store/db");
		await store.applyBatch({
			cid: "91",
			messages: [
				{
					id: 1001,
					seq: 5,
					rev: 5,
					type: "contact",
					created_at: "2026-08-30T10:00:00Z",
					contact: CARRIED,
				},
				{
					id: 1002,
					seq: 6,
					rev: 6,
					type: "location",
					created_at: "2026-08-30T10:01:00Z",
					location: { lat: 19.076, lng: 72.8777, label: "Gateway of India" },
				},
			] as unknown as import("../src/protocol/wire").WireMessage[],
			lastRev: 6,
			lastSeq: 6,
			hasMore: false,
		});

		const rows = await store.messagesOf("91");
		expect(rows[0]?.contact).toEqual(CARRIED);
		expect(rows[1]?.location).toEqual({
			lat: 19.076,
			lng: 72.8777,
			label: "Gateway of India",
		});
		// Absence is authoritative, the poll's rule: a row carrying neither holds neither.
		expect(rows[0]?.location).toBeNull();
		expect(rows[1]?.contact).toBeNull();

		await store.wipe();
	});
});

describe("the coordinate and the URI", () => {
	it("prints four decimal places and drops trailing zeros, as Android does", () => {
		expect(formatCoordinate(19.0759837, 72.87765432)).toBe("19.076, 72.8777");
		expect(formatCoordinate(0, -0.5)).toBe("0, -0.5");
	});

	it("percent-encodes the label, which is the only user text in the URI", () => {
		expect(geoUri({ lat: 1, lng: 2, label: "Ravi's café & bar" })).toBe(
			"geo:1,2?q=1,2(Ravi's%20caf%C3%A9%20%26%20bar)",
		);
	});
});
