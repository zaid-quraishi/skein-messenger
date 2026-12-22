import * as api from "../protocol/client";
import type { SocketEvent } from "../protocol/frames";
import type { SyncCursor } from "../protocol/wire";
import * as receipts from "../receipts/watermarks";
import * as store from "../store/db";
import { id } from "../store/map";
import { bump } from "../store/notify";
import { applyServedDrafts } from "../ui/drafts";

/**
 * Catching up with the server.
 *
 * 1. The next cursor is the `last_rev` the server reports, never a count of what arrived:
 *    revisions have gaps.
 * 2. Applying a batch is an upsert by message identity, so a repeated batch changes nothing.
 * 3. The cursor is committed together with the rows. A tab that dies midway repeats a page and
 *    never skips one.
 * 4. A conversation seen for the first time gets one page; the rest is fetched on scroll.
 *
 * A live frame is a shortcut for something the next delta would have brought anyway, so losing
 * every frame costs time and not data. Nothing here retries on a timer: a failed pull waits for
 * the next edge, such as a reconnect.
 */

/** Conversations per request, and messages per conversation: about 4,000 rows at worst. */
const STALE_BATCH = 20;
const SYNC_LIMIT = 200;

/**
 * Loop guards. Every non-empty batch strictly advances the cursor, so the loop terminates on
 * its own; these bound the pathological case where a server never stops saying `has_more`,
 * which would otherwise be an unbounded request loop against the rate limiter.
 */
const MAX_PAGES = 200;
const MAX_PASSES = 50;

/**
 * The reconnect order is not negotiable: metadata delta FIRST, then messages.
 *
 * Running `/sync` first means a conversation the client was added to while offline has no
 * cursor and no local row to render into. Both halves are non-fatal to each other — a failed
 * metadata delta must not stop the message delta — but neither is swallowed silently, which is
 * what made an always-failing sync indistinguishable from a sync that ran and found nothing on
 * the Android client.
 */
export async function syncOnce(): Promise<void> {
	const errors: unknown[] = [];
	try {
		// Through the single-flight, never beside it: a delta run commits its rows and cursor
		// with no staleness check, so a second run in flight — a `conv.changed` pull, say —
		// could commit an OLDER answer last and put a pin, a mute, an archive or a mark back
		// the way it was.
		await conversationDeltaOnce();
	} catch (error) {
		errors.push(error);
	}
	try {
		await messageDelta();
	} catch (error) {
		errors.push(error);
	}
	bump();
	// Surfaced rather than swallowed: the caller decides whether a 401 ends the session.
	// Rethrowing the first is enough — they share a cause far more often than not.
	if (errors.length > 0) throw errors[0];
}

/**
 * The one-time policy-change notice, read by `ui/PolicyNotice.tsx` through
 * `useSyncExternalStore`. `null` while nothing is shown.
 *
 * [conversationDelta] owns it: a page naming `policy_version` sets it and a page without the
 * key clears it, because the server names the version on every page for as long as the account
 * owes it — so absence means another device recorded, or nothing is owed. The one exception: a
 * page naming the version this tab has already posted leaves the notice as it is, so a delta
 * that raced the post cannot bring back a closed notice. `SyncEngine.kt` holds the same rule.
 */
let policyVersion: number | null = null;

/**
 * The version this tab has posted, so a re-render, a second key or a remount never posts it
 * twice. Per session, like the notice: [forgetPolicyNotice] drops both.
 */
let policyPosted: number | null = null;

export function getPolicyVersion(): number | null {
	return policyVersion;
}

/**
 * The reader used the page while the notice was on screen — the "continued use" the policy
 * page calls agreement — so agreement to the shown version is recorded, once, in the
 * background. `ui/PolicyNotice.tsx` decides what counts as use and whether the notice was
 * actually visible; this owns "once".
 *
 * A failed post forgets it was posted AND hides the notice: the account still owes, the next
 * delta naming the version shows it again, and the next use after that posts again. Hiding it
 * is what keeps a failing server from being asked on every key the reader types.
 */
export function policyUsed(): void {
	const version = policyVersion;
	if (version === null || version === policyPosted) return;
	policyPosted = version;
	api.recordConsent(version).catch(() => {
		if (policyPosted !== version) return;
		policyPosted = null;
		if (policyVersion === version) {
			policyVersion = null;
			bump();
		}
	});
}

