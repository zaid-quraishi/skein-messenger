import { useState } from "react";
import { t } from "../../i18n";
import type { LocalConversation, LocalUser } from "../../store/db";
import { titleOf } from "../ChatList";
import { Disappearing } from "../chat/Disappearing";
import { usePresenceText } from "../chat/presence";
import { Avatar } from "../Media";
import { typingUser } from "../typing";
import { canAdminister } from "./permissions.ts";

export function Header({
	conversation,
	me,
	users,
	onBack,
	onOpenInfo,
}: {
	conversation: LocalConversation;
	me: string;
	users: Map<string, LocalUser>;
	onBack?: () => void;
	onOpenInfo?: () => void;
}) {
	const peerId =
		conversation.participants.find((p) => p.user_id !== me)?.user_id ?? null;
	const peer = peerId ? users.get(peerId) : undefined;
	// Null for a group, which is what makes the hook fetch nothing: a group has no presence of
	// any kind. The hook itself lives in `chat/presence.ts` because the info pane shows the
	// same line — see its header.
	const presenceText = usePresenceText(
		conversation.type === "dm" ? peerId : null,
	);

	const typing = typingUser(conversation.id) !== null;
	const subtitle = typing
		? t("typing_indicator")
		: conversation.type !== "dm"
			? t("members_count", {
					count: conversation.member_count ?? conversation.participants.length,
				})
			: presenceText || (peer?.about ?? "");

	return (
		<header className="conversation-head">
			{/*
			 * Narrow screens run single-pane, so the list is behind this button; CSS hides it
			 * on wide layouts where both panes are visible and there is nothing to go back to.
			 */}
			{onBack && (
				<button
					type="button"
					className="back"
					aria-label={t("back_to_chats")}
					onClick={onBack}
				>
					&#8249;
				</button>
			)}
			<button
				type="button"
				className="head-identity"
				aria-label={t("chat_info")}
				onClick={onOpenInfo}
				disabled={!onOpenInfo}
			>
				<Avatar
					url={conversation.avatar_url ?? peer?.avatar_url}
					name={titleOf(conversation, me, users)}
					deleted={conversation.type === "dm" && peer?.deleted === true}
				/>
				<span className="head-text">
					<strong>
						{/*
						 * The timer badge: one glyph while the timer is on, before the title
						 * so a long name's ellipsis cannot swallow it — Android's placement,
						 * for Android's reason. It is state and not an action; setting the
						 * timer lives in the menu, where the authorisation gate is.
						 * `role="img"` so the label is announced: an aria-label on a role-less
						 * span is ignored, and the badge would be a silent glyph.
						 */}
						{Boolean(conversation.disappear_seconds) && (
							<span
								className="timer-badge"
								role="img"
								aria-label={t("disappear_badge")}
							>
								⏳
							</span>
						)}
						{titleOf(conversation, me, users)}
					</strong>
					<span className="muted">{subtitle}</span>
				</span>
			</button>
			<HeaderMenu
				conversation={conversation}
				me={me}
				{...(onOpenInfo ? { onOpenInfo } : {})}
			/>
		</header>
	);
}

/**
 * The conversation's overflow menu: Chat info first, then the disappearing timer.
 *
 * `SetDisappearTimer` carries `PinMessage`'s authorisation exactly, so {@link canAdminister}
 * answers both and there is no second mirror to drift.
 */
function HeaderMenu({
	conversation,
	me,
	onOpenInfo,
}: {
	conversation: LocalConversation;
	me: string;
	onOpenInfo?: () => void;
}) {
	const [open, setOpen] = useState(false);
	const maySetTimer = canAdminister(conversation, me);

	if (!onOpenInfo && !maySetTimer) return null;

	/*
	 * Escape closes, and picking closes; there is no outside-click listener and no
	 * document-level key listener, which is `ReactionInput`'s bargain in this file — global
	 * machinery for a panel with four rows.
	 */
	const onEscape = (event: React.KeyboardEvent) => {
		if (event.key === "Escape") setOpen(false);
	};

	return (
		<div className="head-menu">
			<button
				type="button"
				className="head-menu-button"
				aria-label={t("more_options")}
				aria-expanded={open}
				onClick={() => setOpen((v) => !v)}
				onKeyDown={onEscape}
			>
				⋯
			</button>
			{open && (
				<div className="menu-panel">
					{onOpenInfo && (
						<button
							type="button"
							className="menu-item"
							onClick={() => {
								setOpen(false);
								onOpenInfo();
							}}
							onKeyDown={onEscape}
						>
							{t("chat_info")}
						</button>
					)}
					{maySetTimer && (
						<Disappearing
							conversation={conversation}
							onPick={() => setOpen(false)}
							onKeyDown={onEscape}
						/>
					)}
				</div>
			)}
		</div>
	);
}
