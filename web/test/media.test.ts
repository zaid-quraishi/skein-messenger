import { afterEach, describe, expect, it, vi } from "vitest";
import {
	BLURHASH_GRID_EDGE,
	capFor,
	compositeOverGrey,
	fitWithin,
	kindFor,
	MEDIA_CAPS,
	ORIGINAL_MAX_EDGE,
	ORIGINAL_QUALITY,
	prepare,
	sniffPassthroughMime,
	THUMB_MAX_BYTES,
	THUMB_MAX_EDGE,
	THUMB_QUALITY_LADDER,
	thumbnailLadder,
} from "../src/media/prepare";

/**
 * The media pipeline's arithmetic.
 *
 * The real canvas encode is not proven here and cannot be.
 */

/** A stand-in for `canvas.toBlob`, sized by whatever the caller says quality is worth. */
function encoder(sizes: Record<number, number>) {
	return vi.fn(
		async (quality: number) =>
			new Blob([new Uint8Array(sizes[quality] ?? 0)], { type: "image/jpeg" }),
	);
}

describe("the thumbnail quality ladder", () => {
	it("descends 70 / 55 / 40 / 25 against a 64 KB ceiling", () => {
		// The ladder and the ceiling are the phone's, unchanged, and the ceiling is the
		// server's own refusal threshold rather than a target of this client's choosing.
		expect(THUMB_QUALITY_LADDER).toEqual([0.7, 0.55, 0.4, 0.25]);
		expect(THUMB_MAX_BYTES).toBe(64 * 1024);
		expect(THUMB_MAX_EDGE).toBe(512);
	});

	it("stops at the FIRST result under the ceiling and encodes no further", async () => {
		/*
		 * 64 KB is a rejection threshold, not a target. The server refuses a thumbnail over it,
		 * and the one failure the client-side pre-checks exist to prevent is discovering that
		 * as a `422` after the original has already been uploaded — the user's uplink spent on
		 * bytes that were always going to be thrown away, and a permanently-invalid row parked
		 * against a message whose only defect was a thumbnail four kilobytes too fat.
		 *
		 * Descending the ladder costs a few small encodes of an already-decoded bitmap. Not
		 * stopping costs image quality nobody asked to give up, which is why the first result
		 * under the ceiling wins rather than the smallest.
		 */
		const encode = encoder({
			0.7: 90_000,
			0.55: 60_000,
			0.4: 10_000,
			0.25: 4_000,
		});
		const result = await thumbnailLadder(encode);
		expect(result?.size).toBe(60_000);
		expect(encode).toHaveBeenCalledTimes(2);
		expect(encode.mock.calls.map(([q]) => q)).toEqual([0.7, 0.55]);
	});

	it("takes the first rung when it already fits", async () => {
		const encode = encoder({ 0.7: 1_000 });
		expect((await thumbnailLadder(encode))?.size).toBe(1_000);
		expect(encode).toHaveBeenCalledTimes(1);
	});

	it("REFUSES rather than exceeding, when even the lowest quality is over", async () => {
		/*
		 * Returning the smallest over-size result would send an upload we already know the
		 * server will reject — spending the round trip *and* the client-error budget to learn
		 * something the client could see for itself. A refusal the compose surface can render
		 * is the honest outcome, and it is the same shape as refusing a video at the picker.
		 */
		const encode = encoder({
			0.7: 200_000,
			0.55: 150_000,
			0.4: 100_000,
			0.25: 70_000,
		});
		expect(await thumbnailLadder(encode)).toBeNull();
		expect(encode).toHaveBeenCalledTimes(4);
	});

	it("treats the ceiling as exclusive, so a thumbnail exactly at it is refused", async () => {
		// The server's rule is "exceeds 64 KB", and a client that shaved the boundary the
		// other way would be betting a parked row on an off-by-one in somebody else's
		// validator.
		expect(
			await thumbnailLadder(encoder({ 0.7: THUMB_MAX_BYTES }), [0.7]),
		).toBeNull();
		expect(
			(await thumbnailLadder(encoder({ 0.7: THUMB_MAX_BYTES - 1 }), [0.7]))
				?.size,
		).toBe(THUMB_MAX_BYTES - 1);
	});
});

