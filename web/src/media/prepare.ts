import { encode as encodeBlurhash } from "blurhash";

/**
 * pick → decode → orientation → resize → encode → thumbnail → BlurHash.
 *
 * The server refuses an upload of kind `image` or `video` that carries no client-generated
 * thumbnail — "the server must refuse the upload when it is missing, is not a decodable image,
 * exceeds 64 KB, or has a longest edge exceeding 512 pixels" — and refuses one carrying no
 * BlurHash of at most 64 characters. It generates neither, because the deployment target has no
 * media toolchain and only the device can produce a frame for a video. So a browser that wants
 * to send a photograph must decode it and re-encode it before a single byte goes on the wire,
 * and "does the web client compress?" is not a preference question.
 */

/**
 * The per-kind byte caps, mirrored from the server's `media.caps` — a courtesy, not the
 * enforcement. The server checks the same numbers against bytes it can vouch for and answers
 * `413` naming the kind and the cap, and a client running a stale copy is already handled by
 * that answer. This copy exists so the common case never spends the user's uplink to learn what
 * the server would have said.
 */
export const MEDIA_CAPS: Readonly<Record<string, number>> = {
	image: 10_000_000,
	video: 25_000_000,
	document: 25_000_000,
	voice: 3_000_000,
};

/**
 * The client's own downscale bound, which is not the trust boundary: the server bounds the
 * longest edge at the same 2048 and records the dimensions of what it stored.
 */
export const ORIGINAL_MAX_EDGE = 2048;

/**
 * A *target*, not the server's 64 KB rejection threshold — see {@link thumbnailLadder}.
 */
export const THUMB_MAX_EDGE = 512;

/**
 * The same 80 the Android client uses (`MediaScale.ORIGINAL_QUALITY`), expressed on the canvas
 * API's 0-1 scale so the two clients ask for the same quality.
 */
export const ORIGINAL_QUALITY = 0.8;

/** The ladder, highest first. See {@link thumbnailLadder} for why it is a ladder. */
export const THUMB_QUALITY_LADDER: readonly number[] = [0.7, 0.55, 0.4, 0.25];

/** The server's refusal threshold for a thumbnail, in bytes. */
export const THUMB_MAX_BYTES = 64 * 1024;

/**
 * The grid the BlurHash DCT runs over. 32 px on the longest edge is ~1024 pixels, the
 * reference implementation's own scale and the phone's constant.
 */
export const BLURHASH_GRID_EDGE = 32;

/**
 * 4×3, the reference default and the phone's — `1 + 1 + 4 + 2 * (4 * 3 - 1)` = 28 characters,
 * comfortably inside the server's 64. Fixed rather than derived from the aspect ratio: the
 * adaptive choice is one more thing to get wrong for a marginally better blur on very wide
 * images, at ~30 bytes either way.
 */
const BLURHASH_COMPONENTS_X = 4;
const BLURHASH_COMPONENTS_Y = 3;

/**
 * The server's bound on the string. Asserted rather than relied upon: 4×3 cannot produce a
 * longer one, so a value over this is a defect in the encoder rather than a large image, and
 * it must not be allowed to reach a request and become a `422`.
 */
const BLURHASH_MAX_LENGTH = 64;

/**
 * The formats preserved in family rather than flattened to JPEG, and the one deliberate
 * divergence from the Android client in this module.
 */
const IN_FAMILY = new Set(["image/png", "image/webp"]);

/**
 * The thumbnail's own encoding, always. The server admits JPEG or WebP for it; JPEG is the one
 * every canvas implementation can write.
 */
const THUMB_TYPE = "image/jpeg";

const JPEG = "image/jpeg";

/**
 * A prepared file and the provisional numbers that describe it.
 *
 * Every number here is the client's and is deliberately provisional. The server re-encodes the
 * original and derives the kind from its bytes, so its answers replace all of these when the
 * upload returns. They exist so a bubble can render at the right aspect ratio before the round
 * trip, not as truth.
 */
