import { isolateLinks } from "../format/isolate";
import { plain } from "../format/plain";
import { t } from "../i18n";
import type { SocketEvent } from "../protocol/frames";
import * as store from "../store/db";
import { isArchived, isRequest, userName } from "../store/map";
import * as session from "../store/session";
// Closes no cycle: `sync/engine.ts` imports the protocol, the store and the receipts, and
// nothing that reaches back here. See `decideAndPost` for why this module pulls a delta at
// all.
import { conversationDeltaOnce } from "../sync/engine";
import { shouldNotify } from "./decide";

/**
 * One key, so a half-written preference cannot leave "enabled" true with a pause nobody can
 * see. `session.ts`'s rule, one store along.
 */
const KEY = "skein.notify";

export interface NotifyPrefs {
	enabled: boolean;
	/**
	 * Epoch millis, or null. An instant rather than a flag plus a duration, so a pause
	 * survives a reload without a timer and expires by comparison — the phone's own shape.
	 */
	pausedUntil: number | null;
}

const OFF: NotifyPrefs = { enabled: false, pausedUntil: null };

/**
 * Android's three, verbatim, and there is no "until I turn it back on": an unbounded pause is
 * how a user ends up wondering for a week why the browser is quiet.
 */
export const PAUSE_DURATIONS = [
	{ ms: 60 * 60 * 1000, label: "notify_pause_1h" },
	{ ms: 8 * 60 * 60 * 1000, label: "notify_pause_8h" },
	{ ms: 24 * 60 * 60 * 1000, label: "notify_pause_24h" },
] as const;

export function readPrefs(): NotifyPrefs {
	try {
		const raw = globalThis.localStorage?.getItem(KEY);
		if (!raw) return OFF;
		const value = JSON.parse(raw) as Partial<NotifyPrefs>;
		return {
			enabled: value.enabled === true,
			pausedUntil:
				typeof value.pausedUntil === "number" ? value.pausedUntil : null,
		};
	} catch {
		// Storage can be blocked outright, and a hand-edited value can be anything. Falling
		// back to OFF is the safe direction: the failure is a quiet browser, not a browser
		// posting when the reader asked it not to.
		return OFF;
	}
}

export function writePrefs(prefs: NotifyPrefs): void {
	try {
		globalThis.localStorage?.setItem(KEY, JSON.stringify(prefs));
	} catch {
		// See readPrefs. A preference that cannot be persisted is still applied for this
		// page's life, which is better than a switch that refuses to move.
	}
}

/**
 * Forget this browser's notification preference — part of ending a session, not a convenience
 * (`session/runtime.ts`'s `endSession`).
 */
export function forgetPrefs(): void {
	try {
		globalThis.localStorage?.removeItem(KEY);
	} catch {
		// See readPrefs. Storage that refuses to be written also refuses to be cleared, and a
		// browser that cannot persist the preference had nothing to inherit in the first
		// place.
	}
}

/**
 * Whether this browser can post at all. `Notification` is absent in a test environment and in
 * some embedded webviews, and every path below asks this before touching it.
 */
export function supported(): boolean {
	return typeof Notification !== "undefined";
}

export function permission(): NotificationPermission | "unsupported" {
	return supported() ? Notification.permission : "unsupported";
}

/**
 * Ask, once, from the toggle.
 *
 * Answers the permission the browser ended up holding rather than a boolean, because the page
 * renders three different things for the three outcomes — and `denied` in particular is not a
 * failure to retry but a state to explain, since script cannot ask again.
 */
export async function requestPermission(): Promise<
	NotificationPermission | "unsupported"
> {
	if (!supported()) return "unsupported";
	if (Notification.permission !== "default") return Notification.permission;
	try {
		return await Notification.requestPermission();
	} catch {
		// Some browsers reject rather than resolve when the request is not user-activated.
		return Notification.permission;
	}
}

/**
 * What the app shell knows and this module does not: which conversation is open, and how to
 * open one.
 *
 * Registered rather than imported, because the alternative is this module holding a reference
 * to React state and the app importing a notifier — a cycle in both directions for two values.
 * `App.tsx` sets it in one effect whenever the pane changes.
 */
let openCid: string | null = null;
let opener: ((cid: string) => void) | null = null;

export function configure(params: {
	openCid: string | null;
	onOpen: (cid: string) => void;
}): void {
	openCid = params.openCid;
	opener = params.onOpen;
}

/**
 * A `msg.new` frame reached this device — decide, and post if the decision says so.
 *
 * Called from `session/runtime.ts` beside `applyFrame` rather than from inside it: applying a
 * frame is convergence and must not depend on a notification permission, and posting is a
 * device concern that must not be able to fail a store write. The two run independently for
 * that reason, and this one swallows everything.
 */
export async function onMessage(event: SocketEvent): Promise<void> {
	try {
		await decideAndPost(event);
	} catch {
		// Nothing to recover and nothing to report: the message is already stored and counted
		// by the apply that ran beside this, and a notification is the one thing on this path
		// whose absence costs the reader nothing durable.
	}
}

