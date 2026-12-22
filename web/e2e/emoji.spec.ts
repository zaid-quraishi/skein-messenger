import { expect, test } from "@playwright/test";

/**
 * The flag font polyfill makes no third-party request.
 *
 * `emoji.ts` self-hosts "Twemoji Country Flags" as a same-origin Vite asset specifically so
 * this client never reaches `cdn.jsdelivr.net`, the package's own default — a CSP violation in
 * production (`font-src 'self'`) and, unit-untestable, the one thing only a real browser
 * against a real bundle can prove: that the `?url` import really does resolve to a hashed asset
 * this origin serves, rather than to the bare specifier the package ships.
 */
test("the flag font never leaves the origin, and answers when it is fetched", async ({
	page,
}) => {
	const requests: string[] = [];
	page.on("request", (request) => requests.push(request.url()));
	const responses = new Map<string, number>();
	page.on("response", (response) =>
		responses.set(response.url(), response.status()),
	);

	await page.goto("/");
	// The pairing screen's own first paint — proof the bundle loaded and ran, so a failure to
	// find the font below is a genuine absence and not a page that never got this far.
	await expect(page.locator("h1")).toHaveText("Skein");

	// A browser that draws flags itself is left alone: Chromium on Linux does as soon as Noto
	// Color Emoji is installed, and on Windows it never does. Then nothing may be requested.
	const injected = await page.evaluate(() =>
		document.head.innerHTML.includes("Twemoji Country Flags"),
	);
	if (!injected) {
		expect(requests.filter((url) => url.includes("woff"))).toEqual([]);
		expect(new Set(requests.map((url) => new URL(url).origin))).toEqual(
			new Set([new URL(page.url()).origin]),
		);
		return;
	}

	/*
	 * `document.fonts.load` is the deterministic hook: it resolves once every font FACE needed
	 * to render the given text in the given family has finished loading (or immediately, with
	 * nothing fetched, if none is registered under that name) — no arbitrary wait, and no
	 * reliance on a real flag actually painting a pixel happy-dom or a screenshot could not
	 * tell apart from a fallback glyph anyway.
	 */
	await page.evaluate(async () => {
		await document.fonts.load('48px "Twemoji Country Flags"', "🇮🇳");
	});

	const fontRequests = requests.filter((url) =>
		url.includes("TwemojiCountryFlags"),
	);
	expect(fontRequests.length).toBeGreaterThan(0);

	const origin = new URL(page.url()).origin;
	for (const url of fontRequests) {
		// The property itself: every request this client ever made for the font stayed on this
		// origin — never `cdn.jsdelivr.net`, the package's own compiled-in default.
		expect(new URL(url).origin).toBe(origin);
		expect(responses.get(url)).toBe(200);
	}
});
