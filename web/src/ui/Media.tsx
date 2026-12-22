import { decode } from "blurhash";
import { useEffect, useRef, useState } from "react";
import { t } from "../i18n";
import { capFor } from "../media/prepare";
import { stagedPreview } from "../media/upload";
import { OP } from "../outbox";
import { bytes } from "../protocol/client";
import type { WireAttachment, WireLinkPreview } from "../protocol/wire";
import { db } from "../store/db";
import { toApiPath, useObjectUrl, usePrefersReducedMotion } from "./hooks";

/** Everything that renders bytes. */

const MAX_BUBBLE_PX = 320;

/**
 * The sticker bound, matching `.sticker-bubble`'s own `8rem` in `app.css` at a 16px root — the
 * same figure `StickerBubble` renders at, so a borderless attachment sizes like a catalog
 * sticker rather than keeping the full bubble width.
 */
const STICKER_BOUND_PX = 128;

/**
 * Decoded at a deliberately tiny resolution and scaled up by the browser: the point is a
 * colour field in the right shape, and 32×32 is more than a blurhash carries anyway.
 */
const BLURHASH_PX = 32;

function boxOf(attachment: WireAttachment): { width: number; height: number } {
	const width = attachment.width ?? 0;
	const height = attachment.height ?? 0;
	// A document or a voice note has no dimensions; it gets a fixed row rather than a guess.
	if (width <= 0 || height <= 0) return { width: MAX_BUBBLE_PX, height: 72 };
	const bound = attachment.borderless ? STICKER_BOUND_PX : MAX_BUBBLE_PX;
	const scale = Math.min(1, bound / width);
	return {
		width: Math.round(width * scale),
		height: Math.round(height * scale),
	};
}

/**
 * `842 kB`, `2.4 MB` — exactly what Android's `formatBytes` renders: SI units, kB and MB of
 * 1000, as Android's own Formatter has read files since Android 8.
 */
export function formatBytes(size: number): string {
	const safe = Math.max(0, size);
	if (safe < 1000) return `${safe} B`;
	if (safe < 1_000_000) return `${Math.floor(safe / 1000)} kB`;
	const tenths = Math.floor((safe * 10) / 1_000_000);
	return `${Math.floor(tenths / 10)}.${tenths % 10} MB`;
}

/**
 * "Too large to send (max 25 MB)." — the kind's cap in the same SI megabytes {@link
 * formatBytes} shows, and the one place the refusal's unit is decided, so the chat composer
 * and the status composer cannot disagree about it.
 */
export function tooLargeText(kind: string): string {
	return t("refusal_too_large", {
		cap: Math.round(capFor(kind) / 1_000_000),
	});
}

/**
 * The placeholder. Rendered into a canvas rather than a data URL so that the CSP needs no
 * `data:` allowance in `img-src`.
 */
function Blurhash({
	hash,
	width,
	height,
}: {
	hash: string;
	width: number;
	height: number;
}) {
	const ref = useRef<HTMLCanvasElement>(null);

	useEffect(() => {
		const canvas = ref.current;
		if (!canvas) return;
		let pixels: Uint8ClampedArray;
		try {
			pixels = decode(hash, BLURHASH_PX, BLURHASH_PX);
		} catch {
			// A malformed hash is a missing placeholder, never a broken bubble: the layout
			// above already reserved the space and the real bytes are on their way.
			return;
		}
		const context = canvas.getContext("2d");
		if (!context) return;
		// `createImageData` + `set` rather than `new ImageData(pixels, …)`: the decoder hands
		// back a view whose buffer type the DOM constructor will not accept, and copying into
		// a canvas-owned buffer is both the typed answer and the one that cannot alias.
		const image = context.createImageData(BLURHASH_PX, BLURHASH_PX);
		image.data.set(pixels);
		context.putImageData(image, 0, 0);
	}, [hash]);

	// No `aria-hidden`: a canvas is focusable, and hiding a focusable element from assistive
	// technology creates an element a keyboard can reach and a screen reader cannot describe.
	// An empty canvas has no accessible name to announce anyway, so it is already silent.
	return (
		<canvas
			ref={ref}
			className="blurhash"
			width={BLURHASH_PX}
			height={BLURHASH_PX}
			style={{ width, height }}
		/>
	);
}

/**
 * The prepared bytes of an attachment this device has not yet uploaded, for the pending
 * bubble's own picture.
 */
async function localPreview(localId: string): Promise<Blob | null> {
	const staged = stagedPreview(localId);
	if (staged) return staged;
	try {
		const row = await (await db()).getFromIndex("outbox", "by_client_op", [
			localId,
			OP.UPLOAD,
		]);
		return row?.bytes ?? null;
	} catch {
		// The store can be gone underneath this — a revocation in another tab deletes the
		// database — and a missing preview is a blur, never a broken bubble.
		return null;
	}
}

/**
 * An animated attachment at or under this size fetches and plays its original the moment it
 * renders; a bigger one waits for a tap, the same 3 MB bound both clients apply.
 */
const AUTO_FETCH_ANIMATED_MAX_BYTES = 3 * 1024 * 1024;

