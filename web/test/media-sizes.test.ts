import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import { MEDIA_CAPS, prepare } from "../src/media/prepare";
import { formatBytes, tooLargeText } from "../src/ui/Media";

/** One unit and one set of limits for both clients. */

const here = dirname(fileURLToPath(import.meta.url));
const fixture = JSON.parse(
	readFileSync(resolve(here, "../../tests/fixtures/media-sizes.json"), "utf8"),
) as {
	caps: Record<string, number>;
	cases: { bytes: number; text: string }[];
};

describe("the shared media-sizes fixture", () => {
	it.each(fixture.cases)("formats $bytes bytes as $text", ({ bytes, text }) => {
		expect(formatBytes(bytes)).toBe(text);
	});

	it("holds the caps the client refuses a file against", () => {
		expect({ ...MEDIA_CAPS }).toEqual(fixture.caps);
	});
});

describe("a refusal names its cap in the unit the badge uses", () => {
	it("refuses a document one byte over 25 MB, and says max 25 MB", async () => {
		// `prepareDocument` reads only `size` and `name`, so the size is set rather than
		// allocated: the property is the boundary, not 25 MB of zeroes.
		const file = new File([], "big.pdf", { type: "application/pdf" });
		Object.defineProperty(file, "size", { value: 25_000_001 });

		const result = await prepare(file);

		expect(result).toMatchObject({
			ok: false,
			reason: "too_large",
			kind: "document",
			cap: 25_000_000,
		});
		expect(tooLargeText("document")).toBe("Too large to send (max 25 MB).");
	});

	it("reads the video cap as max 25 MB, not the 24 a binary divisor makes of it", () => {
		expect(tooLargeText("video")).toBe("Too large to send (max 25 MB).");
		expect(tooLargeText("image")).toBe("Too large to send (max 10 MB).");
		expect(tooLargeText("voice")).toBe("Too large to send (max 3 MB).");
	});
});
