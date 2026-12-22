import { useEffect, useRef, useState } from "react";
import { t } from "../../i18n";
import { discardStaged } from "../../media/upload";
import { deleteMessage, pin, react, retry, star } from "../../outbox";
import type { LocalMessage } from "../../store/db";
import type { SendState } from "../sendState";

/**
 * The per-message controls.
 *
 * Every one of them calls the outbox or the store — none of them calls `protocol/client.ts`.
 */
export function Actions({
	message,
	mine,
	sendState,
	onReply,
	onEdit,
	onReport,
	canPin,
	starred,
}: {
	message: LocalMessage;
	mine: boolean;
	sendState: SendState;
	onReply: (message: LocalMessage) => void;
	onEdit: (message: LocalMessage) => void;
	onReport: () => void;
	canPin: boolean;
	starred: boolean;
}) {
	const [reacting, setReacting] = useState(false);
	/**
	 * Whether the menu is open. The actions live behind one `⋯` beside the bubble: drawn inside
	 * it, they sat on top of the text, so a click on a link pinned the message and a short link
	 * could not be clicked at all.
	 */
	const [open, setOpen] = useState(false);
	const toggle = useRef<HTMLButtonElement>(null);
	const panel = useRef<HTMLSpanElement>(null);

	// Opening moves focus to the first action, as the chat-row menu does.
	useEffect(() => {
		if (open) panel.current?.querySelector("button")?.focus();
	}, [open]);

	const close = () => {
		setOpen(false);
		setReacting(false);
		toggle.current?.focus();
	};
	const onEscape = (event: React.KeyboardEvent) => {
		if (event.key === "Escape") close();
	};
	/**
	 * The menu closes, then the action runs — what choosing from a menu does. In that order so
	 * an action that moves focus itself (Reply and Edit go to the composer) keeps it, and
	 * every other one leaves focus on the `⋯` it was chosen from.
	 */
	const choose = (action: () => void) => () => {
		close();
		action();
	};

	if (sendState === "failed") {
		// In the flow, under the text, and never hidden: recovery must stay visible, and a
		// control drawn over the words is the fault this component was moved out of the bubble
		// to end.
		return (
			<span className="actions actions-failed">
				<button type="button" onClick={() => retry(message.id)}>
					{t("retry")}
				</button>
				<button
					type="button"
					onClick={() => {
						// The staged bytes go with the row. They are in-memory and would
						// otherwise pin the whole prepared file for the life of the tab, keyed
						// under an identifier nothing will ever ask for again.
						discardStaged(message.id);
						void deleteMessage(message.id);
					}}
				>
					{t("remove")}
				</button>
			</span>
		);
	}

	return (
		<span className="actions">
			<button
				ref={toggle}
				type="button"
				className="actions-toggle"
				aria-label={t("message_actions")}
				aria-expanded={open}
				onClick={() => (open ? close() : setOpen(true))}
				onKeyDown={onEscape}
			>
				⋯
			</button>
			{open && (
				<span ref={panel} className="menu-panel actions-menu">
					{/*
					 * A reply and a reaction both name a server id, so neither is offered for
					 * a message that has not been acknowledged. `react` refuses one locally as
					 * well — a chip that appeared and then silently waited would be worse than
					 * a gesture that does not take — and this is the affordance side of the
					 * same rule.
					 */}
					{message.server_id && (
						<button
							type="button"
							className="menu-item"
							onClick={choose(() => onReply(message))}
							onKeyDown={onEscape}
						>
							{t("reply")}
						</button>
					)}
					{message.server_id && (
						<button
							type="button"
							className="menu-item"
							onClick={() => setReacting((showing) => !showing)}
							onKeyDown={onEscape}
						>
							{t("react")}
						</button>
					)}
					{reacting && <ReactionInput localId={message.id} onDone={close} />}
					{/*
					 * Edit is offered on either side of the acknowledgement, and one function
					 * covers both: before it, the queued payload and the local body are
					 * rewritten in place under the same identifier; after it, a `msg.edit` is
					 * queued against the assigned id. Resending the compose-time identifier
					 * would be the wrong answer after an acknowledgement — the server applies
					 * first-write-wins and would return the stored body unchanged.
					 */}
					{/*
					 * Pin, beside the others because a pin is the same shape of gesture: it
					 * names a server id, so it is not offered before the acknowledgement, and
					 * it is two labels rather than a toggle — the user is offered the action
					 * rather than left to infer the state from a control that means one thing
					 * on Tuesday and the other on Wednesday. What reaches the queue is
					 * correspondingly a desired end state, which is what makes a replayed
					 * operation safe.
					 */}
					{message.server_id && canPin && (
						<button
							type="button"
							className="menu-item"
							onClick={choose(() => void pin(message.id, !message.pinned))}
							onKeyDown={onEscape}
						>
							{message.pinned ? t("action_unpin") : t("action_pin")}
						</button>
					)}
					{/*
					 * Star, beside Pin because it is the same shape of gesture and two labels
					 * rather than a toggle, which is the phone's `starActionLabel` verbatim:
					 * the user is offered the action rather than left to infer the state from
					 * a control that means one thing on Tuesday and the other on Wednesday.
					 * What reaches the queue is correspondingly a desired end state, which is
					 * what makes a replay safe.
					 */}
					{message.server_id && (
						<button
							type="button"
							className="menu-item"
							onClick={choose(() => void star(message.id, !starred))}
							onKeyDown={onEscape}
						>
							{starred ? t("action_unstar") : t("action_star")}
						</button>
					)}
					{mine && message.type === "text" && (
						<button
							type="button"
							className="menu-item"
							onClick={choose(() => onEdit(message))}
							onKeyDown={onEscape}
						>
							{t("edit")}
						</button>
					)}
					{mine && (
						<button
							type="button"
							className="menu-item"
							onClick={choose(() => void deleteMessage(message.id))}
							onKeyDown={onEscape}
						>
							{t("delete")}
						</button>
					)}
					{/*
					 * Report, and the two conditions are the payload's own.
					 *
					 * A server id, because that is what the report names and what a message
					 * the server has not acknowledged cannot be named by. Not the reader's own
					 * message, because `reports_not_self` is a CHECK on the table — reporting
					 * yourself is a row the database refuses, so the control would be one that
					 * can only fail, which is this file's standing prohibition.
					 */}
					{!mine && message.server_id && message.sender_id && (
						<button
							type="button"
							className="menu-item"
							onClick={choose(onReport)}
							onKeyDown={onEscape}
						>
							{t("report")}
						</button>
					)}
				</span>
			)}
		</span>
	);
}

function ReactionInput({
	localId,
	onDone,
}: {
	localId: string;
	onDone: () => void;
}) {
	const [value, setValue] = useState("");

	const apply = (emoji: string | null) => {
		void react(localId, emoji);
		onDone();
	};

	return (
		<span className="react-input">
			<input
				type="text"
				value={value}
				aria-label={t("reaction_emoji_aria")}
				placeholder="🙂"
				onChange={(event) => setValue(event.target.value)}
				onKeyDown={(event) => {
					if (event.nativeEvent.isComposing) return;
					if (event.key === "Escape") onDone();
					if (event.key !== "Enter") return;
					event.preventDefault();
					if (value.length > 0) apply(value);
				}}
			/>
			<button type="button" onClick={() => apply(null)}>
				{t("clear")}
			</button>
		</span>
	);
}
