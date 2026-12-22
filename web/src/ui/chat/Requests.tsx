import { useMemo } from "react";
import { t } from "../../i18n";
import * as store from "../../store/db";
import {
	isRequest,
	type LocalConversation,
	type LocalUser,
} from "../../store/map";
import { titleOf } from "../ChatList";
import { useLiveQuery } from "../hooks";
import { Avatar } from "../Media";
import { previewLabel } from "../preview";
import { SettingsPage } from "../settings/Chrome";

/**
 * The Requests pane: the conversations held apart from the chat list, listed on their own.
 *
 * `App.tsx`'s fifth `Pane` kind, on the terms the other four take: component state, no URL, no
 * history integration.
 */
export function Requests({
	me,
	onSelect,
	onBack,
}: {
	me: string;
	onSelect: (cid: string) => void;
	onBack: () => void;
}) {
	const conversations = useLiveQuery<LocalConversation[]>(
		"conversations",
		store.allConversations,
		[],
	);
	const userList = useLiveQuery<LocalUser[]>("users", store.allUsers, []);
	const users = useMemo(
		() => new Map(userList.map((each) => [each.id, each])),
		[userList],
	);

	/**
	 * Newest first, and no pin: a request has no per-chat settings — pinning, muting and
	 * filing are things a reader does to a conversation they have accepted.
	 */
	const rows = useMemo(
		() =>
			conversations
				.filter(isRequest)
				.sort(
					(a, b) =>
						(b.last_message_at ?? 0) - (a.last_message_at ?? 0) ||
						a.id.localeCompare(b.id),
				),
		[conversations],
	);

	return (
		<SettingsPage
			title={t("requests")}
			onBack={onBack}
			nested
			backLabel={t("back_to_chats")}
		>
			{rows.length === 0 && (
				<p className="muted settings-note">{t("requests_empty")}</p>
			)}
			{rows.map((row) => {
				const peer = row.participants.find((p) => p.user_id !== me);
				const user = peer ? users.get(peer.user_id) : undefined;
				const title = titleOf(row, me, users);
				return (
					<button
						type="button"
						key={row.id}
						className="settings-card"
						onClick={() => onSelect(row.id)}
					>
						<Avatar
							url={row.avatar_url ?? user?.avatar_url}
							name={title}
							deleted={row.type === "dm" && user?.deleted === true}
						/>
						<span className="settings-card-text">
							<strong>{title}</strong>
							{user?.username && (
								<span className="muted">{`@${user.username}`}</span>
							)}
							{/*
							 * Previews are TEXT here as everywhere: rendering one as markup is
							 * banned by a lint rule in this tree and by an assertion.
							 */}
							<span className="muted">
								{previewLabel(row.last_message_preview)}
							</span>
						</span>
					</button>
				);
			})}
		</SettingsPage>
	);
}
