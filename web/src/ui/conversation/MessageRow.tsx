import { isolateLinks } from "../../format/isolate";
import { plain } from "../../format/plain";
import { renderBody } from "../../format/render";
import { t } from "../../i18n";
import type {
	LocalConversation,
	LocalMessage,
	LocalUser,
} from "../../store/db";
import { userName } from "../../store/map";
import { ContactCard, currentProfile, LocationCard } from "../Cards";
import { AttachmentBubble, LinkPreviewCard } from "../Media";
import type { SendState } from "../sendState";
import { systemLine } from "../systemLine";
import { Actions } from "./MessageActions";
import { PollBubble } from "./PollBubble";
import { StickerBubble } from "./StickerBubble";

/**
 * One message row.
 *
 * Replies, reaction chips and delivery/read state all ride this row — the reply's parent is
 * named by `parent_message_id`, the reactions are the row's own authoritative list, and the
 * ticks are derived from watermarks already on the conversation — so none of them costs a
 * second fetch.
 */
// Exported so the contact card's `openContact` gating can be asserted directly, the way
// `cards.test.tsx` asserts `ContactCard` directly — a row is a renderer of one message and
// needs no transcript, no store and no virtualiser around it to be tested on its own terms.
export function MessageRow({
	message,
	conversation,
	me,
	users,
	sendState,
	parent,
	onReply,
	onEdit,
	onReport,
	canPin,
	starred,
	dmByPeer,
	onOpen,
}: {
	message: LocalMessage;
	conversation: LocalConversation;
	me: string;
	users: Map<string, LocalUser>;
	sendState: SendState;
	parent: LocalMessage | undefined;
	onReply: (message: LocalMessage) => void;
	onEdit: (message: LocalMessage) => void;
	/**
	 * Open the report dialog for this message. The name is resolved here, where the `users`
	 * map already is, rather than inside the dialog.
	 */
	onReport: (message: LocalMessage, name: string) => void;
	/**
	 * Whether the server would accept a pin from this user in this conversation. Computed once
	 * per conversation rather than per row — it is a fact about the room.
	 */
	canPin: boolean;
	/**
	 * This reader's own private mark, from the local `stars` store. It is on no wire and no
	 * other participant can observe it — including the author — which is why it arrives as a
	 * boolean from a separate query rather than as a field of the message.
	 */
	starred: boolean;
	/**
	 * Peer user id → the DM this device holds with them. A contact card offers the
	 * conversation only when one is in here; see where it is built.
	 */
	dmByPeer: Map<string, string>;
	onOpen?: (cid: string) => void;
}) {
	const mine = message.sender_id === me;
	const sender = message.sender_id ? users.get(message.sender_id) : undefined;

	/*
	 * The contact card's offer, resolved here rather than inside the card so the card stays a
	 * renderer with no knowledge of conversations.
	 *
	 * Withheld in three cases, each because the control would do nothing: this screen cannot
	 * navigate at all (`onOpen` absent), the account holds no DM with the card's subject, or
	 * the card names the very conversation being read — "open the chat you are already looking
	 * at". An absent control rather than an inert one is this file's standing rule; see
	 * `Actions` for the same choice on an unacknowledged message.
	 */
	const contactTarget = message.contact
		? dmByPeer.get(message.contact.user_id)
		: undefined;
	const contactDeleted = message.contact
		? currentProfile(message.contact, users).deleted
		: false;
	const openContact =
		onOpen &&
		contactTarget &&
		contactTarget !== conversation.id &&
		!contactDeleted
			? () => onOpen(contactTarget)
			: undefined;

	if (message.type === "system") {
		// Rendered from the body's descriptor, never the descriptor itself: the server stores
		// machine-readable JSON precisely so the READING client words it. See systemLine.tsx
		// for the forward-compatibility rule that keeps an unknown kind a neutral sentence
		// rather than a crash or a printed wire constant.
		return <p className="system muted">{systemLine(message.body, users)}</p>;
	}

	if (message.deleted_at !== null) {
		return (
			<article className={mine ? "message mine deleted" : "message deleted"}>
				<p className="muted">{t("message_deleted")}</p>
			</article>
		);
	}

	return (
		<article
			className={[
				"message",
				mine ? "mine" : "",
				// The sticker IS the message, so the bubble surface goes: borderless as
				// claimed, not a picture on a card. A frameless attachment makes the same
				// claim about an ordinary image — a GIF or a picture inserted sticker-shaped
				// from the keyboard — and gets the identical layout for the identical reason.
				message.sticker || message.attachment?.borderless ? "sticker-only" : "",
			]
				.filter(Boolean)
				.join(" ")}
		>
			{!mine && conversation.type !== "dm" && (
				<span className="sender muted">
					{userName(sender, t("someone_fallback"))}
				</span>
			)}

			{/*
			 * The reply quote is STRIPPED, not styled. It is one ellipsised line naming the
			 * message being answered, and a bold word inside a quote that is already a size
			 * smaller and a shade lighter would be shouting from the wrong place — while the
			 * asterisks themselves would be worse, since this is a surface with no styling to
			 * explain them. `plain()` keeps every character the user typed and removes only
			 * the markers that formed a span. Each link sits in a left-to-right isolate
			 * (D-URL-BIDI), so an override cannot reverse it.
			 */}
			{parent && (
				<blockquote className="reply">
					<span className="muted">
						{parent.body === null
							? t("attachment_fallback")
							: isolateLinks(plain(parent.body))}
					</span>
				</blockquote>
			)}

			{message.attachment && (
				<AttachmentBubble
					attachment={message.attachment}
					localId={message.id}
				/>
			)}

			{/*
			 * A message body is TEXT. It is never interpreted as markup — a lint rule in this
			 * tree bans the only React API that could, so characters that would form markup
			 * are displayed as themselves. `renderBody` splits the string into formatting runs
			 * and hands each one through the mention highlight; both passes wrap slices of the
			 * body in elements this client constructs, so every character still reaches the
			 * DOM as text and the markers that formed a span are simply not among them.
			 */}
			{message.body && (
				<p className="body">
					{renderBody(message.body, message.mentions, users)}
				</p>
			)}

			{message.link_preview && (
				<LinkPreviewCard preview={message.link_preview} />
			)}

			{message.poll && <PollBubble message={message} me={me} />}

			{message.sticker && <StickerBubble sticker={message.sticker} />}

			{message.contact && (
				<ContactCard
					contact={message.contact}
					users={users}
					onOpen={openContact}
				/>
			)}

			{message.location && <LocationCard location={message.location} />}

			{message.reactions.length > 0 && (
				<span className="reactions">
					{groupReactions(message).map(([emoji, count]) => (
						<span className="chip" key={emoji}>
							{emoji}
							{count > 1 && <span className="chip-count">{count}</span>}
						</span>
					))}
				</span>
			)}

			<Actions
				message={message}
				mine={mine}
				sendState={sendState}
				onReply={onReply}
				onEdit={onEdit}
				/*
				 * Resolved here, where the profile is already in hand, and falling back to the
				 * same "Someone" the rest of this file uses for a sender whose row has not
				 * arrived. It is copy for the Block offer and reaches no payload.
				 */
				onReport={() =>
					onReport(message, userName(sender, t("someone_fallback")))
				}
				canPin={canPin}
				starred={starred}
			/>

			<span className="meta muted">
				{/*
				 * The pin mark. One glyph, labelled, saying that this row is the one the bar
				 * names — the transcript's half of a pair, so a reader who scrolls past the
				 * pinned message recognises it without jumping to it.
				 */}
				{Boolean(message.pinned) && (
					<span role="img" aria-label={t("pinned_marker")}>
						📌{" "}
					</span>
				)}
				{/*
				 * The star mark — the phone's ★, in the phone's position, and it is the one
				 * glyph on this line nobody else can ever see. It is drawn from the local
				 * `stars` store rather than from the message, because the server puts a star
				 * on no message it serves, to anybody, including the author.
				 */}
				{starred && (
					<span role="img" aria-label={t("starred_marker")}>
						★{" "}
					</span>
				)}
				{/*
				 * The disappearing glyph, on Android's terms: it says "this one disappears"
				 * and nothing more. No countdown and no local hiding — the row goes when the
				 * server's tombstone arrives by `rev`, exactly as a manual deletion does, so
				 * there is no clock here to drift or to be wrong offline.
				 */}
				{Boolean(message.expires_at) && (
					<span role="img" aria-label={t("disappear_message")}>
						⏳{" "}
					</span>
				)}
				{new Date(
					message.created_at ?? message.local_created_at,
				).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}
				{message.edited_at !== null && ` · ${t("edited")}`}
				{mine && (
					<Indicator
						message={message}
						conversation={conversation}
						me={me}
						sendState={sendState}
					/>
				)}
			</span>
		</article>
	);
}

