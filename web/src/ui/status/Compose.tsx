import { useEffect, useRef, useState } from "react";
import { t } from "../../i18n";
import { type PreparedMedia, prepare } from "../../media/prepare";
import {
	ApiErrorException,
	postImageStory,
	postTextStory,
} from "../../protocol/client";
import { BODY_MAX_CODE_POINTS, normaliseBody } from "../Composer";
import { tooLargeText } from "../Media";
import { STORY_PALETTES, storyPalette } from "./palette";

/**
 * The status composer — the phone's two kinds, in a sheet.
 *
 * Nothing is chosen: a textarea, twelve swatches, and a live preview on the chosen colour. A
 * photo is chosen: the picture, a caption field, and Post. Choosing a photo is what switches
 * states, and clearing it switches back — there are no tabs, because a status is one thing at a
 * time and a tab strip would invite composing both.
 */
export function StoryCompose({
	onPosted,
	onClose,
}: {
	/** A post landed: the strip re-fetches the snapshot so "My status" rings at once. */
	onPosted: () => void;
	onClose: () => void;
}) {
	const [text, setText] = useState("");
	const [palette, setPalette] = useState(0);
	const [picked, setPicked] = useState<PreparedMedia | null>(null);
	const [caption, setCaption] = useState("");
	const [busy, setBusy] = useState(false);
	const [refusal, setRefusal] = useState<string | null>(null);
	const surface = useRef<HTMLDivElement>(null);

	useEffect(() => {
		surface.current?.focus();
	}, []);

	const body = normaliseBody(text);
	const length = [...body].length;
	const overLong = length > BODY_MAX_CODE_POINTS;

	const captionBody = normaliseBody(caption);
	const captionLength = [...captionBody].length;
	const captionOverLong = captionLength > BODY_MAX_CODE_POINTS;

	const pick = async (file: File) => {
		setRefusal(null);
		setBusy(true);
		try {
			const result = await prepare(file);
			if (!result.ok) {
				setRefusal(
					result.reason === "unsupported"
						? t("story_video_refused")
						: result.reason === "too_large"
							? tooLargeText(result.kind)
							: t("refusal_undecodable"),
				);
				return;
			}
			// A document that came through the chooser's "All files" escape is not a photo,
			// and the story routes would answer 422 for it. Same words as the video: the rule
			// the user needs is "photos only", not a taxonomy.
			if (result.media.kind !== "image") {
				setRefusal(t("story_video_refused"));
				return;
			}
			setPicked(result.media);
		} finally {
			setBusy(false);
		}
	};

	const post = async () => {
		setBusy(true);
		setRefusal(null);
		try {
			if (picked) await postImageStory(picked.file, captionBody.trim() || null);
			else await postTextStory(body, palette);
			onPosted();
		} catch (error) {
			// The draft stays exactly as it is, whatever the words.
			setRefusal(refusalFor(error));
		} finally {
			setBusy(false);
		}
	};

	return (
		<div
			className="status-compose"
			role="dialog"
			aria-modal="true"
			aria-label={t("story_compose_title")}
			tabIndex={-1}
			ref={surface}
			onKeyDown={(event) => {
				if (event.key === "Escape") onClose();
			}}
		>
			<div className="status-compose-sheet">
				<div className="status-compose-head">
					<strong>{t("story_compose_title")}</strong>
					<button type="button" className="link" onClick={onClose}>
						{t("cancel")}
					</button>
				</div>

				{picked ? (
					<>
						<Preview media={picked} />
						<p className="muted">{t("story_photo_ready")}</p>
						<input
							type="text"
							value={caption}
							placeholder={t("story_caption_hint")}
							aria-label={t("story_caption_hint")}
							onChange={(event) => setCaption(event.target.value)}
						/>
						{captionOverLong && (
							<p className="muted status-count">
								{t("char_count", {
									length: captionLength,
									max: BODY_MAX_CODE_POINTS,
								})}
							</p>
						)}
					</>
				) : (
					<>
						{/*
						 * The live preview IS the swatch's answer: a colour named in a row of
						 * twelve circles tells a poster nothing about what their sentence will
						 * look like on it.
						 */}
						<div
							className="status-preview"
							style={{ background: storyPalette(palette).background }}
						>
							<p style={{ color: storyPalette(palette).ink }}>
								{text || t("story_text_hint")}
							</p>
						</div>
						<textarea
							value={text}
							rows={3}
							placeholder={t("story_text_hint")}
							aria-label={t("story_text_hint")}
							onChange={(event) => setText(event.target.value)}
						/>
						{overLong && (
							<p className="muted status-count">
								{t("char_count", {
									length,
									max: BODY_MAX_CODE_POINTS,
								})}
							</p>
						)}
						<div className="status-swatches">
							{STORY_PALETTES.map((entry, index) => (
								<button
									key={entry.background}
									type="button"
									className={
										index === palette
											? "status-swatch status-swatch-on"
											: "status-swatch"
									}
									style={{ background: entry.background }}
									aria-label={t("story_palette_n", { n: index + 1 })}
									aria-pressed={index === palette}
									onClick={() => setPalette(index)}
								/>
							))}
						</div>
					</>
				)}

				{refusal && (
					<p className="settings-error" role="alert">
						{refusal}
					</p>
				)}

				<div className="status-compose-actions">
					{picked ? (
						<button
							type="button"
							disabled={busy}
							onClick={() => setPicked(null)}
						>
							{t("cancel")}
						</button>
					) : (
						<label className="link status-pick">
							{t("story_pick_photo")}
							<input
								type="file"
								accept="image/*"
								disabled={busy}
								onChange={(event) => {
									const file = event.target.files?.[0];
									// The input is cleared so choosing the SAME file after a
									// refusal fires `change` again — without it the second
									// attempt is silent.
									event.target.value = "";
									if (file) void pick(file);
								}}
							/>
						</label>
					)}
					<button
						type="button"
						className="status-post"
						disabled={
							busy ||
							(picked ? captionOverLong : body.trim() === "" || overLong)
						}
						onClick={() => void post()}
					>
						{t("story_post")}
					</button>
				</div>
			</div>
		</div>
	);
}

/**
 * What to tell a poster whose post was refused.
 *
 * `story_post_failed` says check your connection, which is the right remedy for the failure
 * that usually happens and the wrong one for the three the server refuses permanently: a poster
 * told to check a connection that is fine will retry a photograph the server will never accept,
 * and the draft-preserving behaviour turns into an unbreakable loop done by hand.
 */
function refusalFor(error: unknown): string {
	const refused =
		error instanceof ApiErrorException
			? error.error.fields?.file?.[0]
			: undefined;
	if (refused === "too_large") return tooLargeText("image");
	if (refused === "unsupported") return t("story_video_refused");
	if (refused === "undecodable") return t("refusal_undecodable");
	return t("story_post_failed");
}

/**
 * The chosen photograph, from an object URL over the PREPARED bytes — which is what will
 * actually be posted, so the poster sees the picture the server will store rather than the
 * file they picked. Revoked when the choice changes, like every other object URL here.
 */
function Preview({ media }: { media: PreparedMedia }) {
	const [url, setUrl] = useState<string | null>(null);

	useEffect(() => {
		const objectUrl = URL.createObjectURL(media.file);
		setUrl(objectUrl);
		return () => URL.revokeObjectURL(objectUrl);
	}, [media]);

	return url ? <img src={url} alt="" className="status-compose-photo" /> : null;
}
