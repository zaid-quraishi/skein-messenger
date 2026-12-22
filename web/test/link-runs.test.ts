import { describe, expect, it } from "vitest";
import { isolateLinks, linkRuns } from "../src/format/isolate";

/**
 * What in a body is a link, for `isolateLinks`. The cases are Android's `LinkRunsTest`, so the
 * two clients isolate the same runs: URLs by the grammar's own URL run, email addresses, and
 * phone numbers of 7 to 15 digits, never a time, a date or a card number.
 */

const runs = (text: string) =>
	linkRuns(text).map(([start, end]) => text.slice(start, end));

describe("linkRuns", () => {
	it("finds the wiki URL as one run", () => {
		const url = "https://en.wikipedia.org/wiki/Palolem_Beach";
		expect(runs(`Found the place for day 2 — ${url}`)).toEqual([url]);
	});

	it("ends a URL at every bidi control, as whitespace does", () => {
		for (const control of [
			"\u200E",
			"\u200F",
			"\u202A",
			"\u202B",
			"\u202C",
			"\u202D",
			"\u202E",
			"\u2066",
			"\u2067",
			"\u2068",
			"\u2069",
		]) {
			expect(runs(`https://ex.com/${control}moc.knab`)).toEqual([
				"https://ex.com/",
			]);
		}
	});

	it("gives back a bracket and a full stop after a URL", () => {
		expect(runs("(see https://ex.com/page).")).toEqual(["https://ex.com/page"]);
	});

	it("finds an email beside a mention, and the mention is no link", () => {
		expect(runs("@asha mail priya@example.co.in please")).toEqual([
			"priya@example.co.in",
		]);
	});

	it("finds the bounded email pattern's cases", () => {
		expect(runs("a.b@c.com")).toEqual(["a.b@c.com"]);
		expect(runs("mail priya+tag@skein.example now")).toEqual([
			"priya+tag@skein.example",
		]);
		expect(runs("x@y.com.")).toEqual(["x@y.com"]);
		expect(runs("x@y")).toEqual([]);
	});

	it("does not find an email inside a URL twice", () => {
		expect(runs("https://ex.com/a@b.com")).toEqual(["https://ex.com/a@b.com"]);
	});

	it("finds phone numbers", () => {
		expect(runs("call me on +91 98765 43210")).toEqual(["+91 98765 43210"]);
		expect(runs("call 98765 43210.")).toEqual(["98765 43210"]);
		expect(runs("1-800-555-0199")).toEqual(["1-800-555-0199"]);
	});

	it("finds no link in a time, a date, a card number, a year range or a code", () => {
		for (const text of [
			"7:15 confirmed",
			"on 20/09/2026",
			"on 2026-09-23",
			"card 4111 1111 1111 1111",
			"I lived there 2019-2026",
			"season 2019 - 2026",
			"meet on 23 09 2026",
			"ping @raj9876543210",
			"IFSC SBIN0001234",
			"ref ABC1234567",
		]) {
			expect(runs(text), text).toEqual([]);
		}
	});

	it("scans a 4096-character token without an at sign quickly", () => {
		const token = "a1._-".repeat(820).slice(0, 4096);
		const started = performance.now();
		for (let round = 0; round < 10; round += 1)
			expect(linkRuns(token)).toEqual([]);
		expect((performance.now() - started) / 10).toBeLessThan(20);
	});
});

describe("isolateLinks", () => {
	it("puts the attack's link inside a left-to-right isolate", () => {
		expect(
			isolateLinks("Pay here \u202Ehttps://evil.com/moc.knab//:sptth today"),
		).toBe(
			"Pay here \u202E\u2066https://evil.com/moc.knab//:sptth\u2069 today",
		);
	});

	it("isolates every kind of link, in order", () => {
		expect(
			isolateLinks("see https://ex.com/x, mail a@b.com or call 98765 43210"),
		).toBe(
			"see \u2066https://ex.com/x\u2069, mail \u2066a@b.com\u2069 or call \u206698765 43210\u2069",
		);
	});

	it("leaves a body with no link byte-identical", () => {
		for (const text of [
			"",
			"hello there",
			"see you at 7:15 on 20/09/2026, \u202Eok",
		]) {
			expect(isolateLinks(text)).toBe(text);
		}
	});
});
