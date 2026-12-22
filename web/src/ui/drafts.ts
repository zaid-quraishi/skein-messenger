import { setDraft } from "../protocol/client";
import type { WireConversation } from "../protocol/wire";
import { db } from "../store/db";
import { id, millis } from "../store/map";

/**
 * The composer's draft, resolved.
 *
 * A browser tab that closes with a half-typed message is the same event as a phone screen
 * leaving the back stack, and the phone persists a draft per conversation
 * (`ConversationRepository.setDraft`, debounced). A client that lost the text on a reload would
 * be the only one in the product that did. So: yes.
 */

/** The namespace. Long enough that a conversation id cannot collide with a cursor key. */
const PREFIX = "draft:";

/** The stamp and the sync bit, in a second `meta` row rather than encoded into the first. */
const SYNC_PREFIX = "draft-sync:";

/** How long the composer sits still before the draft is pushed to the server. */
export const DRAFT_PUSH_MS = 1500;

/** A conversation's draft as this device holds it. */
export interface Draft {
	text: string;
	stamp: string | null;
	synced: boolean;
}

const NO_DRAFT: Draft = { text: "", stamp: null, synced: false };

/**
 * The draft for one conversation.
 *
 * A failed read is an empty composer rather than a thrown render: the store can legitimately
 * be gone underneath this — a revocation in another tab deletes the database — and a draft is
 * not worth a broken screen.
 */
export async function loadDraft(cid: string): Promise<Draft> {
	try {
		const database = await db();
		const text = (await database.get("meta", PREFIX + cid))?.value ?? "";
		const sync = (await database.get("meta", SYNC_PREFIX + cid))?.value;
		return { text, ...decodeSync(sync) };
	} catch {
		return { ...NO_DRAFT };
	}
}

function decodeSync(value: string | undefined): Omit<Draft, "text"> {
	if (!value) return { stamp: null, synced: false };
	try {
		const parsed = JSON.parse(value) as Partial<Draft>;
		return { stamp: parsed.stamp ?? null, synced: parsed.synced === true };
	} catch {
		return { stamp: null, synced: false };
	}
}

/**
 * Both rows, in one transaction.
 *
 * Deleting the text rather than storing `""` keeps the store free of a row per conversation
 * the user once opened, and makes "is there a draft" a question about existence rather than
 * about content. The stamp row outlives the text, though, and that is deliberate: a composer
 * the user emptied has to keep the stamp of the emptying, or the older draft the server is
 * still serving would be "newer than nothing" and reappear on the next delta.
 */
async function write(cid: string, draft: Draft): Promise<void> {
	const database = await db();
	const tx = database.transaction("meta", "readwrite");
	if (draft.text.length === 0) await tx.store.delete(PREFIX + cid);
	else await tx.store.put({ key: PREFIX + cid, value: draft.text });
	if (draft.stamp === null && !draft.synced)
		await tx.store.delete(SYNC_PREFIX + cid);
	else
		await tx.store.put({
			key: SYNC_PREFIX + cid,
			value: JSON.stringify({ stamp: draft.stamp, synced: draft.synced }),
		});
	await tx.done;
}

/**
 * Persist what the user typed, and push it once they stop.
 *
 * A save that changes nothing mints nothing and sends nothing. The composer re-saves the draft
 * it seeded itself with on entry, and re-saves a draft this module applied from a delta; both
 * would otherwise restamp somebody else's newer text as this device's, and the first would do
 * it every time a conversation was merely opened.
 */
export async function saveDraft(cid: string, text: string): Promise<void> {
	// Consumed by the FIRST save after a send whatever that save turns out to be, so a marker
	// can never sit around suppressing a clear the user makes later. It suppresses the push
	// only for the empty save the send's own `setText("")` produces.
	const afterSend = sentIn.delete(cid);
	try {
		const held = await loadDraft(cid);
		if (held.text === text) return;
		const cleared = afterSend && text.length === 0;
		await write(cid, {
			text,
			stamp: new Date().toISOString(),
			// The send cleared the server's copy inside its own transaction, so the server is
			// known to hold none — and this device owes it no request to say so.
			synced: cleared ? false : held.synced,
		});
		if (cleared) cancelPush(cid);
		else schedulePush(cid);
	} catch {
		// See above. A lost draft is a lost draft; it is not an error state.
	}
}

/**
 * The user committed a message in this conversation, and the composer is about to empty.
 *
 * `SendMessage` clears the sender's draft inside the send transaction, on the same participant
 * row, so the client owes NO request here — this only has to stop the composer's own emptying
 * from being read as the user deleting their draft and pushing that deletion back over a clear
 * the server is already making.
 */
export function draftSentIn(cid: string): void {
	sentIn.add(cid);
	cancelPush(cid);
}

const sentIn = new Set<string>();

/*
 * -- the push -------------------------------------------------------------------------
 */

const pushes = new Map<string, ReturnType<typeof setTimeout>>();

function schedulePush(cid: string): void {
	cancelPush(cid);
	pushes.set(
		cid,
		setTimeout(() => {
			pushes.delete(cid);
			void pushDraft(cid);
		}, DRAFT_PUSH_MS),
	);
}