export function AttachmentBubble({
	attachment,
	localId,
}: {
	attachment: WireAttachment;
	/**
	 * The message's local identity, which is the key the staged bytes and the queued upload
	 * row are both held under. Only consulted while the attachment is provisional.
	 */
	localId: string;
}) {
	const box = boxOf(attachment);
	const isImage = attachment.kind === "image" || attachment.kind === "video";
	/*
	 * An empty `id` is the render signal, and it means: fetch nothing.
	 *
	 * A provisional attachment is the ordinary ten-key object with the one field the server
	 * has not assigned yet left empty. Building a byte path from it would request
	 * `/attachments//thumb` — a `404` for a picture this browser is already holding, charged
	 * against the budget that revokes a device at sixty client errors in a minute, once per
	 * pending bubble per mount. So the path is null while the id is empty, and the picture
	 * comes from the bytes instead.
	 */
	const provisional = attachment.id === "";
	const animated = attachment.animated === true;
	const reducedMotion = usePrefersReducedMotion();

	/*
	 * The animated original: fetched automatically only within the size bound, never once
	 * `evicted`, and never under a reduced-motion preference — each of which a tap overrides,
	 * which is the whole of {@link wantsOriginal}'s two sources. `attachment.id` resets both on
	 * a genuinely different attachment (a reused component across a virtualiser recycle), so a
	 * click on one bubble cannot leave a later bubble that happens to land in the same slot
	 * pre-armed.
	 */
	const [wantsOriginal, setWantsOriginal] = useState(false);
	const [originalFailed, setOriginalFailed] = useState(false);
	/**
	 * A 410 discovered by the original's own fetch: `attachment.evicted` is server truth as of
	 * the last sync, and a row can go stale between then and a reader's tap. Once the byte
	 * route itself says the original is gone, this bubble treats it exactly as an eviction the
	 * sync already knew about — no play control offered again, because retrying would only earn
	 * a second 410.
	 */
	const [originalGone, setOriginalGone] = useState(false);
	// `attachment.id` is a RE-TRIGGER, not a value the body reads — `useLiveQuery`'s `key`
	// carries the identical shape and the identical reason.
	// biome-ignore lint/correctness/useExhaustiveDependencies: re-trigger dep; see above.
	useEffect(() => {
		setWantsOriginal(false);
		setOriginalFailed(false);
		setOriginalGone(false);
	}, [attachment.id]);

	const evicted = attachment.evicted === true || originalGone;
	const autoEligible =
		animated &&
		!evicted &&
		!reducedMotion &&
		attachment.size <= AUTO_FETCH_ANIMATED_MAX_BYTES;
	const fetchingOriginal =
		isImage &&
		!provisional &&
		!evicted &&
		!originalFailed &&
		(autoEligible || wantsOriginal);
	const originalPath = fetchingOriginal
		? `/attachments/${attachment.id}`
		: null;
	const original = useObjectUrl(originalPath, (status) => {
		setOriginalFailed(true);
		if (status === 410) setOriginalGone(true);
	});
	const showingOriginal = original !== null;

	// The thumbnail, not the original: a chat list renders many and the original is a
	// deliberate act. `evicted` originals still have a thumbnail, which is why a reclaimed
	// attachment renders as a blurred picture with an honest label rather than as an error.
	const thumbPath =
		isImage && !provisional && !(autoEligible && !originalFailed)
			? `/attachments/${attachment.id}/thumb`
			: null;
	const thumb = useObjectUrl(thumbPath);
	const [local, setLocal] = useState<string | null>(null);

	useEffect(() => {
		if (!provisional) {
			setLocal(null);
			return;
		}
		let live = true;
		let objectUrl: string | null = null;
		void localPreview(localId).then((blob) => {
			if (!live || !blob) return;
			objectUrl = URL.createObjectURL(blob);
			setLocal(objectUrl);
		});
		// Revoked on unmount, and on the transition out of provisional — the bind has arrived,
		// the real thumbnail is a request away, and holding this would retain the whole
		// prepared file for the life of the tab.
		return () => {
			live = false;
			if (objectUrl) URL.revokeObjectURL(objectUrl);
		};
	}, [provisional, localId]);

	const url = showingOriginal ? original : (thumb ?? local);
	// The tap that loads the animation: offered whenever an animated, non-evicted row is
	// showing a still (the thumbnail or nothing yet) rather than its own original — over size,
	// under reduced motion, or a failed auto-fetch retried by hand.
	const canLoadAnimation =
		animated && !provisional && !evicted && !showingOriginal;
	// A filename is a label the sender chose; when there is none, an animated or borderless row
	// still needs SOME accessible name rather than an empty string.
	const mediaLabel =
		attachment.filename ??
		(animated
			? t("preview_gif")
			: attachment.borderless
				? t("sticker_label")
				: "");
	const oversizedBadge =
		animated && attachment.size > AUTO_FETCH_ANIMATED_MAX_BYTES;

	if (!isImage)
		return <DocumentRow attachment={attachment} provisional={provisional} />;

	return (
		<figure
			className="bubble-media"
			style={{ width: box.width, height: box.height }}
		>
			{/*
			 * A frameless attachment paints no placeholder box at all: a blurred box around a
			 * frameless sticker is the frame it must not have, so it shows nothing until its
			 * own (small, transparent) thumbnail lands.
			 */}
			{attachment.blurhash && !url && !attachment.borderless && (
				<Blurhash
					hash={attachment.blurhash}
					width={box.width}
					height={box.height}
				/>
			)}
			{url &&
				(canLoadAnimation ? (
					<button
						type="button"
						className="bubble-media-play"
						onClick={() => {
							// Clears a PRIOR failure so the click can actually start a new
							// fetch: `fetchingOriginal` requires `!originalFailed`, and without
							// this a retry after a network error sets `wantsOriginal` to a
							// value it already holds and issues no request at all.
							setOriginalFailed(false);
							setWantsOriginal(true);
						}}
						// The button's own accessible name, not just "Play animation": an
						// `aria-label` here wins over the nested `<img>`'s `alt` in the
						// accessible-name computation, so without this every animated
						// attachment announced the same generic label regardless of which
						// picture it plays.
						aria-label={`${t("gif_play")}: ${mediaLabel}`}
					>
						<img
							src={url}
							alt={mediaLabel}
							width={box.width}
							height={box.height}
						/>
						{/*
						 * The size travels with the badge once it is the reason the original
						 * was not fetched automatically, not for the reduced-motion or
						 * evicted-recovery cases, whose badge is offering a tap rather than
						 * explaining a size bound.
						 */}
						<span className="gif-badge">
							{oversizedBadge
								? `${t("preview_gif")} · ${formatBytes(attachment.size)}`
								: t("preview_gif")}
						</span>
					</button>
				) : (
					<img
						src={url}
						alt={mediaLabel}
						width={box.width}
						height={box.height}
					/>
				))}
			{evicted && (
				<figcaption className="muted">{t("no_longer_stored")}</figcaption>
			)}
		</figure>
	);
}

