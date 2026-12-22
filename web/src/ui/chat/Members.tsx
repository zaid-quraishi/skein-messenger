import { useState } from "react";
import { t } from "../../i18n";
import {
	addParticipant,
	removeParticipant,
	setRole,
} from "../../protocol/client";
import type { WireParticipant } from "../../protocol/wire";
import * as store from "../../store/db";
import { id, type LocalUser, userName } from "../../store/map";
import { bump } from "../../store/notify";
import { Avatar } from "../Media";
import { ReportDialog } from "../safety/Report";

/**
 * One roster row as the pane holds it: the id and the role, and the profile is looked up in
 * the `users` store the roster response filled. A member whose profile has not arrived yet
 * renders the monogram rather than vanishing — the phone's rule.
 */
export interface Member {
	userId: string;
	role: string;
}

/**
 * The group's member list and its controls.
 *
 * Adding, promoting, demoting and removing all change what the roster says, and two of them can
 * change what the reader may do — a demote can be the reader's own. So none of them patches a
 * local list: each calls, then asks the parent to re-fetch, and the parent rebuilds the role
 * gate from the answer.
 */
export function Members({
	cid,
	me,
	roster,
	users,
	meAdmin,
	busy,
	onChanged,
	onRefused,
}: {
	cid: string;
	/** The reader, for the own-row rule above. */
	me: string;
	roster: Member[];
	users: Map<string, LocalUser>;
	meAdmin: boolean;
	busy: boolean;
	/** Re-fetch the roster. */
	onChanged: () => void;
	onRefused: () => void;
}) {
	const [handle, setHandle] = useState("");
	const [confirming, setConfirming] = useState<string | null>(null);
	const [writing, setWriting] = useState(false);
	/**
	 * Which member's report dialog is open — one id rather than a boolean per row, so opening
	 * a second closes the first without either row knowing about the other. It is the chat
	 * list's row-menu rule, one pane along.
	 */
	const [reporting, setReporting] = useState<string | null>(null);

	const run = (call: () => Promise<unknown>) => {
		if (writing) return;
		setWriting(true);
		void (async () => {
			try {
				await call();
			} catch {
				onRefused();
			} finally {
				setWriting(false);
				onChanged();
			}
		})();
	};

	/** Every control here is disabled by the pane's writes and by this component's own. */
	const held = busy || writing;

	const add = () => {
		const username = handle.trim();
		if (!username) return;
		setHandle("");
		run(async () => {
			const response = await addParticipant(cid, username);
			// The answer carries the new roster's profiles, so the row that appears already
			// has a name and a face. Written to the one `users` store, like every other
			// profile this client learns about outside the delta.
			await store.putUsers(response.users ?? []);
			bump();
		});
	};

	return (
		<>
			{/*
			 * Any current member may add, irrespective of role. The field takes a handle with
			 * or without its `@` — the sigil is how a person writes a username, and the
			 * request builder strips it.
			 */}
			<label className="settings-field">
				<span>{t("group_add_member")}</span>
				<input
					type="text"
					value={handle}
					placeholder={t("username_handle")}
					disabled={held}
					onChange={(event) => setHandle(event.target.value)}
				/>
			</label>
			<div className="settings-actions">
				<button
					type="button"
					disabled={held || handle.trim() === ""}
					onClick={add}
				>
					{t("add")}
				</button>
			</div>

			<ul className="settings-list">
				{roster.map((member) => {
					const user = users.get(member.userId);
					const name = userName(user, t("someone_fallback"));
					const admin = member.role === "admin";
					return (
						<li key={member.userId} className="settings-line">
							<Avatar
								url={user?.avatar_url}
								name={name}
								deleted={user?.deleted}
							/>
							<span className="settings-line-text">
								<span>
									{name}
									{admin && (
										<span className="settings-tag">{t("group_admin_tag")}</span>
									)}
								</span>
								{user?.username && (
									<span className="muted">{`@${user.username}`}</span>
								)}
							</span>
							{/*
							 * One action group per row, and the buttons inside it are gated
							 * separately — because their gates are different. The two admin
							 * verbs are the reader's role; Report is not a moderation power at
							 * all, it is what any member does about anyone in a room they
							 * share, and the server asks only that the reporter's own
							 * membership is current, which every reader of this list has by
							 * being here.
							 */}
							{(meAdmin || member.userId !== me) && (
								<div className="settings-actions">
									{meAdmin && (
										<button
											type="button"
											disabled={held}
											onClick={() =>
												run(() =>
													setRole(
														cid,
														member.userId,
														admin ? "member" : "admin",
													),
												)
											}
										>
											{admin ? t("group_demote") : t("group_promote")}
										</button>
									)}
									{/*
									 * Never on your own row: `use_leave`, always — see the
									 * header.
									 */}
									{meAdmin && member.userId !== me && (
										<button
											type="button"
											className="settings-danger"
											disabled={held}
											onClick={() => setConfirming(member.userId)}
										>
											{t("remove")}
										</button>
									)}
									{/*
									 * Report last: it is the least powerful control on the row
									 * and the one a reader reaches for least often. Never on
									 * your own row either — `reports_not_self` is a CHECK on
									 * the table, so it would be a control that could only
									 * fail, which is this component's standing prohibition.
									 */}
									{member.userId !== me && (
										<button
											type="button"
											disabled={held}
											onClick={() =>
												setReporting((open) =>
													open === member.userId ? null : member.userId,
												)
											}
										>
											{t("report")}
										</button>
									)}
								</div>
							)}
							{reporting === member.userId && (
								/*
								 * The conversation travels with it, because a report about a
								 * group member is a report about something said in that group
								 * — and the server's visibility check is the shared row.
								 */
								<ReportDialog
									userId={member.userId}
									name={user?.username ? `@${user.username}` : name}
									cid={cid}
									onClose={() => setReporting(null)}
								/>
							)}
							{confirming === member.userId && (
								<div className="settings-confirm">
									<p>{t("group_remove_confirm", { name })}</p>
									<div className="settings-actions">
										<button type="button" onClick={() => setConfirming(null)}>
											{t("cancel")}
										</button>
										<button
											type="button"
											className="settings-danger"
											disabled={held}
											onClick={() => {
												setConfirming(null);
												run(() => removeParticipant(cid, member.userId));
											}}
										>
											{t("remove")}
										</button>
									</div>
								</div>
							)}
						</li>
					);
				})}
			</ul>
		</>
	);
}

/**
 * The roster response's rows, reduced to what the pane holds.
 *
 * The id coercion is `store/map.ts`'s, because the server emits a user id as a bare JSON
 * number and everything on this client compares ids as strings — a row keyed `91` and looked
 * up as `"91"` is a row that renders as a stranger. A `user_id` that does not survive the
 * coercion names nobody and is dropped, exactly as the store drops such a row.
 */
export function toMembers(rows: readonly WireParticipant[]): Member[] {
	return rows
		.map((row) => ({
			userId: id(row.user_id) ?? "",
			role: row.role ?? "member",
		}))
		.filter((row) => row.userId !== "");
}
