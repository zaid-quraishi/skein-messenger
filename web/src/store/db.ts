import {
	type DBSchema,
	type IDBPDatabase,
	type IDBPObjectStore,
	type IDBPTransaction,
	openDB,
	type StoreNames,
} from "idb";
import type {
	WireConversation,
	WireFolder,
	WireMessage,
	WireReaction,
	WireUser,
} from "../protocol/wire";
import {
	id,
	isMarkedUnread,
	isPending,
	isRequest,
	type LocalConversation,
	type LocalFolder,
	type LocalMessage,
	type LocalUser,
	mergeConversation,
	millis,
	raiseMyRead,
	systemPreview,
	toLocalFolder,
	toLocalMessage,
	toLocalUser,
	withOwnMessage,
} from "./map";
import { isLive, peek } from "./session";

/**
 * The local store.
 *
 * Not sql.js, not a Wasm SQLite build, not the shared SQLDelight schema.
 */

const DB_NAME = "skein";

const DB_VERSION = 5;

/**
 * The `meta` key holding the conversation-delta cursor. Message cursors live on their
 * conversation rows, not here.
 */
export const CONVERSATIONS_SINCE = "conversations_since";

/**
 * The `meta` key holding the reader's folders.
 *
 * One row in an existing store rather than a store of its own, so there is no version bump and
 * no migration.
 */
export const FOLDERS = "folders";

/**
 * A queued operation's resting states. There is no `in_flight`: an attempt in progress is
 * in-memory coordination state on the drainer, not a durable fact, because a row whose process
 * died mid-attempt must be indistinguishable from one that never started.
 */
export type OutboxState = "queued" | "failed";

export interface OutboxRow {
	/**
	 * Assigned by the key generator; absent until the row is added. See the store's
	 * declaration below — this is the FIFO position, not a surrogate.
	 */
	id: number;
	op: string;
	/**
	 * The envelope `id`, minted once at compose time and never again. This is the
	 * acknowledgement correlation key, and it is what makes a replay exactly-once.
	 */
	client_id: string;
	/**
	 * The envelope `cid`. Conversations drain independently, so this is what partitions the
	 * queue.
	 */
	conversation_id: string;
	payload: string;
	state: OutboxState;
	attempts: number;
	next_attempt_at: number;
	last_error: string | null;
	created_at: number;
	/**
	 * The prepared bytes of an `att.upload`, and the reason they live on the row rather than in
	 * memory is durability across a reload. IndexedDB structured-clones a `Blob` natively, so
	 * this costs no encoding and no sixth store; `payload` stays the string that
	 * `deleteIfUnchanged` compares, and the attachment object stays closed at ten keys.
	 */
	bytes?: Blob | null;
	/**
	 * The prepared thumbnail, stored for the same reason as {@link bytes}. Null for a
	 * document, which has no thumbnail by construction.
	 */
	thumb_bytes?: Blob | null;
	/** A queued send whose body was changed after it was composed. */
	edited?: boolean;
}

/**
 * One local star — the mark, and never the message.
 *
 * Keyed by the message's local identity (`client_id ?? server_id`), which is the `messages`
 * store's own key, because the one thing that reads this store is a bubble that already has
 * that id in hand. Reconciling the server's `/starred` page therefore resolves each returned
 * server id through the `by_server_id` index before it writes — see {@link reconcileStars}.
 */
export interface StarRow {
	id: string;
	cid: string;
	starred_at: number;
}

interface SkeinSchema extends DBSchema {
	conversations: { key: string; value: LocalConversation };
	messages: {
		key: string;
		value: LocalMessage;
		indexes: {
			by_conversation_ord: [string, number, number];
			by_server_id: string;
		};
	};
	users: { key: string; value: LocalUser };
	stars: { key: string; value: StarRow };
	meta: { key: string; value: { key: string; value: string } };
	outbox: {
		key: number;
		value: OutboxRow;
		indexes: {
			by_client_op: [string, string];
			by_conversation: [string, number];
		};
	};
}

export type SkeinDb = IDBPDatabase<SkeinSchema>;

let handle: Promise<SkeinDb> | null = null;

/** True from a sign-out until somebody is signed in again. See {@link discard}. */
let discarded = false;

export function db(): Promise<SkeinDb> {
	if (discarded) {
		if (!isLive(peek()))
			return Promise.reject(new Error("the store went with its session"));
		discarded = false;
	}
	handle ??= openDB<SkeinSchema>(DB_NAME, DB_VERSION, {
		upgrade,
		/*
		 * The standard IndexedDB `versionchange` handling, and the reason `wipe()`'s own
		 * `onblocked` resolving is not enough by itself: this tab closing its own handle before
		 * it deletes says nothing about every other open tab's connection to the same database,
		 * and each of those had no `blocking` handler — so a `deleteDatabase` reaching one sat
		 * in `onblocked` for as long as that tab stayed open, and the wiping tab's own promise
		 * resolving on `onblocked` hid exactly that: it looked done and the rows were still
		 * there.
		 */
		blocking() {
			void handle?.then((open) => open.close());
			handle = null;
		},
	});
	return handle;
}

