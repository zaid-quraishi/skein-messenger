import { useState } from "react";
import { t } from "../../i18n";
import type { WireSticker } from "../../protocol/wire";
import { toApiPath, useObjectUrl, usePrefersReducedMotion } from "../hooks";

/**
 * A sticker bubble: borderless, sized from the wire-carried dimensions before a byte arrives —
 * the media renderer's own rule — with the image filled in through the same authenticated
 * object-URL hook every other picture on this client uses. A failed fetch keeps the sized box.
 *
 * A moving sticker under a reduced-motion preference renders its own thumbnail
 * (`/stickers/{id}/thumb`) with a play mark instead of `/file`, and a tap swaps to the animated
 * file — the attachment bubble's own rule, one component along.
 */
export function StickerBubble({ sticker }: { sticker: WireSticker }) {
	const reducedMotion = usePrefersReducedMotion();
	const animated = sticker.animated === true;
	const [wantsAnimation, setWantsAnimation] = useState(false);
	const showThumb = animated && reducedMotion && !wantsAnimation;
	const filePath = showThumb ? null : `/stickers/${sticker.id}/file`;
	const fileUrl = useObjectUrl(toApiPath(filePath));
	/*
	 * Kept mounted through the tap→file download, not just while `showThumb` itself is true:
	 * `useObjectUrl` revokes a path's object URL the instant its `path` argument changes — the
	 * thumb's included — so gating this purely on `showThumb` blanks the sticker for as long as
	 * the file download takes. `wantsAnimation && fileUrl === null` names exactly that window,
	 * and produces the identical path string `showThumb` alone would have while it holds, so it
	 * never triggers a second request — only keeps the first one's result alive a little
	 * longer.
	 */
	const thumbPath =
		animated && (showThumb || (wantsAnimation && fileUrl === null))
			? `/stickers/${sticker.id}/thumb`
			: null;
	const thumbUrl = useObjectUrl(toApiPath(thumbPath));
	const url = showThumb ? thumbUrl : (fileUrl ?? thumbUrl);
	const ratio =
		sticker.width > 0 && sticker.height > 0
			? sticker.width / sticker.height
			: 1;
	const label = sticker.emoji
		? t("sticker_label_named", { emoji: sticker.emoji })
		: t("sticker_label");
	return (
		<span className="sticker-bubble" style={{ aspectRatio: String(ratio) }}>
			{url && showThumb ? (
				<button
					type="button"
					className="sticker-play"
					onClick={() => setWantsAnimation(true)}
					// The button's own accessible name: an `aria-label` here wins over the
					// nested `<img>`'s `alt` in the accessible-name computation, so without the
					// sticker's own label folded in, every animated sticker announced the same
					// generic "Play animation" regardless of which one it was.
					aria-label={`${t("gif_play")}: ${label}`}
				>
					<img src={url} alt={label} />
				</button>
			) : (
				url && <img src={url} alt={label} />
			)}
		</span>
	);
}
