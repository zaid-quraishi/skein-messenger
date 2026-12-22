import { useCallback, useEffect, useRef, useState } from "react";
import { t } from "../../i18n";
import {
	ApiErrorException,
	deleteStory,
	storyBytes,
	viewStory,
} from "../../protocol/client";
import type { WireStory } from "../../protocol/wire";
import { id, millis } from "../../store/map";
import { Avatar } from "../Media";
import { storyPalette } from "./palette";
import { type Move, move, type Position, ready, shouldWriteView } from "./reel";
import { StoryViewers } from "./Viewers";

/** Five seconds per story, the phone's `delay(5_000)` exactly. */
export const STORY_MS = 5_000;

/**
 * One poster's stories under the name the strip showed. `mine` travels with the reel because
 * the viewer's own controls — the view count and Delete — are the poster's alone.
 */
export interface Reel {
	title: string;
	avatarUrl?: string | null;
	stories: WireStory[];
	mine: boolean;
}

export function StoryViewer({
	reels,
	start,
	onClose,
	onCompose,
}: {
	reels: Reel[];
	/** Which reel the reader tapped. The viewer walks forward from here in strip order. */
	start: number;
	onClose: () => void;
	/**
	 * Post another one, from here — the phone's `onCompose`. Only reachable on the reader's
	 * own reel, because it is the only place a second status is composed from once the strip's
	 * `+` badge has given way to a ring.
	 */
	onCompose?: () => void;
}) {
	const [at, setAt] = useState<Position>({ reel: start, index: 0 });
	const [paused, setPaused] = useState(false);
	const [viewersOpen, setViewersOpen] = useState(false);
	const [image, setImage] = useState<string | null>(null);
	/*
	 * The story the delete confirmation is armed for — an IDENTITY and not a boolean, which is
	 * the whole guard. A `confirming: true` survives the story it was opened on, so a poster
	 * who hesitated long enough for the clock to advance would confirm the deletion of
	 * whatever story happened to be on screen. Keyed this way the confirmation dies with its
	 * story whatever moved the viewer — a tap, a 404, a refreshed snapshot — and `armed` below
	 * stops the clock so the ordinary case cannot arise at all.
	 */
	const [confirming, setConfirming] = useState<string | null>(null);
	const [deleting, setDeleting] = useState(false);
	const surface = useRef<HTMLDivElement>(null);

	const reel = reels[at.reel];
	const story = reel?.stories[at.index];
	const storyId = id(story?.id);

	/*
	 * The position, readable from a timer and from a fetch's rejection without either of them
	 * closing over a stale one — `useLiveQuery`'s latest-ref pattern, for its reason. The
	 * alternative is computing the move inside a `setState` updater, which StrictMode invokes
	 * twice and which therefore must not also decide to close the viewer.
	 */
	const here = useRef(at);
	here.current = at;

	/**
	 * The reel lengths as a primitive, so `go` is stable across renders: a fresh array on
	 * every render would give every effect below a new identity and restart the clock.
	 */
	const countsKey = reels.map((each) => each.stories.length).join(",");

	const go = useCallback(
		(action: Move) => {
			// A confirmation does not travel with the reader. The identity key below already
			// makes a stale one harmless; disarming here is what stops it re-appearing when
			// the reader walks back to the story it was opened on.
			setConfirming(null);
			const next = move(countsKey.split(",").map(Number), here.current, action);
			if (next === null) onClose();
			else setAt(next);
		},
		[countsKey, onClose],
	);

	const kind = story?.kind;

	useEffect(() => {
		if (!storyId || kind !== "image") {
			setImage(null);
			return;
		}
		const controller = new AbortController();
		let objectUrl: string | null = null;
		let live = true;
		setImage(null);

		void storyBytes(storyId, controller.signal)
			.then((blob) => {
				if (!live) return;
				objectUrl = URL.createObjectURL(blob);
				setImage(objectUrl);
			})
			.catch((error: unknown) => {
				// Gone, or never ours. Advance, say nothing, and let the next snapshot be the
				// account of what exists.
				if (live && error instanceof ApiErrorException && error.status === 404)
					go("advance");
			});

		return () => {
			live = false;
			controller.abort();
			if (objectUrl) URL.revokeObjectURL(objectUrl);
		};
	}, [storyId, kind, go]);

	const mine = reel?.mine === true;

	/**
	 * The viewer's own fact, sent the moment the story fronts — before the picture, because
	 * the reader has been shown the story either way and a view is not a rendering event.
	 *
	 * The `live` flag is the bytes effect's, for the same reason: a 404 that arrives after the
	 * reader has moved on is an answer about a story they have already left, and advancing on
	 * it would skip the story they are actually looking at — or, from the last one, close the
	 * viewer under them.
	 */
	useEffect(() => {
		if (!storyId || !shouldWriteView(storyId, mine)) return;
		let live = true;
		void viewStory(storyId).catch((error: unknown) => {
			if (live && error instanceof ApiErrorException && error.status === 404)
				go("advance");
		});
		return () => {
			live = false;
		};
	}, [storyId, mine, go]);

	/**
	 * The confirmation is a dialog over a running clock unless the clock stops, and a
	 * confirmation over a running clock is how the wrong thing gets deleted.
	 */
	const armed = confirming !== null && confirming === storyId;

	const running =
		story !== undefined &&
		ready(story, image) &&
		!paused &&
		!viewersOpen &&
		!armed;

	/*
	 * `storyId` is a dependency because each story arms its OWN five seconds. Keyed on
	 * `running` alone the effect would not re-run when the viewer moved between two stories
	 * that are both ready — `running` stays `true` across the move — so the clock would never
	 * be re-armed and the viewer would stall on story two of a text reel forever. The phone
	 * keys the same `LaunchedEffect` on `story.id`.
	 */
	useEffect(() => {
		if (!running || !storyId) return;
		const timer = setTimeout(() => go("advance"), STORY_MS);
		return () => clearTimeout(timer);
	}, [running, storyId, go]);

	// The focus that makes Escape work, taken once when the overlay appears.
	useEffect(() => {
		surface.current?.focus();
	}, []);

	/*
	 * A position naming no story is the one state this surface cannot render, and it is
	 * reachable: a snapshot refreshed under an open viewer can be shorter than the one the
	 * viewer opened on, and a deleted story is exactly that. Closing is the phone's answer too
	 * (`?: run { onDismiss(); return }`), and it happens from an EFFECT rather than from the
	 * render below, because calling a parent's setter while rendering is the one way to make
	 * this crash instead of close.
	 */
	const empty = !reel || !story || !storyId;
	useEffect(() => {
		if (empty) onClose();
	}, [empty, onClose]);

	if (empty) return null;

	const palette = storyPalette(story.palette);
	const text = story.kind === "text";
	const caption = story.kind === "image" ? (story.body ?? "") : "";
	const posted = millis(story.created_at);

	return (
		<div
			className="status-viewer"
			role="dialog"
			aria-modal="true"
			aria-label={reel.title}
			tabIndex={-1}
			ref={surface}
			onKeyDown={(event) => {
				if (event.key === "Escape") onClose();
			}}
		>
			<div
				className={text ? "status-stage status-stage-text" : "status-stage"}
				style={text ? { background: palette.background } : undefined}
			>
				{text ? (
					/*
					 * A status body is rendered AS TYPED. It is not a message body, so it does
					 * not go through `format/plain()`: nobody types `*bold*` into a status
					 * expecting the asterisks to disappear, and the phone renders it raw too.
					 */
					<p className="status-text" style={{ color: palette.ink }}>
						{story.body ?? ""}
					</p>
				) : (
					image && <img src={image} alt="" className="status-photo" />
				)}
			</div>

			{/* The three regions, over the content and under the chrome. */}
			<div className="status-regions">
				<button
					type="button"
					className="status-region"
					aria-label={t("story_previous")}
					onClick={() => go("back")}
				/>
				<button
					type="button"
					className="status-region"
					aria-label={paused ? t("story_play") : t("story_pause")}
					onClick={() => setPaused((value) => !value)}
				/>
				<button
					type="button"
					className="status-region"
					aria-label={t("story_next")}
					onClick={() => go("advance")}
				/>
			</div>

			<div className="status-chrome">
				<div className="status-segments">
					{reel.stories.map((each, index) => (
						<span
							key={String(each.id)}
							className={
								index < at.index ? "status-seg status-seg-done" : "status-seg"
							}
						>
							{index === at.index && (
								/*
								 * The fill is the clock made visible, and it runs only while
								 * the clock does — the same `running` that arms the timeout —
								 * so a paused viewer and a photograph still arriving both look
								 * like what they are.
								 */
								<span
									className={
										running
											? "status-seg-fill status-seg-running"
											: "status-seg-fill"
									}
								/>
							)}
						</span>
					))}
				</div>

				<div className="status-head">
					<Avatar url={reel.avatarUrl} name={reel.title} />
					<span className="status-title">{reel.title}</span>
					{posted !== null && (
						<span className="status-time muted">
							{new Date(posted).toLocaleTimeString([], {
								hour: "2-digit",
								minute: "2-digit",
							})}
						</span>
					)}
					{reel.mine && (
						<>
							<button
								type="button"
								className="link status-action"
								onClick={() => setViewersOpen(true)}
							>
								{t("story_viewers_count", { count: story.view_count ?? 0 })}
							</button>
							{onCompose && (
								/*
								 * The second door to the composer. Without it a reader who has
								 * posted once cannot post again for 24 hours: the strip's `+`
								 * badge is gone the moment `mine` is non-empty, and this is
								 * where the phone puts the affordance that replaces it. The
								 * accessible name is the sheet's own title, because that is
								 * what the button opens.
								 */
								<button
									type="button"
									className="link status-action status-add"
									aria-label={t("story_compose_title")}
									onClick={onCompose}
								>
									+
								</button>
							)}
							<Delete
								armed={armed}
								busy={deleting}
								onArm={() => setConfirming(storyId)}
								onCancel={() => setConfirming(null)}
								onConfirm={async () => {
									setDeleting(true);
									// AWAITED, so the strip's snapshot refresh — which
									// `onClose` triggers — cannot race the DELETE and fetch the
									// story back. A refresh that won that race left the ring
									// standing over a story the poster had just removed, with
									// no second fetch until they posted again: "delete did
									// nothing".
									try {
										await deleteStory(storyId);
									} catch {
										// Silent on purpose: the viewer closes, the strip
										// re-fetches, and a story still on the strip
										// afterwards is the only honest account of a delete
										// that did not happen.
									} finally {
										onClose();
									}
								}}
							/>
						</>
					)}
					<button
						type="button"
						className="link status-action"
						onClick={onClose}
					>
						{t("story_close")}
					</button>
				</div>
			</div>

			{caption && !viewersOpen && <p className="status-caption">{caption}</p>}

			{viewersOpen && (
				<StoryViewers storyId={storyId} onClose={() => setViewersOpen(false)} />
			)}
		</div>
	);
}

