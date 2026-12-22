import { useVirtualizer } from "@tanstack/react-virtual";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { renderBody } from "../format/render";
import { locale, t } from "../i18n";
import { pin } from "../outbox";
import { watchRead } from "../receipts/watermarks";
import type {
	LocalConversation,
	LocalMessage,
	LocalUser,
	OutboxRow,
} from "../store/db";
import * as store from "../store/db";
import { isPending, isRequest, userName } from "../store/map";
import { drainConversation } from "../sync/engine";
import { titleOf } from "./ChatList";
import { Composer, type EditTarget, type ReplyTarget } from "./Composer";
import type { Mentionable } from "./composer/mentions";
import { Header } from "./conversation/Header";
import { MessageRow } from "./conversation/MessageRow";
import { canAdminister, canSend } from "./conversation/permissions.ts";
import { useLiveQuery } from "./hooks";
import { ReportDialog } from "./safety/Report";
import { RequestBanner } from "./safety/RequestBanner";
import { sendStateOf, sendStates } from "./sendState";

const ROW_ESTIMATE_PX = 72;

const OVERSCAN = 8;

/**
 * One frozen empty set for the star query's initial value. A literal would be a new identity
 * on every render, which `useLiveQuery` keeps as state on mount and would therefore make every
 * consumer's `useMemo` over it recompute for nothing.
 */
const EMPTY_STARS: ReadonlySet<string> = new Set<string>();

/**
 * What the report dialog needs about a reported message: the two ids that reach the payload,
 * and the name that reaches only the copy.
 */
interface ReportTarget {
	/** The server id. A message the server has not named cannot be reported. */
	messageId: string;
	userId: string;
	name: string;
}