export interface PreparedMedia {
	/** `image` or `document`. Never `video` or `voice` — see {@link prepare}. */
	kind: "image" | "document";
	/**
	 * The prepared bytes' media type, which for an image is the type this module chose and not
	 * necessarily the one the file declared.
	 */
	mime: string;
	/** The bytes that will be uploaded. For a document this is the chosen file itself. */
	file: Blob;
	/** Required for an image and forbidden for a document, by the server's own rule. */
	thumb: Blob | null;
	width: number | null;
	height: number | null;
	blurhash: string | null;
	/** The sender's own name for the file, and a label rather than a location. */
	filename: string | null;
	/**
	 * The per-send original-quality request: it skips this client's downscale and asks the
	 * server to skip its own. It never means original *bytes* on either side — the decode, the
	 * orientation bake and the re-encode all still run, because a canvas writes no metadata
	 * and a portrait photograph that skipped the rotation would arrive on its side with
	 * dimensions describing the coded pixels rather than the stored ones.
	 */
	original: boolean;
}

/** What a preparation attempt produced. */
export type PrepareResult =
	| { ok: true; media: PreparedMedia }
	| { ok: false; reason: "too_large"; kind: string; cap: number; size: number }
	| { ok: false; reason: "unsupported"; mime: string }
	| { ok: false; reason: "undecodable"; detail: string };

/**
 * The size `width`×`height` becomes with its longest edge capped at `maxEdge`, preserving the
 * aspect ratio and never scaling up.
 *
 * Rounded rather than truncated, and never allowed to reach zero. A 4000×3 panorama truncates
 * its short edge to 0 at any sane cap, and a zero-dimension canvas is a crash on the compose
 * path — one pathological image turning into a broken composer. The phone's `MediaScale.fit`
 * carries the identical guard for the identical reason.
 */
export function fitWithin(
	width: number,
	height: number,
	maxEdge: number,
): { width: number; height: number } {
	const longest = Math.max(width, height);
	if (longest <= maxEdge || longest <= 0) return { width, height };
	const ratio = maxEdge / longest;
	return {
		width: Math.max(1, Math.round(width * ratio)),
		height: Math.max(1, Math.round(height * ratio)),
	};
}

/**
 * The kind a media type implies — provisional exactly like every other number this module
 * attaches. The server derives `kind` from the bytes themselves and its answer overwrites this
 * one; this exists so the bubble renders as a photo rather than as a paperclip before the
 * round trip completes.
 */
export function kindFor(mime: string): "image" | "document" {
	return family(mime) === "image" ? "image" : "document";
}

/**
 * The cap for a kind, defaulting to the document cap exactly as the phone's `MediaCaps.of`
 * does — an unrecognised kind is a document, and the server agrees.
 */
export function capFor(kind: string): number {
	return MEDIA_CAPS[kind] ?? MEDIA_CAPS.document ?? 0;
}

/** True for the two families this client refuses at the point of choice. */
function refusedFamily(mime: string): boolean {
	const kind = family(mime);
	return kind === "video" || kind === "audio";
}

function family(mime: string): string {
	return (mime.toLowerCase().split("/")[0] ?? "").trim();
}

/**
 * Encode through the quality ladder, stopping at the first result under `maxBytes`, or `null`
 * when even the lowest quality is over it.
 *
 * 64 KB is a rejection threshold, not a target. The server refuses a thumbnail over it, and the
 * one failure the client-side pre-checks exist to prevent is discovering that as a `422` after
 * the original has already been uploaded — the user's uplink spent on bytes that were always
 * going to be thrown away, and a permanently-invalid row parked against a message whose only
 * defect was a thumbnail four kilobytes too fat. Descending the ladder costs a few small
 * encodes of an already-decoded bitmap; the alternative costs a round trip of the whole file.
 */
export async function thumbnailLadder(
	encode: (quality: number) => Promise<Blob>,
	qualities: readonly number[] = THUMB_QUALITY_LADDER,
	maxBytes: number = THUMB_MAX_BYTES,
): Promise<Blob | null> {
	for (const quality of qualities) {
		const encoded = await encode(quality);
		if (encoded.size < maxBytes) return encoded;
	}
	return null;
}