async function decideAndPost(event: SocketEvent): Promise<void> {
	if (event.t !== "msg.new") return;
	if (permission() !== "granted") return;
	const prefs = readPrefs();
	if (!prefs.enabled) return;
	const me = session.peek()?.userId;
	if (!me) return;

	/*
	 * This browser does not decide from a row it does not hold.
	 *
	 * The rule that governs here is the request gate, and it is state on the conversation — so
	 * an absent row is not a fact about the message, it is this client not knowing yet.
	 */
	let conversation = await store.conversation(event.cid);
	if (!conversation) {
		await conversationDeltaOnce().catch(() => undefined);
		conversation = await store.conversation(event.cid);
		if (!conversation) return;
	}

	const decided = shouldNotify(event, {
		pausedUntil: prefs.pausedUntil,
		// The one row the frame names. See `decide.ts` for why the state's shape is a map even
		// though the shell only ever knows one entry of it.
		muted: new Map([[event.cid, conversation.muted_until ?? null]]),
		/* The same one row, asked the other question. */
		requests: new Set(isRequest(conversation) ? [event.cid] : []),
		// The same one row, asked whether the reader archived it.
		archived: new Set(isArchived(conversation) ? [event.cid] : []),
		openCid,
		visible: globalThis.document?.visibilityState === "visible",
		me,
		now: Date.now(),
	});
	if (!decided) return;

	/*
	 * One user row, not the table. `ChatList` reads every user because it draws every
	 * conversation; this draws one line about one message, and a full `getAll` per arriving
	 * message would be a table scan on the socket's own path.
	 *
	 * That is also why `titleOf` is not reused here even though it is exported. It takes the
	 * whole user map, and — more importantly — importing `ui/ChatList` from a module that
	 * `session/runtime.ts` imports would close a cycle through `ui/hooks.ts`, which imports
	 * `endSession` back out of the runtime. The DM half of its rule is one line when the sender
	 * is already in hand, and a group's title is a field.
	 */
	const senderId = event.message.sender_id;
	const sender = senderId ? await store.user(String(senderId)) : undefined;
	const senderName = userName(sender, t("someone_fallback"));
	/*
	 * A DM is titled by the person and a group by the room, which is what a reader recognises
	 * first in each case — and in a DM the conversation's own title IS the sender, so naming
	 * them twice would be the notification stuttering.
	 *
	 * A bodyless message is named by its kind rather than posted blank, exactly as the reply
	 * quote and the pin bar name theirs: a notification saying nothing is worse than one saying
	 * "Attachment".
	 */
	/*
	 * Stripped, never styled. A desktop notification is a plain string the OS draws — there is
	 * no run list to hand it — so a body carrying `bold` must arrive as `bold`, exactly as the
	 * chat-list preview beside it does. `plain()` and not a regex, for the reason that module
	 * states: the asterisk in `2*3` is text. Each link then sits inside U+2066 … U+2069: the OS
	 * draws this string too, and a sender's U+202E before a link read `https://bank.com/…` in
	 * it.
	 */
	const text = event.message.body
		? isolateLinks(plain(event.message.body))
		: t("attachment_fallback");
	// Two `post` calls rather than two ternaries over one, so the branch chooses the whole
	// shape — the title AND whether the sender is prefixed — in one place.
	if (conversation.type === "dm") {
		post(senderName, text, event.cid);
		return;
	}
	post(
		conversation.title ?? t("group_fallback"),
		`${senderName}: ${text}`,
		event.cid,
	);
}

/** Every `Notification` this tab has posted and not yet closed. */
const posted = new Set<Notification>();

function post(title: string, body: string, cid: string): void {
	try {
		/*
		 * `tag` is the conversation, so a burst from one room REPLACES rather than stacks —
		 * the browser's own coalescing, and the behaviour a reader expects from every other
		 * messenger. It is also why nothing here counts: the notification says a message
		 * arrived, and the unread count on the row says how many.
		 */
		const notification = new Notification(title, { body, tag: cid });
		posted.add(notification);
		notification.onclick = () => {
			// Focus first: opening a conversation in a window the user cannot see is the same
			// as doing nothing. `window.focus()` is permitted from a notification's activation
			// even though it is blocked from ordinary script.
			globalThis.focus?.();
			notification.close();
			opener?.(cid);
		};
	} catch {
		// Constructing a Notification throws on platforms that require a service worker for
		// them (Android Chrome, chiefly). There is nothing to recover: this is a device that
		// cannot post, and the message is already stored and counted.
	}
}

/**
 * Close every notification this tab has posted. Called from `endSession()` beside {@link
 * forgetPrefs}: the preference and the notifications it produced leave together, because a
 * departure that forgot only the setting would still leave the last few messages legible in
 * the notification centre on a machine the reader may be handing over.
 *
 * The set is cleared unconditionally rather than pruned by a `close` event — closing an
 * already-dismissed `Notification` is specified as a harmless no-op, and this tab shows few
 * enough notifications in one session that holding stale references between sign-outs costs
 * nothing worth a second listener to avoid.
 */
export function closeAll(): void {
	for (const notification of posted) notification.close();
	posted.clear();
}