function createOutbox(database: SkeinDb): void {
	const outbox = database.createObjectStore("outbox", {
		keyPath: "id",
		autoIncrement: true,
	});
	// The unique index is the coalescing rule, exactly as `outbox_client_op` is: one row per
	// (message, operation kind) can exist, by index, so "latest desired state per message wins"
	// is the storage engine's job rather than a convention this file would have to keep getting
	// right. IndexedDB indexes take a uniqueness constraint on a compound key path, which is
	// the finding the whole store shape rests on — without it the rule would survive the move
	// only as a comment.
	outbox.createIndex("by_client_op", ["client_id", "op"], { unique: true });
	// Per-conversation FIFO in one ordered range: conversations drain independently, so every
	// head query is "this conversation, lowest id first".
	outbox.createIndex("by_conversation", ["conversation_id", "id"]);
}

/**
 * The `stars` store.
 *
 * No index. Everything that reads it reads it whole — the transcript wants the SET of marked
 * ids for the conversation it is drawing, and there are as many stars as a person has
 * deliberately made, which is a number in the tens. An index on `cid` would be machinery
 * bought so that a `getAll` could become a range query over the same handful of rows.
 */
function createStars(database: SkeinDb): void {
	database.createObjectStore("stars", { keyPath: "id" });
}

function createMessages(database: SkeinDb): void {
	// `id` is the LOCAL identity — `client_id ?? server_id`, see `map.ts`'s `LocalMessage`.
	const messages = database.createObjectStore("messages", { keyPath: "id" });
	// Every message read is "this conversation, in render order", which is one bounded range
	// over this key.
	messages.createIndex("by_conversation_ord", [
		"conversation_id",
		"ord",
		"local_created_at",
	]);
	// How a server id finds its row now that the primary key is the local one. Unique, and
	// null-safe by construction: neither `null` nor `undefined` is a valid IndexedDB key, so a
	// record yielding one is given no index entry at all and cannot collide. That is what lets
	// a unique index coexist with any number of pending rows, and it is exactly what
	// `message_server_id`'s `WHERE server_id IS NOT NULL` buys in SQLite.
	messages.createIndex("by_server_id", "server_id", { unique: true });
}

/**
 * v1 → v2. Purely additive for the user's unsent work — `outbox` is created empty, so the
 * upgrade cannot lose a queued message — and destructive for the cache half.
 *
 * The message rows are cleared, and they have to be. v2 re-keys `messages` on the local
 * identity (`client_id ?? server_id`). A re-key without a clear would leave every message this
 * account ever sent present under its server id, and then re-fetched under its `client_id` on
 * the next sync — two rows for one message, which is the exact duplicate the re-key exists to
 * prevent, and one the rev guard cannot catch because the two rows are never compared.
 */
async function upgrade(
	database: SkeinDb,
	oldVersion: number,
	_newVersion: number | null,
	tx: IDBPTransaction<SkeinSchema, StoreNames<SkeinSchema>[], "versionchange">,
): Promise<void> {
	if (oldVersion < 1) {
		database.createObjectStore("conversations", { keyPath: "id" });
		database.createObjectStore("users", { keyPath: "id" });
		database.createObjectStore("meta", { keyPath: "key" });
	}
	if (oldVersion >= 1 && oldVersion < 2) {
		// Re-key: IndexedDB has no ALTER, so the store is dropped and rebuilt. Dropping it IS
		// the clear. Scoped to the v1 -> v2 step, because that is the step that re-keyed — a
		// later upgrade must not silently discard a reader's messages on its way past.
		database.deleteObjectStore("messages");
	}

	// GUARDED, and the guard is why the v3 bump did not brick every existing browser.
	if (oldVersion < 2) {
		createMessages(database);
		createOutbox(database);
	}

	if (oldVersion < 4) createStars(database);

	if (oldVersion >= 1 && oldVersion < 2) {
		const conversations = tx.objectStore("conversations");
		let cursor = await conversations.openCursor();
		while (cursor) {
			await cursor.update({
				...cursor.value,
				last_synced_rev: 0,
				partially_synced: false,
			});
			cursor = await cursor.continue();
		}
	}

	if (oldVersion >= 1 && oldVersion < 3) {
		const conversations = tx.objectStore("conversations");
		let row = await conversations.openCursor();
		while (row) {
			await row.update({
				...row.value,
				members_can_send: row.value.members_can_send ?? true,
				members_can_edit_info: row.value.members_can_edit_info ?? false,
				disappear_seconds: row.value.disappear_seconds ?? null,
			});
			row = await row.continue();
		}

		// The message pass is the one that turns phantom pins and phantom hourglasses back
		// off. `pinned` and `expires_at` default to null — ABSENT MEANS NOT PINNED and NOT
		// EXPIRING, which is the same rule the wire uses.
		const messages = tx.objectStore("messages");
		let message = await messages.openCursor();
		while (message) {
			await message.update({
				...message.value,
				pinned: message.value.pinned ?? null,
				expires_at: message.value.expires_at ?? null,
				contact: message.value.contact ?? null,
				location: message.value.location ?? null,
			});
			message = await message.continue();
		}
	}

	/* v4 -> v5: the message-request pair, on the v3 pass's rules exactly. */
	if (oldVersion >= 1 && oldVersion < 5) {
		const conversations = tx.objectStore("conversations");
		let row = await conversations.openCursor();
		while (row) {
			await row.update({
				...row.value,
				request: row.value.request ?? false,
				pending: row.value.pending ?? false,
			});
			row = await row.continue();
		}
	}
}

