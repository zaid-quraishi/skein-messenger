import { useMemo, useState } from "react";
import { t } from "../i18n";
import * as store from "../store/db";
import type { LocalConversation, LocalFolder, LocalUser } from "../store/map";
import {
	isArchived,
	isMarkedUnread,
	isMuted,
	isRequest,
	unreadOf,
	userName,
} from "../store/map";
import { RowMenu } from "./chat/RowMenu";
import { useLiveQuery, useMuteExpiry } from "./hooks";
import { Avatar } from "./Media";
import { PolicyNotice } from "./PolicyNotice";
import { previewLabel } from "./preview";
import { StatusStrip } from "./status/Strip";
import { typingUser } from "./typing";

/**
 * The conversation list.
 *
 * `useLiveQuery` reads IndexedDB and re-reads it when the store changes; nothing here waits on
 * the network, and there is no loading state for content already held. A session that has
 * synchronised before renders its list at first paint and never shows a skeleton again — the
 * first session is the only one that waits, and what it shows is an empty state rather than a
 * spinner, because on a cold start there is genuinely nothing yet.
 */

/**
 * Pinned first, then most recent activity. The tie-break is the id, so two conversations with
 * the same timestamp do not swap places between renders.
 */
function order(a: LocalConversation, b: LocalConversation): number {
	if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
	const byTime = (b.last_message_at ?? 0) - (a.last_message_at ?? 0);
	return byTime !== 0 ? byTime : a.id.localeCompare(b.id);
}

/** The three destinations a conversation can be in, decided in one place. */
export function partition(rows: readonly LocalConversation[]): {
	requests: LocalConversation[];
	live: LocalConversation[];
	archived: LocalConversation[];
} {
	const sorted = [...rows].sort(order);
	return {
		requests: sorted.filter(isRequest),
		live: sorted.filter((row) => !isRequest(row) && !isArchived(row)),
		archived: sorted.filter((row) => !isRequest(row) && isArchived(row)),
	};
}

/**
 * The Archived toggle's words: "Archived (N)" for N archived chats with something unread or a
 * mark, plain "Archived" when there are none.
 */
export function archivedLabel(
	archived: readonly LocalConversation[],
	me: string,
): string {
	const waiting = archived.filter(
		(row) => unreadOf(row, me) > 0 || isMarkedUnread(row),
	).length;
	return waiting > 0
		? t("chat_list_archived_count", { count: waiting })
		: t("chat_list_archived");
}

/**
 * A row's unread mark: the number while something is unread, a dot when the reader marked the
 * chat and nothing is, and nothing otherwise.
 */
function UnreadMark({ row, me }: { row: LocalConversation; me: string }) {
	const unread = unreadOf(row, me);
	if (unread > 0) return <span className="badge">{unread}</span>;
	if (!isMarkedUnread(row)) return null;
	// `role="img"` so the label is announced, the pin mark's reason: an empty span has no
	// text.
	return (
		<span
			className="badge badge-dot"
			role="img"
			aria-label={t("cd_marked_unread")}
		/>
	);
}

export function titleOf(
	row: LocalConversation,
	me: string,
	users: Map<string, LocalUser>,
): string {
	if (row.title) return row.title;
	if (row.type === "dm") {
		const peer = row.participants.find((p) => p.user_id !== me);
		// A dm whose only live participant is the reader is Saved Messages — the self
		// conversation every account holds. "Conversation" here was the fallback leaking.
		if (!peer) return t("saved_messages");
		const user = users.get(peer.user_id);
		return userName(user, t("conversation_fallback"));
	}
	return t("group_fallback");
}

