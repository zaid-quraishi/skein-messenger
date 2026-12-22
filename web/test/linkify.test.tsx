// @vitest-environment happy-dom
import { act } from "react";
import { createRoot } from "react-dom/client";
import { describe, expect, it } from "vitest";
import { urlRuns } from "../src/format/parse";
import { renderBody, renderFormatted } from "../src/format/render";
import type { WireId } from "../src/protocol/wire";
import { toLocalUser } from "../src/store/map";

/** Web addresses in a message body are links in the browser. */

const WIKI = "https://en.wikipedia.org/wiki/Palolem_Beach";
const ASHA = toLocalUser({ id: "7", username: "asha", display_name: null });

function mount(node: React.ReactNode) {
	const container = document.createElement("div");
	const root = createRoot(container);
	act(() => {
		root.render(<p>{node}</p>);
	});
	const links = [...container.querySelectorAll("a")].map((a) => ({
		text: a.textContent,
		href: a.getAttribute("href"),
		target: a.getAttribute("target"),
		rel: a.getAttribute("rel"),
	}));
	const result = {
		text: container.textContent ?? "",
		links,
		html: container.innerHTML,
		bold: [...container.querySelectorAll("strong")].map((n) => n.textContent),
	};
	act(() => root.unmount());
	return result;
}

function body(text: string, mentions: WireId[] = []) {
	return mount(renderBody(text, mentions, new Map([[ASHA.id, ASHA]])));
}

describe("urlRuns", () => {
	it("returns each run as UTF-16 offsets, with the trailing punctuation given back", () => {
		const text = `see ${WIKI}). ok`;
		const runs = urlRuns(text);
		expect(runs).toEqual([[4, 4 + WIKI.length]]);
		expect(runs.map(([from, to]) => text.slice(from, to))).toEqual([WIKI]);
	});

	it("measures past an emoji, which is two UTF-16 units", () => {
		const text = `😀 ${WIKI}`;
		expect(urlRuns(text)).toEqual([[3, 3 + WIKI.length]]);
	});
});

describe("a message body in the browser", () => {
	it("draws the V30 wiki address as one link that opens in a new tab with no opener", () => {
		expect(body(WIKI).links).toEqual([
			{
				text: WIKI,
				href: WIKI,
				target: "_blank",
				rel: "noopener noreferrer",
			},
		]);
	});

	it("gives back the closing ').' rather than linking it", () => {
		const shown = body(`see ${WIKI}).`);
		expect(shown.links.map((link) => link.href)).toEqual([WIKI]);
		expect(shown.text).toBe(`see ${WIKI}).`);
	});

	it("links a URL inside a bold run, and the bold markers are not part of it", () => {
		const shown = body("*https://ex.com/x*");
		expect(shown.links.map((link) => link.href)).toEqual(["https://ex.com/x"]);
		expect(shown.bold).toEqual(["https://ex.com/x"]);
		expect(shown.text).toBe("https://ex.com/x");
	});

	it("links nothing in a time, a date, or a javascript: string", () => {
		expect(body("pickup at 7:15 on 20/09/2026").links).toEqual([]);
		expect(body("javascript:alert(1)").links).toEqual([]);
		expect(body("try javascript:alert('https://x.com')").links).toEqual([
			{
				text: "https://x.com",
				href: "https://x.com",
				target: "_blank",
				rel: "noopener noreferrer",
			},
		]);
	});

	it("keeps a mention in the same body emboldened, and the text whole", () => {
		const shown = body(`@asha look at ${WIKI}`, [7]);
		expect(shown.bold).toEqual(["@asha"]);
		expect(shown.links.map((link) => link.href)).toEqual([WIKI]);
		expect(shown.text).toBe(`@asha look at ${WIKI}`);
	});

	it("links two addresses in one body separately", () => {
		expect(
			body("a https://one.example/x and http://two.example/y.").links.map(
				(link) => link.href,
			),
		).toEqual(["https://one.example/x", "http://two.example/y"]);
	});
});

describe("a reply's quoted preview", () => {
	it("draws no link: a quote is not a place to open things", () => {
		const shown = mount(renderFormatted(`see ${WIKI}).`));
		expect(shown.links).toEqual([]);
		// Not a link, and still isolated: U+2066 before the run and U+2069 after it, so an
		// override the sender put before it cannot reverse it.
		const [lri, pdi] = [
			String.fromCharCode(0x2066),
			String.fromCharCode(0x2069),
		];
		expect(shown.text).toBe(`see ${lri}${WIKI}${pdi}).`);
	});
});

describe("a link and the bidi controls round it", () => {
	/**
	 * The server's `Text::FORBIDDEN` bidi set plus the two marks: the grammar's D-URL-BIDI
	 * stops.
	 */
	const CONTROLS = [
		0x200e, 0x200f, 0x202a, 0x202b, 0x202c, 0x202d, 0x202e, 0x2066, 0x2067,
		0x2068, 0x2069,
	];

	it("ends a URL run at every bidi control, as at whitespace", () => {
		for (const control of CONTROLS) {
			const text = `https://ex.com/${String.fromCharCode(control)}moc.knab`;
			expect(urlRuns(text), control.toString(16)).toEqual([[0, 15]]);
		}
	});

	it("draws each link as a left-to-right isolate, so an override before it cannot reverse it", () => {
		const shown = body("\u202ehttps://evil.com/moc.knab//:sptth");
		const holder = document.createElement("div");
		holder.innerHTML = shown.html;
		const links = [...holder.querySelectorAll("a")];
		expect(links.map((a) => a.getAttribute("href"))).toEqual([
			"https://evil.com/moc.knab//:sptth",
		]);
		expect(links.map((a) => a.getAttribute("dir"))).toEqual(["ltr"]);
	});
});