describe("the bounds the pipeline is built against", () => {
	it("holds the four numbers the server refuses an upload without", () => {
		expect(ORIGINAL_MAX_EDGE).toBe(2048);
		expect(ORIGINAL_QUALITY).toBe(0.8);
		expect(BLURHASH_GRID_EDGE).toBe(32);
		// SI bytes; `media-sizes.test.ts` holds all four to the shared fixture.
		expect(MEDIA_CAPS.image).toBe(10_000_000);
		expect(MEDIA_CAPS.document).toBe(25_000_000);
	});

	it("defaults an unrecognised kind to the document cap, exactly as the phone does", () => {
		expect(capFor("image")).toBe(MEDIA_CAPS.image);
		expect(capFor("something-new")).toBe(MEDIA_CAPS.document);
		expect(kindFor("image/png")).toBe("image");
		expect(kindFor("application/pdf")).toBe("document");
	});

	it("never scales up, and never lets a panorama's short edge reach zero", () => {
		/*
		 * The panorama guard, and it is a crash rather than a cosmetic defect: a 4000×3 image
		 * truncates its short edge to 0 at any sane cap, and a zero-dimension canvas throws on
		 * the compose path — one pathological image turning into a broken composer.
		 * `MediaScale.fit` carries the identical guard for the identical reason, which is why
		 * this rounds rather than truncates and floors at one pixel.
		 */
		// At the thumbnail's 512 px cap the short edge scales to 0.384, which rounds to zero —
		// this is the case the floor exists for, and it is reachable by an ordinary panorama
		// rather than by a contrived one.
		expect(fitWithin(4_000, 3, THUMB_MAX_EDGE)).toEqual({
			width: 512,
			height: 1,
		});
		// At 2048 the same image scales to 1.536, and rounding rather than truncating is what
		// keeps it at two pixels instead of one.
		expect(fitWithin(4_000, 3, ORIGINAL_MAX_EDGE)).toEqual({
			width: 2_048,
			height: 2,
		});
		expect(fitWithin(800, 600, ORIGINAL_MAX_EDGE)).toEqual({
			width: 800,
			height: 600,
		});
		expect(fitWithin(4_096, 2_048, ORIGINAL_MAX_EDGE)).toEqual({
			width: 2_048,
			height: 1_024,
		});
		expect(fitWithin(0, 0, THUMB_MAX_EDGE)).toEqual({ width: 0, height: 0 });
	});
});

describe("sniffPassthroughMime", () => {
	function gifFile(signature: "GIF87a" | "GIF89a", type = ""): File {
		const bytes = new TextEncoder().encode(
			`${signature}\0\0\0\0\0\0\0\0\0\0\0\0\0\0`,
		);
		return new File([bytes], "x.gif", { type });
	}

	/**
	 * A minimal `RIFF`/`WEBP`/`VP8X` header: the twelve-byte RIFF wrapper, the `VP8X` FourCC
	 * and its chunk size, then the one flags byte this function reads (file offset 20 — `Rsv
	 * Rsv I L E X A R`, so the animation bit is `0x02`).
	 */
	function webpBytes(flags: number) {
		const bytes = new Uint8Array(30);
		const put = (offset: number, ascii: string) => {
			for (let i = 0; i < ascii.length; i++)
				bytes[offset + i] = ascii.charCodeAt(i);
		};
		put(0, "RIFF");
		put(8, "WEBP");
		put(12, "VP8X");
		bytes[20] = flags;
		return bytes;
	}

	it("names a GIF by its header, whatever `file.type` says", async () => {
		expect(await sniffPassthroughMime(gifFile("GIF89a"))).toBe("image/gif");
		expect(await sniffPassthroughMime(gifFile("GIF87a"))).toBe("image/gif");
		expect(await sniffPassthroughMime(gifFile("GIF89a", ""))).toBe("image/gif");
		// And a DECLARED type that lies the other way changes nothing: the bytes decide.
		expect(
			await sniffPassthroughMime(gifFile("GIF89a", "application/octet-stream")),
		).toBe("image/gif");
	});

	it("names an animated WebP by its VP8X flags byte, bit 0x02", async () => {
		const file = new File([webpBytes(0x02)], "x.webp", { type: "" });
		expect(await sniffPassthroughMime(file)).toBe("image/webp");
		// A file whose animation bit rides alongside other flags (alpha, ICC) still counts.
		const withAlpha = new File([webpBytes(0x02 | 0x10)], "x.webp", {
			type: "",
		});
		expect(await sniffPassthroughMime(withAlpha)).toBe("image/webp");
	});

	it("leaves a STILL WebP for the ordinary path — VP8X without the animation bit", async () => {
		const file = new File([webpBytes(0x10)], "x.webp", { type: "image/webp" });
		expect(await sniffPassthroughMime(file)).toBeNull();
		const noFlags = new File([webpBytes(0x00)], "x.webp", {
			type: "image/webp",
		});
		expect(await sniffPassthroughMime(noFlags)).toBeNull();
	});

	it("answers null for anything that is not GIF or animated WebP", async () => {
		expect(
			await sniffPassthroughMime(
				new File([new Uint8Array([0xff, 0xd8, 0xff, 0xe0])], "x.jpg", {
					type: "image/jpeg",
				}),
			),
		).toBeNull();
		// A simple (non-extended) WebP: "VP8 " or "VP8L" rather than "VP8X" — never animated
		// by construction, so the RIFF/WEBP prefix alone must not be enough to match.
		const simple = new Uint8Array(20);
		simple.set(new TextEncoder().encode("RIFF"), 0);
		simple.set(new TextEncoder().encode("WEBP"), 8);
		simple.set(new TextEncoder().encode("VP8 "), 12);
		expect(
			await sniffPassthroughMime(new File([simple], "x.webp", { type: "" })),
		).toBeNull();
		// Too short to hold a signature at all — must not throw.
		expect(
			await sniffPassthroughMime(new File([new Uint8Array([0x47])], "x", {})),
		).toBeNull();
	});
});

