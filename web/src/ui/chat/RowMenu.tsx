import { useEffect, useRef, useState } from "react";
import { t } from "../../i18n";
import type { LocalConversation, LocalFolder } from "../../store/map";
import { isArchived, isMarkedUnread, isMuted, unreadOf } from "../../store/map";
import {
	MUTE_CHOICES,
	markRead,
	markUnread,
	muteUntil,
	setArchived,
	setFolder,
	setMuted,
	setPinned,
} from "./perChat";

/**
 * The chat-list row's menu — mark read or unread, pin, mute, archive, move to folder.
 *
 * One verb, chosen from the row: Mark as unread when nothing is unread and nothing is marked,
 * Mark as read otherwise — the phone's rule, from the same two inputs its row indicator is
 * drawn from, so the menu never offers to do what is already so.
 *
 * Mute opens a second panel — 8 hours, 1 week, Always — the folder picker's pattern. Unmute
 * stays one tap: there is nothing to choose about ending a mute.
 */
export function RowMenu({
	row,
	me,
	folders,
	open,
	onOpenChange,
}: {
	row: LocalConversation;
	/** The reader, whose own watermark decides which mark verb is offered. */
	me: string;
	/**
	 * The reader's folders, in position order, from the delta. The submenu is this plus None:
	 * the browser files into folders and never makes them.
	 */
	folders: LocalFolder[];
	open: boolean;
	onOpenChange: (open: boolean) => void;
}) {
	// Which second panel is showing, if any: the folder picker or the mute durations. A second
	// panel rather than a nested one, exactly as the phone's second `DropdownMenu` is — a
	// submenu that hovers open is a pointer affordance, and this list is reached by touch as
	// often as not.
	const [panel, setPanel] = useState<"folder" | "mute" | null>(null);
	/** The `⋯` button, which gets focus back when the menu closes. */
	const toggle = useRef<HTMLButtonElement>(null);
	/** The first choice of whichever second panel is showing — only one ever is. */
	const firstChoice = useRef<HTMLButtonElement>(null);

	useEffect(() => {
		if (panel !== null) firstChoice.current?.focus();
	}, [panel]);

	const close = () => {
		setPanel(null);
		onOpenChange(false);
		toggle.current?.focus();
	};

	/*
	 * Escape closes, and choosing closes; there is no outside-click listener and no
	 * document-level key listener — `HeaderMenu`'s bargain in `ui/Conversation.tsx`, for its
	 * reason: global machinery for a panel with four rows. It hangs on the CONTROLS because
	 * those are the elements that hold focus, and a key listener on a static container is both
	 * a lint failure in this tree and a keystroke that works by accident.
	 */
	const onEscape = (event: React.KeyboardEvent) => {
		if (event.key === "Escape") close();
	};

	const muted = isMuted(row);
	const archived = isArchived(row);
	const offerRead = unreadOf(row, me) > 0 || isMarkedUnread(row);

	return (
		<div className="head-menu row-menu">
			<button
				ref={toggle}
				type="button"
				className="head-menu-button"
				aria-label={t("more_options")}
				aria-expanded={open}
				onClick={() => (open ? close() : onOpenChange(true))}
				onKeyDown={onEscape}
			>
				⋯
			</button>
			{open && panel === null && (
				<div className="menu-panel">
					<button
						type="button"
						className="menu-item"
						onClick={() => {
							close();
							void (offerRead ? markRead(row, me) : markUnread(row));
						}}
						onKeyDown={onEscape}
					>
						{offerRead ? t("action_mark_read") : t("action_mark_unread")}
					</button>
					<button
						type="button"
						className="menu-item"
						onClick={() => {
							close();
							void setPinned(row, !row.pinned);
						}}
						onKeyDown={onEscape}
					>
						{row.pinned ? t("action_unpin") : t("action_pin")}
					</button>
					<button
						type="button"
						className="menu-item"
						onClick={() => {
							if (!muted) {
								setPanel("mute");
								return;
							}
							close();
							void setMuted(row, null);
						}}
						onKeyDown={onEscape}
					>
						{muted ? t("action_unmute") : t("action_mute")}
					</button>
					<button
						type="button"
						className="menu-item"
						onClick={() => {
							close();
							void setArchived(row, !archived);
						}}
						onKeyDown={onEscape}
					>
						{archived ? t("action_unarchive") : t("action_archive")}
					</button>
					<button
						type="button"
						className="menu-item"
						onClick={() => setPanel("folder")}
						onKeyDown={onEscape}
					>
						{t("action_move_to_folder")}
					</button>
				</div>
			)}
			{open && panel === "mute" && (
				<div className="menu-panel">
					<p className="muted">{t("mute_dialog_title")}</p>
					{MUTE_CHOICES.map(({ choice, label }, index) => (
						<button
							key={choice}
							ref={index === 0 ? firstChoice : undefined}
							type="button"
							className="menu-item"
							onClick={() => {
								close();
								void setMuted(row, muteUntil(choice, Date.now()));
							}}
							onKeyDown={onEscape}
						>
							{t(label)}
						</button>
					))}
				</div>
			)}
			{open && panel === "folder" && (
				<div className="menu-panel">
					{/*
					 * None first, and always present: unfiling is the one choice that exists
					 * whether or not the reader has made any folders, and a picker whose only
					 * row was "None" is still the honest answer for an account with none.
					 */}
					<button
						ref={firstChoice}
						type="button"
						className="menu-item"
						onClick={() => {
							close();
							void setFolder(row, null);
						}}
						onKeyDown={onEscape}
					>
						{t("folder_none")}
					</button>
					{folders.map((folder) => (
						<button
							key={folder.id}
							type="button"
							className="menu-item"
							onClick={() => {
								close();
								void setFolder(row, folder.id);
							}}
							onKeyDown={onEscape}
						>
							{folder.name}
						</button>
					))}
				</div>
			)}
		</div>
	);
}
