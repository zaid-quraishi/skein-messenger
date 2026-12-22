import * as api from "../protocol/client";
import * as store from "../store/db";
import { bump } from "../store/notify";
import * as session from "../store/session";

/*
 * In-memory, per conversation, and recorded on the attempt rather than on success.
 *
 * Recording on the attempt is what keeps a failing advance from being re-posted by every
 * subsequent trigger: a 404 or a 422 re-fired on each scroll would be a client-error loop, and
 * sixty of those inside a minute is `ThrottleClientErrors`' revocation threshold. Recovery is
 * by recomputation and never by retry — the next higher `seq` posts, and a coarse presence
 * edge clears the read record so a resume re-asserts (see `watchRead`).
 *
 * Lost with the tab, which is correct: a reload re-asserts once and the server no-ops it.
 */
const postedRead = new Map<string, number>();
const postedDelivered = new Map<string, number>();

/**
 * Dropped with the session. The store is wiped on revocation, so a record surviving it would
 * suppress the first advance of a re-paired session against `seq` values identical to the ones
 * it had already recorded.
 */
export function forgetWatermarks(): void {
	postedRead.clear();
	postedDelivered.clear();
}

/**
 * The read-presence predicate: all three, and the third is the one a naive port drops.
 *
 * The phone's trigger is "on resume and when the newest message becomes visible". The browser's
 * equivalent needs a conjunct the phone gets for free, because an Android screen that is not
 * resumed is not composed at all, while a browser tab sitting behind another application is
 * still rendering, still receiving frames, and still perfectly able to post.
 */
export function isReading(
	visible: boolean,
	focused: boolean,
	newestRendered: boolean,
): boolean {
	return visible && focused && newestRendered;
}

/**
 * The highest `seq` this device holds for a conversation — Android's `messages.maxSeq(cid)`,
 * which is what both watermarks are computed from.
 *
 * Deliberately not the conversation row's `last_seq`: that is the server's head, and claiming
 * it would assert delivery of messages this device has not fetched. Both watermarks assert what
 * is held.
 */
async function maxHeldSeq(cid: string): Promise<number> {
	const database = await store.db();
	const range = IDBKeyRange.bound(
		[cid, 0, 0],
		[cid, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER],
	);
	let cursor = await database
		.transaction("messages")
		.store.index("by_conversation_ord")
		.openCursor(range, "prev");
	while (cursor) {
		const { seq } = cursor.value;
		if (seq !== null) return seq;
		cursor = await cursor.continue();
	}
	return 0;
}

/**
 * Advance the read watermark for one conversation.
 *
 * Bulk: one advance carrying one instant for however many messages it covers, which `sync`
 * requires in as many words — "viewing many unread messages at once must produce a single
 * watermark advance carrying a single timestamp", and "must NOT be worked around by stamping
 * messages individually".
 *
 * The caller owns the presence gate; this is the effect. {@link watchRead} composes the two and
 * is what a view should use.
 */
export async function advanceRead(cid: string): Promise<void> {
	try {
		const seq = await maxHeldSeq(cid);
		if (seq <= 0) return;
		const me = session.peek()?.userId;
		const local = me
			? await store.readLocally(cid, me, seq, Date.now())
			: { marked: false, moved: false };
		if (local.marked || local.moved) bump();
		if (seq <= (postedRead.get(cid) ?? 0) && !local.marked) return;
		postedRead.set(cid, seq);
		await api.advanceRead(cid, seq);
	} catch {}
}

/**
 * The row menu's Mark as read — the one read post a person asks for by name, and so the one
 * that is NOT swallowed.
 *
 * Everything else in this module is fire-and-forget because nothing is waiting on it. This has
 * a caller that is: `ui/chat/perChat.ts` has already cleared the badge and the dot, and must
 * put them back if the server refuses. It lives here rather than there because the read route
 * has one home (`test/discipline.test.ts`), and a second module posting reads is how a second
 * policy for them starts.
 */
export function markRead(cid: string, seq: number): Promise<void> {
	return api.advanceRead(cid, seq);
}

/**
 * Advance the delivered watermark for one conversation.
 *
 * Not gated on visibility or focus, and the asymmetry with {@link advanceRead} is the point.
 * The two watermarks assert different things. Delivered asserts that at least one of the user's
 * devices holds the message — and a backgrounded tab that received the frame does hold it, so
 * withholding the advance would make the claim false in the safe direction and would leave a
 * correspondent's single tick stuck for as long as the tab sat behind something. Read asserts
 * that a person looked. Gating the one and not the other is the distinction between the two
 * facts, not an inconsistency between two code paths.
 */
export async function advanceDelivered(cid: string): Promise<void> {
	try {
		const seq = await maxHeldSeq(cid);
		// Nothing held is nothing to assert, and zero is never posted: the server would clamp
		// it into a no-op, and a request whose only outcome can be a no-op is still a request.
		if (seq <= 0 || seq <= (postedDelivered.get(cid) ?? 0)) return;
		postedDelivered.set(cid, seq);
		await api.advanceDelivered(cid, seq);
	} catch {}
}

/**
 * Watch one conversation's read presence and advance when all three conjuncts hold — the wiring
 * a conversation view should use.
 *
 * This module owns the two document-level triggers, because they are facts about the browser
 * rather than about the view: `visibilitychange` and `focus`. The third trigger is the
 * caller's, and it is the one this module cannot observe — the rendered range changed. Call
 * this from an effect whose dependencies include the virtualiser's rendered range and the
 * newest message, so that a message arriving while the user sits at the end of a conversation
 * re-evaluates.
 */
export function watchRead(cid: string, newestRendered: boolean): () => void {
	const evaluate = (): void => {
		if (
			isReading(
				document.visibilityState === "visible",
				document.hasFocus(),
				newestRendered,
			)
		)
			void advanceRead(cid);
	};

	/*
	 * A presence edge is the browser's *"on resume"*, and clearing the record is what makes it
	 * a re-assertion rather than a no-op: a resume re-posts the current watermark even when it
	 * has not moved, which is how an advance lost to a network flap is recovered. That is the
	 * recomputation half of "self-healing by recomputation", and it is bounded — a person can
	 * only focus a window so many times, and the server treats a repeat at or below the
	 * current watermark as a no-op that stamps nothing.
	 */
	const onPresenceEdge = (): void => {
		postedRead.delete(cid);
		evaluate();
	};

	document.addEventListener("visibilitychange", onPresenceEdge);
	window.addEventListener("focus", onPresenceEdge);
	evaluate();

	return () => {
		document.removeEventListener("visibilitychange", onPresenceEdge);
		window.removeEventListener("focus", onPresenceEdge);
	};
}