/**
 * The poster's early delete, confirmed in place.
 *
 * The confirmation is a control on this surface, not a `window.confirm` — the rule the settings
 * pane follows, and the reason this client draws no browser dialogs anywhere.
 *
 * It holds no state. Whether the confirmation is armed is the VIEWER's fact, because the viewer
 * is what has to stop its clock while it is open and what knows which story it belongs to — a
 * local `confirming` boolean here would be a second answer to both questions, and the one that
 * outlives its story is how a poster deletes the wrong one.
 */
function Delete({
	armed,
	busy,
	onArm,
	onCancel,
	onConfirm,
}: {
	armed: boolean;
	busy: boolean;
	onArm: () => void;
	onCancel: () => void;
	onConfirm: () => Promise<void>;
}) {
	if (!armed)
		return (
			<button type="button" className="link status-action" onClick={onArm}>
				{t("delete")}
			</button>
		);

	return (
		<span className="status-confirm">
			<span className="status-confirm-text">{t("story_delete_confirm")}</span>
			<button
				type="button"
				className="link status-action"
				disabled={busy}
				onClick={onCancel}
			>
				{t("cancel")}
			</button>
			<button
				type="button"
				className="link status-action status-danger"
				disabled={busy}
				onClick={() => void onConfirm()}
			>
				{t("settings_confirm")}
			</button>
		</span>
	);
}
