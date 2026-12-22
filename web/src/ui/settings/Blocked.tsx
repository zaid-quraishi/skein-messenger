import { useEffect, useMemo, useState } from "react";
import { t } from "../../i18n";
import { blocks, unblock } from "../../protocol/client";
import type { WireBlock } from "../../protocol/wire";
import * as store from "../../store/db";
import { id, type LocalUser, userName } from "../../store/map";
import { bump } from "../../store/notify";
import { useLiveQuery } from "../hooks";
import { Avatar } from "../Media";
import { SettingsPage } from "./Chrome";

/** The blocked contacts, and the way out of the list. */
export function Blocked({ onBack }: { onBack: () => void }) {
	const [rows, setRows] = useState<WireBlock[] | null>(null);
	const [refused, setRefused] = useState(false);
	/**
	 * A failed READ, as against a failed write. Without it a dead connection drew the empty
	 * state, which claims the reader has blocked nobody — a statement about their own settings
	 * that this page had no evidence for.
	 */
	const [unreadable, setUnreadable] = useState(false);
	const userList = useLiveQuery<LocalUser[]>("users", store.allUsers, []);
	const users = useMemo(
		() => new Map(userList.map((each) => [each.id, each])),
		[userList],
	);

	useEffect(() => {
		const controller = new AbortController();
		void blocks(controller.signal)
			.then(async (response) => {
				// The users first, so the list never paints a row whose name has not landed.
				await store.putUsers(response.users ?? []);
				bump();
				setRows(response.blocks ?? []);
			})
			.catch(() => {
				// Terminal for this fetch. Nothing retries; the notice below says so and
				// reopening the page issues the read again.
				if (!controller.signal.aborted) setUnreadable(true);
			});
		return () => controller.abort();
	}, []);

	const drop = (row: WireBlock) => {
		const userId = id(row.user_id);
		if (!userId) return;
		const previous = rows;
		setRows((current) =>
			(current ?? []).filter((each) => id(each.user_id) !== userId),
		);
		setRefused(false);
		void unblock(userId).catch(() => {
			setRows(previous);
			setRefused(true);
		});
	};

	return (
		<SettingsPage
			title={t("privacy_blocked")}
			onBack={onBack}
			nested
			refused={refused}
		>
			{unreadable && (
				<p className="muted settings-note" role="status">
					{t("settings_read_failed")}
				</p>
			)}
			{!unreadable && rows !== null && rows.length === 0 && (
				<p className="muted settings-note">{t("blocked_empty")}</p>
			)}
			<ul className="settings-list">
				{(rows ?? []).map((row) => {
					const userId = id(row.user_id) ?? "";
					const user = users.get(userId);
					const name = userName(user, userId);
					return (
						<li key={userId} className="settings-line">
							<Avatar
								url={user?.avatar_url}
								name={name}
								deleted={user?.deleted}
							/>
							<span className="settings-line-text">
								<span>{name}</span>
								{user?.username && (
									<span className="muted">{`@${user.username}`}</span>
								)}
							</span>
							<button type="button" onClick={() => drop(row)}>
								{t("blocked_unblock")}
							</button>
						</li>
					);
				})}
			</ul>
		</SettingsPage>
	);
}