/**
 * The whole pipeline for one chosen file.
 *
 * Never throws for a file it cannot handle: every failure is a {@link PrepareResult} the
 * compose surface can render, because a thrown exception on the pick path is a composer that
 * silently does nothing.
 */
export async function prepare(
	file: File,
	options: { originalQuality?: boolean; passthrough?: boolean } = {},
): Promise<PrepareResult> {
	const declared = file.type || "application/octet-stream";
	if (refusedFamily(declared))
		return { ok: false, reason: "unsupported", mime: declared };
	if (file.size <= 0)
		return { ok: false, reason: "undecodable", detail: "empty file" };

	if (options.passthrough) {
		const sniffed = await sniffPassthroughMime(file);
		if (sniffed) {
			const result = await preparePassthrough(file, sniffed);
			if (result) return result;
			return prepareImage(file, sniffed, options.originalQuality === true);
		}
	}

	return kindFor(declared) === "image"
		? prepareImage(file, declared, options.originalQuality === true)
		: prepareDocument(file, declared);
}

/**
 * First bytes, never `file.type`: `"GIF87a"`/`"GIF89a"`, or a RIFF/WEBP container whose first
 * chunk is `VP8X` with the animation flag set (bit `0x02` of the flags byte at file offset 20 —
 * `Rsv Rsv I L E X A R` from bit 7 down to bit 0, so `A` is bit 1).
 */
export async function sniffPassthroughMime(file: File): Promise<string | null> {
	const head = new Uint8Array(await file.slice(0, 21).arrayBuffer());
	if (matchesAscii(head, 0, "GIF87a") || matchesAscii(head, 0, "GIF89a"))
		return "image/gif";
	if (
		matchesAscii(head, 0, "RIFF") &&
		matchesAscii(head, 8, "WEBP") &&
		matchesAscii(head, 12, "VP8X") &&
		head.length >= 21 &&
		((head[20] ?? 0) & 0x02) !== 0
	)
		return "image/webp";
	return null;
}

function matchesAscii(
	bytes: Uint8Array,
	offset: number,
	ascii: string,
): boolean {
	if (offset + ascii.length > bytes.length) return false;
	for (let i = 0; i < ascii.length; i++)
		if (bytes[offset + i] !== ascii.charCodeAt(i)) return false;
	return true;
}

/**
 * The passthrough proper: the original bytes and `mime` go up UNCHANGED — no
 * decode-then-reencode, unlike every other image this module prepares — and only the thumbnail
 * and BlurHash are computed, from frame 0.
 */
async function preparePassthrough(
	file: File,
	mime: string,
): Promise<PrepareResult | null> {
	let bitmap: ImageBitmap;
	try {
		bitmap = await createImageBitmap(file);
	} catch (error) {
		return { ok: false, reason: "undecodable", detail: String(error) };
	}
	try {
		const longest = Math.max(bitmap.width, bitmap.height);
		if (file.size > capFor("image") || longest > ORIGINAL_MAX_EDGE) return null;

		const small = fitWithin(bitmap.width, bitmap.height, THUMB_MAX_EDGE);
		const thumb = await passthroughThumbnail(bitmap, small);
		if (!thumb)
			return {
				ok: false,
				reason: "undecodable",
				detail: "no thumbnail under 64 KB",
			};

		const blurhash = await blurhashOf(thumb);
		if (!blurhash)
			return { ok: false, reason: "undecodable", detail: "no blurhash" };

		return capped({
			kind: "image",
			mime,
			file,
			thumb,
			width: bitmap.width,
			height: bitmap.height,
			blurhash,
			filename: file.name || null,
			original: false,
		});
	} catch (error) {
		return { ok: false, reason: "undecodable", detail: String(error) };
	} finally {
		bitmap.close();
	}
}