/** A document or a voice note. */
function DocumentRow({
	attachment,
	provisional,
}: {
	attachment: WireAttachment;
	/**
	 * True while the server has not named the attachment. The bytes route has no id to take,
	 * so the control is disabled rather than pointed at `/attachments/` — the same 404 the
	 * image path refuses to issue, and the same budget it would be charged against.
	 */
	provisional: boolean;
}) {
	const [busy, setBusy] = useState(false);

	const download = async () => {
		setBusy(true);
		try {
			const blob = await bytes(`/attachments/${attachment.id}`);
			const url = URL.createObjectURL(blob);
			const anchor = document.createElement("a");
			anchor.href = url;
			anchor.download = attachment.filename ?? "attachment";
			anchor.click();
			// Revoked immediately: the browser has already taken its own reference by the time
			// `click()` returns, and holding it would retain the whole file.
			URL.revokeObjectURL(url);
		} catch {
			// Terminal for this fetch and not retried on a timer.
		} finally {
			setBusy(false);
		}
	};

	return (
		<div className="bubble-doc">
			<span className="doc-name">{attachment.filename ?? "Attachment"}</span>
			<span className="muted doc-mime">{attachment.mime}</span>
			<button
				type="button"
				onClick={() => void download()}
				disabled={busy || provisional || attachment.evicted}
			>
				{provisional
					? t("sending_ellipsis")
					: attachment.evicted
						? t("no_longer_stored")
						: busy
							? t("downloading_ellipsis")
							: t("download")}
			</button>
		</div>
	);
}

export function Avatar({
	url,
	name,
	deleted = false,
}: {
	url: string | null | undefined;
	name: string;
	deleted?: boolean;
}) {
	const objectUrl = useObjectUrl(deleted ? null : toApiPath(url));
	if (!objectUrl) {
		return (
			<span className="avatar avatar-fallback" aria-hidden="true">
				{deleted ? "?" : name.slice(0, 1).toUpperCase()}
			</span>
		);
	}
	return (
		<img className="avatar" src={objectUrl} alt="" width={40} height={40} />
	);
}

/**
 * A link preview card.
 *
 * `title` and `description` are untrusted third-party text: bounded server-side at ingest,
 * rendered here as text and never as markup — which in this tree is a lint rule rather than a
 * convention — and clamped so a hostile page cannot push the conversation off the screen.
 */
export function LinkPreviewCard({ preview }: { preview: WireLinkPreview }) {
	const image = useObjectUrl(toApiPath(preview.image));
	return (
		<a
			className="preview"
			href={preview.url}
			target="_blank"
			rel="noreferrer noopener"
		>
			{image && <img src={image} alt="" className="preview-image" />}
			<span className="preview-text">
				{/*
				 * The title is NOT put through `plain()`, and that is a decision rather than
				 * an omission.
				 */}
				{preview.title && <strong>{preview.title}</strong>}
				{preview.description && (
					<span className="muted">{preview.description}</span>
				)}
				<span className="muted preview-url">{preview.url}</span>
			</span>
		</a>
	);
}
