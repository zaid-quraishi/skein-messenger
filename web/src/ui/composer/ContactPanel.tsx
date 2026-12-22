import { useMemo } from "react";
import { t } from "../../i18n";
import * as store from "../../store/db";
import { type LocalUser, userName } from "../../store/map";
import { useLiveQuery } from "../hooks";
import { Avatar } from "../Media";

/**
 * Android's `CONTACT_PICKER_LIMIT`, the same number for the same reason as the mention row's:
 * a panel is a list somebody reads, and an account with a thousand known profiles would render
 * a thousand rows nobody scrolls to the end of.
 */
const CONTACT_PICKER_LIMIT = 50;

/**
 * The contact picker: the profiles this device already holds, minus the reader, and nothing
 * else.
 *
 * Deliberately NOT a directory search, which is Android's own reason for the same restriction:
 * a card names somebody the sender already knows of, and a search box here would be the
 * username oracle the server's mention resolver spends structure to refuse to be.
 *
 * The reader is excluded because a card naming yourself is not a contact card — Saved Messages
 * is where a note to self goes, and the phone excludes the same row.
 */
export function ContactPanel({
	me,
	onPick,
}: {
	me: string;
	onPick: (user: LocalUser) => void;
}) {
	const users = useLiveQuery<LocalUser[]>("users", store.allUsers, []);
	const candidates = useMemo(
		() =>
			users
				.filter((user) => user.id !== me && !user.deleted)
				.slice(0, CONTACT_PICKER_LIMIT),
		[users, me],
	);

	return (
		<div className="contact-panel">
			<p className="muted">{t("contact_picker_title")}</p>
			{candidates.length === 0 ? (
				<p className="composer-refusal">{t("contact_picker_empty")}</p>
			) : (
				<div className="contact-grid">
					{candidates.map((user) => {
						const shown = userName(user, t("contact_card_unknown"));
						return (
							<button
								type="button"
								key={user.id}
								className="contact-choice"
								onClick={() => onPick(user)}
							>
								<Avatar url={user.avatar_url} name={shown} />
								<span className="contact-text">
									<strong>{shown}</strong>
									{user.username && (
										<span className="muted">@{user.username}</span>
									)}
								</span>
							</button>
						);
					})}
				</div>
			)}
		</div>
	);
}
