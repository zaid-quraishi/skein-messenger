import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { t } from "../../i18n";
import {
	block,
	blocks,
	leaveGroup,
	participants,
	setDescription,
	setGroupAvatar,
	setPermission,
	setTitle,
	unblock,
	uploadGroupAvatar,
} from "../../protocol/client";
import * as store from "../../store/db";
import {
	id,
	isArchived,
	isMuted,
	type LocalConversation,
	type LocalFolder,
	type LocalUser,
} from "../../store/map";
import { bump } from "../../store/notify";
import { conversationDelta } from "../../sync/engine";
import { titleOf } from "../ChatList";
import { useLiveQuery, useMuteExpiry } from "../hooks";
import { Avatar } from "../Media";
import { ReportDialog } from "../safety/Report";
import { SettingsPage } from "../settings/Chrome";
import { Disappearing } from "./Disappearing";
import { Invite } from "./Invite";
import { type Member, Members, toMembers } from "./Members";
import {
	MUTE_CHOICES,
	type MuteChoice,
	muteUntil,
	setArchived,
	setFolder,
	setMuted,
	setPinned,
} from "./perChat";
import { usePresenceText } from "./presence";

/** A conversation's own information and settings. */
export function ChatInfo({
	cid,
	me,
	onBack,
	onLeft,
}: {
	cid: string;
	me: string;
	/** Back to the conversation this describes — not to the list. */
	onBack: () => void;
	/**
	 * Leaving has no conversation to return to: the row goes when the next delta names it in
	 * `removed`, so the pane closes to the empty state rather than to a conversation that is
	 * about to disappear.
	 */
	onLeft: () => void;
}) {
	const conversation = useLiveQuery<LocalConversation | undefined>(
		`conversation:${cid}`,
		useCallback(() => store.conversation(cid), [cid]),
		undefined,
	);
	const userList = useLiveQuery<LocalUser[]>("users", store.allUsers, []);
	const users = useMemo(
		() => new Map(userList.map((each) => [each.id, each])),
		[userList],
	);
	const folderList = useLiveQuery<LocalFolder[]>(
		"meta:folders",
		store.folders,
		[],
	);

	const [roster, setRoster] = useState<Member[] | null>(null);
	const [description, setDescriptionText] = useState<string | null>(null);
	const [descriptionDraft, setDescriptionDraft] = useState<string | null>(null);
	const [titleDraft, setTitleDraft] = useState<string | null>(null);
	const [blocked, setBlocked] = useState<boolean | null>(null);
	const [refused, setRefused] = useState(false);
	const [unreadable, setUnreadable] = useState(false);
	const [busy, setBusy] = useState(false);
	const [confirming, setConfirming] = useState<"block" | "leave" | null>(null);
	/** Whether the DM's report dialog is open. */
	const [reporting, setReporting] = useState(false);
	/**
	 * The duration selected while the Muted box is ticked and asking, or null when it is not
	 * asking. Local to this pane, like `confirming`: a question on screen, not a setting.
	 */
	const [muteChoice, setMuteChoice] = useState<MuteChoice | null>(null);
	/**
	 * Bumped to re-issue the roster read. A counter rather than a function the children call
	 * directly, because the read has to be cancellable and its effect owns the controller.
	 */
	const [reload, setReload] = useState(0);
	const photo = useRef<HTMLInputElement>(null);

	const type = conversation?.type ?? null;
	const group = type !== null && type !== "dm";
	const peerId =
		conversation?.participants.find((p) => p.user_id !== me)?.user_id ?? null;
	const peer = peerId ? users.get(peerId) : undefined;
	const presenceText = usePresenceText(group ? null : peerId);
	// The Muted box unticks when a timed mute ends, the chat list's rule.
	useMuteExpiry(conversation ? [conversation] : []);

	/*
	 * `reload` is a RE-TRIGGER rather than a value the body reads — `useLiveQuery`'s own
	 * pattern, and the exhaustive-dependencies rule models a dependency as "a value used inside
	 * the effect", which this deliberately inverts.
	 */
	// biome-ignore lint/correctness/useExhaustiveDependencies: `reload` is a re-trigger; see above.
	useEffect(() => {
		if (!group) return;
		const controller = new AbortController();
		void participants(cid, controller.signal)
			.then(async (response) => {
				// The profiles first, so no member row paints before its name has landed, and
				// the member count on the conversation row catches up with the list.
				await store.applyRoster(
					cid,
					response.users ?? [],
					(response.participants ?? []).length,
				);
				bump();
				setRoster(toMembers(response.participants ?? []));
				setDescriptionText(response.description ?? null);
				// The draft is dropped on every re-read, so an edit made on the phone is what
				// the field shows — unless the reader is mid-edit, which only happens between
				// their keystroke and their Save.
				setDescriptionDraft(null);
			})
			.catch(() => {
				// Terminal for this fetch, like every read on this client. Nothing retries;
				// the notice says so and re-opening the pane asks again.
				if (!controller.signal.aborted) setUnreadable(true);
			});
		return () => controller.abort();
	}, [cid, group, reload]);

	useEffect(() => {
		if (group || !peerId) return;
		const controller = new AbortController();
		void blocks(controller.signal)
			.then((response) =>
				setBlocked(
					(response.blocks ?? []).some((row) => id(row.user_id) === peerId),
				),
			)
			.catch(() => {
				// The row stays absent rather than guessing: a Block control drawn from a
				// guess would offer to block somebody who is already blocked, or the reverse.
				if (!controller.signal.aborted) setUnreadable(true);
			});
		return () => controller.abort();
	}, [group, peerId]);

	if (!conversation) return <section className="conversation settings" />;

	const title = titleOf(conversation, me, users);
	const myRole = roster?.find((member) => member.userId === me)?.role ?? null;
	const meAdmin = myRole === "admin";
	/*
	 * The server's `requireEditInfo`, mirrored: an admin always, any member while the group has
	 * `members_can_edit_info` open.
	 */
	const meCanEditInfo = meAdmin || conversation.members_can_edit_info;

	/**
	 * A per-chat write: it has already flipped locally, so all that is left is to say so when
	 * the server refused and the flip went back.
	 */
	const flip = (call: Promise<boolean>) => {
		setRefused(false);
		void call.then((ok) => {
			if (!ok) setRefused(true);
		});
	};

	/**
	 * A shared setting whose new value the server just confirmed, written to the stored row.
	 *
	 * Not an optimistic guess — it runs only after a 204 — and not tidiness either. This client
	 * syncs on edges and never on a timer (`session/runtime.ts`), and the system message these
	 * writes mint arrives as a `msg.new` frame, which applies a message and touches no
	 * conversation field.
	 */
	const settle = (patch: Parameters<typeof store.patchConversation>[1]) => {
		void store.patchConversation(cid, patch).then(bump);
	};

	/**
	 * The other half of {@link settle}: a write whose new value only the server can name,
	 * pulled rather than guessed.
	 */
	const pull = () => {
		// A failed pull is not a failed write: the write already answered 2xx and the row
		// catches up on the next sync edge. Drawing the refusal line here would blame the
		// upload for the reader's network.
		void conversationDelta().then(bump, () => undefined);
	};

	/** A shared-settings write: no local guess, so the pane settles on the outcome. */
	const apply = (call: () => Promise<unknown>, after?: () => void) => {
		setBusy(true);
		setRefused(false);
		void (async () => {
			try {
				await call();
				after?.();
			} catch {
				setRefused(true);
			} finally {
				setBusy(false);
			}
		})();
	};

	const reread = () => setReload((n) => n + 1);

	return (
		<SettingsPage
			title={t("chat_info")}
			onBack={onBack}
			nested
			backLabel={t("back_to_chat")}
			refused={refused}
		>
			{unreadable && (
				<p className="muted settings-note" role="status">
					{t("settings_read_failed")}
				</p>
			)}

			<div className="settings-avatar">
				<Avatar
					url={conversation.avatar_url ?? peer?.avatar_url}
					name={title}
					deleted={!group && peer?.deleted === true}
				/>
				{group && meCanEditInfo && (
					<div className="settings-actions">
						<button
							type="button"
							disabled={busy}
							onClick={() => photo.current?.click()}
						>
							{t("profile_change_photo")}
						</button>
						{conversation.avatar_url && (
							<button
								type="button"
								disabled={busy}
								onClick={() =>
									apply(
										() => setGroupAvatar(cid, null),
										// The clear's new value is knowable, so it settles; an
										// UPLOAD's is not — the server names the stored
										// reference from the bytes — so that one pulls the
										// delta instead.
										() => settle({ avatar_url: null }),
									)
								}
							>
								{t("profile_remove_photo")}
							</button>
						)}
						<input
							ref={photo}
							type="file"
							accept="image/*"
							hidden
							onChange={(event) => {
								const file = event.target.files?.[0];
								event.target.value = "";
								// `pull` and not `settle`: the new reference is the server's
								// to mint, so the only honest local answer is to go and read
								// it.
								if (file) apply(() => uploadGroupAvatar(cid, file), pull);
							}}
						/>
					</div>
				)}
			</div>

			<div className="info-identity">
				<strong>{title}</strong>
				{group ? (
					<span className="muted">
						{t("members_count", {
							count:
								roster?.length ??
								conversation.member_count ??
								conversation.participants.length,
						})}
					</span>
				) : (
					<>
						{peer?.username && (
							<span className="muted">{`@${peer.username}`}</span>
						)}
						{presenceText && <span className="muted">{presenceText}</span>}
						{peer?.about && <span className="muted">{peer.about}</span>}
					</>
				)}
			</div>

			{/*
			 * The name is the photo's gate exactly, and for its reason: `PUT …/title` is
			 * `requireEditInfo` on the server.
			 */}
			{group && meCanEditInfo && (
				<>
					<label className="settings-field">
						<span>{t("group_name")}</span>
						<input
							type="text"
							value={titleDraft ?? conversation.title ?? ""}
							disabled={busy}
							onChange={(event) => setTitleDraft(event.target.value)}
						/>
					</label>
					<div className="settings-actions">
						{/*
						 * Disabled while unchanged, `Profile`'s rule: a Save that is always
						 * available invites a request that changes nothing, and a no-op write
						 * would still mint a system message in everybody's transcript.
						 */}
						<button
							type="button"
							disabled={
								busy ||
								titleDraft === null ||
								titleDraft.trim() === (conversation.title ?? "")
							}
							onClick={() =>
								apply(
									() => setTitle(cid, (titleDraft ?? "").trim()),
									() => {
										settle({ title: (titleDraft ?? "").trim() });
										setTitleDraft(null);
									},
								)
							}
						>
							{busy ? t("settings_saving") : t("save")}
						</button>
					</div>
				</>
			)}

			<h3 className="settings-section">{t("chat_this_chat")}</h3>
			{/*
			 * Nobody else sees any of these: they are the reader's own row on `participants`.
			 * All four are optimistic with revert through `./perChat.ts`, which is the same
			 * code the chat-list row menu calls — one behaviour, two places to reach it.
			 */}
			{/*
			 * Ticking Muted ASKS how long — the three the row menu and the phone offer, as
			 * radios under the box, this page's own form idiom. Choosing a radio only selects
			 * (8 hours first, as the phone's dialog does); Mute commits and Cancel stops
			 * asking, the phone's OK and Cancel. A radio that muted on `change` muted a
			 * keyboard user for whatever the first arrow press landed on. Unticking unmutes at
			 * once, or stops asking.
			 */}
			<label className="settings-toggle">
				<input
					type="checkbox"
					checked={isMuted(conversation) || muteChoice !== null}
					onChange={(event) => {
						if (event.target.checked) {
							setMuteChoice("8h");
							return;
						}
						const wasMuted = isMuted(conversation);
						setMuteChoice(null);
						if (wasMuted) flip(setMuted(conversation, null));
					}}
				/>
				<span>{t("chat_muted")}</span>
			</label>
			{muteChoice !== null && !isMuted(conversation) && (
				<fieldset className="settings-group">
					<legend>{t("mute_dialog_title")}</legend>
					{MUTE_CHOICES.map(({ choice, label }) => (
						<label className="settings-option" key={choice}>
							<input
								type="radio"
								name={`mute-${cid}`}
								checked={muteChoice === choice}
								onChange={() => setMuteChoice(choice)}
							/>
							{t(label)}
						</label>
					))}
					<div className="settings-actions">
						<button type="button" onClick={() => setMuteChoice(null)}>
							{t("cancel")}
						</button>
						<button
							type="button"
							onClick={() => {
								setMuteChoice(null);
								flip(setMuted(conversation, muteUntil(muteChoice, Date.now())));
							}}
						>
							{t("action_mute")}
						</button>
					</div>
				</fieldset>
			)}
			<label className="settings-toggle">
				<input
					type="checkbox"
					checked={conversation.pinned}
					onChange={(event) =>
						flip(setPinned(conversation, event.target.checked))
					}
				/>
				<span>{t("chat_pinned")}</span>
			</label>
			<label className="settings-toggle">
				<input
					type="checkbox"
					checked={isArchived(conversation)}
					onChange={(event) =>
						flip(setArchived(conversation, event.target.checked))
					}
				/>
				<span>{t("chat_archived")}</span>
			</label>

			{/* The folder picker is the set the delta carries plus None. */}
			{folderList.length > 0 && (
				<fieldset className="settings-group">
					<legend>{t("folder")}</legend>
					<label className="settings-option">
						<input
							type="radio"
							name={`folder-${cid}`}
							checked={conversation.folder_id === null}
							onChange={() => flip(setFolder(conversation, null))}
						/>
						{t("folder_none")}
					</label>
					{folderList.map((each) => (
						<label className="settings-option" key={each.id}>
							<input
								type="radio"
								name={`folder-${cid}`}
								checked={conversation.folder_id === each.id}
								onChange={() => flip(setFolder(conversation, each.id))}
							/>
							{each.name}
						</label>
					))}
				</fieldset>
			)}

			{(!group || meAdmin) && (
				<div className="settings-timer">
					<Disappearing conversation={conversation} />
				</div>
			)}

			{group && (
				<>
					{/*
					 * The description is shown to every member and editable only by those the
					 * permission admits. Hiding it from the people it describes in order to
					 * express that they may not change it would be the wrong reading of a
					 * permission.
					 */}
					<h3 className="settings-section">{t("group_description")}</h3>
					{meCanEditInfo ? (
						<>
							<label className="settings-field">
								<span>{t("group_description")}</span>
								<input
									type="text"
									value={descriptionDraft ?? description ?? ""}
									placeholder={t("group_description_placeholder")}
									disabled={busy}
									onChange={(event) => setDescriptionDraft(event.target.value)}
								/>
							</label>
							<div className="settings-actions">
								<button
									type="button"
									disabled={
										busy ||
										descriptionDraft === null ||
										descriptionDraft === (description ?? "")
									}
									onClick={() =>
										apply(
											// Empty clears, exactly as null does — the server
											// treats the two the same and the reader who deleted
											// the text meant the clear.
											() => setDescription(cid, descriptionDraft ?? ""),
											() => {
												// The new text IS knowable here, so it settles
												// locally and the field stops disagreeing with
												// itself the moment the 204 lands.
												setDescriptionText(descriptionDraft ?? "");
												setDescriptionDraft(null);
												// …and then the roster is re-read, because the
												// settle alone can be undone.
												reread();
											},
										)
									}
								>
									{busy ? t("settings_saving") : t("save")}
								</button>
							</div>
						</>
					) : (
						<p className="settings-note">
							{description?.trim() ? description : t("group_no_description")}
						</p>
					)}

					<h3 className="settings-section">{t("group_members")}</h3>
					<Members
						cid={cid}
						me={me}
						roster={roster ?? []}
						users={users}
						meAdmin={meAdmin}
						busy={busy}
						onChanged={reread}
						onRefused={() => setRefused(true)}
					/>

					{/*
					 * The permissions are admin-only whatever the edit-info flag says: these
					 * settings govern what members may do, so members may not govern them.
					 * Each switch is one request, one system message and one thing to undo —
					 * there is no Apply button whose partial failure would leave this pane
					 * disagreeing with the group.
					 */}
					{meAdmin && (
						<>
							<h3 className="settings-section">{t("group_permissions")}</h3>
							<label className="settings-toggle">
								<input
									type="checkbox"
									checked={conversation.members_can_send}
									disabled={busy}
									onChange={(event) => {
										const value = event.target.checked;
										apply(
											() => setPermission(cid, "members_can_send", value),
											() => settle({ members_can_send: value }),
										);
									}}
								/>
								<span>{t("group_permission_send")}</span>
							</label>
							<p className="muted settings-note">
								{conversation.members_can_send
									? t("group_permission_all")
									: t("group_permission_admins")}
							</p>
							<label className="settings-toggle">
								<input
									type="checkbox"
									checked={conversation.members_can_edit_info}
									disabled={busy}
									onChange={(event) => {
										const value = event.target.checked;
										apply(
											() => setPermission(cid, "members_can_edit_info", value),
											() => settle({ members_can_edit_info: value }),
										);
									}}
								/>
								<span>{t("group_permission_edit_info")}</span>
							</label>
							<p className="muted settings-note">
								{conversation.members_can_edit_info
									? t("group_permission_all")
									: t("group_permission_admins")}
							</p>

							<Invite cid={cid} onRefused={() => setRefused(true)} />
						</>
					)}
				</>
			)}

			{!group &&
				peerId &&
				(reporting ? (
					<ReportDialog
						userId={peerId}
						name={peer?.username ? `@${peer.username}` : title}
						cid={cid}
						onClose={() => setReporting(false)}
						onBlocked={() => setBlocked(true)}
					/>
				) : (
					<button
						type="button"
						className="settings-row"
						onClick={() => setReporting(true)}
					>
						<span className="settings-row-title">
							{t("report_user", {
								name: peer?.username ? `@${peer.username}` : title,
							})}
						</span>
					</button>
				))}

			{/*
			 * The end. A DM ends with the block; a group ends with the leave. Both confirm on
			 * the page rather than in a browser dialog — this client draws none — and both use
			 * the sentence the phone uses, because the two clients must not describe one
			 * consequence two ways.
			 */}
			{group ? (
				confirming === "leave" ? (
					<div className="settings-confirm">
						<p>{t("group_leave_confirm")}</p>
						<div className="settings-actions">
							<button
								type="button"
								onClick={() => setConfirming(null)}
								disabled={busy}
							>
								{t("cancel")}
							</button>
							<button
								type="button"
								className="settings-danger"
								disabled={busy}
								onClick={() =>
									apply(
										() => leaveGroup(cid),
										() => {
											// Nothing is deleted by hand: the conversation goes
											// when the delta names it in `removed`, which is the
											// one path that also reaches this user's other
											// devices. `pull` fetches that delta now — without
											// it the row sat in the chat list with a live
											// composer until the socket resubscribed, and a send
											// from it was refused with the same 404 a stranger
											// gets.
											setConfirming(null);
											onLeft();
											pull();
										},
									)
								}
							>
								{t("group_leave")}
							</button>
						</div>
					</div>
				) : (
					<button
						type="button"
						className="settings-row settings-danger"
						onClick={() => setConfirming("leave")}
					>
						<span className="settings-row-title">{t("group_leave")}</span>
					</button>
				)
			) : (
				peerId &&
				blocked !== null &&
				(blocked ? (
					<button
						type="button"
						className="settings-row settings-danger"
						disabled={busy}
						onClick={() =>
							apply(
								() => unblock(peerId),
								() => setBlocked(false),
							)
						}
					>
						<span className="settings-row-title">{t("blocked_unblock")}</span>
					</button>
				) : confirming === "block" ? (
					<div className="settings-confirm">
						<p>{t("block_confirm_title", { name: title })}</p>
						<p>{t("block_confirm_body")}</p>
						<div className="settings-actions">
							<button
								type="button"
								onClick={() => setConfirming(null)}
								disabled={busy}
							>
								{t("cancel")}
							</button>
							<button
								type="button"
								className="settings-danger"
								disabled={busy}
								onClick={() =>
									apply(
										() => block(peerId),
										() => {
											setConfirming(null);
											// The state the pane shows is the state it just
											// wrote; the composer's existing refusal handling
											// covers a send.
											setBlocked(true);
										},
									)
								}
							>
								{t("block")}
							</button>
						</div>
					</div>
				) : (
					<button
						type="button"
						className="settings-row settings-danger"
						onClick={() => setConfirming("block")}
					>
						<span className="settings-row-title">{t("block")}</span>
					</button>
				))
			)}
		</SettingsPage>
	);
}