async function passthroughThumbnail(
	bitmap: ImageBitmap,
	size: { width: number; height: number },
): Promise<Blob | null> {
	if (hasTransparentPixel(bitmap, size)) {
		const webp = await thumbnailLadder((quality) =>
			encode(bitmap, size, "image/webp", quality),
		);
		if (webp && webp.type === "image/webp") return webp;
	}
	return thumbnailLadder((quality) =>
		encode(bitmap, size, THUMB_TYPE, quality),
	);
}

/**
 * Whether ANY pixel of `bitmap`, drawn at `size`, has alpha under 255 — "a transparent pixel,
 * not an alpha channel".
 *
 * Scanned at the THUMBNAIL's own size rather than the full bitmap: {@link passthroughThumbnail}
 * draws the identical downscaled canvas a moment later, so this spends one decode rather than a
 * second, larger one.
 */
function hasTransparentPixel(
	bitmap: ImageBitmap,
	size: { width: number; height: number },
): boolean {
	const canvas = new OffscreenCanvas(size.width, size.height);
	const context = canvas.getContext("2d");
	if (!context) return false;
	context.drawImage(bitmap, 0, 0, size.width, size.height);
	const data = context.getImageData(0, 0, size.width, size.height).data;
	for (let i = 3; i < data.length; i += 4)
		if ((data[i] ?? 255) < 255) return true;
	return false;
}

/**
 * The document path: no decode, no thumbnail, no BlurHash, bytes pass through.
 *
 * A document has no pixels, so it pays for no decode that could only produce nothing — and the
 * server refuses a `document` upload that supplies a thumbnail or a BlurHash, so producing one
 * would be a defect rather than a courtesy.
 */
function prepareDocument(file: File, mime: string): PrepareResult {
	// The cap is checked here, before anything is queued, on the bytes that will actually be
	// uploaded — which for a document is the chosen file byte-for-byte.
	return capped({
		kind: "document",
		mime,
		file,
		thumb: null,
		width: null,
		height: null,
		blurhash: null,
		filename: file.name || null,
		original: false,
	});
}

async function prepareImage(
	file: File,
	declared: string,
	originalQuality: boolean,
): Promise<PrepareResult> {
	let bitmap: ImageBitmap;
	try {
		bitmap = await createImageBitmap(file, { imageOrientation: "from-image" });
	} catch (error) {
		return { ok: false, reason: "undecodable", detail: String(error) };
	}

	try {
		// `originalQuality` skips the DOWNSCALE and nothing else — the decode above, the
		// orientation bake it performed, and the re-encode below all still run. That is the
		// client's exact mirror of the server's treatment of the same flag, and it is why
		// original quality never means original bytes on either side.
		const full = originalQuality
			? { width: bitmap.width, height: bitmap.height }
			: fitWithin(bitmap.width, bitmap.height, ORIGINAL_MAX_EDGE);

		const original = await encodeOriginal(bitmap, full, declared);
		const small = fitWithin(bitmap.width, bitmap.height, THUMB_MAX_EDGE);
		const thumb = await thumbnailLadder((quality) =>
			encode(bitmap, small, THUMB_TYPE, quality),
		);
		if (!thumb)
			return {
				ok: false,
				reason: "undecodable",
				detail: "no thumbnail under 64 KB",
			};

		const blurhash = await blurhashOf(thumb);
		if (!blurhash)
			return { ok: false, reason: "undecodable", detail: "no blurhash" };

		return capped({
			kind: "image",
			mime: original.type || JPEG,
			file: original,
			thumb,
			width: full.width,
			height: full.height,
			blurhash,
			filename: file.name || null,
			original: originalQuality,
		});
	} catch (error) {
		return { ok: false, reason: "undecodable", detail: String(error) };
	} finally {
		// The decoded bitmap holds width×height×4 bytes until it is collected. Released
		// explicitly rather than left to the GC because the compose path can run this several
		// times in a row and a 48 MP photograph is ~190 MB of it.
		bitmap.close();
	}
}

