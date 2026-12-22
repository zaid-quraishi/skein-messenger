import { onCallFrame } from "../call";
import * as notify from "../notify";
import * as outbox from "../outbox";
import { ApiErrorException } from "../protocol/client";
import type { SocketEvent } from "../protocol/frames";
import { SkeinSocket, type SocketState } from "../protocol/socket";
import { forgetWatermarks } from "../receipts/watermarks";
import * as db from "../store/db";
import { bump } from "../store/notify";
import * as session from "../store/session";
import {
	applyFrame,
	cancelConversationDeltaRequest,
	forgetPolicyNotice,
	syncOnce,
} from "../sync/engine";
import { forgetViews } from "../ui/status/reel";
import { clearTyping, noteTyping } from "../ui/typing";

/**
 * What a paired session *does*: hold a socket, converge, and die when told to.
 *
 * One instance exists while a session exists. It is started when a pairing is collected or
 * when the application boots holding a credential, and it is stopped exactly once — by {@link
 * endSession} — after which the client is in the unpaired state and nothing here is running.
 */

let socket: SkeinSocket | null = null;
let unlisten: (() => void) | null = null;
let state: SocketState = "disconnected";
const stateListeners = new Set<() => void>();
/** `session.clear()` below notifies this tab too, which asks for a second `endSession()`. */
let ending = false;

export function socketState(): SocketState {
	return state;
}

export function subscribeSocketState(listener: () => void): () => void {
	stateListeners.add(listener);
	return () => {
		stateListeners.delete(listener);
	};
}

function setState(next: SocketState): void {
	state = next;
	for (const listener of stateListeners) listener();
}

/**
 * End the session in this tab and, through the credential, in every other one.
 *
 * Called on a sign-out, on `conn.close`, and on any request refused as unauthenticated. The
 * local store is deleted: a revoked browser must not keep the account's messages readable.
 */
export async function endSession(): Promise<void> {
	if (ending) return;
	ending = true;
	try {
		await endSessionOnce();
	} finally {
		ending = false;
	}
}

async function endSessionOnce(): Promise<void> {
	socket?.disconnect();
	unlisten?.();
	socket = null;
	unlisten = null;
	setState("disconnected");
	/*
	 * Requests already in flight cannot be called back, so everything they could still do is
	 * closed first: `session.end()` makes the request builder drop their responses, the
	 * drainer stops, and `discard()` keeps the store shut until somebody signs in again.
	 */
	session.end();
	outbox.stop();
	await db.discard();
	/*
	 * What this tab holds outside the store is about the account that is leaving too, and each
	 * of these would reach whoever signs in next: receipts suppressed as already sent, a name
	 * still "typing", notifications with message text in the system tray and the permission to
	 * post more, stories never reported as seen, somebody else's policy notice.
	 */
	forgetWatermarks();
	clearTyping();
	notify.forgetPrefs();
	notify.closeAll();
	forgetViews();
	forgetPolicyNotice();
	cancelConversationDeltaRequest();
	// Last: this is what puts every open tab on the pairing screen.
	session.clear();
	bump();
}

let sessionWatcherArmed = false;

/**
 * Another tab signed out: do the same here. The screen changes by itself when the credential
 * goes, but this tab's copy of the store and its in-memory state do not.
 */
function armSessionWatcher(): void {
	if (sessionWatcherArmed) return;
	sessionWatcherArmed = true;
	session.subscribe(() => {
		if (!session.peek()) void endSession();
	});
}

/**
 * Run a sync, ending the session if the credential turns out to be dead. Every sync trigger
 * goes through here so that "the token was revoked" has exactly one consequence.
 */
async function converge(): Promise<void> {
	try {
		await syncOnce();
	} catch (error) {
		if (error instanceof ApiErrorException && error.isUnauthenticated) {
			await endSession();
			return;
		}
		// Anything else — offline, a 5xx, a rate limit — is left alone. Sync runs on edges and
		// the next edge retries it; a catch that scheduled a retry here is exactly the
		// timer-retry `protocol/client.ts` forbids.
	}
}

function onEvent(event: SocketEvent): void {
	if (event.t === "conn.close") {
		void endSession();
		return;
	}
	if (event.t === "typing") {
		noteTyping(event.cid, event.userId, event.on);
		return;
	}
	if (
		event.t === "call.offer" ||
		event.t === "call.answer" ||
		event.t === "call.ice" ||
		event.t === "call.end"
	) {
		onCallFrame(event);
		return;
	}
	/*
	 * The notification decision runs beside the apply rather than inside it.
	 *
	 * Applying a frame is convergence and must not depend on a notification permission, a
	 * device-local preference or a `Notification` constructor that some platforms refuse; and
	 * posting is a device concern that must not be able to fail a store write. So the two are
	 * independent, neither is awaited by the other, and `notify.onMessage` swallows everything.
	 * It filters for `msg.new` itself, which is why this line has no branch.
	 */
	void notify.onMessage(event);
	void applyFrame(event);
}

/**
 * Start the session runtime. Idempotent: calling it twice does not open a second socket, so a
 * re-render or a second tab-visibility edge cannot double-subscribe.
 *
 * Sync runs on edges, never on a timer — the pairing completed, the socket subscribed, the
 * network came back. A polling sync would be a scheduled way to spend the
 * `ThrottleClientErrors` budget on a failure the user cannot see.
 */
export function startSession(): void {
	const current = session.peek();
	if (!current || socket) return;
	armSessionWatcher();

	socket = new SkeinSocket(
		{ userId: current.userId, deviceId: current.deviceId },
		{
			onEvent,
			onState: (next) => {
				setState(next);
				// Subscribed is the edge that matters: it means the socket is live, so
				// anything missed while it was not is now the only gap, and one delta closes
				// it. This is the browser's version of the reconnect-triggered sync.
				if (next === "subscribed") {
					void converge();
					// The queue's own reconnect trigger. It is separate from `converge()` on
					// purpose: convergence pulls what the socket missed, and this pushes what
					// the user wrote while it was gone. A subscribed socket is the strongest
					// evidence the client has that the network is real — stronger than
					// `navigator.onLine`, which reports a link rather than a route.
					outbox.trigger({ type: "SocketSubscribed" });
				}
			},
			// A 401/419 authorising a channel: the credential is dead by the same measure
			// `conn.close` already is, so it runs the same departure.
			onUnauthenticated: () => void endSession(),
		},
	);
	unlisten = socket.listen();
	socket.connect();
	// The drainer owns its own triggers from here (online, visibility, page load, and the one
	// timer armed from the queue's own `next_attempt_at`); this only starts it.
	outbox.start();
	// The cold-start delta. It does not wait for the socket, deliberately: the socket is a
	// best-effort accelerator and convergence must not depend on it.
	void converge();
}