/**
 * Discard everything.
 *
 * Called on revocation and on any authenticated request refused as unauthenticated.
 */
export function wipe(): Promise<void> {
	discarded = false;
	return deleteStore();
}

/**
 * {@link wipe} for a sign-out: the store stays shut afterwards.
 *
 * {@link db} creates the database when it is missing, so deleting it was not enough. A
 * response that was already on its way when the user signed out arrived a moment later,
 * asked for the store, got a new one, and wrote the old account's chats into it for the
 * next person to find.
 */
export function discard(): Promise<void> {
	discarded = true;
	return deleteStore();
}

async function deleteStore(): Promise<void> {
	const open = handle;
	handle = null;
	if (open) (await open).close();
	await new Promise<void>((resolve) => {
		const request = indexedDB.deleteDatabase(DB_NAME);
		// Resolve on every terminal outcome, `blocked` included: another tab holding the
		// database open must not be able to keep this one rendering an unpaired screen over a
		// populated store.
		request.onsuccess = () => resolve();
		request.onerror = () => resolve();
		request.onblocked = () => resolve();
	});
}

// --- reads -------------------------------------------------------------------

export async function allConversations(): Promise<LocalConversation[]> {
	return (await db()).getAll("conversations");
}

export async function conversation(
	cid: string,
): Promise<LocalConversation | undefined> {
	return (await db()).get("conversations", cid);
}

/**
 * One conversation's messages, in render order, which the index gives directly and with no
 * JavaScript sort at all. Batch order is `rev` order and is never display order.
 */
export async function messagesOf(cid: string): Promise<LocalMessage[]> {
	return (await db()).getAllFromIndex(
		"messages",
		"by_conversation_ord",
		conversationRange(cid),
	);
}

/** Every row of one conversation over the render index, pending rows included. */
function conversationRange(cid: string): IDBKeyRange {
	return IDBKeyRange.bound(
		[cid, 0, 0],
		[cid, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER],
	);
}

export async function allUsers(): Promise<LocalUser[]> {
	return (await db()).getAll("users");
}

/**
 * One user by id — the settings profile card's read, which wants a single row rather than the
 * whole table the chat list already loads for its titles.
 */
export async function user(id: string): Promise<LocalUser | undefined> {
	return (await db()).get("users", id);
}

export async function meta(key: string): Promise<string | null> {
	return (await db()).get("meta", key).then((row) => row?.value ?? null);
}

/** The reader's folders, in position order. */
export async function folders(): Promise<LocalFolder[]> {
	const raw = await meta(FOLDERS);
	if (!raw) return [];
	try {
		const rows = JSON.parse(raw) as LocalFolder[];
		return [...rows].sort(
			(a, b) => a.position - b.position || a.id.localeCompare(b.id),
		);
	} catch {
		return [];
	}
}

/**
 * Every locally-marked message id, as a set.
 *
 * The transcript's read: one query per conversation render rather than one per bubble, which is
 * `ChatList`'s own arrangement for users and the reason `messagesOf` returns a page rather than
 * answering per row. The whole store is read because the whole store is small — a star is a
 * deliberate act and there are tens of them, not thousands — and because the alternative is an
 * index on `cid` bought to range-scan the same handful of rows.
 */
export async function starredIds(): Promise<Set<string>> {
	return new Set(await (await db()).getAllKeys("stars"));
}

/**
 * Apply what `GET /starred` returned to the local marks.
 *
 * The mark is keyed on the local identity, so a message this device composed is keyed by its
 * `client_id` and not by the id the server's page names. Resolving through the index is what
 * makes the two halves meet. A starred message the store does not hold yet gets no mark, and
 * that is honest rather than lossy: there is no bubble to mark, the Starred page renders the
 * server's own row regardless, and the next visit to that page reconciles again once sync has
 * brought the message down.
 */
