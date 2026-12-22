import type { Key } from "../../i18n";
import * as api from "../../protocol/client";
import * as receipts from "../../receipts/watermarks";
import * as store from "../../store/db";
import {
	FAR_FUTURE,
	isMarkedUnread,
	type LocalConversation,
} from "../../store/map";
import { bump } from "../../store/notify";

type Patch = Parameters<typeof store.patchConversation>[1];

function direct(
	cid: string,
	next: Patch,
	previous: Patch,
	call: () => Promise<void>,
): Promise<boolean> {
	return optimistic(
		() => store.patchConversation(cid, next),
		() => store.patchConversation(cid, previous),
		call,
	);
}

/**
 * {@link direct}'s shape for a write that is not one patch of plain fields — "Mark as read"
 * moves the reader's own participant record, and its undo has to put that record back.
 */
async function optimistic(
	apply: () => Promise<unknown>,
	undo: () => Promise<void>,
	call: () => Promise<void>,
): Promise<boolean> {
	await apply();
	bump();
	try {
		await call();
		return true;
	} catch {
		// Terminal for this write, whatever the status: nothing here retries (a settings page
		// that retried on a timer is how this client spends the budget that revokes its own
		// device), and the row goes back to the state the server actually holds.
		await undo();
		bump();
		return false;
	}
}

export function setPinned(
	row: LocalConversation,
	pinned: boolean,
): Promise<boolean> {
	return direct(row.id, { pinned }, { pinned: row.pinned }, () =>
		api.setPinned(row.id, pinned),
	);
}

export type MuteChoice = "8h" | "1w" | "always";

/** The three in the order both clients offer them, with the words for each. */
export const MUTE_CHOICES: readonly { choice: MuteChoice; label: Key }[] = [
	{ choice: "8h", label: "mute_8_hours" },
	{ choice: "1w", label: "mute_1_week" },
	{ choice: "always", label: "mute_always" },
];

const HOUR = 60 * 60 * 1000;

/**
 * The instant a mute chosen at `now` ends. Always is {@link FAR_FUTURE}, Android's sentinel to
 * the millisecond, so a chat muted for ever on either client reports one end date on both. One
 * function for the row menu and the info page, so the two cannot disagree about a week.
 */
export function muteUntil(choice: MuteChoice, now: number): number {
	switch (choice) {
		case "8h":
			return now + 8 * HOUR;
		case "1w":
			return now + 7 * 24 * HOUR;
		case "always":
			return FAR_FUTURE;
	}
}

/**
 * Mute until an instant, or unmute with null.
 *
 * The server's column is an instant and it always was, so a timed mute needs nothing new on
 * the wire; `isMuted` already compares against the clock, so it expires here by arithmetic
 * with nothing to clear it.
 */
export function setMuted(
	row: LocalConversation,
	until: number | null,
): Promise<boolean> {
	return direct(
		row.id,
		{ muted_until: until },
		{ muted_until: row.muted_until },
		() =>
			api.setMuted(
				row.id,
				until === null ? null : new Date(until).toISOString(),
			),
	);
}

/**
 * Archive and unarchive.
 *
 * The local stamp is this device's clock, and the server's is the one that lasts: the route
 * takes a boolean precisely because the instant is server-stamped, so what is written here is
 * a placeholder that makes `isArchived` (`archived_at !== null`) true in this frame and is
 * overwritten verbatim by the next delta.
 */
export function setArchived(
	row: LocalConversation,
	archived: boolean,
): Promise<boolean> {
	return direct(
		row.id,
		{ archived_at: archived ? Date.now() : null },
		{ archived_at: row.archived_at },
		() => api.setArchived(row.id, archived),
	);
}

/**
 * Mark as unread: a flag on the reader's own record, a dot on the row, and no watermark moved.
 * The server tells the reader's other devices to pull the delta.
 */
export function markUnread(row: LocalConversation): Promise<boolean> {
	return direct(
		row.id,
		{ marked_unread: true },
		{ marked_unread: isMarkedUnread(row) },
		() => api.markUnread(row.id),
	);
}

/**
 * Mark as read: the count and the mark clear here first, then `/read` goes with the
 * conversation's newest `seq` — the server clamps it, and clears the mark even when the
 * watermark does not move.
 *
 * The count clears through `pending_read_seq`, not through the watermark. A refusal takes back
 * only that pending position and the mark; the reader's real watermark is never lowered, so a
 * read that arrived from the phone while this request was out survives it. A confirmation
 * moves the watermark itself forward and drops the pending position.
 */
export function markRead(row: LocalConversation, me: string): Promise<boolean> {
	const seq = row.last_seq;
	const wasMarked = isMarkedUnread(row);
	return optimistic(
		() =>
			store.patchConversation(row.id, {
				pending_read_seq: seq,
				marked_unread: false,
			}),
		() => store.settleMarkRead(row.id, me, seq, false, wasMarked),
		async () => {
			await receipts.markRead(row.id, seq);
			await store.settleMarkRead(row.id, me, seq, true, wasMarked);
		},
	);
}

/** File into a folder, or unfile with null. */
export function setFolder(
	row: LocalConversation,
	folderId: string | null,
): Promise<boolean> {
	return direct(
		row.id,
		{ folder_id: folderId },
		{ folder_id: row.folder_id },
		() => api.setFolder(row.id, folderId),
	);
}