/**
 * `ui/PolicyNotice.tsx`'s close button: hides it. The close is itself a use, and the
 * component's listener has already recorded it by the time this runs.
 */
export function dismissPolicyNotice(): void {
	policyVersion = null;
	bump();
}

/**
 * `session/runtime.ts`'s `endSessionOnce`: the notice and what was posted belong to the
 * session, and the next account to pair in this tab must not inherit either.
 */
export function forgetPolicyNotice(): void {
	policyVersion = null;
	policyPosted = null;
	bump();
}

/**
 * Step 1: conversation and participant metadata, from `GET /conversations?since=` and never
 * from `/sync` — one durable source per fact.
 */
export async function conversationDelta(): Promise<void> {
	let since = await store.meta(store.CONVERSATIONS_SINCE);
	for (let page = 0; page < MAX_PAGES; page += 1) {
		const response = await api.conversationDelta(since);
		await store.applyConversationDelta({
			conversations: response.conversations ?? [],
			users: response.users ?? [],
			removed: (response.removed ?? [])
				.map((value) => id(value) ?? "")
				.filter(Boolean),
			nextSince: response.next_since ?? null,
			/*
			 * Passed through UNDEFAULTED, and that is the whole of the rule. `?? []` here would
			 * turn a server that does not send the key into a server that says the reader has
			 * no folders, and the store would clear a strip the phone had just filled. The
			 * store reads absent as "leave it alone" and `[]` as "there are none", which it can
			 * only do if the difference survives this call.
			 */
			folders: response.folders,
		});
		const owed = response.policy_version ?? null;
		if (owed !== policyVersion && (owed === null || owed !== policyPosted)) {
			policyVersion = owed;
			bump();
		}
		/*
		 * The reader's own draft, applied after the rows are committed and outside their
		 * transaction.
		 *
		 * It is not part of `mergeConversation` and not a field on the local conversation row,
		 * because it is not a cache of server truth: whether a served draft may land depends on
		 * a stamp comparison and on whether the composer has focus, which is a rule about the
		 * user's unsent words rather than about a metadata row. `ui/drafts.ts` owns that rule
		 * whole — `session/runtime.ts`'s precedent for reaching into `ui/` — and swallows its
		 * own failures, so a draft can never leave this cursor unadvanced.
		 */
		await applyServedDrafts(response.conversations ?? []);
		since = response.next_since ?? null;
		if (!since || !response.has_more) break;
	}
}

/** The delta in flight, or null. Module state, because the point is to be shared. */
let inFlightConversationDelta: Promise<void> | null = null;

/**
 * The single trailing run promised to everyone who asked while [inFlightConversationDelta] was
 * already out, or null. One for all of them, however many arrive.
 */
let queuedConversationDelta: Promise<void> | null = null;

/**
 * {@link conversationDelta}, one at a time. Everything on the live path goes through here.
 *
 * A caller who arrives while a pull is out gets a second pull and not the first one's promise:
 * the first was asked before the thing this caller wants to know had happened. However many
 * arrive, they share that one second pull.
 */
export function conversationDeltaOnce(): Promise<void> {
	if (inFlightConversationDelta) {
		if (!queuedConversationDelta) {
			queuedConversationDelta = inFlightConversationDelta
				.catch(() => undefined)
				.then(() => {
					queuedConversationDelta = null;
					return conversationDeltaOnce();
				});
		}
		return queuedConversationDelta;
	}
	const running = conversationDelta().finally(() => {
		inFlightConversationDelta = null;
	});
	inFlightConversationDelta = running;
	return running;
}

/** The jittered pull waiting to fire, or null. */
let jitteredDelta: ReturnType<typeof setTimeout> | null = null;

/**
 * "Pull the conversation delta soon": after a random wait of up to a second, through
 * [conversationDeltaOnce].
 */
export function requestConversationDelta(): void {
	if (jitteredDelta !== null) return;
	jitteredDelta = setTimeout(() => {
		jitteredDelta = null;
		void conversationDeltaOnce().then(bump, () => undefined);
	}, Math.random() * 1000);
}

/**
 * `session/runtime.ts`'s `endSessionOnce`: a pull still waiting out its jitter belongs to the
 * session that asked for it, and firing after sign-out would reopen the store just wiped.
 */