export function Conversation({
	cid,
	me,
	onBack,
	onOpen,
	onOpenInfo,
	onOpenHelp,
	focus,
}: {
	cid: string;
	me: string;
	onBack?: () => void;
	/**
	 * Open another conversation — the contact card's one navigation, threaded from `App.tsx`
	 * because which conversation is open is that component's state and this client has no
	 * router. Absent means the card informs and does not navigate, which is what the Android
	 * card does unconditionally.
	 */
	onOpen?: (cid: string) => void;
	/**
	 * Opens this conversation's info pane. Threaded from `App.tsx` on `onOpen`'s rule: which
	 * pane is open is that component's state.
	 */
	onOpenInfo?: () => void;
	/**
	 * Opens Settings › Help, threaded from `App.tsx` on `onOpenInfo`'s rule and reaching only
	 * as far as `Composer`'s sticker picker, its one caller.
	 */
	onOpenHelp?: () => void;
	/**
	 * A message to scroll to once, on open — the Starred page's jump.
	 *
	 * A server id, because that is what a starred row carries and what a message this device
	 * has not yet synced can be named by at all. {@link jumpTo} matches either identity, so
	 * the pin bar keeps passing a local one.
	 */
	focus?: string;
}) {
	const conversation = useLiveQuery<LocalConversation | undefined>(
		`conversation:${cid}`,
		useCallback(() => store.conversation(cid), [cid]),
		undefined,
	);
	const messages = useLiveQuery<LocalMessage[]>(
		`messages:${cid}`,
		useCallback(() => store.messagesOf(cid), [cid]),
		[],
	);
	const outbox = useLiveQuery<OutboxRow[]>("outbox", store.allOutbox, []);
	const states = useMemo(() => sendStates(outbox), [outbox]);
	const starred = useLiveQuery<ReadonlySet<string>>(
		"stars",
		store.starredIds,
		EMPTY_STARS,
	);
	const userList = useLiveQuery<LocalUser[]>("users", store.allUsers, []);
	const users = useMemo(
		() => new Map(userList.map((u) => [u.id, u])),
		[userList],
	);
	/* Peer user id → the DM with them, for the contact card's one offer. */
	const conversations = useLiveQuery<LocalConversation[]>(
		"conversations",
		store.allConversations,
		[],
	);
	const dmByPeer = useMemo(
		() =>
			new Map(
				conversations
					/*
					 * `participants.length > 0` keeps STUBS out. A conversation first met
					 * through `/sync` is stubbed with `type: "dm"` and no participants before
					 * its metadata arrives — even when it is really a group, since the stub
					 * cannot yet know. Every such stub then hashed to the `?? me` key below,
					 * and `new Map` keeps the LAST entry for a duplicate key, so a stub could
					 * shadow Saved Messages and a contact card naming the reader would open an
					 * unrelated conversation.
					 */
					.filter((row) => row.type === "dm" && row.participants.length > 0)
					.map(
						(row) =>
							[
								row.participants.find((p) => p.user_id !== me)?.user_id ?? me,
								row.id,
							] as const,
					),
			),
		[conversations, me],
	);
	/*
	 * Keyed on the server id, not on `m.id`. Since the store re-keyed `messages` on the local
	 * identity (`client_id ?? server_id`), the two differ for every message this user sent —
	 * and `parent_message_id` is always a server id.
	 */
	const byId = useMemo(
		() =>
			new Map(
				messages.flatMap((m) =>
					m.server_id ? [[m.server_id, m] as const] : [],
				),
			),
		[messages],
	);

	const [replyTo, setReplyTo] = useState<ReplyTarget | null>(null);
	const [editing, setEditing] = useState<EditTarget | null>(null);
	/** The message the reader is reporting, or null. */
	const [reporting, setReporting] = useState<ReportTarget | null>(null);

	const scroller = useRef<HTMLDivElement>(null);
	const virtualizer = useVirtualizer({
		count: messages.length,
		getScrollElement: () => scroller.current,
		estimateSize: () => ROW_ESTIMATE_PX,
		overscan: OVERSCAN,
		/* The local identity, and that is what buys the ordering rule. */
		getItemKey: (index) => messages[index]?.id ?? index,
	});
	const items = virtualizer.getVirtualItems();

	/*
	 * The third conjunct of the read-presence predicate: is the newest message inside the
	 * rendered range? The other two — the document's visibility and the window's focus — are
	 * facts about the browser and are owned by `watchRead`, which listens for them itself.
	 */
	const newestRendered =
		messages.length > 0 && (items.at(-1)?.index ?? -1) >= messages.length - 1;
	const newest = messages.at(-1);
	const newestKey = newest ? `${newest.id}:${newest.seq ?? ""}` : "";
	// biome-ignore lint/correctness/useExhaustiveDependencies: `newestKey` is a re-trigger, not a value this effect reads; see above.
	useEffect(
		() => watchRead(cid, newestRendered),
		[cid, newestRendered, newestKey],
	);

	/* Pagination on scroll (the first-sight rule it implements), and the pin. */
	const draining = useRef(false);
	const pinned = useRef(true);
	const onScroll = useCallback(() => {
		const element = scroller.current;
		if (!element) return;
		const nearEnd =
			element.scrollHeight - element.scrollTop - element.clientHeight <
			ROW_ESTIMATE_PX * 4;
		pinned.current = nearEnd;
		if (draining.current || !conversation?.partially_synced || !nearEnd) return;
		draining.current = true;
		void drainConversation(cid, 1).finally(() => {
			draining.current = false;
		});
	}, [cid, conversation?.partially_synced]);

	/*
	 * Stay at the newest message while the reader is already there — on open, and on every
	 * message that arrives or is composed while they have not scrolled away.
	 */
	// biome-ignore lint/correctness/useExhaustiveDependencies: `virtualizer` is a stable instance; `messages.length` is the arrival edge this pins on.
	useEffect(() => {
		if (messages.length === 0 || !pinned.current) return;
		virtualizer.scrollToIndex(messages.length - 1, { align: "end" });
	}, [messages.length]);

	const onReply = useCallback((message: LocalMessage) => {
		// A reply names a server id, so a message the server has not acknowledged cannot be
		// one. The control is not offered for those; this is the guard behind it.
		if (!message.server_id) return;
		setEditing(null);
		setReplyTo({
			serverId: message.server_id,
			preview: message.body ?? t("attachment_fallback"),
		});
	}, []);

	const onEdit = useCallback((message: LocalMessage) => {
		setReplyTo(null);
		setEditing({ localId: message.id, body: message.body ?? "" });
	}, []);

	/**
	 * Open the report dialog for one message.
	 *
	 * The server id, because that is what a report names and what a message the server has not
	 * acknowledged cannot be named by at all; the control is withheld for those, and this is
	 * the guard behind it. The sender is verified server-side against the message row, so a
	 * payload cannot name the wrong person even if this ever handed one.
	 */
	const onReport = useCallback((message: LocalMessage, name: string) => {
		if (!message.server_id || !message.sender_id) return;
		setReporting({
			messageId: message.server_id,
			userId: message.sender_id,
			name,
		});
	}, []);

	/*
	 * The composer's @-autocomplete candidates, which are Android's `mentionables` from the
	 * same place its are: the participants this client already holds, never a lookup. A search
	 * box here would be the username oracle the server's mention resolver deliberately refuses
	 * to be — it resolves against the conversation's members precisely so that
	 * `@someone_not_here` cannot probe whether an account exists.
	 */
	const mentionables = useMemo<Mentionable[]>(
		() =>
			(conversation?.participants ?? []).flatMap((participant) => {
				const user =
					participant.user_id === me
						? undefined
						: users.get(participant.user_id);
				return user?.username
					? [
							{
								username: user.username,
								name: userName(user, user.username),
							},
						]
					: [];
			}),
		[conversation, users, me],
	);

	/*
	 * The pin bar's one row, DERIVED and stored nowhere — Android's `pinBarFlow` reduced to
	 * what a client that already holds the transcript needs.
	 *
	 * Read out of the conversation's own rows rather than fetched: the pin is a field on the
	 * message, the messages are in hand, and a `GET …/pins` would be a second source for a fact
	 * that already arrives three ways.
	 */
	const pinBar = useMemo(
		() =>
			messages
				.filter((row) => Boolean(row.pinned) && row.deleted_at === null)
				.sort((a, b) => (b.pinned?.at ?? "").localeCompare(a.pinned?.at ?? ""))
				.at(0),
		[messages],
	);

	const canPin = canAdminister(conversation, me);

	const jumpTo = useCallback(
		(target: string): boolean => {
			// Either identity, because two callers name a message two ways: the pin bar holds
			// the local row it drew from, while a starred row holds the SERVER id — which is
			// the only name a message this device has not synced yet has at all. One match
			// covers both rather than a second jump for the second caller.
			const index = messages.findIndex(
				(row) => row.id === target || row.server_id === target,
			);
			if (index < 0) return false;
			pinned.current = false;
			virtualizer.scrollToIndex(index, { align: "center" });
			return true;
		},
		[messages, virtualizer],
	);

	/*
	 * The starred row's jump, taken ONCE.
	 *
	 * It cannot be taken on mount: the transcript renders from an asynchronous store read, so
	 * the row is usually not in `messages` for the first frame or two, and a jump that missed
	 * would leave the reader at the newest message with no sign anything was asked for. So the
	 * effect re-runs as rows arrive and stops the moment it lands — `jumpTo` answering false is
	 * "not here yet", which for a message still being synced can persist for several batches.
	 */
	const jumped = useRef(false);
	/*
	 * A starred row can name a message OLDER than anything this browser holds — the star was
	 * made on the phone, or years of transcript sit between here and there — and this client
	 * syncs backwards a batch at a time on demand.
	 */
	const [focusUnheld, setFocusUnheld] = useState(false);
	// No suppression here any more: `messages.length` was an extra dependency the linter could
	// not see a use for, and the line above now reads it, so the array is exhaustive as
	// written.
	useEffect(() => {
		if (!focus || jumped.current) return;
		jumped.current = jumpTo(focus);
		setFocusUnheld(!jumped.current && messages.length > 0);
	}, [focus, jumpTo, messages.length]);

	if (!conversation) return <section className="conversation" />;

	/*
	 * The message-request state, read through `store/map.ts`'s predicates so the `=== true` is
	 * written once for the whole client. The two are mutually exclusive by construction — the
	 * server tests `request` first and serves one field or neither — so this is two
	 * independent questions rather than a tri-state to keep in step.
	 */
	const request = isRequest(conversation);
	const pending = isPending(conversation);
	const peerId =
		conversation.participants.find((p) => p.user_id !== me)?.user_id ?? null;
	const peer = peerId ? users.get(peerId) : undefined;

	return (
		<section className="conversation">
			<Header
				conversation={conversation}
				me={me}
				users={users}
				onBack={onBack}
				{...(onOpenInfo ? { onOpenInfo } : {})}
			/>
			{request && (
				<RequestBanner
					cid={cid}
					peerId={peerId}
					name={titleOf(conversation, me, users)}
					handle={peer?.username ?? null}
					avatarUrl={conversation.avatar_url ?? peer?.avatar_url ?? null}
					deleted={peer?.deleted === true}
					{...(onBack ? { onBlocked: onBack } : {})}
				/>
			)}
			{pending && (
				<p className="request-pending muted" role="status">
					{t("request_pending")}
				</p>
			)}
			<div className="messages" ref={scroller} onScroll={onScroll}>
				<div
					className="messages-inner"
					style={{ height: virtualizer.getTotalSize() }}
				>
					{items.map((item) => {
						const message = messages[item.index];
						if (!message) return null;
						return (
							<div
								key={item.key}
								ref={virtualizer.measureElement}
								data-index={item.index}
								className="row-anchor"
								style={{ transform: `translateY(${item.start}px)` }}
							>
								<DaySeparator
									message={message}
									previous={messages[item.index - 1]}
								/>
								<MessageRow
									message={message}
									conversation={conversation}
									me={me}
									users={users}
									sendState={sendStateOf(message.id, message.seq, states)}
									parent={
										message.parent_message_id
											? byId.get(message.parent_message_id)
											: undefined
									}
									onReply={onReply}
									onEdit={onEdit}
									onReport={onReport}
									canPin={canPin}
									starred={starred.has(message.id)}
									dmByPeer={dmByPeer}
									onOpen={onOpen}
								/>
							</div>
						);
					})}
				</div>
			</div>
			{pinBar && (
				<PinBar
					message={pinBar}
					users={users}
					onJump={() => jumpTo(pinBar.id)}
					onUnpin={canPin ? () => void pin(pinBar.id, false) : undefined}
				/>
			)}
			{/*
			 * The unlanded jump's one line — see `focusUnheld` above. It borrows the pin bar's
			 * slot and its rules because it is the same kind of thing: a transient sentence
			 * about the transcript, above the composer, gone the moment it stops being true.
			 * `role="status"` because it appears without the reader acting.
			 */}
			{focusUnheld && (
				<p className="pin-bar transcript-note muted" role="status">
					{t("starred_not_held")}
				</p>
			)}
			{/*
			 * The announcement gate. A member of a group whose admins have closed sending gets
			 * the reason and no control, because — unlike a block — this is not the reader's
			 * to undo.
			 *
			 * Ordered so that a personal refusal would come first.
			 */}
			{/*
			 * The report dialog, in the pin bar's slot rather than inside the message's own
			 * control pill — that pill is absolutely positioned, opens on hover and is the
			 * width of five words, which is no place for a reason picker and a note.
			 */}
			{reporting && (
				<ReportDialog
					key={reporting.messageId}
					userId={reporting.userId}
					name={reporting.name}
					cid={cid}
					messageId={reporting.messageId}
					onClose={() => setReporting(null)}
				/>
			)}
			{canSend(conversation, me) ? (
				<Composer
					cid={cid}
					me={me}
					replyTo={replyTo}
					onCancelReply={() => setReplyTo(null)}
					editing={editing}
					onCancelEdit={() => setEditing(null)}
					mentionables={mentionables}
					{...(onOpenHelp ? { onOpenHelp } : {})}
					/*
					 * The attachment affordances go while the conversation is an unaccepted
					 * request — the composer stays, because a reply is the natural accept, and
					 * hiding it would leave the one gesture that answers a request unavailable
					 * from the request itself.
					 */
					attachments={!request}
				/>
			) : (
				/*
				 * `.composer` as well, so the notice stands exactly where the composer stood —
				 * same rule, same border, same slot — rather than beside it.
				 */
				<p className="composer composer-notice muted" role="status">
					{t("composer_admins_only")}
				</p>
			)}
		</section>
	);
}

