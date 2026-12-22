import { useEffect, useState } from "react";
import { t } from "../../i18n";
import { getStickers } from "../../protocol/client";
import type { WireStickerPack } from "../../protocol/wire";
import { toApiPath, useObjectUrl } from "../hooks";

export function StickerPanel({
	onPick,
	onOpenHelp,
}: {
	onPick: (sticker: { id: string; width: number; height: number }) => void;
	onOpenHelp?: () => void;
}) {
	const [packs, setPacks] = useState<WireStickerPack[] | null>(null);
	const [selected, setSelected] = useState(0);

	useEffect(() => {
		let live = true;
		void getStickers()
			.then((catalog) => {
				if (live) setPacks(catalog.packs);
			})
			.catch(() => {
				if (live) setPacks([]);
			});
		return () => {
			live = false;
		};
	}, []);

	const pack = packs?.[selected];

	return (
		<div className="sticker-panel">
			<div className="sticker-tabs">
				{(packs ?? []).map((p, index) => (
					<button
						type="button"
						key={p.id}
						className={index === selected ? "tab active" : "tab"}
						onClick={() => setSelected(index)}
					>
						{p.title}
					</button>
				))}
			</div>
			<div className="sticker-grid">
				{pack?.stickers.map((sticker) => (
					<StickerCell
						key={sticker.id}
						id={String(sticker.id)}
						emoji={sticker.emoji ?? null}
						onPick={() =>
							onPick({
								id: String(sticker.id),
								width: sticker.width,
								height: sticker.height,
							})
						}
					/>
				))}
				{packs !== null && packs.length === 0 && (
					<p className="composer-refusal">{t("sticker_empty")}</p>
				)}
			</div>
			{/*
			 * The credit: "one muted line under each pack's grid. Tapping it opens Help ›
			 * Acknowledgements" — the whole line is the control, not a second word appended to
			 * it. Present whenever the pack carries one, which is absent only for a pack
			 * seeded before the credit columns existed (`wire.ts`'s additive rule); this
			 * client renders that as "nothing to say" rather than as an error. A `<button>`,
			 * not an `<a href>`: this pane has nowhere to navigate to on its own — the credit
			 * text itself lives on Help, which is state inside `Settings` rather than a URL a
			 * link could name — and a caller that never wires `onOpenHelp` gets inert text
			 * rather than a control that does nothing.
			 */}
			{pack?.attribution &&
				(onOpenHelp ? (
					<button
						type="button"
						className="sticker-credit muted link"
						onClick={onOpenHelp}
					>
						{pack.attribution}
					</button>
				) : (
					<p className="sticker-credit muted">{pack.attribution}</p>
				))}
		</div>
	);
}

/**
 * One cell: `/thumb` rather than `/file` — a few kilobytes per cell instead of the sticker's
 * full animated bytes, which is the whole of what makes opening this panel affordable. The cell
 * always shows the still thumbnail regardless of the reduce-motion preference, exactly as the
 * phone's picker does: a grid of moving pictures is the one place motion would be pure noise,
 * and the picked sticker plays in the bubble it lands in, not in the tray it was chosen from.
 */
function StickerCell({
	id,
	emoji,
	onPick,
}: {
	id: string;
	emoji: string | null;
	onPick: () => void;
}) {
	const url = useObjectUrl(toApiPath(`/stickers/${id}/thumb`));
	const label = emoji
		? t("sticker_label_named", { emoji })
		: t("sticker_label");
	return (
		<button type="button" className="sticker-cell" onClick={onPick}>
			{url && <img src={url} alt={label} />}
		</button>
	);
}