export async function reconcileStars(
	entries: readonly { serverId: string; cid: string }[],
	options: { complete: boolean; keep: ReadonlySet<string> },
): Promise<void> {
	const database = await db();
	const tx = database.transaction(["messages", "stars"], "readwrite");
	const messages = tx.objectStore("messages");
	const stars = tx.objectStore("stars");
	const now = Date.now();
	const seen = new Set<string>();
	for (const entry of entries) {
		const row = await messages.index("by_server_id").get(entry.serverId);
		// A starred message this device does not hold gets no mark: there is no bubble to
		// mark, and inventing a row under the server's id would key it where nothing looks.
		if (!row) continue;
		// Seen before the skip below, so an id the caller is protecting is also an id the
		// prune has no business reaching by a second route.
		seen.add(row.id);
		// A queued operation owns this mark and the page cannot speak for it — see `keep` in
		// the header. The commonest case is an unstar the server has not been told about yet.
		if (options.keep.has(row.id)) continue;
		// `put` rather than "add when absent": the value is the same either way, and a read
		// per entry to avoid rewriting an identical row would cost more than the write.
		await stars.put({ id: row.id, cid: entry.cid, starred_at: now });
	}
	if (options.complete) {
		let cursor = await stars.openCursor();
		while (cursor) {
			const id = cursor.value.id;
			if (!seen.has(id) && !options.keep.has(id)) await cursor.delete();
			cursor = await cursor.continue();
		}
	}
	await tx.done;
}

/**
 * The conversations whose cursor is behind the server's reported head, newest activity first,
 * bounded. This is the staleness predicate the sync loop drives from; a conversation whose
 * `last_synced_rev` equals its `last_rev` is current and is not asked for again.
 */
export async function staleCursors(
	limit: number,
): Promise<LocalConversation[]> {
	const rows = await allConversations();
	return rows
		.filter((row) => row.last_synced_rev < row.last_rev)
		.sort((a, b) => (b.last_message_at ?? 0) - (a.last_message_at ?? 0))
		.slice(0, limit);
}

// --- writes ------------------------------------------------------------------

/**
 * The conversation metadata delta, applied in one transaction with its cursor.
 *
 * Metadata comes from here and never from `/sync` — one durable source per fact.
 */
export async function applyConversationDelta(params: {
	conversations: WireConversation[];
	users: WireUser[];
	removed: string[];
	nextSince: string | null;
	/** The complete set, or `undefined` from a server that does not send one. */
	folders?: WireFolder[] | undefined;
}): Promise<void> {
	const database = await db();
	const tx = database.transaction(
		["conversations", "messages", "users", "meta"],
		"readwrite",
	);
	const conversations = tx.objectStore("conversations");
	const messages = tx.objectStore("messages");
	const users = tx.objectStore("users");

	for (const wire of params.users) {
		const user = toLocalUser(wire);
		if (user.id) await users.put(user);
	}
	for (const wire of params.conversations) {
		const key = id(wire.id);
		if (!key) continue;
		await conversations.put(
			mergeConversation(wire, await conversations.get(key)),
		);
	}
	for (const key of params.removed) {
		await conversations.delete(key);
		await deleteConversationMessages(messages, key);
	}
	if (params.folders) {
		await tx.objectStore("meta").put({
			key: FOLDERS,
			value: JSON.stringify(params.folders.map(toLocalFolder)),
		});
	}
	// After the rows, in the same transaction: an interrupted delta replays rather than
	// skipping, for the same reason a message cursor does.
	if (params.nextSince) {
		await tx
			.objectStore("meta")
			.put({ key: CONVERSATIONS_SINCE, value: params.nextSince });
	}
	await tx.done;
}

type MessageStore = IDBPObjectStore<
	SkeinSchema,
	ArrayLike<StoreNames<SkeinSchema>>,
	"messages",
	"readwrite"
>;

async function deleteConversationMessages(
	store: MessageStore,
	cid: string,
): Promise<void> {
	let cursor = await store
		.index("by_conversation_ord")
		.openCursor(conversationRange(cid));
	while (cursor) {
		await cursor.delete();
		cursor = await cursor.continue();
	}
}

/**
 * Conversations the user does not participate in, reported by `/sync`'s `dropped`. Reconciled
 * locally rather than retried in a loop.
 */
export async function dropConversations(ids: string[]): Promise<void> {
	if (ids.length === 0) return;
	const database = await db();
	const tx = database.transaction(["conversations", "messages"], "readwrite");
	const messages = tx.objectStore("messages");
	for (const cid of ids) {
		await tx.objectStore("conversations").delete(cid);
		await deleteConversationMessages(messages, cid);
	}
	await tx.done;
}

/**
 * Apply a sync batch and advance its cursor in one transaction.
 *
 * @param hasMore whether rows remain above this batch. A conversation left with a remainder
 *  is marked `partially_synced`, which is what stops a live mutation far above its cursor
 *  being mistaken for an unexpected gap.
 */
