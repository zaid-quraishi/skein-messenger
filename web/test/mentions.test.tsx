// @vitest-environment happy-dom
import { act } from "react";
import { createRoot } from "react-dom/client";
import { describe, expect, it } from "vitest";
import { highlightMentions } from "../src/format/render";
import type { WireId } from "../src/protocol/wire";
import { toLocalUser } from "../src/store/map";
import { insertMention, matchMentions } from "../src/ui/composer/mentions";

/**
 * Mentions, both halves.
 *
 * `highlightMentions` returns a node list, and the property under test is which characters end
 * up inside a `<strong>` — not which array elements exist. Rendering it and reading the
 * emboldened text back is therefore the assertion, and it catches the failure a shape check
 * would not: a split that drops or duplicates a slice of the body still produces the right
 * number of parts.
 */

function user(id: string, username: string, displayName?: string) {
	return toLocalUser({
		id,
		username,
		display_name: displayName ?? null,
	});
}

/**
 * Render a highlight and read back what was emboldened, plus the full text so a case can
 * assert the body survived intact.
 */
function render(
	body: string,
	mentions: WireId[],
	users: ReturnType<typeof user>[],
): { bold: string[]; text: string } {
	const container = document.createElement("div");
	const root = createRoot(container);
	act(() => {
		root.render(
			<p>
				{highlightMentions(
					body,
					mentions,
					new Map(users.map((u) => [u.id, u])),
				)}
			</p>,
		);
	});
	const bold = [...container.querySelectorAll("strong")].map(
		(node) => node.textContent ?? "",
	);
	const text = container.textContent ?? "";
	act(() => root.unmount());
	return { bold, text };
}

const ASHA = user("7", "asha", "Asha Rao");
const BOB = user("9", "bob", "Bob");

describe("the highlight comes from the resolved list", () => {
	it("emboldens a resolved handle and leaves an unresolved one plain", () => {
		// The @-run for `bob` is username-shaped and the old regex emboldened it. The server
		// resolved only `asha` — `bob` may have left the conversation, or never been in it —
		// so `bob` is text, which is the whole of "wrong in both directions" fixed in the
		// direction a reader could see.
		const { bold, text } = render("hi @asha and @bob", [ASHA.id], [ASHA, BOB]);
		expect(bold).toEqual(["@asha"]);
		expect(text).toBe("hi @asha and @bob");
	});

	it("emboldens nothing in a body whose only @-run is a URL nobody was mentioned in", () => {
		// `MENTION_RUN` emboldened this: it looked at the body and saw something
		// username-shaped after an `@`. The resolved list is empty, so nothing is a mention.
		const { bold, text } = render("read https://x.com/@asha now", [], [ASHA]);
		expect(bold).toEqual([]);
		expect(text).toBe("read https://x.com/@asha now");
	});

	it("does not read an email tail as a second sighting of a mentioned handle", () => {
		// The server's own left boundary, mirrored: `bob@asha.com` produces no candidate for
		// `asha`, so it must produce no highlight either even though `asha` IS mentioned two
		// words later.
		const { bold } = render(
			"mail bob@asha.com then thank @asha",
			[ASHA.id],
			[ASHA],
		);
		expect(bold).toEqual(["@asha"]);
	});

	it("prefers the longer handle where one is a prefix of another", () => {
		const ashanti = user("11", "ashanti");
		const { bold } = render(
			"welcome @ashanti",
			[ASHA.id, ashanti.id],
			[ASHA, ashanti],
		);
		expect(bold).toEqual(["@ashanti"]);
	});

	it("matches case-insensitively, because usernames are citext", () => {
		const { bold } = render("thanks @ASHA", [ASHA.id], [ASHA]);
		expect(bold).toEqual(["@ASHA"]);
	});

	it("treats a handle as literal text rather than as a pattern", () => {
		// The escaping, asserted from both sides: a handle carrying a regex metacharacter
		// matches itself, and does NOT match what that metacharacter would have matched. This
		// is the direction the old regex could not serve at all — a handle outside its
		// character class was invisible to it.
		const odd = user("13", "a.c");
		expect(render("hi @a.c", [odd.id], [odd]).bold).toEqual(["@a.c"]);
		expect(render("hi @abc", [odd.id], [odd]).bold).toEqual([]);
	});

	it("emboldens nothing for a mentioned id whose profile is not held", () => {
		// The honest failure: with no handle there is no run to find, and guessing at one
		// would be the regex again.
		const { bold, text } = render("hi @asha", [ASHA.id], []);
		expect(bold).toEqual([]);
		expect(text).toBe("hi @asha");
	});

	it("keeps every character of a body with several mentions", () => {
		const { bold, text } = render(
			"@asha and @bob, both of you",
			[ASHA.id, BOB.id],
			[ASHA, BOB],
		);
		expect(bold).toEqual(["@asha", "@bob"]);
		expect(text).toBe("@asha and @bob, both of you");
	});
});

