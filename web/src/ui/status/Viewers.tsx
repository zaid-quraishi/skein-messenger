import { useEffect, useState } from "react";
import { t } from "../../i18n";
import { storyViewers } from "../../protocol/client";
import type { WireStoryViewer } from "../../protocol/wire";
import { userName } from "../../store/map";
import { Avatar } from "../Media";

/**
 * Who has seen one of my stories — a panel over the viewer, the phone's `StoryViewersPanel` on
 * the browser's terms.
 *
 * Loading is distinguished from empty because "nobody has seen this yet" is a fact about the
 * story, and claiming it before the request that would disprove it has answered is the phone's
 * own recorded mistake. `null` is "not yet", `[]` is "nobody".
 */
export function StoryViewers({
	storyId,
	onClose,
}: {
	storyId: string;
	onClose: () => void;
}) {
	const [viewers, setViewers] = useState<WireStoryViewer[] | null>(null);

	useEffect(() => {
		const controller = new AbortController();
		setViewers(null);
		void storyViewers(storyId, controller.signal)
			.then((response) => setViewers(response.viewers ?? []))
			.catch(() => {
				if (!controller.signal.aborted) setViewers([]);
			});
		return () => controller.abort();
	}, [storyId]);

	return (
		<div className="status-viewers">
			<div className="status-viewers-head">
				<strong>{t("story_viewers_title")}</strong>
				<button type="button" className="link" onClick={onClose}>
					{t("cancel")}
				</button>
			</div>
			{viewers === null ? (
				<p className="muted">{t("story_viewers_loading")}</p>
			) : viewers.length === 0 ? (
				<p className="muted">{t("story_viewers_none")}</p>
			) : (
				<ul className="status-viewers-list">
					{viewers.map((viewer) => {
						// The tombstone: the view happened, so the row stays, and it renders
						// as "Deleted account" — never the blank a null display_name/username
						// would otherwise leave.
						const name = userName(viewer, "");
						return (
							<li key={String(viewer.user_id)}>
								<Avatar
									url={viewer.avatar_url}
									name={name}
									deleted={viewer.deleted}
								/>
								<span>{name}</span>
							</li>
						);
					})}
				</ul>
			)}
		</div>
	);
}