export async function applyBatch(params: {
	cid: string;
	messages: WireMessage[];
	lastRev: number;
	lastSeq: number;
	hasMore: boolean;
}): Promise<void> {
	const database = await db();
	const tx = database.transaction(["conversations", "messages"], "readwrite");
	const conversations = tx.objectStore("conversations");
	const messages = tx.objectStore("messages");
	const me = peek()?.userId ?? null;
	/** The highest `seq` of the reader's OWN messages in this batch, and when it was sent. */
	let own: { seq: number; at: number | null } | null = null;

	for (const wire of params.messages) {
		const local = toLocalMessage(wire, params.cid);
		await putMessage(messages, local);
		if (me && local.sender_id === me && (local.seq ?? 0) > (own?.seq ?? 0))
			own = { seq: local.seq ?? 0, at: local.created_at };
	}

	// A conversation the client has never seen arrives unrequested, at `since_rev` 0, with no
	// metadata row yet — the metadata delta may not have carried it. A stub keeps the cursor
	// somewhere rather than dropping it, and the next delta fills the row in.
	const existing = await conversations.get(params.cid);
	let row: LocalConversation = existing ?? stubConversation(params.cid);
	row.last_synced_rev = Math.max(row.last_synced_rev, params.lastRev);
	row.last_rev = Math.max(row.last_rev, params.lastRev);
	row.last_seq = Math.max(row.last_seq, params.lastSeq);
	row.partially_synced = params.hasMore;
	if (me && own) row = withOwnMessage(row, me, own.seq, own.at);
	await conversations.put(row);

	await tx.done;
}

function stubConversation(cid: string): LocalConversation {
	return {
		id: cid,
		type: "dm",
		title: null,
		avatar_url: null,
		last_seq: 0,
		last_rev: 0,
		last_message_at: null,
		last_message_preview: null,
		last_message_sender_id: null,
		marked_unread: false,
		pinned: false,
		muted_until: null,
		participants: [],
		member_count: null,
		min_read_seq: null,
		min_delivered_seq: null,
		folder_id: null,
		archived_at: null,
		disappear_seconds: null,
		// Open, which is `mergeConversation`'s default and must be this one too: a stub is a
		// conversation whose metadata row has not arrived yet, and gating its composer on
		// metadata nobody has served would silence a conversation for no stated reason.
		members_can_send: true,
		// The column's own server-side default, and `mergeConversation`'s: group info is
		// admin-edited unless the admins have opened it.
		members_can_edit_info: false,
		// Neither, which is the wire's absent case and the only safe stub: a conversation met
		// through `/sync` before its metadata row arrived must not be filed under Requests on
		// a guess, and a stub that claimed `pending` would hang "they haven't accepted" under
		// a conversation this client knows nothing about. The delta names the truth on
		// arrival.
		request: false,
		pending: false,
		last_synced_rev: 0,
		partially_synced: false,
	};
}

/**
 * The disappearing timer, written locally the moment the user picks it.
 *
 * Optimistic, and the divergence heals by itself — Android's `setDisappearLocal` shape and its
 * reason. The delta is authoritative for this column and `mergeConversation` writes whatever it
 * reports verbatim, so a call that never landed is corrected on the next delta rather than
 * needing a rollback path here. Without this the badge would not appear until the next sync
 * edge, because nothing in this client polls the delta on a timer.
 */
export async function setDisappearSeconds(
	cid: string,
	seconds: number | null,
): Promise<void> {
	await patchConversation(cid, { disappear_seconds: seconds });
}

/**
 * The local half of every direct conversation-setting write.
 *
 * Pin, mute, archive, folder and the timer are five columns with one shape: the user picks a
 * value, the value goes in locally so the row moves in the same frame, one request goes out,
 * and the delta reconciles. Five setters would be five transactions to keep identical and five
 * places for a future column to be added to four of them.
 */
export async function patchConversation(
	cid: string,
	fields: Partial<
		Pick<
			LocalConversation,
			| "pinned"
			| "marked_unread"
			| "pending_read_seq"
			| "muted_until"
			| "archived_at"
			| "folder_id"
			| "disappear_seconds"
			// The group-shared four, written only after the server has confirmed them.
			| "title"
			| "avatar_url"
			| "members_can_send"
			| "members_can_edit_info"
		>
	>,
): Promise<void> {
	const database = await db();
	const tx = database.transaction("conversations", "readwrite");
	const row = await tx.store.get(cid);
	if (row) await tx.store.put({ ...row, ...fields });
	await tx.done;
}

/** User records written outside the delta. */
export async function putUsers(wire: WireUser[]): Promise<void> {
	if (wire.length === 0) return;
	const database = await db();
	const tx = database.transaction("users", "readwrite");
	for (const each of wire) {
		const row = toLocalUser(each);
		// An id that did not survive coercion is not a user. Dropping it is what the delta
		// does with the same row, and a store keyed on "" would collide every such record onto
		// one.
		if (row.id) await tx.store.put(row);
	}
	await tx.done;
}

