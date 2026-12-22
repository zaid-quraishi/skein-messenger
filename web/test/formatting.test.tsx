// @vitest-environment happy-dom
import { readdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { act } from "react";
import { createRoot } from "react-dom/client";
import { describe, expect, it } from "vitest";
import { plain } from "../src/format/plain";
import { renderBody, renderFormatted } from "../src/format/render";
import { t } from "../src/i18n";
import type { WireId } from "../src/protocol/wire";
import { toLocalUser } from "../src/store/map";
import {
	type Chord,
	FORMAT_ACTIONS,
	FormatBar,
	type FormatMarker,
	shortcutMarker,
	toggleMarker,
} from "../src/ui/composer/formatting";
import { previewLabel } from "../src/ui/preview";

/**
 * Inline formatting on the screen and in the composer.
 *
 * `test/parse.test.ts` proves the GRAMMAR against the shared fixture and is the file that keeps
 * this client in step with the phone.
 */

function user(id: string, username: string) {
	return toLocalUser({ id, username, display_name: null });
}

const ASHA = user("7", "asha");
/**
 * A handle carrying an underscore, which is the only character a run boundary can fall on
 * inside one: `_` is both a marker and a closing flank.
 */
const BOB = user("9", "bob_smith");

/**
 * Render a body and read back the DOM: the full text, and the text inside each kind of element
 * the renderer is allowed to produce.
 */
function render(
	body: string,
	mentions: WireId[] = [],
	users: ReturnType<typeof user>[] = [],
) {
	const container = document.createElement("div");
	const root = createRoot(container);
	act(() => {
		root.render(
			<p>{renderBody(body, mentions, new Map(users.map((u) => [u.id, u])))}</p>,
		);
	});
	const inside = (selector: string) =>
		[...container.querySelectorAll(selector)].map(
			(node) => node.textContent ?? "",
		);
	const result = {
		text: container.textContent ?? "",
		bold: inside("strong"),
		italic: inside("em"),
		strike: inside("s"),
		mono: inside("code"),
	};
	act(() => root.unmount());
	return result;
}

describe("a styled body in the DOM", () => {
	it("leaves a body with no marker as bare text", () => {
		const shown = render("hello there");
		expect(shown).toEqual({
			text: "hello there",
			bold: [],
			italic: [],
			strike: [],
			mono: [],
		});
	});

	it("draws each of the four styles with its own element", () => {
		expect(render("*bold*").bold).toEqual(["bold"]);
		expect(render("_italic_").italic).toEqual(["italic"]);
		expect(render("~gone~").strike).toEqual(["gone"]);
		expect(render("`mono`").mono).toEqual(["mono"]);
	});

	it("removes the markers that formed a span and keeps the ones that did not", () => {
		expect(render("*bold*").text).toBe("bold");
		// The unmatched marker is text, on screen as well as in `plain()`. A renderer that
		// stripped every marker instead of every PAIR would silently edit this message.
		expect(render("*bold").text).toBe("*bold");
		expect(render("*bold").bold).toEqual([]);
		expect(render("2*3").text).toBe("2*3");
	});

	it("nests a span inside another and gives the middle run both elements", () => {
		const shown = render("*bold _and italic_ here*");
		expect(shown.text).toBe("bold and italic here");
		expect(shown.bold).toEqual(["bold ", "and italic", " here"]);
		expect(shown.italic).toEqual(["and italic"]);
	});

	it("emits monospace content verbatim", () => {
		// D-MONO-ISOLATED on screen: the asterisks inside backticks are characters, not a
		// span.
		const shown = render("`*x*`");
		expect(shown.mono).toEqual(["*x*"]);
		expect(shown.bold).toEqual([]);
		expect(shown.text).toBe("*x*");
	});

	it("makes a mention inside a bold run both bold and emboldened", () => {
		const shown = render("*hi @asha*", [ASHA.id], [ASHA]);
		expect(shown.text).toBe("hi @asha");
		expect(shown.bold).toEqual(["hi @asha", "@asha"]);
	});

	it("emboldens a handle that straddles two runs along its whole length", () => {
		// `*@bob*_smith` parses to `B[@bob]` then `_smith` — the closing `*` is followed by
		// `_`, which is a closing flank — and what the reader sees is one handle, `@bob_smith`.
		// A mention pass run PER RUN is handed `@bob` and `_smith` separately and finds the
		// handle in neither, so it went unmarked here while the phone, which joins first,
		// marked all of it. The shared fixture cannot see this: it describes `parse()` and this
		// is the composition on top, so it is pinned here and in Android's `StyledBodyTest`.
		const shown = render("*@bob*_smith", [BOB.id], [BOB]);
		expect(shown.text).toBe("@bob_smith");
		// Three <strong> in document order: the bold run, the mention's slice nested inside
		// it, and the mention's slice in the unstyled run that follows.
		expect(shown.bold).toEqual(["@bob", "@bob", "_smith"]);
	});

	it("still highlights a mention in a body that carries a lone marker", () => {
		const shown = render("2*3 @asha", [ASHA.id], [ASHA]);
		expect(shown.text).toBe("2*3 @asha");
		expect(shown.bold).toEqual(["@asha"]);
	});

	it("styles a body with no mention list at all", () => {
		// `renderFormatted` — the composer's reply banner, which holds a preview string and no
		// message to take a mention list from.
		const container = document.createElement("div");
		const root = createRoot(container);
		act(() => {
			root.render(<p>{renderFormatted("say ~no~ more")}</p>);
		});
		expect(container.textContent).toBe("say no more");
		expect(container.querySelector("s")?.textContent).toBe("no");
		act(() => root.unmount());
	});
});

describe("the surfaces that strip instead", () => {
	it("shows the chat-list preview with no markers and no lost characters", () => {
		expect(previewLabel("*done* and 2*3")).toBe("done and 2*3");
	});

	it("strips a media caption but not the label in front of it", () => {
		// The label is this client's word for a wire marker and has no markers to strip; the
		// caption is typed by a person and does.
		expect(previewLabel("image *nice*")).toBe("📷 Photo nice");
	});

	it("keeps an unmatched marker in a preview", () => {
		expect(previewLabel("*half a thought")).toBe("*half a thought");
		expect(plain("snake_case and https://ex.com/a_b")).toBe(
			"snake_case and https://ex.com/a_b",
		);
	});
});

describe("the composer's format bar and its shortcuts", () => {
	const CENSUS: Array<[FormatMarker, string, string, boolean]> = [
		["*", "format_bold", "b", false],
		["_", "format_italic", "i", false],
		["~", "format_strike", "x", true],
		["`", "format_mono", "e", false],
	];

	it("names four styles and no others", () => {
		expect(
			FORMAT_ACTIONS.map((a) => [a.marker, a.label, a.key, a.shift]),
		).toEqual(CENSUS);
	});

	it("gives every style a name in the reader's language", () => {
		for (const action of FORMAT_ACTIONS) {
			expect(t(action.label).trim().length).toBeGreaterThan(0);
		}
	});

	const chord = (over: Partial<Chord>): Chord => ({
		key: "b",
		ctrlKey: false,
		metaKey: false,
		shiftKey: false,
		altKey: false,
		...over,
	});

	/**
	 * A chord, end to end: the key press decides the marker and the marker wraps the word. The
	 * platform is passed explicitly — the whole point of the branch is that it differs.
	 */
	const press = (over: Partial<Chord>, apple = false, text = "word") => {
		const marker = shortcutMarker(chord(over), apple);
		return marker === null
			? null
			: toggleMarker(text, 0, text.length, marker).text;
	};

	it("Ctrl+B bolds the selection", () => {
		expect(press({ key: "b", ctrlKey: true })).toBe("*word*");
	});

	it("Ctrl+I italicises the selection", () => {
		expect(press({ key: "i", ctrlKey: true })).toBe("_word_");
	});

	it("Ctrl+Shift+X strikes the selection", () => {
		expect(press({ key: "x", ctrlKey: true, shiftKey: true })).toBe("~word~");
	});

	it("Ctrl+E makes the selection monospace", () => {
		expect(press({ key: "e", ctrlKey: true })).toBe("`word`");
	});

	it("answers ⌘ on an Apple platform", () => {
		expect(press({ key: "b", metaKey: true }, true)).toBe("*word*");
		expect(press({ key: "e", metaKey: true }, true)).toBe("`word`");
	});

	it("leaves Ctrl to the text system on an Apple platform", () => {
		// The reason for the branch. Ctrl+B (back one character) and Ctrl+E (end of line) are
		// Cocoa bindings that Chrome and Safari honour inside a <textarea>, so a handler that
		// accepted `ctrlKey` on a Mac would swallow two navigation keys that work in every
		// other field on the page — silently, since the marker insert preventDefaults first.
		expect(shortcutMarker(chord({ key: "b", ctrlKey: true }), true)).toBeNull();
		expect(shortcutMarker(chord({ key: "e", ctrlKey: true }), true)).toBeNull();
		// And the mirror: the Windows key is not a chord modifier off Apple.
		expect(
			shortcutMarker(chord({ key: "b", metaKey: true }), false),
		).toBeNull();
	});

	it("leaves the browser's own chords alone", () => {
		// Ctrl+X without Shift is Cut, and strikethrough must not steal it.
		expect(shortcutMarker(chord({ key: "x", ctrlKey: true }))).toBeNull();
		// Shift is part of strikethrough's chord and of no other, so Ctrl+Shift+B is not bold.
		expect(
			shortcutMarker(chord({ key: "b", ctrlKey: true, shiftKey: true })),
		).toBeNull();
		// A bare letter is a letter.
		expect(shortcutMarker(chord({ key: "b" }))).toBeNull();
	});

	it("does not swallow AltGr, which reports itself as Ctrl+Alt", () => {
		// The bug this guard exists for: on a Polish layout `Ctrl+Alt+B` types a character. A
		// handler reading `ctrlKey` alone bolds the message instead, in exactly the locales
		// least likely to be exercised.
		expect(
			shortcutMarker(chord({ key: "b", ctrlKey: true, altKey: true })),
		).toBeNull();
	});

	it("wraps the selection and leaves the same characters selected", () => {
		// The selection covers `word` before and after, so B then I gives `*_word_*` with no
		// mouse in between — each pair laid immediately around the selection, which nests them
		// in the order they were pressed and is a case the fixture already pins (`*_both_*`).
		const bolded = toggleMarker("say word now", 4, 8, "*");
		expect(bolded).toEqual({ text: "say *word* now", start: 5, end: 9 });
		const both = toggleMarker(bolded.text, bolded.start, bolded.end, "_");
		expect(both).toEqual({ text: "say *_word_* now", start: 6, end: 10 });
		expect(render(both.text).bold).toEqual(["word"]);
		expect(render(both.text).italic).toEqual(["word"]);
	});

	it("unwraps when the markers sit just outside the selection", () => {
		// The state a wrap leaves behind, so pressing the same button again undoes it.
		expect(toggleMarker("say *word* now", 5, 9, "*")).toEqual({
			text: "say word now",
			start: 4,
			end: 8,
		});
	});

	it("unwraps when the selection took the markers with it", () => {
		// What a drag across a whole styled word gives you in most browsers.
		expect(toggleMarker("say *word* now", 4, 10, "*")).toEqual({
			text: "say word now",
			start: 4,
			end: 8,
		});
	});

	it("does not unwrap a selection that merely begins and ends with the marker", () => {
		// Select-all over a draft that already holds two spans, which is the ordinary way to
		// style a whole message and the input that broke the old rule: `*bold* and *more*`
		// begins and ends with `*`, so a test of the two END characters called it "already
		// wrapped" and deleted the outer asterisk from each end — two characters of the user's
		// own text gone, in a field with no undo, on Ctrl+A then Ctrl+B.
		const draft = "*bold* and *more*";
		const pressed = toggleMarker(draft, 0, draft.length, "*");
		expect(pressed.text).toBe("**bold* and *more**");
		expect(pressed.text.slice(pressed.start, pressed.end)).toBe(draft);
		// A second press adds a second pair rather than taking the first back, because what
		// the first press left is not a span either — the trade `toggleMarker` names. It is
		// the additive direction, which is the one a user can see and undo with a backspace.
		expect(
			toggleMarker(pressed.text, pressed.start, pressed.end, "*").text,
		).toBe("***bold* and *more***");

		// `ab` with the two asterisks selected: D-DOUBLE leaves them literal, so they are not
		// a span and stripping them would delete text the parser never claimed.
		expect(toggleMarker("a**b", 1, 3, "*").text).toBe("a****b");

		// What DOES unwrap from inside: one real span with its markers dragged in — including
		// a nested pair, where the run carries two styles and the question is only about this
		// one.
		expect(toggleMarker("*bold*", 0, 6, "*").text).toBe("bold");
		expect(toggleMarker("*_both_*", 0, 8, "*").text).toBe("_both_");
	});

	it("does not strip two literal markers that sit around the selection", () => {
		// The outside half of the same rule.
		expect(toggleMarker("a*b*c", 2, 3, "*").text).toBe("a**b**c");

		// The case no parse of the selection alone can decide: the markers are inside an
		// opaque URL run and style nothing, and the fact that says so — the scheme further
		// left — is outside the selection entirely.
		const url = "see https://ex.com/x*b* now";
		const at = url.indexOf("b");
		expect(toggleMarker(url, at, at + 1, "*").text).toBe(
			"see https://ex.com/x**b** now",
		);

		// And the shape the branch exists for still unwraps: a real span, its pair just
		// outside.
		expect(toggleMarker("say *word* now", 5, 9, "*").text).toBe("say word now");
	});

	it("inserts a pair with the caret between it when nothing is selected", () => {
		expect(toggleMarker("say ", 4, 4, "~")).toEqual({
			text: "say ~~",
			start: 5,
			end: 5,
		});
		// Pressing again inserts a second pair rather than removing the first: `~~` is literal
		// by D-DOUBLE, so the grammar reads no span there and this function removes only what
		// the grammar calls a pair. The alternative — a positional strip — is what deleted two
		// of the user's own markers in the case below, and an empty pair is two characters the
		// user can see and backspace.
		expect(toggleMarker("say ~~", 5, 5, "~")).toEqual({
			text: "say ~~~~",
			start: 6,
			end: 6,
		});
	});

	it("draws one button per style and dispatches that style's marker", () => {
		const container = document.createElement("div");
		const root = createRoot(container);
		const applied: FormatMarker[] = [];
		act(() => {
			root.render(
				<FormatBar disabled={false} onApply={(m) => applied.push(m)} />,
			);
		});
		const buttons = [...container.querySelectorAll("button")];
		expect(buttons.map((b) => b.getAttribute("aria-label"))).toEqual(
			FORMAT_ACTIONS.map((action) => t(action.label)),
		);
		for (const button of buttons) act(() => button.click());
		expect(applied).toEqual(FORMAT_ACTIONS.map((action) => action.marker));
		act(() => root.unmount());
	});
});

/**
 * The chords belong to the message field and to nothing else.
 *
 * This client has more text fields than the one the composer sends from: the chat-list filter,
 * the poll question and its option rows, the reaction-emoji box. None of them may answer
 * Ctrl+B. A chord that inserted an asterisk into a poll option would put a marker where no
 * parser ever runs, and one that fired on the filter box would eat a keystroke the browser owns
 * — in a field that has no send button to undo it with.
 */
describe("the chords belong to the message field and to no other", () => {
	const SRC = path.resolve(import.meta.dirname, "../src");

	function sources(dir: string): string[] {
		return readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
			const full = path.join(dir, entry.name);
			if (entry.isDirectory()) return sources(full);
			return /\.tsx?$/.test(entry.name) ? [full] : [];
		});
	}

	it("consults the chord table from the message field and nowhere else", () => {
		// Exact equality, not `toContain`: the point is that the set is CLOSED. A second file
		// reading `shortcutMarker` is a second surface answering the chords, and it should
		// have to be added here before it works.
		const readers = sources(SRC)
			.filter((file) => readFileSync(file, "utf8").includes("shortcutMarker"))
			.map((file) => path.relative(SRC, file).replaceAll("\\", "/"));
		// `formatting.tsx` defines it.
		expect(readers.sort()).toEqual([
			"ui/Composer.tsx",
			"ui/composer/formatting.tsx",
		]);
	});

	it("gives that file exactly one field that handles keys at all", () => {
		// The composer also holds a file picker, which has no key handler. So "one `onKeyDown`
		// in this file" means that only the message textarea answers a key press.
		const source = readFileSync(path.join(SRC, "ui/Composer.tsx"), "utf8");
		expect(source.match(/onKeyDown=/g)).toHaveLength(1);
	});
});
