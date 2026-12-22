import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { renderFormatted } from "../format/render";
import { t } from "../i18n";
import { type PrepareResult, prepare } from "../media/prepare";
import { enqueueMedia } from "../media/upload";
import { edit, send, wake } from "../outbox";
import type { LocalUser } from "../store/map";
import { watchTyping } from "../typing";
import { ContactPanel } from "./composer/ContactPanel";
import {
	FormatBar,
	type FormatMarker,
	shortcutMarker,
	toggleMarker,
} from "./composer/formatting";
import {
	insertMention,
	type Mentionable,
	MentionRow,
} from "./composer/mentions";
import { PollForm } from "./composer/PollForm";
import { StickerPanel } from "./composer/StickerPanel";
import {
	composerFocused,
	draftSentIn,
	loadDraft,
	onDraftServed,
	saveDraft,
} from "./drafts";
import { tooLargeText } from "./Media";

/** The server's own bound, mirrored so the refusal is local. */
export const BODY_MAX_CODE_POINTS = 4096;

/**
 * How long the composer sits still before a draft is written. Long enough that a sentence is
 * one write rather than forty; short enough that a closed tab loses at most a word. Zero when
 * the composer is empty, so clearing it — by sending, or by deleting the text — removes the
 * stored draft at once rather than half a second later.
 */
const DRAFT_DEBOUNCE_MS = 500;

export function normaliseBody(raw: string): string {
	return raw.replace(/\r\n?/g, "\n").normalize("NFC");
}

export function bodyLength(value: string): number {
	return [...value].length;
}

/**
 * Whether the composer holds composition in progress, which is the typing signal's whole
 * decision.
 */
export function composingNow(
	text: string,
	typedIn: string | null,
	cid: string,
): boolean {
	return typedIn === cid && text.trim().length > 0;
}

export interface ReplyTarget {
	/** The server id, which is the only thing a reply can name. */
	serverId: string;
	preview: string;
}

export interface EditTarget {
	/**
	 * The local id — `client_id ?? server_id` — because that is what the queue and the message
	 * store are both keyed on.
	 */
	localId: string;
	body: string;
}