export function ChatList({
	me,
	selected,
	onSelect,
	onOpenSettings,
	onJoin,
	onFind,
	onOpenRequests,
}: {
	me: string;
	selected: string | null;
	onSelect: (cid: string) => void;
	/** Opens the settings pane. */
	onOpenSettings: () => void;
	onJoin: () => void;
	/**
	 * Opens the profile preview with nothing held — the `+` menu's second row, where the
	 * reader types a handle or pastes a link.
	 */
	onFind: () => void;
	/**
	 * Opens the Requests pane. Threaded from `App.tsx` on `onJoin`'s rule: which pane is open
	 * is that component's state and this client has no router.
	 */
	onOpenRequests?: () => void;
}) {
	const [showArchived, setShowArchived] = useState(false);
	/** Whether the header's `+` menu is open. */
	const [newOpen, setNewOpen] = useState(false);
	const [query, setQuery] = useState("");
	/**
	 * The folder tab in view, or null for All. Local to this mount, like the archive toggle
	 * beside it: which destination is showing is a reading position, not a setting, and
	 * nothing on the phone syncs one either.
	 */
	const [folder, setFolder] = useState<string | null>(null);
	/**
	 * Which row's menu is open — one id rather than a boolean per row, so opening a second
	 * menu closes the first without either row knowing about the other.
	 */
	const [menuFor, setMenuFor] = useState<string | null>(null);
	const conversations = useLiveQuery<LocalConversation[]>(
		"conversations",
		store.allConversations,
		[],
	);
	/*
	 * The folders, from the `meta` row the sync engine writes on every delta. A live query
	 * rather than a fetch: the set is the delta's to state, it arrives whole on every
	 * response, and a folder made on the phone therefore appears here on the next poll with
	 * nothing on this screen asking for it.
	 */
	const folderList = useLiveQuery<LocalFolder[]>(
		"meta:folders",
		store.folders,
		[],
	);
	const userList = useLiveQuery<LocalUser[]>("users", store.allUsers, []);
	const users = useMemo(
		() => new Map(userList.map((u) => [u.id, u])),
		[userList],
	);
	// The reader's own row, held since pairing and kept fresh by the delta, so the settings
	// entry has a face from the first paint of a freshly linked browser.
	const self = users.get(me);

	const { requests, live, archived } = useMemo(
		() => partition(conversations),
		[conversations],
	);
	// A timed mute's 🔕 goes when the mute ends, not at the next unrelated redraw.
	useMuteExpiry(conversations);

	/*
	 * The folder filter applies to the LIVE list only, and the archive stays one destination
	 * across every folder. That is the phone's arrangement and it is the one that answers the
	 * question a reader actually asks: "what have I archived" is asked of the account, not of
	 * a folder, and a per-folder archive would hide an archived chat from a reader who filed
	 * it before archiving it.
	 */
	/*
	 * The tab actually in force, clamped to the folders that still EXIST.
	 *
	 * The delta replaces the whole `folders` array on every response, so a folder deleted on
	 * the phone simply stops being in the set — while this component's `folder` state still
	 * names it. Filtering by that id matches nothing, and when the deleted folder was the last
	 * one the strip that could clear the filter is not rendered either: a permanently blank
	 * list (`conversations.length` is not zero, so not even the empty line shows) with no
	 * control anywhere on screen to recover it, short of reloading the tab.
	 */
	const activeFolder =
		folder !== null && folderList.some((each) => each.id === folder)
			? folder
			: null;

	const pool = showArchived
		? archived
		: activeFolder === null
			? live
			: live.filter((row) => row.folder_id === activeFolder);
	const shown = query.trim()
		? pool.filter((row) =>
				titleOf(row, me, users)
					.toLowerCase()
					.includes(query.trim().toLowerCase()),
			)
		: pool;

	return (
		<nav className="chat-list" aria-label={t("chat_list_aria")}>
			<PolicyNotice />
			<header className="chat-list-head">
				{/*
				 * The reader's own face, and it is a BUTTON rather than a decoration: it is
				 * the only way into settings in this client. The row it opens is the account
				 * tree, so the control that opens it is the account's own picture — a user who
				 * has set an avatar recognises it before they read anything.
				 */}
				<button
					type="button"
					className="settings-entry"
					aria-label={t("settings")}
					onClick={onOpenSettings}
				>
					<Avatar
						url={self?.avatar_url}
						name={self?.display_name ?? self?.username ?? "?"}
					/>
				</button>
				<h1>Skein</h1>
				{/*
				 * The `+` menu. Two rows now, which is what the menu was built for: `+` on a
				 * chat list means "start something", a button that silently meant "join by
				 * link" would have been a control that lies about itself, and a second row is
				 * what makes the first read as a menu rather than as a detour. Find someone is
				 * first because starting a chat with a person is the commoner errand. A new
				 * group stays on the phone, and this is where it lands when it does not.
				 */}
				<div className="head-menu">
					<button
						type="button"
						className="head-menu-button"
						aria-label={t("menu_new")}
						aria-expanded={newOpen}
						onClick={() => setNewOpen((open) => !open)}
						onKeyDown={(event) => {
							if (event.key === "Escape") setNewOpen(false);
						}}
					>
						+
					</button>
					{newOpen && (
						<div className="menu-panel">
							<button
								type="button"
								className="menu-item"
								onClick={() => {
									setNewOpen(false);
									onFind();
								}}
								onKeyDown={(event) => {
									if (event.key === "Escape") setNewOpen(false);
								}}
							>
								{t("find_someone")}
							</button>
							<button
								type="button"
								className="menu-item"
								onClick={() => {
									setNewOpen(false);
									onJoin();
								}}
								onKeyDown={(event) => {
									if (event.key === "Escape") setNewOpen(false);
								}}
							>
								{t("join_link_title")}
							</button>
						</div>
					)}
				</div>
				{/*
				 * The way IN is offered only when there is something archived; the way back is
				 * offered whenever the archive is what is showing, and that second half is not
				 * symmetry for its own sake.
				 */}
				{(showArchived || archived.length > 0) && (
					<button
						type="button"
						className="link"
						onClick={() => setShowArchived((v) => !v)}
					>
						{showArchived ? t("chat_list_back") : archivedLabel(archived, me)}
					</button>
				)}
			</header>

			<StatusStrip />

			{/*
			 * The folder tabs: All, then each folder in position order. Hidden while the
			 * archive is showing, because the archive is itself a destination and two
			 * destination pickers on one list is two answers to "where am I".
			 *
			 * Absent entirely for an account with no folders — a strip whose only tab is All
			 * is a control that cannot do anything.
			 */}
			{!showArchived && folderList.length > 0 && (
				<div className="folder-tabs" role="tablist" aria-label={t("folders")}>
					<button
						type="button"
						role="tab"
						aria-selected={activeFolder === null}
						className={activeFolder === null ? "folder-tab on" : "folder-tab"}
						onClick={() => setFolder(null)}
					>
						{t("folder_all")}
					</button>
					{folderList.map((each) => (
						<button
							key={each.id}
							type="button"
							role="tab"
							aria-selected={activeFolder === each.id}
							className={
								activeFolder === each.id ? "folder-tab on" : "folder-tab"
							}
							onClick={() => setFolder(each.id)}
						>
							{each.name}
						</button>
					))}
				</div>
			)}

			<div className="list-search">
				<input
					type="search"
					placeholder={t("filter_chats")}
					aria-label={t("filter_chats")}
					value={query}
					onChange={(event) => setQuery(event.target.value)}
				/>
			</div>

			{onOpenRequests && !showArchived && requests.length > 0 && (
				<button
					type="button"
					className="row requests-row"
					onClick={onOpenRequests}
				>
					<span className="row-text">
						<span className="row-title">{t("requests")}</span>
					</span>
					<span className="badge">{requests.length}</span>
				</button>
			)}

			{conversations.length === 0 && (
				<p className="muted empty">{t("nothing_here_yet")}</p>
			)}

			<ul>
				{shown.map((row) => {
					const typing = typingUser(row.id) !== null;
					const peer = row.participants.find((p) => p.user_id !== me);
					const user = peer ? users.get(peer.user_id) : undefined;
					return (
						/*
						 * The row and its menu are SIBLINGS inside the line, not nested. A
						 * `<button>` inside a `<button>` is invalid markup that browsers
						 * resolve by unnesting — the menu button would end up outside the row
						 * and the row's click would fire on its own child — so the line is a
						 * flex container holding the two controls the row actually has.
						 */
						<li key={row.id} className="row-line">
							<button
								type="button"
								className={row.id === selected ? "row row-selected" : "row"}
								onClick={() => onSelect(row.id)}
								/*
								 * The desktop gesture for the same menu the `⋯` opens. Default
								 * prevented so the browser's own context menu does not cover
								 * ours; the `⋯` remains for every reader who does not
								 * right-click, which is most of them.
								 */
								onContextMenu={(event) => {
									event.preventDefault();
									setMenuFor(row.id);
								}}
							>
								<Avatar
									url={row.avatar_url ?? user?.avatar_url}
									name={titleOf(row, me, users)}
									deleted={row.type === "dm" && user?.deleted === true}
								/>
								<span className="row-text">
									<span className="row-title">
										{row.pinned && (
											// `role="img"` so the label is announced: a bare
											// span carries no role, and an aria-label on a
											// role-less element is ignored by screen readers —
											// the pin would be a silent bullet.
											<span className="pin" role="img" aria-label={t("pinned")}>
												•
											</span>
										)}
										{/*
										 * The mute mark, on the pin's rule and for its reason.
										 * It is beside the title rather than on the badge
										 * because a muted chat still counts its unread
										 * messages — mute governs alerting, not counting.
										 */}
										{isMuted(row) && (
											<span className="pin" role="img" aria-label={t("muted")}>
												🔕
											</span>
										)}
										{titleOf(row, me, users)}
									</span>
									{/*
									 * Message previews and titles are TEXT. Rendering them as
									 * markup is banned by a lint rule in this tree, not by a
									 * convention.
									 */}
									<span className="row-preview muted">
										{typing
											? t("typing_indicator")
											: previewLabel(row.last_message_preview, users)}
									</span>
								</span>
								{/*
								 * Worked out here, from my own watermark, every time the row
								 * is drawn: the number when something is unread, the dot when
								 * the reader marked it and nothing is.
								 */}
								<UnreadMark row={row} me={me} />
							</button>
							<RowMenu
								row={row}
								me={me}
								folders={folderList}
								open={menuFor === row.id}
								onOpenChange={(next) => setMenuFor(next ? row.id : null)}
							/>
						</li>
					);
				})}
			</ul>
		</nav>
	);
}