export function cancelConversationDeltaRequest(): void {
	if (jitteredDelta !== null) clearTimeout(jitteredDelta);
	jitteredDelta = null;
}

/** Step 2: the message delta loop. */
export async function messageDelta(): Promise<void> {
	for (let pass = 0; pass < MAX_PASSES; pass += 1) {
		const stale = await store.staleCursors(STALE_BATCH);
		if (stale.length === 0) return;

		const cursors: SyncCursor[] = stale.map((row) => ({
			cid: row.id,
			since_rev: row.last_synced_rev,
		}));
		const response = await api.sync(cursors, SYNC_LIMIT);

		// Conversations the user does not participate in: reconciled locally rather than
		// retried in a loop.
		await store.dropConversations(
			(response.dropped ?? []).map((v) => id(v) ?? "").filter(Boolean),
		);

		let progressed = false;
		for (const batch of response.batches ?? []) {
			const cid = id(batch.cid);
			if (!cid) continue;
			const messages = batch.messages ?? [];
			const lastRev = batch.last_rev ?? 0;

			if (messages.length === 0) {
				// An empty batch is terminal: `last_rev` equals the conversation's current
				// revision, `has_more` is false, and the cursor is left unchanged. Not an
				// error and not a reason to re-request.
				await repairIfCursorAhead(cid, lastRev);
				continue;
			}

			const before = stale.find((row) => row.id === cid);
			const firstSight = (before?.last_synced_rev ?? 0) === 0;

			await store.applyBatch({
				cid,
				messages,
				lastRev,
				lastSeq: batch.last_seq ?? 0,
				hasMore: batch.has_more ?? false,
			});
			progressed = true;

			// First sight fetches no further page. The conversation is left marked partially
			// synced and its remainder is fetched on scroll, so a client added to a 900-message
			// group while offline renders immediately instead of draining five requests before
			// it shows anything. A conversation that is merely behind — a non-zero cursor —
			// drains its own `has_more` loop here, because catching up is not first sight.
			if (!firstSight && batch.has_more)
				await drainConversation(cid, MAX_PAGES);

			void receipts.advanceDelivered(cid);
		}

		if ((response.deferred ?? []).length > 0) progressed = true;
		if (!progressed) return;
	}
}

/**
 * Drain a conversation's remainder — the per-conversation `has_more` loop, and the entry point
 * the conversation view calls when the user scrolls.
 *
 * @param pages how many further requests to make. The scroll path passes 1, so the user's
 *  scroll buys one page rather than an unbounded catch-up they did not ask for.
 * @returns whether anything was applied, so a scroll handler can stop asking.
 */
export async function drainConversation(
	cid: string,
	pages: number,
): Promise<boolean> {
	let applied = false;
	for (let page = 0; page < pages; page += 1) {
		const row = await store.conversation(cid);
		// Every exit from this loop is a `break` rather than a `return`, so that the one
		// watermark advance below is reached from all of them. A page that applied rows and
		// then stopped for any reason has still made the claim true.
		if (!row) break;
		const response = await api.sync(
			[{ cid, since_rev: row.last_synced_rev }],
			SYNC_LIMIT,
		);
		const batch = (response.batches ?? []).find((b) => id(b.cid) === cid);
		const messages = batch?.messages ?? [];
		if (!batch || messages.length === 0) {
			if (batch) await repairIfCursorAhead(cid, batch.last_rev ?? 0);
			break;
		}
		await store.applyBatch({
			cid,
			messages,
			lastRev: batch.last_rev ?? 0,
			lastSeq: batch.last_seq ?? 0,
			hasMore: batch.has_more ?? false,
		});
		applied = true;
		bump();
		if (!batch.has_more) break;
	}
	// The same advance as `messageDelta`'s, at Android's other call site: this is also the
	// entry point the socket-triggered and scroll-triggered catch-ups run through, and a
	// conversation whose rows were just committed has the same claim to make. Scrolling
	// backwards posts nothing, because older rows do not move the highest held `seq`.
	if (applied) void receipts.advanceDelivered(cid);
	return applied;
}

/**
 * Cursor-ahead-of-server repair: an empty batch whose `last_rev` is below the local cursor
 * means the local cursor is corrupt or the server was restored from a backup. Clamp down and
 * re-fetch above it rather than trusting local state — the alternative is a conversation that
 * reports itself current forever while missing everything above the server's real head.
 */