/**
 * The one writer. Every path that stores a message goes through here — a sync batch, a
 * `msg.new` frame, and the read-modify-write of an edit, a deletion or a reaction update — so a
 * frame and a batch cannot disagree about how a message is merged.
 *
 * A write lands only when the incoming `rev` is at least the stored one.
 */
async function putMessage(
	store: MessageStore,
	next: LocalMessage,
): Promise<void> {
	if (!next.id) return;
	const existing = await store.get(next.id);
	if (existing && existing.rev > next.rev) return;
	await store.put(
		existing ? { ...next, local_created_at: existing.local_created_at } : next,
	);
}

/**
 * Apply a live mutation to a message already held.
 *
 * A patch on a message this client does not hold is a no-op, deliberately: the row arrives on
 * the next delta at its current revision, carrying the same mutation, so there is nothing to
 * reconstruct and nothing to guess. This is the concrete form of "correctness does not depend
 * on the socket".
 *
 * `messageId` is a server id, and the primary key is not.
 */
export async function patchMessage(
	messageId: string,
	rev: number,
	patch: (row: LocalMessage) => LocalMessage,
): Promise<void> {
	const database = await db();
	const tx = database.transaction(["conversations", "messages"], "readwrite");
	const store = tx.objectStore("messages");
	const existing = await store.index("by_server_id").get(messageId);
	if (existing && existing.rev <= rev) await store.put(patch(existing));
	await tx.done;
}

/**
 * `msg.new`, through the same writer and the same guard as a batch row.
 *
 * Answers `firstSight`: whether the conversation had to be STUBBED — first sight of a cid this
 * client holds no metadata row for. That bit is what the caller needs to repair itself
 * (`sync/engine.ts`'s `applyFrame`), and it can only be known here, inside the transaction that
 * looked: asking `conversation(cid)` afterwards would answer "held", because this function has
 * just written the stub.
 */
export async function putLiveMessage(
	cid: string,
	wire: WireMessage,
): Promise<{ firstSight: boolean; unanswered: boolean }> {
	const database = await db();
	const tx = database.transaction(["conversations", "messages"], "readwrite");
	await putMessage(tx.objectStore("messages"), toLocalMessage(wire, cid));

	const conversations = tx.objectStore("conversations");
	const held = await conversations.get(cid);
	let row = held ?? stubConversation(cid);
	const seq = wire.seq ?? 0;
	if (seq > row.last_seq) {
		row.last_seq = seq;
		row.last_message_at = millis(wire.created_at) ?? row.last_message_at;
		// A system row's body is JSON for the reader's client to word, not text: the list gets
		// the server's marker for its kind, with the body kept for names.
		row.last_message_preview =
			wire.type === "system"
				? systemPreview(wire.body)
				: (wire.body ?? row.last_message_preview);
		row.last_message_sender_id = id(wire.sender_id);
	}
	row.last_rev = Math.max(row.last_rev, wire.rev ?? 0);
	const me = peek()?.userId;
	if (me && seq > 0 && id(wire.sender_id) === me)
		row = withOwnMessage(row, me, seq, millis(wire.created_at));
	await conversations.put(row);
	await tx.done;
	return {
		firstSight: held === undefined,
		unanswered: held !== undefined && (isRequest(held) || isPending(held)),
	};
}

/**
 * A watermark advance for one participant, from `read.update` / `delivered.update`.
 *
 * A read naming the reader is kept even when the row holds no record of them. A `msg.new` stub
 * has no participants, and dropping the reader's own read there would leave a first-sight
 * conversation counting as unread what another device has already read. A peer's watermark
 * into a stub is still dropped: it is nobody's count, and the delta carries it.
 */
export async function applyWatermark(
	cid: string,
	userId: string,
	seq: number,
	at: string | null,
	kind: "read" | "delivered",
): Promise<void> {
	const database = await db();
	const tx = database.transaction("conversations", "readwrite");
	const row = await tx.store.get(cid);
	if (
		row &&
		kind === "read" &&
		userId === peek()?.userId &&
		!row.participants.some((p) => p.user_id === userId)
	) {
		row.participants = raiseMyRead(row.participants, userId, seq, millis(at));
		await tx.store.put(row);
	} else if (row) {
		const participant = row.participants.find((p) => p.user_id === userId);
		if (participant) {
			// MAX-guarded, because a socket frame is reorderable: two advances can arrive out
			// of order, and a watermark that moved backwards would un-read a message. This is
			// the opposite treatment from `archived_at`, which is written verbatim precisely
			// because it comes from the server's own projection rather than from a frame.
			if (kind === "read") {
				participant.last_read_seq = Math.max(participant.last_read_seq, seq);
				participant.last_read_at = millis(at) ?? participant.last_read_at;
			} else {
				participant.last_delivered_seq = Math.max(
					participant.last_delivered_seq,
					seq,
				);
				participant.last_delivered_at =
					millis(at) ?? participant.last_delivered_at;
			}
			await tx.store.put(row);
		}
	}
	await tx.done;
}