function cancelPush(cid: string): void {
	const timer = pushes.get(cid);
	if (timer === undefined) return;
	clearTimeout(timer);
	pushes.delete(cid);
}

/**
 * One `PUT /conversations/{id}/draft`, carrying what is stored now rather than what was typed
 * when the timer was armed — the two are the same text, and reading it back is what makes the
 * stamp on the wire the stamp that is stored.
 *
 * Nothing retries. A draft is superseded by the next keystroke and re-pushed by it, so a failed
 * push costs one debounce interval; a retry loop here would spend the client-error budget that
 * revokes the device, which is `protocol/client.ts`'s standing rule.
 */
async function pushDraft(cid: string): Promise<void> {
	const held = await loadDraft(cid);
	// No stamp means no draft this device ever wrote — a store wiped by a revocation between
	// the keystroke and the timer, which is precisely the case that must send nothing.
	if (held.stamp === null) return;
	const empty = held.text.length === 0;
	let stored: boolean;
	try {
		stored = await setDraft(cid, empty ? null : held.text, held.stamp);
	} catch {
		return;
	}
	if (!stored) return;
	// Re-read rather than reusing `held`: the user may have typed again while the request was
	// in flight, and the only field this write owns is the bit it just learned.
	const now = await loadDraft(cid);
	// And the bit describes the draft that was PUSHED, not whatever is held now. A keystroke or
	// a send landing inside the request's flight leaves a different draft on the row, and
	// `synced` is a claim about the server's copy: writing it here would say the server holds a
	// sentence it has never been told about — and `applyServedDraft`'s clear arm deletes
	// exactly that on the next delta that serves none. The stamp is the identity of the draft,
	// so an unchanged stamp is what makes this write the one that was earned. `saveDraft`'s
	// deliberate `synced: false` after a send is the same value under attack.
	if (now.stamp !== held.stamp) return;
	if (now.synced === !empty) return;
	await write(cid, { ...now, synced: !empty });
}

/*
 * -- the delta ------------------------------------------------------------------------
 */

/**
 * Apply the drafts a conversation delta served.
 *
 * Called by `sync/engine.ts` after the rows are committed, on `session/runtime.ts`'s precedent
 * for reaching into `ui/` from outside it: the focus rule is a fact about a component and the
 * stamp rule is a fact about this module, and splitting them across two files would leave
 * neither able to state the rule.
 *
 * Errors are swallowed per conversation rather than allowed to abort the delta loop, which
 * would leave the cursor unadvanced and the whole metadata sync stuck on a draft.
 */
export async function applyServedDrafts(
	conversations: readonly WireConversation[],
): Promise<void> {
	for (const wire of conversations) {
		const cid = id(wire.id);
		if (!cid) continue;
		await applyServedDraft(
			cid,
			wire.draft ?? null,
			wire.draft_updated_at ?? null,
		);
	}
}

/** The apply rule for one conversation, and every clause of it is load-bearing. */
export async function applyServedDraft(
	cid: string,
	served: string | null,
	servedAt: string | null,
): Promise<void> {
	try {
		if (focused === cid) return;
		const held = await loadDraft(cid);

		if (served === null) {
			if (!held.synced) return;
			cancelPush(cid);
			// The stamp goes with the text rather than staying behind as a tombstone. A
			// tombstone could only be stamped from THIS device's clock, and one that runs fast
			// would then refuse the phone's next perfectly good draft for as long as the two
			// clocks disagree — a worse failure than the reordered delta it would guard
			// against, which the engine's sequential page loop does not produce.
			await write(cid, { ...NO_DRAFT });
			if (held.text.length > 0) announce(cid, "");
			return;
		}

		const incoming = millis(servedAt);
		// A draft with no stamp cannot be shown to be newer than one that has been stamped,
		// and this is the only honest thing to do with it: leave what is held.
		if (incoming === null) return;
		const local = millis(held.stamp);
		if (local !== null && incoming <= local) return;
		await write(cid, { text: served, stamp: servedAt, synced: true });
		if (held.text !== served) announce(cid, served);
	} catch {
		// The store is gone, or the row would not write. See {@link loadDraft}.
	}
}

/*
 * -- the composer's two facts ---------------------------------------------------------
 */

let focused: string | null = null;

/**
 * Which conversation's composer has focus, or `null`. Reported by `ui/Composer.tsx` from the
 * field's own focus events, because "is the user typing in this right now" is a fact only the
 * field holds — and it is the difference between a draft arriving and a draft deleting a
 * sentence somebody is in the middle of.
 */
export function composerFocused(cid: string | null): void {
	focused = cid;
}

type Served = (cid: string, text: string) => void;

const listeners = new Set<Served>();

/**
 * Fired when a DELTA changed a conversation's stored draft — never for this device's own
 * writes, so a listener that puts the text back in the field cannot echo.
 */
export function onDraftServed(listener: Served): () => void {
	listeners.add(listener);
	return () => {
		listeners.delete(listener);
	};
}

function announce(cid: string, text: string): void {
	for (const listener of listeners) listener(cid, text);
}
