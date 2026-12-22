import { readFileSync } from "node:fs";
import path from "node:path";
import { describe, expect, it } from "vitest";

/**
 * Two properties of the one stylesheet, asserted rather than eyeballed.
 *
 * Both are things that fail SILENTLY. CSS has no error channel: a rule referring to a custom
 * property nobody declared is simply dropped at computed-value time, and a control revealed
 * only on hover simply never appears on a touch screen.
 */

const CSS = readFileSync(
	path.resolve(import.meta.dirname, "../src/app.css"),
	"utf8",
);

describe("every custom property this stylesheet uses is one it declares", () => {
	it("references no undeclared token", () => {
		/*
		 * `.sticker-panel` and, copied from it, `.contact-panel` both bordered with
		 * `var(--border)` — a token that has never existed in this file, whose only declared
		 * border colour is `--line`.
		 */
		const used = new Set(
			[...CSS.matchAll(/var\(\s*(--[A-Za-z0-9_-]+)/g)].map(
				(match) => match[1] as string,
			),
		);
		const declared = new Set(
			[...CSS.matchAll(/^[\t ]*(--[A-Za-z0-9_-]+)[\t ]*:/gm)].map(
				(match) => match[1] as string,
			),
		);
		expect([...used].filter((token) => !declared.has(token))).toEqual([]);
		// A guard on the guard: if the reader regex ever stops matching, the assertion above
		// passes vacuously.
		expect(used.size).toBeGreaterThan(5);
	});
});

describe("a control hidden until hover has a coarse-pointer escape", () => {
	it("reveals the chat row's menu button where there is no hover", () => {
		/*
		 * `.row-menu .head-menu-button` is `opacity: 0` and revealed on `:hover`,
		 * `:focus-visible` and while its own panel is open. On a phone or a tablet none of
		 * those fires — and `opacity: 0` hides a control without removing it from the hit test.
		 * So the four per-chat settings had no discoverable entry point on the list at all,
		 * while a tap landing on the last couple of rem of any row opened a menu the reader
		 * could not see, instead of opening the chat, which is that row's primary action.
		 *
		 * An invisible-but-tappable target is the defect.
		 */
		const coarse = CSS.match(
			/@media[^{]*\((?:hover:\s*none|pointer:\s*coarse)\)[^{]*\{([\s\S]*?\n\})/,
		);
		expect(coarse).not.toBeNull();
		const body = coarse?.[1] ?? "";
		expect(body).toContain(".row-menu .head-menu-button");
		expect(body).toMatch(/opacity:\s*1/);
	});
});

describe("every token pair a rule reads for BODY text reaches WCAG AA", () => {
	/**
	 * The declarations inside `:root { … }`, light and dark, as `{ "--token": "#hex" }` — the
	 * same two blocks a browser resolves `var(--token)` against in each scheme.
	 */
	function tokens(block: string): Record<string, string> {
		const declared: Record<string, string> = {};
		for (const match of block.matchAll(
			/(--[A-Za-z0-9_-]+)\s*:\s*(#[0-9a-fA-F]{3,8})/g,
		)) {
			declared[match[1] as string] = match[2] as string;
		}
		return declared;
	}

	const rootBlock = CSS.match(/:root\s*\{([\s\S]*?)\n\}/)?.[1] ?? "";
	const darkBlock =
		CSS.match(
			/@media \(prefers-color-scheme: dark\)\s*\{\s*:root\s*\{([\s\S]*?)\n\t\}/,
		)?.[1] ?? "";
	const light = tokens(rootBlock);
	// The dark scheme OVERRIDES a subset of the light tokens (`app.css`'s own `:root` header
	// comment) — anything it does not re-declare, `--accent` among them today, keeps its
	// light-scheme value in both.
	const dark = { ...light, ...tokens(darkBlock) };

	/**
	 * WCAG 2.1's own formula: relative luminance, then the ratio of the lighter over the
	 * darker plus the same 0.05 offset both sides.
	 */
	function contrast(hexA: string, hexB: string): number {
		const luminance = (hex: string): number => {
			const channel = (value: number) => {
				const s = value / 255;
				return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
			};
			const n = hex.replace("#", "");
			const r = channel(Number.parseInt(n.slice(0, 2), 16));
			const g = channel(Number.parseInt(n.slice(2, 4), 16));
			const b = channel(Number.parseInt(n.slice(4, 6), 16));
			return 0.2126 * r + 0.7152 * g + 0.0722 * b;
		};
		const la = luminance(hexA);
		const lb = luminance(hexB);
		const [hi, lo] = la > lb ? [la, lb] : [lb, la];
		return (hi + 0.05) / (lo + 0.05);
	}

	const BODY_TEXT_RULES: { selector: string; against: string }[] = [
		{ selector: ".policy-link", against: "--bg" },
	];

	it.each(BODY_TEXT_RULES)(
		"$selector reaches 4.5:1 against $against in both themes",
		({ selector, against }) => {
			const rule = CSS.match(
				new RegExp(
					`${selector.replace(/[.[\]]/g, "\\$&")}\\s*\\{([\\s\\S]*?)\\}`,
				),
			);
			expect(rule, `no rule found for ${selector}`).not.toBeNull();
			const colorToken = rule?.[1]?.match(
				/color:\s*var\((--[A-Za-z0-9_-]+)\)/,
			)?.[1];
			expect(colorToken, `${selector} sets no var(--…) color`).toBeTruthy();

			const lightRatio = contrast(
				light[colorToken as string] as string,
				light[against] as string,
			);
			const darkRatio = contrast(
				dark[colorToken as string] as string,
				dark[against] as string,
			);
			expect(
				lightRatio,
				`light: ${colorToken} on ${against}`,
			).toBeGreaterThanOrEqual(4.5);
			expect(
				darkRatio,
				`dark: ${colorToken} on ${against}`,
			).toBeGreaterThanOrEqual(4.5);
		},
	);
});

describe("the policy notice's close button is a target a finger can hit", () => {
	it("is at least 24 by 24 CSS pixels (WCAG 2.2, 2.5.8)", () => {
		/*
		 * It was a bare "×" at `font-size: 1rem; line-height: 1; padding: 0 0.25rem` — about
		 * 16px square, under the 24px minimum, on a notice whose whole job is to be
		 * dismissible. A minimum box rather than padding arithmetic, so a later font tweak
		 * cannot shrink it.
		 */
		const rule =
			CSS.match(/\.policy-notice-dismiss\s*\{([\s\S]*?)\}/)?.[1] ?? "";
		const px = (property: string): number => {
			const value = rule.match(new RegExp(`${property}:\\s*([\\d.]+)(rem|px)`));
			if (!value) return 0;
			return Number(value[1]) * (value[2] === "rem" ? 16 : 1);
		};
		expect(px("min-height")).toBeGreaterThanOrEqual(24);
		expect(px("min-width")).toBeGreaterThanOrEqual(24);
	});
});