/**
 * This tab's own read of a conversation: my watermark moves forward to `seq` and my mark is
 * cleared, in one write, before the request is sent — so the count drops the moment the reader
 * looks rather than a round trip later.
 *
 * Answers what the row held: `marked` so the caller posts even a read the server will treat as
 * a no-op, because that request is what clears the mark there; `moved` so it redraws only when
 * something changed. A row this client does not hold is left alone.
 */
export async function readLocally(
	cid: string,
	me: string,
	seq: number,
	at: number,
): Promise<{ marked: boolean; moved: boolean }> {
	const database = await db();
	const tx = database.transaction("conversations", "readwrite");
	const row = await tx.store.get(cid);
	let answer = { marked: false, moved: false };
	if (row) {
		const participants = raiseMyRead(row.participants, me, seq, at);
		answer = {
			marked: isMarkedUnread(row),
			moved: participants !== row.participants,
		};
		if (answer.marked || answer.moved)
			await tx.store.put({ ...row, participants, marked_unread: false });
	}
	await tx.done;
	return answer;
}

/**
 * Settle this device's own "Mark as read" at `seq`, once the server has answered.
 *
 * Confirmed: the reader's own record moves forward to `seq`, the forward-only raise every other
 * read takes, and the pending position is dropped because the record now holds it.
 */
export async function settleMarkRead(
	cid: string,
	me: string,
	seq: number,
	confirmed: boolean,
	wasMarked: boolean,
): Promise<void> {
	const database = await db();
	const tx = database.transaction("conversations", "readwrite");
	const row = await tx.store.get(cid);
	if (row) {
		const next: LocalConversation = {
			...row,
			pending_read_seq:
				row.pending_read_seq === seq ? null : (row.pending_read_seq ?? null),
		};
		if (confirmed)
			next.participants = raiseMyRead(row.participants, me, seq, Date.now());
		else if (wasMarked && !isMarkedUnread(row)) next.marked_unread = true;
		await tx.store.put(next);
	}
	await tx.done;
}

/**
 * The group aggregate, from `ticks.update` — one frame per advance instead of one per member
 * per advance. MAX-guarded for the same reason a per-user watermark is.
 */
export async function applyTicks(
	cid: string,
	readSeq: number,
	deliveredSeq: number,
): Promise<void> {
	const database = await db();
	const tx = database.transaction("conversations", "readwrite");
	const row = await tx.store.get(cid);
	if (row) {
		row.min_read_seq = Math.max(row.min_read_seq ?? 0, readSeq);
		row.min_delivered_seq = Math.max(row.min_delivered_seq ?? 0, deliveredSeq);
		await tx.store.put(row);
	}
	await tx.done;
}

/**
 * The roster, fetched once on first sight of a group and re-fetched when the member list is
 * opened.
 */
export async function applyRoster(
	cid: string,
	users: WireUser[],
	memberCount: number,
): Promise<void> {
	const database = await db();
	const tx = database.transaction(["conversations", "users"], "readwrite");
	for (const wire of users) {
		const user = toLocalUser(wire);
		if (user.id) await tx.objectStore("users").put(user);
	}
	const row = await tx.objectStore("conversations").get(cid);
	if (row) {
		row.member_count = memberCount;
		await tx.objectStore("conversations").put(row);
	}
	await tx.done;
}

// --- the outbox --------------------------------------------------------------

/**
 * A row on its way in. `id` is absent because the key generator assigns it — see {@link
 * OutboxRow.id}: it is the FIFO position, so the store mints it and nothing else may.
 */
export type OutboxDraft = Omit<OutboxRow, "id">;

/**
 * The fields a caller supplies; the rest are the queue's own bookkeeping and are set here so
 * no call site can invent a different starting state for them.
 */
export interface OutboxInput {
	op: string;
	client_id: string;
	conversation_id: string;
	payload: string;
	/** See {@link OutboxRow.bytes}. Omitted by every non-upload caller. */
	bytes?: Blob | null;
	/** See {@link OutboxRow.thumb_bytes}. */
	thumb_bytes?: Blob | null;
	created_at: number;
}

function draft(input: OutboxInput): OutboxDraft {
	return {
		...input,
		state: "queued",
		attempts: 0,
		// Due immediately. Backoff is earned by a failed attempt, never charged up front.
		next_attempt_at: 0,
		last_error: null,
	};
}

export async function enqueue(input: OutboxInput): Promise<number> {
	// The key generator assigns `id`, so the record handed to `add` does not carry one. idb's
	// types cannot express "in-line key path, but generated"; the cast is here, once, and
	// `add` returns the key it minted.
	return (await db()).add("outbox", draft(input) as OutboxRow);
}

/**
 * Queue one operation, replacing any un-drained operation of the same kind for the same
 * message.
 */