const CANDIDATES = [
	{ username: "asha", name: "Asha Rao" },
	{ username: "ashanti", name: "Ashanti" },
	{ username: "bob", name: "Bob" },
	{ username: "carol", name: "Carol" },
	{ username: "dev", name: "Dev" },
	{ username: "eve", name: "Eve" },
];

const handles = (matches: { username: string }[]) =>
	matches.map((m) => m.username);

describe("the composer's @-autocomplete", () => {
	it("is armed only while the trailing token is an @-run", () => {
		// Position is the whole rule. A mid-sentence `@` is prose; a trailing one is somebody
		// mid-handle.
		expect(matchMentions("email me @ home", CANDIDATES)).toEqual([]);
		expect(handles(matchMentions("hi @as", CANDIDATES))).toEqual([
			"asha",
			"ashanti",
		]);
	});

	it("disarms on the space that ends the run", () => {
		expect(matchMentions("hi @asha ", CANDIDATES)).toEqual([]);
	});

	it("disarms on a newline, which this composer's Shift+Enter produces", () => {
		expect(matchMentions("hi @asha\n", CANDIDATES)).toEqual([]);
		expect(handles(matchMentions("hi\n@as", CANDIDATES))).toEqual([
			"asha",
			"ashanti",
		]);
	});

	it("matches the display name as well as the handle, case-insensitively", () => {
		expect(handles(matchMentions("hi @CAR", CANDIDATES))).toEqual(["carol"]);
		expect(handles(matchMentions("hi @Asha R", CANDIDATES))).toEqual([]);
		// The display name half: "Bob" is reachable by its name even though the prefix is
		// capitalised differently from the handle.
		expect(handles(matchMentions("hi @Bo", CANDIDATES))).toEqual(["bob"]);
	});

	it("answers a bare @ with the room, capped at four chips", () => {
		expect(handles(matchMentions("hi @", CANDIDATES))).toEqual([
			"asha",
			"ashanti",
			"bob",
			"carol",
		]);
	});

	it("replaces the trailing run and ends it with a space", () => {
		// The trailing space is what disarms the row, so a chip cannot re-offer the handle it
		// has just written.
		expect(insertMention("hi @as", "asha")).toBe("hi @asha ");
		expect(insertMention("@as", "asha")).toBe("@asha ");
		expect(insertMention("hi @", "asha")).toBe("hi @asha ");
		expect(matchMentions(insertMention("hi @as", "asha"), CANDIDATES)).toEqual(
			[],
		);
	});

	it("replaces only the trailing run, leaving an earlier @ alone", () => {
		expect(insertMention("mail a@b.com then @as", "asha")).toBe(
			"mail a@b.com then @asha ",
		);
		expect(insertMention("hi @bob and @as", "asha")).toBe("hi @bob and @asha ");
	});
});