/** The full `prepare()` pipeline, over a STUBBED canvas. */
describe("prepare() passthrough, over a stubbed canvas", () => {
	const realCreateImageBitmap = globalThis.createImageBitmap;
	const realOffscreenCanvas = globalThis.OffscreenCanvas;

	afterEach(() => {
		globalThis.createImageBitmap =
			realCreateImageBitmap as typeof createImageBitmap;
		globalThis.OffscreenCanvas = realOffscreenCanvas as typeof OffscreenCanvas;
	});

	/**
	 * `alpha` is the same value at every pixel the fake context ever reports — 255 for an
	 * opaque frame, under 255 for a transparent one, `passthroughThumbnail`'s own test.
	 */
	function installCanvasStubs(
		{ alpha, webpWrites }: { alpha: number; webpWrites: boolean } = {
			alpha: 255,
			webpWrites: true,
		},
	): { encodeCalls: Array<{ type: string; quality: number }> } {
		const encodeCalls: Array<{ type: string; quality: number }> = [];

		class FakeBitmap {
			readonly width = 8;
			readonly height = 8;
			close() {}
		}
		globalThis.createImageBitmap = (async () =>
			new FakeBitmap()) as unknown as typeof createImageBitmap;

		class FakeCanvas {
			constructor(
				public width: number,
				public height: number,
			) {}
			getContext() {
				return {
					drawImage: () => {},
					getImageData: (_x: number, _y: number, w: number, h: number) => {
						const data = new Uint8ClampedArray(w * h * 4);
						for (let i = 0; i < data.length; i += 4) {
							data[i] = 200;
							data[i + 1] = 60;
							data[i + 2] = 60;
							data[i + 3] = alpha;
						}
						return { data };
					},
				};
			}
			convertToBlob({
				type,
				quality,
			}: {
				type: string;
				quality: number;
			}): Promise<Blob> {
				encodeCalls.push({ type, quality });
				const wroteType =
					type === "image/webp" && !webpWrites ? "image/png" : type;
				// Comfortably under the 64 KB ceiling at every quality on the ladder, so
				// `thumbnailLadder` always stops at the FIRST rung — the arithmetic
				// `media.test.ts`'s ladder tests above already cover on its own.
				const size = Math.max(1, Math.round(quality * 1_000));
				return Promise.resolve(
					new Blob([new Uint8Array(size)], { type: wroteType }),
				);
			}
		}
		globalThis.OffscreenCanvas =
			FakeCanvas as unknown as typeof OffscreenCanvas;

		return { encodeCalls };
	}

	it("keeps the bytes identical, including for a GIF File with an empty type", async () => {
		installCanvasStubs();
		const original = new Uint8Array([
			...new TextEncoder().encode("GIF89a"),
			1,
			2,
			3,
			4,
			5,
		]);
		const file = new File([original], "party.gif", { type: "" });

		const result = await prepare(file, { passthrough: true });

		expect(result.ok).toBe(true);
		if (!result.ok) return;
		expect(result.media.kind).toBe("image");
		expect(result.media.mime).toBe("image/gif");
		// Byte-identical because it is not merely equal but the SAME object: passthrough never
		// decodes-then-reencodes, so no copy is ever made.
		expect(result.media.file).toBe(file);
		const bytes = new Uint8Array(await result.media.file.arrayBuffer());
		expect(Array.from(bytes)).toEqual(Array.from(original));
		expect(result.media.original).toBe(false);
	});

	it("prepare(gif) WITHOUT the option still yields a still JPEG (the status path)", async () => {
		installCanvasStubs();
		const original = new Uint8Array([
			...new TextEncoder().encode("GIF89a"),
			9,
			9,
			9,
		]);
		// Declared honestly this time — the status composer's own file input always carries a
		// real `type` from the OS picker, unlike a keyboard drop.
		const file = new File([original], "party.gif", { type: "image/gif" });

		const result = await prepare(file);

		expect(result.ok).toBe(true);
		if (!result.ok) return;
		// GIF is not in `IN_FAMILY` (only PNG and WebP are), so the still path's own rule —
		// unchanged by this task — flattens it to JPEG exactly as it always has.
		expect(result.media.mime).toBe("image/jpeg");
		// And it is a NEW blob from the canvas, not the original bytes: the still path decodes
		// and re-encodes, which passthrough is the one thing that skips.
		expect(result.media.file).not.toBe(file);
	});

	it("gives a transparent frame a WebP thumbnail when the canvas really writes WebP", async () => {
		installCanvasStubs({ alpha: 0, webpWrites: true });
		const file = new File([new TextEncoder().encode("GIF89a")], "cutout.gif", {
			type: "",
		});

		const result = await prepare(file, { passthrough: true });

		expect(result.ok).toBe(true);
		if (!result.ok) return;
		expect(result.media.thumb?.type).toBe("image/webp");
	});

	it("falls back to JPEG when the canvas silently writes PNG instead (Safari)", async () => {
		installCanvasStubs({ alpha: 0, webpWrites: false });
		const file = new File([new TextEncoder().encode("GIF89a")], "cutout.gif", {
			type: "",
		});

		const result = await prepare(file, { passthrough: true });

		expect(result.ok).toBe(true);
		if (!result.ok) return;
		// Never PNG on the wire: the server's thumbnail route admits JPEG or WebP only, and
		// this is the one branch that would otherwise produce a PNG.
		expect(result.media.thumb?.type).toBe("image/jpeg");
	});

	it("takes the still path for an opaque frame — no transparency, no WebP attempt", async () => {
		const { encodeCalls } = installCanvasStubs({
			alpha: 255,
			webpWrites: true,
		});
		const file = new File([new TextEncoder().encode("GIF89a")], "opaque.gif", {
			type: "",
		});

		const result = await prepare(file, { passthrough: true });

		expect(result.ok).toBe(true);
		if (!result.ok) return;
		expect(result.media.thumb?.type).toBe("image/jpeg");
		// The WebP branch is never even ATTEMPTED for an opaque frame — one canvas encode, not
		// two, and it is at the still thumbnail's own JPEG type.
		expect(encodeCalls.filter((c) => c.type === "image/webp")).toHaveLength(0);
	});
});