export async function enqueueCoalescing(input: OutboxInput): Promise<number> {
	const database = await db();
	const tx = database.transaction("outbox", "readwrite");
	const existing = await tx.store
		.index("by_client_op")
		.get([input.client_id, input.op]);
	const key = existing
		? await tx.store.put({
				...existing,
				payload: input.payload,
				state: "queued",
			})
		: await tx.store.add(draft(input) as OutboxRow);
	await tx.done;
	return key;
}

/**
 * Every queued and failed operation, in key order, which is global compose order.
 *
 * The head query reads the whole table and groups in memory rather than reproducing SQLite's
 * correlated `MIN` subquery, which IndexedDB cannot express. That is a deliberate choice and
 * not a concession: the queue is one person's unsent work, bounded by composition rather than
 * by history — a user who composes a hundred messages on a flight has a hundred rows of a few
 * hundred bytes each. A cursor dance to avoid this read would be a performance optimisation
 * with no measurement behind it and a bug surface in front of it.
 */
export async function allOutbox(): Promise<OutboxRow[]> {
	return (await db()).getAll("outbox");
}

/**
 * Park an operation. `'failed'` is the only terminal resting place, and a parked row is never
 * silently discarded: it stays readable, retryable by hand under its original `client_id`, and
 * deletable locally with no server call.
 */
export async function markFailed(id: number, reason: string): Promise<void> {
	await update(id, (row) => ({ ...row, state: "failed", last_error: reason }));
}

/**
 * Charge a transient failure's backoff. `attempts` is written by the caller rather than
 * incremented here, because the reducer owns the arithmetic and a store that also counted
 * would be a second opinion about the same number.
 */
export async function reschedule(
	id: number,
	attempts: number,
	at: number,
	reason: string | null,
): Promise<void> {
	await update(id, (row) => ({
		...row,
		attempts,
		next_attempt_at: at,
		last_error: reason,
	}));
}

/**
 * Manual retry: un-park every operation carrying this `client_id`, reset its schedule, and
 * restamp its compose time so the 24-hour window restarts from the tap.
 *
 * No `op` filter, deliberately. One tap revives an upload and the send that names its
 * attachment together, in key order, with no second code path — which is why the promotion
 * hazard (a parked upload promoting its send) needs a counterpart on the failure side and none
 * here.
 */
export async function requeue(clientId: string, now: number): Promise<void> {
	const database = await db();
	const tx = database.transaction("outbox", "readwrite");
	let cursor = await tx.store
		.index("by_client_op")
		.openCursor(IDBKeyRange.bound([clientId], [clientId, []]));
	while (cursor) {
		await cursor.update({
			...cursor.value,
			state: "queued",
			next_attempt_at: 0,
			attempts: 0,
			last_error: null,
			created_at: now,
		});
		cursor = await cursor.continue();
	}
	await tx.done;
}

/** Consume an operation whose outcome is settled. */
export async function deleteOutbox(id: number): Promise<void> {
	await (await db()).delete("outbox", id);
}

/**
 * The compare-and-swap delete: consume the operation only if it still carries the payload the
 * attempt was made with.
 *
 * @returns whether the row was consumed. `false` means the payload moved and the row stands.
 */
export async function deleteIfUnchanged(
	id: number,
	payload: string,
): Promise<boolean> {
	const database = await db();
	const tx = database.transaction("outbox", "readwrite");
	const existing = await tx.store.get(id);
	const match = existing?.payload === payload;
	if (match) await tx.store.delete(id);
	await tx.done;
	return match;
}

/**
 * The 24-hour sweep: park every queued operation composed before `cutoff`.
 *
 * Strictly less-than, because the rule is "more than 24 hours in the past" — an operation
 * composed exactly 24 hours ago is still queued.
 */
export async function expireOlderThan(cutoff: number): Promise<OutboxRow[]> {
	const database = await db();
	const tx = database.transaction("outbox", "readwrite");
	const swept: OutboxRow[] = [];
	let cursor = await tx.store.openCursor();
	while (cursor) {
		if (cursor.value.state === "queued" && cursor.value.created_at < cutoff) {
			const expired: OutboxRow = {
				...cursor.value,
				state: "failed",
				last_error: "expired",
			};
			await cursor.update(expired);
			swept.push(expired);
		}
		cursor = await cursor.continue();
	}
	await tx.done;
	return swept;
}

/**
 * One row, read-modified-written in one transaction. A bare `put` would need the caller to
 * hold a copy of the row, and a caller holding a stale copy is how `attempts` gets reset.
 */
async function update(
	id: number,
	patch: (row: OutboxRow) => OutboxRow,
): Promise<void> {
	const database = await db();
	const tx = database.transaction("outbox", "readwrite");
	const existing = await tx.store.get(id);
	if (existing) await tx.store.put(patch(existing));
	await tx.done;
}

export type { LocalConversation, LocalMessage, LocalUser, WireReaction };