/**
 * The pin bar: one line naming the newest pinned message, with the jump to it.
 *
 * The 📌 leads so the line reads as state rather than as a message — Android's reason for the
 * same glyph in the same position — and the body is one line, ellipsised in CSS, because the
 * bar is a bookmark and the jump is the affordance.
 */
function PinBar({
	message,
	users,
	onJump,
	onUnpin,
}: {
	message: LocalMessage;
	users: Map<string, LocalUser>;
	onJump: () => void;
	onUnpin?: () => void;
}) {
	return (
		<div className="pin-bar">
			<button
				type="button"
				className="pin-bar-jump"
				aria-label={t("pin_jump")}
				onClick={onJump}
			>
				<span aria-hidden="true">📌</span>
				<span className="pin-bar-body">
					{/*
					 * No links: the bar is itself a button that jumps to the message, and a
					 * link inside a button is a control inside a control. The link is one tap
					 * away, on the message it jumps to.
					 */}
					{message.body
						? renderBody(message.body, message.mentions, users, false)
						: t("pin_bar_attachment")}
				</span>
			</button>
			{onUnpin && (
				<button
					type="button"
					className="pin-bar-unpin"
					aria-label={t("action_unpin")}
					onClick={onUnpin}
				>
					×
				</button>
			)}
		</div>
	);
}

function DaySeparator({
	message,
	previous,
}: {
	message: LocalMessage;
	previous?: LocalMessage;
}) {
	const day = dayLabel(message.created_at ?? message.local_created_at);
	const before = previous
		? dayLabel(previous.created_at ?? previous.local_created_at)
		: null;
	if (!day || day === before) return null;
	return (
		<div className="day-sep">
			<span>{day}</span>
		</div>
	);
}

function dayLabel(at: number | null): string | null {
	if (!at) return null;
	const d = new Date(at);
	const now = new Date();
	const startOf = (x: Date) =>
		new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
	const diff = (startOf(now) - startOf(d)) / 86_400_000;
	if (diff === 0) return t("today");
	if (diff === 1) return t("yesterday");
	return d.toLocaleDateString(locale === "hi" ? "hi-IN" : undefined, {
		day: "numeric",
		month: "short",
		year: d.getFullYear() === now.getFullYear() ? undefined : "numeric",
	});
}