async function repairIfCursorAhead(
	cid: string,
	serverRev: number,
): Promise<void> {
	const row = await store.conversation(cid);
	if (!row || serverRev >= row.last_synced_rev) return;
	await store.applyBatch({
		cid,
		messages: [],
		lastRev: serverRev,
		lastSeq: row.last_seq,
		hasMore: false,
	});
}

/**
 * Live frames, applied to the same store the sync loop writes, through the same writer, so a
 * frame and a batch cannot disagree about how a message is merged.
 *
 * `conn.close` is deliberately absent from this switch: it is not a store mutation, it is the
 * end of the session, and it is handled where sessions are ended.
 */
export async function applyFrame(event: SocketEvent): Promise<void> {
	switch (event.t) {
		case "msg.new": {
			const { firstSight, unanswered } = await store.putLiveMessage(
				event.cid,
				event.message,
			);
			if (unanswered) requestConversationDelta();
			if (firstSight) void conversationDeltaOnce().then(bump, () => undefined);
			/*
			 * The delivered watermark, after an applied `msg.new`. The row is committed, so
			 * this device holds it, and *delivered* asserts exactly that — which is why the
			 * advance is not gated on the tab being visible or focused: a backgrounded tab
			 * that received the frame does hold the message, and withholding the advance would
			 * leave a correspondent's single tick stuck for as long as the tab sat behind
			 * something.
			 *
			 * Deliberately stronger than the phone, and recorded because it is a divergence
			 * rather than a port.
			 */
			void receipts.advanceDelivered(event.cid);
			break;
		}

		case "msg.edit":
			await store.patchMessage(event.messageId, event.rev, (row) => ({
				...row,
				rev: event.rev,
				body: event.body ?? row.body,
				edited_at: event.editedAt ? Date.parse(event.editedAt) : row.edited_at,
			}));
			break;

		case "msg.delete":
			// A tombstone drops the attachment, the reactions and the preview with the body,
			// which is the server's own shape for a deleted row: it emits none of them.
			await store.patchMessage(event.messageId, event.rev, (row) => ({
				...row,
				rev: event.rev,
				body: null,
				attachment: null,
				reactions: [],
				link_preview: null,
				deleted_at: event.deletedAt ? Date.parse(event.deletedAt) : Date.now(),
			}));
			break;

		case "reaction.update":
			// The list is authoritative and full, never a delta: whatever arrives replaces
			// what is held, which is what makes a clear converge with no special case.
			await store.patchMessage(event.messageId, event.rev, (row) => ({
				...row,
				rev: event.rev,
				reactions: event.reactions,
			}));
			break;

		case "poll.update":
			// The whole tally, never a delta — the reaction frame's rule one sibling along,
			// and the same rev-gated patch, so a frame arriving out of order behind a newer
			// sync cannot roll a displayed tally backwards.
			await store.patchMessage(event.messageId, event.rev, (row) => ({
				...row,
				rev: event.rev,
				poll: event.poll,
			}));
			break;

		case "pin.update":
			// The whole pin, never a delta — the poll frame's rule, through the poll frame's
			// patch. `patchMessage` is already revision-gated, so the reordered-socket case
			// needs nothing new here: a frame arriving behind newer state is dropped by the
			// same comparison that drops a stale tally, in both directions — a late unpin
			// cannot clear a pin made after it, and a late pin cannot resurrect a cleared one.
			await store.patchMessage(event.messageId, event.rev, (row) => ({
				...row,
				rev: event.rev,
				pinned: event.pinned,
			}));
			break;

		case "read.update":
			await store.applyWatermark(
				event.cid,
				event.userId,
				event.seq,
				event.at,
				"read",
			);
			break;

		case "delivered.update":
			await store.applyWatermark(
				event.cid,
				event.userId,
				event.seq,
				event.at,
				"delivered",
			);
			break;

		case "ticks.update":
			await store.applyTicks(event.cid, event.readSeq, event.deliveredSeq);
			break;

		case "conv.changed":
			requestConversationDelta();
			return;

		// Typing is presentation state with a fifteen-second life, not store state. It is held
		// in memory by `typing.ts` and deliberately never written here: persisting it would
		// survive a reload and pin `typing…` on a peer who closed their laptop.
		case "typing":
		case "conn.close":
			return;
	}
	bump();
}