function groupReactions(message: LocalMessage): [string, number][] {
	const counts = new Map<string, number>();
	for (const reaction of message.reactions) {
		counts.set(reaction.emoji, (counts.get(reaction.emoji) ?? 0) + 1);
	}
	return [...counts.entries()];
}

/** The three states of one's own message, in one place because they are one question. */
function Indicator({
	message,
	conversation,
	me,
	sendState,
}: {
	message: LocalMessage;
	conversation: LocalConversation;
	me: string;
	sendState: SendState;
}) {
	if (sendState === "failed")
		return (
			<span className="tick tick-failed" title={t("not_sent")}>
				{" "}
				⚠ {t("not_sent")}
			</span>
		);
	if (sendState === "pending")
		return (
			<span className="tick tick-pending" title={t("sending")}>
				{" "}
				◌
			</span>
		);
	return <Ticks message={message} conversation={conversation} me={me} />;
}

/**
 * Delivered and read state, derived from watermarks only and never stored per message.
 *
 * A DM reads the peer's own watermarks off the conversation's participant rows. A group reads
 * the aggregate — one `min_*` pair over every current participant — which is why one scalar
 * serves every viewer instead of one per sender, and why a group needs no per-recipient
 * bookkeeping to show a tick.
 *
 * Only ever rendered for the user's own messages: a tick on somebody else's message would be
 * telling them what they already know.
 */
function Ticks({
	message,
	conversation,
	me,
}: {
	message: LocalMessage;
	conversation: LocalConversation;
	me: string;
}) {
	const isGroup = conversation.type !== "dm";
	const readSeq = isGroup
		? (conversation.min_read_seq ?? 0)
		: (conversation.participants.find((p) => p.user_id !== me)?.last_read_seq ??
			0);
	const deliveredSeq = isGroup
		? (conversation.min_delivered_seq ?? 0)
		: (conversation.participants.find((p) => p.user_id !== me)
				?.last_delivered_seq ?? 0);

	/*
	 * `ord`, never `seq`. `seq` is null until the server acks, and `readSeq >= null` coerces
	 * the null to 0 — so a message would render ✓✓ READ the instant it was composed, before it
	 * had left the browser. `ord` is the acked sequence when there is one and MAX_SAFE_INTEGER
	 * while pending, so no watermark can ever reach an unsent row.
	 */
	if (readSeq >= message.ord)
		return <span className="tick tick-read"> ✓✓</span>;
	if (deliveredSeq >= message.ord) return <span className="tick"> ✓✓</span>;
	return <span className="tick"> ✓</span>;
}
