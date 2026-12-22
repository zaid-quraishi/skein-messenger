import { useCallback, useEffect, useRef, useState } from "react";
import { t } from "../../i18n";
import { stories } from "../../protocol/client";
import type { StoriesResponse } from "../../protocol/wire";
import { userName } from "../../store/map";
import { Avatar } from "../Media";
import { StoryCompose } from "./Compose";
import { type Reel, StoryViewer } from "./Viewer";

export function StatusStrip() {
	const [snapshot, setSnapshot] = useState<StoriesResponse | null>(null);
	const [open, setOpen] = useState<
		{ kind: "compose" } | { kind: "viewer"; start: number } | null
	>(null);
	const live = useRef(true);

	const refresh = useCallback(() => {
		void stories()
			.then((next) => {
				if (live.current) setSnapshot(next);
			})
			.catch(() => {
				/*
				 * A failed snapshot leaves the strip exactly as it was, and says nothing.
				 *
				 * Terminal for this fetch, like every direct read on this client — retrying on
				 * a timer is how a browser spends the client-error budget that revokes its own
				 * device. And there is no banner: a status strip that could not refresh is the
				 * one surface where silence is honest, because it holds nothing the reader
				 * asked for and the next open re-asks.
				 */
			});
	}, []);

	useEffect(() => {
		live.current = true;
		refresh();
		return () => {
			live.current = false;
		};
	}, [refresh]);

	const mine = snapshot?.mine ?? [];
	const peers = snapshot?.peers ?? [];

	/**
	 * The reels the viewer walks. Opening My status hands it one reel; opening a peer hands it
	 * every peer from that one on, which is what "the next poster in strip order" means.
	 */
	const reels: Reel[] =
		open?.kind === "viewer" && open.start < 0
			? [{ title: t("story_mine"), stories: mine, mine: true }]
			: peers.map((peer) => ({
					title: userName(peer.user, ""),
					avatarUrl: peer.user.avatar_url,
					stories: peer.stories,
					mine: false,
				}));

	/*
	 * The three handlers the overlays receive are MEMOISED, and that is correctness rather than
	 * tidiness.
	 */
	const close = useCallback(() => {
		setOpen(null);
		refresh();
	}, [refresh]);

	/**
	 * Dismissing the composer WITHOUT a post: nothing changed server-side, so nothing is
	 * re-fetched.
	 */
	const dismiss = useCallback(() => setOpen(null), []);

	/**
	 * Open the composer. Shared by the strip's own `+` cell and by the viewer's own-story
	 * chrome, which is why it is memoised with the other two.
	 */
	const compose = useCallback(() => setOpen({ kind: "compose" }), []);

	return (
		<>
			<div className="status-strip">
				<button
					type="button"
					className="status-cell"
					onClick={() => {
						// Nothing of mine to look at means the cell is the post affordance
						// rather than a viewer that would open on nothing — the phone's rule.
						if (mine.length === 0) {
							setOpen({ kind: "compose" });
							return;
						}
						refresh();
						setOpen({ kind: "viewer", start: -1 });
					}}
				>
					<span className="status-ring status-ring-mine">
						<Avatar url={null} name={t("story_mine")} />
						{mine.length === 0 && (
							<span className="status-plus" aria-hidden="true">
								+
							</span>
						)}
					</span>
					<span className="status-cell-label">{t("story_mine")}</span>
				</button>

				{/*
				 * The compose door, unconditional and its own button. Unconditional because a
				 * control that appears and disappears with the reader's own story is a control
				 * they have to look for; its own button because the alternative — a `+` nested
				 * in the My-status cell — is a button inside a button, which has no defined
				 * activation behaviour and is what the badge above avoids by being
				 * `aria-hidden` decoration. Its accessible name is the sheet's own title.
				 */}
				<button
					type="button"
					className="status-add-cell"
					aria-label={t("story_compose_title")}
					onClick={compose}
				>
					<span className="status-add-ring" aria-hidden="true">
						+
					</span>
				</button>

				{peers.map((peer, index) => {
					const name = userName(peer.user, "");
					const unviewed = peer.stories.some((story) => !story.viewed);
					return (
						<button
							key={String(peer.user.id)}
							type="button"
							className="status-cell"
							onClick={() => setOpen({ kind: "viewer", start: index })}
						>
							<span
								className={
									unviewed
										? "status-ring status-ring-unviewed"
										: "status-ring status-ring-viewed"
								}
							>
								<Avatar
									url={peer.user.avatar_url}
									name={name}
									deleted={peer.user.deleted}
								/>
							</span>
							<span className="status-cell-label">{name}</span>
						</button>
					);
				})}
			</div>

			{open?.kind === "compose" && (
				<StoryCompose onPosted={close} onClose={dismiss} />
			)}

			{open?.kind === "viewer" && (
				<StoryViewer
					reels={reels}
					start={open.start < 0 ? 0 : open.start}
					onClose={close}
					onCompose={compose}
				/>
			)}
		</>
	);
}