describe("compositeOverGrey (ux-parity-R15)", () => {
	/**
	 * The pure step `blurhashOf` needs to composite a transparent thumbnail onto mid-grey
	 * BEFORE hashing it. The real compositing happens on a canvas this suite's `node`
	 * environment does not have — `installCanvasStubs`'s own `getImageData` hard-codes its
	 * pixel data regardless of what was drawn, so it cannot tell a filled canvas from an
	 * unfilled one — which is exactly why this step is split out as a pure function in the
	 * first place, tested directly rather than through the encoder.
	 */
	it("flattens a fully transparent frame to mid-grey rather than near-black", () => {
		const pixels = new Uint8ClampedArray(4 * 4 * 4);
		for (let i = 0; i < pixels.length; i += 4) {
			pixels[i] = 0;
			pixels[i + 1] = 0;
			pixels[i + 2] = 0;
			pixels[i + 3] = 0;
		}

		const out = compositeOverGrey(pixels);

		for (let i = 0; i < out.length; i += 4) {
			expect(out[i]).toBe(128);
			expect(out[i + 1]).toBe(128);
			expect(out[i + 2]).toBe(128);
			expect(out[i + 3]).toBe(255);
		}
	});

	it("leaves a fully opaque pixel unchanged", () => {
		const pixels = new Uint8ClampedArray([200, 60, 60, 255]);

		expect(Array.from(compositeOverGrey(pixels))).toEqual([200, 60, 60, 255]);
	});

	it("blends a half-transparent pixel toward grey", () => {
		const pixels = new Uint8ClampedArray([0, 0, 0, 128]);

		const [r, g, b, a] = compositeOverGrey(pixels);
		// 128/255 alpha over a 0-value channel and a 128 background lands close to 64 — "close
		// to", because the alpha fraction itself is not exactly one half.
		expect(r).toBeGreaterThan(55);
		expect(r).toBeLessThan(75);
		expect(g).toBe(r);
		expect(b).toBe(r);
		expect(a).toBe(255);
	});
});