export function Composer({
	cid,
	me,
	replyTo,
	onCancelReply,
	editing,
	onCancelEdit,
	mentionables,
	attachments = true,
	onOpenHelp,
}: {
	cid: string;
	me: string;
	replyTo: ReplyTarget | null;
	onCancelReply: () => void;
	editing: EditTarget | null;
	onCancelEdit: () => void;
	mentionables: Mentionable[];
	/**
	 * Whether the attach row is offered. False only inside an unaccepted message request, where
	 * "a stranger cannot pull media out of someone who has not said yes" — the text field
	 * stays, because a reply is the natural accept.
	 *
	 * It hides the whole row rather than the file picker alone. Every chip in it attaches
	 * something to a conversation the reader has not agreed to have — a photograph, a poll, a
	 * sticker, a contact card, their own coordinates — and the last of those is the one it
	 * would be worst to leave behind.
	 */
	attachments?: boolean;
	/**
	 * Opens Settings › Help, scrolled to the Acknowledgements section: the sticker picker's
	 * one link out of a pane that otherwise reaches no other screen. Optional and threaded no
	 * further than `App.tsx` — a caller that omits it (there is none today) gets a picker
	 * whose credit line renders as plain text.
	 */
	onOpenHelp?: () => void;
}) {
	const [text, setText] = useState("");
	const [refusal, setRefusal] = useState<string | null>(null);
	const [busy, setBusy] = useState(false);
	const [pollOpen, setPollOpen] = useState(false);
	const [stickerOpen, setStickerOpen] = useState(false);
	const [contactOpen, setContactOpen] = useState(false);
	const fileInput = useRef<HTMLInputElement>(null);
	/**
	 * Held so a chosen mention can hand focus back — see {@link MentionRow}'s call — and so a
	 * format action can read and then restore the selection.
	 */
	const input = useRef<HTMLTextAreaElement>(null);
	/**
	 * Where the caret should sit once React has re-rendered the textarea with the text a format
	 * action produced.
	 */
	const pendingSelection = useRef<[number, number] | null>(null);
	/**
	 * The conversation whose text the USER has changed — the typing signal's other half, and
	 * the only thing that tells a keystroke apart from the draft this composer seeds itself
	 * with.
	 *
	 * A ref rather than state because it changes nothing that renders: it is read during the
	 * render the text change already scheduled, and it is written from the three places the
	 * user writes text (the field, a format button, a picked mention) and from nowhere else.
	 * Holding the CID rather than a boolean is what makes switching conversations reset it in
	 * the same render — see {@link composingNow}.
	 */
	const typedIn = useRef<string | null>(null);
	/*
	 * The commit latch, and it is a ref rather than `busy` because `busy` is a render state
	 * and this needs to be true before the next render happens.
	 *
	 * `busy` disables the button and blocks the key handler, but it takes effect when React
	 * flushes; a ref takes effect on the assignment. The difference is one duplicate message.
	 * The compose-time identifier is minted inside `send`, so two overlapping calls mint two
	 * identifiers and the server — which deduplicates on `(sender, client_id)` and has no
	 * other opinion — correctly stores both. Exactly-once protects a *retry* of one intent; it
	 * cannot tell two intents apart, so the double-submit has to be stopped here or not at
	 * all.
	 */
	const committing = useRef(false);

	const body = useMemo(() => normaliseBody(text), [text]);
	const length = useMemo(() => bodyLength(body), [body]);
	const overLong = length > BODY_MAX_CODE_POINTS;
	const submittable = body.trim().length > 0 && !overLong && !busy;

	/*
	 * The caret, restored after a format action rewrote the text.
	 *
	 * No dependency array on purpose. The condition is "a render has happened and a selection
	 * is pending", which is every render — and the alternative, `[text]`, would be a
	 * dependency the body does not read, declared so the effect fires. The body is a null
	 * check on a ref, so running it on every render costs a comparison.
	 */
	useEffect(() => {
		const selection = pendingSelection.current;
		const field = input.current;
		if (!selection || !field) return;
		pendingSelection.current = null;
		// Focus first: a click on a bar button moved it, and a caret set on an unfocused field
		// is a caret nobody can see or type at.
		field.focus();
		field.setSelectionRange(selection[0], selection[1]);
	});

	/**
	 * Apply one style to the current selection.
	 *
	 * It reads the selection off the DOM rather than tracking it in state, because the textarea
	 * is the only thing that knows it: a `selectionchange` listener mirroring it into React
	 * would be a second copy of a fact the field already holds, wrong for one render after
	 * every arrow key.
	 */
	const applyFormat = useCallback(
		(marker: FormatMarker) => {
			const field = input.current;
			if (!field) return;
			const next = toggleMarker(
				text,
				field.selectionStart,
				field.selectionEnd,
				marker,
			);
			pendingSelection.current = [next.start, next.end];
			// Pressing B is the user changing the text, so it counts as composition — see
			// `typedIn` and {@link composingNow}.
			typedIn.current = cid;
			setText(next.text);
		},
		[text, cid],
	);

	/*
	 * Whether the user is typing in this conversation right now, reported to the module that
	 * decides whether an arriving draft may replace what is in the field.
	 *
	 * The field's own two events carry every ordinary case, because `App.tsx` keys the
	 * conversation pane on the cid: switching chats remounts this composer rather than handing
	 * it a new `cid`, so there is no "focused in one conversation, rendering another" state to
	 * reconcile. The cleanup carries the one case the events miss — a composer unmounted while
	 * it still had focus, which fires no blur and would otherwise leave this conversation
	 * permanently "focused" and deaf to its own drafts.
	 */
	useEffect(() => () => composerFocused(null), []);

	useEffect(
		() =>
			onDraftServed((served, next) => {
				if (served === cid && !editing) setText(next);
			}),
		[cid, editing],
	);

	/*
	 * The edit target's body, loaded into the composer once per target — and the DRAFT read
	 * into it the rest of the time, which is this effect's other edge and the composer's seed
	 * on entry. `App.tsx` keys the pane on the cid, so `cid` is fixed for the life of this
	 * component and the seed happens exactly once, on mount.
	 */
	/*
	 * Choosing Reply or Edit is choosing to type, so the field takes focus the moment either
	 * begins. The message's actions now sit behind the `⋯` beside its bubble, and a menu hands
	 * focus back to its own button when it closes; without this the reader picked Reply and
	 * then had to click the composer before a single key would land.
	 */
	useEffect(() => {
		if (replyTo || editing) input.current?.focus();
	}, [replyTo, editing]);

	useEffect(() => {
		if (editing) {
			setText(editing.body);
			return;
		}
		typedIn.current = null;
		let live = true;
		void loadDraft(cid).then((stored) => {
			// `typedIn` again, and it is the same guard one step later.
			if (live && typedIn.current !== cid) setText(stored.text);
		});
		return () => {
			live = false;
		};
	}, [editing, cid]);

	/*
	 * The draft, written back. Not while editing: an edit's body belongs to the message it is
	 * rewriting, and storing it as the conversation's draft would leave it in the composer
	 * after the edit was cancelled — the user's abandoned correction reappearing as a new
	 * message they never wrote.
	 *
	 * And not before the user has changed the text, which is {@link composingNow}'s fact read
	 * by its second reader. The field starts empty and is filled asynchronously — by the stored
	 * draft on mount, by an edit target, by a draft a delta served — and every one of those
	 * arrives after this effect has already run once against `""`.
	 */
	useEffect(() => {
		if (editing || typedIn.current !== cid) return;
		const delay = text.length === 0 ? 0 : DRAFT_DEBOUNCE_MS;
		const timer = setTimeout(() => void saveDraft(cid, text), delay);
		return () => clearTimeout(timer);
	}, [cid, text, editing]);

	/*
	 * The typing signal. The rising and falling edges are this effect's mount and cleanup,
	 * which is the same edge expressed the way the platform expresses it.
	 *
	 * The visibility and focus gate lives inside `watchTyping` and must stay there: it
	 * re-checks on every refresh tick, so a tab backgrounded mid-compose simply stops
	 * refreshing and the receiver's own timeout clears the indicator. Gating here as well would
	 * be a second mechanism for one rule, and it would be the worse one — an effect keyed on
	 * `document.hasFocus()` needs a listener to observe it, and that listener would tear the
	 * whole signal down and restart it on every alt-tab.
	 */
	const composing = composingNow(body, typedIn.current, cid);
	useEffect(() => watchTyping(cid, composing), [cid, composing]);

	const submit = useCallback(async () => {
		if (!submittable || committing.current) return;
		committing.current = true;
		setBusy(true);
		try {
			if (editing) {
				await edit(editing.localId, body);
				onCancelEdit();
			} else {
				await send(cid, body, replyTo?.serverId ?? null);
				onCancelReply();
				// The send transaction clears this user's draft on the server, so the emptying
				// below must not be pushed back as though the user had deleted it. Said before
				// `setText`, because the save it schedules is what consumes it.
				draftSentIn(cid);
			}
			setText("");
		} finally {
			committing.current = false;
			setBusy(false);
		}
	}, [submittable, editing, body, cid, replyTo, onCancelEdit, onCancelReply]);

	/*
	 * The picker. `prepare` never throws for a file it cannot handle — every failure is a value
	 * — so there is no catch here for the refusals, only for a store write that could not
	 * commit.
	 *
	 * There is deliberately no `accept` filter on the input.
	 */
	const pick = useCallback(
		async (file: File) => {
			if (committing.current) return;
			committing.current = true;
			setRefusal(null);
			setBusy(true);
			try {
				// `passthrough: true`: the message composer is its one caller. The status
				// composer keeps `prepare(file)` bare — `ui/status/Compose.tsx:94` — because
				// `PostStory` refuses GIF and the still path is what it has always taken.
				const result = await prepare(file, { passthrough: true });
				if (!result.ok) {
					setRefusal(refusalText(result));
					return;
				}
				await enqueueMedia({
					conversationId: cid,
					senderId: me,
					media: result.media,
					body: body.trim().length > 0 ? body : null,
					parentMessageId: replyTo?.serverId ?? null,
				});
				/*
				 * The wake belongs here rather than inside `enqueueMedia`, and the reason is a
				 * module cycle: the drainer's upload arm imports the media module, so the
				 * media module importing the drainer back would close a loop whose bindings
				 * are undefined at initialisation time.
				 *
				 * Without it the two rows sit `queued` with `attempts: 0` until some unrelated
				 * trigger fires — the user picks a photograph and nothing happens. `send()`
				 * and `react()` wake the drainer from inside `outbox/compose.ts`, which can
				 * import it freely; this is the one enqueue that cannot, so its caller does
				 * it.
				 */
				wake();
				// A media send is a send: the same server-side clear, so the same suppression
				// as the text path above — the caption the user typed is not deleted twice.
				draftSentIn(cid);
				setText("");
				onCancelReply();
			} finally {
				committing.current = false;
				setBusy(false);
			}
		},
		[cid, me, body, replyTo, onCancelReply],
	);

	/*
	 * Location: the browser is asked once, from the tap, and nothing else about a place is ever
	 * fetched.
	 *
	 * No map, no tiles, no reverse geocoding and no third-party request — the same rule
	 * `LocationCard` already keeps when it RENDERS one. A map here would send this reader's
	 * coordinates to somebody's tile server on the way to sending them to the conversation,
	 * which is a disclosure the reader did not agree to and cannot see.
	 *
	 * `getCurrentPosition` and not `watchPosition`: one fix for one message.
	 */
	const shareLocation = useCallback(() => {
		if (committing.current) return;
		setRefusal(null);
		const geolocation = navigator.geolocation;
		if (!geolocation) {
			setRefusal(t("location_refused"));
			return;
		}
		committing.current = true;
		setBusy(true);
		const done = () => {
			committing.current = false;
			setBusy(false);
		};
		geolocation.getCurrentPosition(
			(position) => {
				void (async () => {
					try {
						await send(cid, "", replyTo?.serverId ?? null, {
							kind: "location",
							lat: position.coords.latitude,
							lng: position.coords.longitude,
						});
						// A location answers a reply as readily as a sentence does, so it
						// CARRIES the parent and then clears the banner — the attachment
						// path's shape exactly. Clearing the banner without carrying the
						// parent is the worst of both: the reply is silently discarded and the
						// surface says it was honoured.
						onCancelReply();
					} finally {
						done();
					}
				})();
			},
			() => {
				setRefusal(t("location_refused"));
				done();
			},
			{ enableHighAccuracy: false, maximumAge: 60_000, timeout: 15_000 },
		);
	}, [cid, replyTo, onCancelReply]);

	/**
	 * Send one person's card. The whole profile goes onto the pending row and only the id goes
	 * on the wire — see {@link Structured}. It carries the reply target for {@link
	 * shareLocation}'s reason: a card answers a message as readily as a sentence.
	 */
	const shareContact = useCallback(
		async (user: LocalUser) => {
			if (committing.current) return;
			committing.current = true;
			setBusy(true);
			try {
				await send(cid, "", replyTo?.serverId ?? null, {
					kind: "contact",
					contact: {
						user_id: user.id,
						username: user.username,
						display_name: user.display_name,
						avatar_url: user.avatar_url,
					},
				});
				setContactOpen(false);
				onCancelReply();
			} finally {
				committing.current = false;
				setBusy(false);
			}
		},
		[cid, replyTo, onCancelReply],
	);

	return (
		<div className="composer">
			{/*
			 * The reply preview is STYLED: it stands in for a bubble that is on screen a
			 * moment ago, so it should look like one.
			 */}
			{replyTo && (
				<Banner label={t("replying_to")} onCancel={onCancelReply}>
					{renderFormatted(replyTo.preview)}
				</Banner>
			)}
			{/*
			 * The edit banner is deliberately RAW. It shows the body that is in the textarea
			 * below it, markers and all, and styling one copy of a string the user is editing
			 * in the other would say the message had already changed.
			 */}
			{editing && (
				<Banner label={t("editing_label")} onCancel={onCancelEdit}>
					{editing.body}
				</Banner>
			)}
			{refusal && (
				<p className="composer-refusal" role="status">
					{refusal}
				</p>
			)}

			{stickerOpen && (
				<StickerPanel
					{...(onOpenHelp ? { onOpenHelp } : {})}
					onPick={async (sticker) => {
						if (committing.current) return;
						committing.current = true;
						setBusy(true);
						try {
							await send(cid, "", null, { kind: "sticker", ...sticker });
							setStickerOpen(false);
						} finally {
							committing.current = false;
							setBusy(false);
						}
					}}
				/>
			)}

			{contactOpen && (
				<ContactPanel me={me} onPick={(user) => void shareContact(user)} />
			)}

			{pollOpen && (
				<PollForm
					busy={busy}
					onCancel={() => setPollOpen(false)}
					onCreate={async (question, options, multi) => {
						if (committing.current) return;
						committing.current = true;
						setBusy(true);
						try {
							// A poll answers a reply as a location and a card do: it CARRIES
							// the parent, then clears the banner.
							await send(cid, question, replyTo?.serverId ?? null, {
								kind: "poll",
								options,
								multi,
							});
							setPollOpen(false);
							onCancelReply();
						} finally {
							committing.current = false;
							setBusy(false);
						}
					}}
				/>
			)}

			<MentionRow
				text={text}
				mentionables={mentionables}
				onPick={(username) => {
					// Picking a handle writes into the field, which is composition like any
					// other keystroke — the row is only offered while the user is mid-word.
					typedIn.current = cid;
					setText((current) => insertMention(current, username));
					// The click took focus off the textarea, and a composer the user has to
					// click back into after every mention costs more than the row saves. The
					// caret lands at the end, which is where the inserted trailing space is.
					input.current?.focus();
				}}
			/>

			<FormatBar disabled={busy} onApply={applyFormat} />

			<div className="composer-row">
				{/*
				 * The attach row — five chips and the hidden picker they drive — HIDDEN rather
				 * than disabled inside an unaccepted request. Absent and not inert, on this
				 * client's standing rule for an affordance the reader may not use: a disabled
				 * row would still say "you could attach something here", which is exactly the
				 * invitation a stranger is being kept from making. The file input goes with
				 * them, because there is nothing left to open it.
				 */}
				{attachments && (
					<>
						<button
							type="button"
							className="attach"
							// An edit rewrites a body; it does not swap an attachment, and the
							// edit route carries no attachment field. Offering the picker
							// mid-edit would offer an operation that does not exist.
							disabled={busy || editing !== null}
							onClick={() => fileInput.current?.click()}
							aria-label={t("attach_a_file")}
						>
							+
						</button>
						<button
							type="button"
							className="attach"
							// A poll is not an edit of anything, so the same mid-edit rule
							// applies.
							disabled={busy || editing !== null}
							onClick={() => setPollOpen((open) => !open)}
							aria-label={t("poll_new")}
						>
							▤
						</button>
						<button
							type="button"
							className="attach"
							// A sticker is not an edit of anything either — the same mid-edit
							// rule.
							disabled={busy || editing !== null}
							onClick={() => setStickerOpen((open) => !open)}
							aria-label={t("sticker_new")}
						>
							☺
						</button>
						<button
							type="button"
							className="attach"
							disabled={busy || editing !== null}
							onClick={() => setContactOpen((open) => !open)}
							aria-label={t("attach_contact")}
						>
							👤
						</button>
						<button
							type="button"
							className="attach"
							disabled={busy || editing !== null}
							onClick={shareLocation}
							aria-label={t("attach_location")}
						>
							📍
						</button>
						<input
							ref={fileInput}
							type="file"
							hidden
							onChange={(event) => {
								const file = event.target.files?.[0];
								// Cleared so choosing the SAME file twice fires `change`
								// twice. A picker that silently did nothing the second time
								// would look like a dropped message.
								event.target.value = "";
								if (file) void pick(file);
							}}
						/>
					</>
				)}
				{/*
				 * A plain textarea. The value is sent as text and reaches the DOM as text:
				 * nothing here interprets it, and the one React API that could is banned by a
				 * lint rule and by an assertion.
				 */}
				<textarea
					ref={input}
					className="composer-input"
					value={text}
					rows={1}
					onChange={(event) => {
						// The one place the USER changes the text. The draft seed, the edit
						// target's body and a caret move all reach `text` by other routes and
						// none of them is typing — see {@link composingNow}.
						typedIn.current = cid;
						setText(event.target.value);
					}}
					onFocus={() => composerFocused(cid)}
					onBlur={() => composerFocused(null)}
					onKeyDown={(event) => {
						// The IME check comes first — see this module's header.
						if (event.nativeEvent.isComposing) return;
						const marker = shortcutMarker(event);
						if (marker) {
							// The default has to go: Ctrl+B and Ctrl+I are the browser's own
							// rich-text commands and Ctrl+E opens Chrome's address bar, so a
							// handler that only added behaviour would also trigger theirs.
							event.preventDefault();
							applyFormat(marker);
							return;
						}
						if (event.key !== "Enter" || event.shiftKey) return;
						event.preventDefault();
						void submit();
					}}
					placeholder={
						editing ? t("edit_your_message") : t("message_placeholder")
					}
					aria-label={
						editing ? t("edit_your_message") : t("message_placeholder")
					}
				/>
				<button
					type="button"
					className="send"
					disabled={!submittable}
					onClick={() => void submit()}
				>
					{editing ? t("save") : t("send")}
				</button>
			</div>

			<p className="composer-hint muted">
				{t("composer_hint")}
				{overLong && (
					<span className="composer-over">
						{" · "}
						{t("char_count", { length, max: BODY_MAX_CODE_POINTS })}
					</span>
				)}
			</p>
		</div>
	);
}

/**
 * The reply and edit banners, which differ in one word and one target. The reply's body is a
 * styled node and the edit's is a raw string, so this takes whatever a caller renders.
 */
function Banner({
	label,
	onCancel,
	children,
}: {
	label: string;
	onCancel: () => void;
	children: React.ReactNode;
}) {
	return (
		<div className="composer-banner">
			<span className="muted">{label}</span>
			<span className="banner-body">{children}</span>
			<button
				type="button"
				onClick={onCancel}
				aria-label={t("cancel_x", { label })}
			>
				×
			</button>
		</div>
	);
}

function refusalText(result: Extract<PrepareResult, { ok: false }>): string {
	switch (result.reason) {
		case "too_large":
			return tooLargeText(result.kind);
		case "unsupported":
			return t("refusal_unsupported");
		default:
			return t("refusal_undecodable");
	}
}