/**
 * The original, at quality 80 and in family where the family is one the server keeps.
 *
 * The cost of preserving PNG is that a downscaled PNG can be *larger* than its JPEG equivalent
 * and can cross the 10 MiB image cap. The ladder answers it the same way the thumbnail's does:
 * if the in-family encode exceeds the cap, fall back to JPEG rather than refusing the file. A
 * refusal the user cannot act on — *"your screenshot is too large, choose a different one"* —
 * is worse than a format change they will not notice on a photograph, and the fallback only
 * ever fires for an image so detailed that PNG was the wrong container for it anyway.
 */
async function encodeOriginal(
	bitmap: ImageBitmap,
	size: { width: number; height: number },
	declared: string,
): Promise<Blob> {
	const type = IN_FAMILY.has(declared.toLowerCase())
		? declared.toLowerCase()
		: JPEG;
	const encoded = await encode(bitmap, size, type, ORIGINAL_QUALITY);
	if (type === JPEG || encoded.size <= capFor("image")) return encoded;
	return encode(bitmap, size, JPEG, ORIGINAL_QUALITY);
}

/**
 * One draw and one encode. `OffscreenCanvas` rather than a detached `<canvas>` element: it
 * needs no document, so this path is identical whether it runs on the main thread or is moved
 * into a worker later, and `convertToBlob` is a promise rather than a callback.
 */
async function encode(
	bitmap: ImageBitmap,
	size: { width: number; height: number },
	type: string,
	quality: number,
): Promise<Blob> {
	const canvas = new OffscreenCanvas(size.width, size.height);
	const context = canvas.getContext("2d");
	if (!context) throw new Error("no 2d canvas context");
	context.drawImage(bitmap, 0, 0, size.width, size.height);
	return canvas.convertToBlob({ type, quality });
}

export function compositeOverGrey(
	pixels: Uint8ClampedArray,
): Uint8ClampedArray {
	const GREY = 128;
	const composited = new Uint8ClampedArray(pixels.length);
	for (let i = 0; i < pixels.length; i += 4) {
		const alpha = (pixels[i + 3] ?? 0) / 255;
		composited[i] = (pixels[i] ?? 0) * alpha + GREY * (1 - alpha);
		composited[i + 1] = (pixels[i + 1] ?? 0) * alpha + GREY * (1 - alpha);
		composited[i + 2] = (pixels[i + 2] ?? 0) * alpha + GREY * (1 - alpha);
		composited[i + 3] = 255;
	}
	return composited;
}

/**
 * The BlurHash, computed over the thumbnail's pixels at a 32 px grid — the phone's grid and the
 * phone's 4×3 components, so a bubble blurs identically whichever client sent it.
 *
 * Over the thumbnail rather than over the original bitmap because that is what the phone
 * encodes, and the whole value of a shared constant is that two clients reach the same string.
 * It costs one decode of a blob already known to be under 64 KB.
 */
async function blurhashOf(thumb: Blob): Promise<string | null> {
	const bitmap = await createImageBitmap(thumb);
	try {
		const grid = fitWithin(bitmap.width, bitmap.height, BLURHASH_GRID_EDGE);
		const canvas = new OffscreenCanvas(grid.width, grid.height);
		const context = canvas.getContext("2d");
		if (!context) return null;
		context.drawImage(bitmap, 0, 0, grid.width, grid.height);
		const pixels = compositeOverGrey(
			context.getImageData(0, 0, grid.width, grid.height).data,
		);
		const hash = encodeBlurhash(
			pixels,
			grid.width,
			grid.height,
			BLURHASH_COMPONENTS_X,
			BLURHASH_COMPONENTS_Y,
		);
		return hash.length > 0 && hash.length <= BLURHASH_MAX_LENGTH ? hash : null;
	} finally {
		bitmap.close();
	}
}

/** The per-kind cap, checked against the prepared bytes and never against the chosen file. */
function capped(media: PreparedMedia): PrepareResult {
	const cap = capFor(media.kind);
	if (media.file.size > cap)
		return {
			ok: false,
			reason: "too_large",
			kind: media.kind,
			cap,
			size: media.file.size,
		};
	return { ok: true, media };
}
