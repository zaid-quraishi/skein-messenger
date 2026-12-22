import { uploadAttachment } from "../protocol/client";
import type {
	AttachmentMeta,
	SendPayload,
	WireAttachment,
} from "../protocol/wire";
import type { LocalConversation, LocalMessage, OutboxRow } from "../store/db";
import { db } from "../store/db";
import type { PreparedMedia } from "./prepare";

/**
 * The media send: two queued operations, one durable commit, and the bind.
 *
 * `fetch` has no upload-progress event. The two ways to get one are `XMLHttpRequest` — a second
 * HTTP client, with its own credential handling, its own error-envelope parsing and its own
 * abort handling, standing beside a `protocol/client.ts` whose entire value is that there is
 * exactly one of each — or a streaming request body, which requires HTTP/2 and is not
 * universally available.
 */

/**
 * The two queued operations a media send produces. The store never inspects `op` and never
 * parses `payload`, so these strings are the only place the vocabulary is written down for
 * this path.
 */
export const ATTACHMENT_UPLOAD_OP = "att.upload";
export const MESSAGE_SEND_OP = "msg.send";

/**
 * The prepared bytes, keyed on the message's compose-time identifier. See this module's header
 * for why they are here rather than in the row.
 */
const staged = new Map<string, { file: Blob; thumb: Blob | null }>();

/**
 * Thrown when a queued upload's bytes are gone — the tab that prepared them was reloaded. The
 * drainer must treat this as terminal and park the row, never as a transient failure: no
 * number of retries will produce bytes this process never held.
 */
export class MediaBytesLostError extends Error {
	constructor(clientId: string) {
		super(`no staged bytes for ${clientId}`);
		this.name = "MediaBytesLostError";
	}
}

export interface MediaCompose {
	conversationId: string;
	/**
	 * The sending user, for the local row. The server takes the sender from the session and
	 * never from a payload; this is the optimistic bubble's copy.
	 */
	senderId: string;
	media: PreparedMedia;
	/**
	 * The caption. A `media` message may carry one; a `voice` message may not, and this client
	 * sends no voice.
	 */
	body?: string | null;
	parentMessageId?: string | null;
	/** The clock reading at the instant of the user's intent. */
	now?: number;
}

/**
 * Commit a media send: one transaction, three stores, two queued operations.
 *
 * The `att.upload` row is added first, so the key generator gives it a strictly lower id than
 * the `msg.send` row that follows it. The head query takes the lowest id per conversation, so
 * it cannot return the send before its upload — the FIFO position is the dependency, and no
 * state, flag or guard expresses it. Both rows carry the same `client_id`, which is what lets
 * one manual retry revive the pair together in key order and what lets a parked upload find its
 * send to fail.
 *
 * @returns the compose-time identifier, which is the local message row's primary key.
 */
export async function enqueueMedia(compose: MediaCompose): Promise<string> {
	const { conversationId, senderId, media } = compose;
	const now = compose.now ?? Date.now();

	/*
	 * Minted at the instant the user submits, once, and never again: it is the acknowledgement
	 * correlation key, and re-minting it on a retry is precisely how a message sends twice.
	 */
	const clientId = crypto.randomUUID();
	const meta: AttachmentMeta = {
		upload_key: crypto.randomUUID(),
		kind: media.kind,
		width: media.width,
		height: media.height,
		blurhash: media.blurhash,
		original: media.original,
		filename: media.filename,
	};
	// `attachment_id` is null until the upload returns and the bind writes it in. The send
	// cannot drain before then, because its row sorts behind the upload's.
	const send: SendPayload = {
		type: "media",
		body: compose.body ?? null,
		attachment_id: null,
		parent_message_id: compose.parentMessageId ?? null,
	};
	const uploadPayload = JSON.stringify(meta);
	const sendPayload = JSON.stringify(send);

	staged.set(clientId, { file: media.file, thumb: media.thumb });

	const database = await db();
	const tx = database.transaction(
		["conversations", "messages", "outbox"],
		"readwrite",
	);
	const outbox = tx.objectStore("outbox");
	const messages = tx.objectStore("messages");

	// The upload FIRST — see this function's header. The two rows differ only in `op`, which
	// is what the unique `(client_id, op)` index permits and what pairs them.
	await outbox.add({
		...row(ATTACHMENT_UPLOAD_OP, clientId, conversationId, uploadPayload, now),
		// Durable, so the queued upload survives a reload — see `OutboxRow.bytes`. Only the
		// upload row carries them; the paired send names the attachment by id once bound.
		bytes: media.file,
		thumb_bytes: media.thumb,
	});
	await outbox.add(
		row(MESSAGE_SEND_OP, clientId, conversationId, sendPayload, now),
	);

	/*
	 * `local_created_at = max(now, highest in this conversation + 1)` — Android's
	 * `insertPending` rule verbatim, and it exists because a device clock can go backwards. A
	 * user who rolls their machine's clock back mid-session must not be able to reorder their
	 * own unsent messages under the reader.
	 */
	const newest = await messages
		.index("by_conversation_ord")
		.openCursor(
			IDBKeyRange.bound(
				[conversationId, 0, 0],
				[conversationId, Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER],
			),
			"prev",
		);
	const localCreatedAt = Math.max(
		now,
		(newest?.value.local_created_at ?? 0) + 1,
	);
	await messages.put(
		pending(clientId, conversationId, senderId, compose, media, localCreatedAt),
	);

	const conversations = tx.objectStore("conversations");
	const existing = await conversations.get(conversationId);
	// The optimistic preview bump. `last_seq` is untouched: the message has no `seq` and the
	// client assigns none. A conversation this store does not hold is not bumped rather than
	// stubbed — the user cannot have composed into one they could not select, and inventing a
	// row here would be a second opinion about what a conversation looks like.
	if (existing)
		await conversations.put(bump(existing, compose, localCreatedAt));

	await tx.done;
	return clientId;
}

/**
 * Perform one queued upload. The drainer's whole knowledge of this operation kind.
 *
 * The `meta` part is the payload verbatim — including the `upload_key`, which is why a replay
 * answers `200` with the original attachment rather than creating a second one. The status is
 * not read: `201` and `200` carry byte-identical bodies, exactly as the send route does.
 */
export async function uploadStaged(
	queued: Pick<OutboxRow, "id" | "client_id" | "payload">,
	signal?: AbortSignal,
): Promise<WireAttachment> {
	/*
	 * The in-tab map first, the stored row second. The map is a fast path for the common case;
	 * the row is what makes a queued upload survive a reload, when the map is empty by
	 * definition and every staged photograph would otherwise be unrecoverable.
	 *
	 * The bytes are re-read here rather than travelling on the row the drainer carries, and
	 * that is deliberate: the reducer holds queued rows in its `inFlight` and `heads` state, so
	 * a `Blob` field on that projection would park every pending photograph in reducer memory
	 * for the life of the pass. `QueuedRow` therefore has no blob fields, and this is the only
	 * place that pays to read them.
	 */
	let held = staged.get(queued.client_id);
	if (!held) {
		const database = await db();
		const row = await database.get("outbox", queued.id);
		if (row?.bytes) held = { file: row.bytes, thumb: row.thumb_bytes ?? null };
	}
	// `async`, so this surfaces as a rejection rather than a synchronous throw: the drainer
	// treats every attempt uniformly, and a function that sometimes throws before returning a
	// promise is the shape that escapes a `.catch()`.
	if (!held) throw new MediaBytesLostError(queued.client_id);
	const bytes = held;
	const meta = JSON.parse(queued.payload) as AttachmentMeta;
	return uploadAttachment(meta, bytes.file, bytes.thumb, signal);
}

/**
 * Apply the upload's answer: the server's numbers replace this device's, the identifier is
 * written into the paired send, and the upload row is consumed — in one transaction.
 */
export async function bindAttachment(
	clientId: string,
	uploadRowId: number,
	attachment: WireAttachment,
): Promise<void> {
	const database = await db();
	const tx = database.transaction(["messages", "outbox"], "readwrite");
	const messages = tx.objectStore("messages");
	const outbox = tx.objectStore("outbox");

	const message = await messages.get(clientId);
	if (message) await messages.put({ ...message, attachment });

	// The send's payload is read-modified-written rather than rebuilt: an edit-before-ack may
	// already have rewritten the body in it, and replacing the payload wholesale here would
	// silently undo the user's edit.
	const pendingSend = await outbox
		.index("by_client_op")
		.get([clientId, MESSAGE_SEND_OP]);
	if (pendingSend) {
		const payload = JSON.parse(pendingSend.payload) as SendPayload;
		payload.attachment_id = String(attachment.id);
		await outbox.put({ ...pendingSend, payload: JSON.stringify(payload) });
	}

	// Deleted by id rather than compare-and-swap: an `att.upload` is never coalesced, so its
	// payload cannot have moved under the attempt that just succeeded.
	await outbox.delete(uploadRowId);
	await tx.done;

	discardStaged(clientId);
}

/**
 * The staged bytes, for the compose surface's local preview — a `blob:` object URL of the
 * user's own file, which the CSP's `img-src 'self' blob:` already admits. This is how a pending
 * media bubble renders its picture: the provisional attachment carries no server id, so nothing
 * may fetch its thumbnail until the bind has run.
 */
export function stagedPreview(clientId: string): Blob | null {
	return staged.get(clientId)?.file ?? null;
}

/**
 * Release the prepared bytes — after a successful bind, or when a queued media send is
 * discarded before it drains.
 */
export function discardStaged(clientId: string): void {
	staged.delete(clientId);
}

/**
 * A queued operation at its starting state. The store's own `enqueue` sets these fields, but a
 * media send must not be built out of it: *"calling this beside a separate message write would
 * be two commits wearing one name"*, so the row is constructed here and added inside the
 * spanning transaction the store's docblock points at. Due immediately — backoff is earned by
 * a failed attempt, never charged up front.
 */
function row(
	op: string,
	clientId: string,
	conversationId: string,
	payload: string,
	now: number,
): OutboxRow {
	// The key generator assigns `id`, so the record handed to `add` does not carry one; idb's
	// types cannot express "in-line key path, but generated".
	return {
		op,
		client_id: clientId,
		conversation_id: conversationId,
		payload,
		state: "queued",
		attempts: 0,
		next_attempt_at: 0,
		last_error: null,
		created_at: now,
	} as OutboxRow;
}

/**
 * The optimistic row. Keyed on the compose-time identifier, which is the local identity
 * (`client_id ?? server_id`): the acknowledgement lands on this very record, so the primary
 * key never changes and the bubble is promoted rather than replaced.
 *
 * `seq` stays null — the client assigns no provisional sequence — and `ord` carries the
 * sentinel that sorts the row after every acknowledged message.
 */
function pending(
	clientId: string,
	conversationId: string,
	senderId: string,
	compose: MediaCompose,
	media: PreparedMedia,
	localCreatedAt: number,
): LocalMessage {
	return {
		id: clientId,
		server_id: null,
		conversation_id: conversationId,
		sender_id: senderId,
		client_id: clientId,
		parent_message_id: compose.parentMessageId ?? null,
		// This client sends one item at a time and mints no album id.
		album_id: null,
		seq: null,
		ord: Number.MAX_SAFE_INTEGER,
		local_created_at: localCreatedAt,
		rev: 0,
		type: "media",
		body: compose.body ?? null,
		created_at: null,
		edited_at: null,
		deleted_at: null,
		/*
		 * The provisional attachment: the ordinary ten-key object, with an empty `id` because
		 * the server has not named it yet. That emptiness is the render signal — a bubble whose
		 * attachment carries no id must paint from {@link stagedPreview} and from the BlurHash,
		 * and must issue no byte fetch. Fetching one would be a `404` charged against the
		 * budget that revokes a device at sixty client errors a minute, for a picture the
		 * browser is already holding.
		 */
		attachment: {
			id: "",
			kind: media.kind,
			mime: media.mime,
			size: media.file.size,
			width: media.width,
			height: media.height,
			duration_ms: null,
			blurhash: media.blurhash,
			filename: media.filename,
			evicted: false,
		},
		reactions: [],
		link_preview: null,
		poll: null,
		mentions: [],
		sticker: null,
		/*
		 * The four facts a message can only acquire from the server, null on every pending row
		 * and deliberately so.
		 *
		 * A pin is somebody's later decision about a message that does not exist yet; a
		 * contact card and a location are not composable on this client at all; and an expiry
		 * is stamped by `SendMessage` from the conversation's timer at the moment the send is
		 * allocated. Guessing any of them here would put a glyph or a card on a bubble before
		 * the server had agreed to it.
		 */
		pinned: null,
		contact: null,
		location: null,
		expires_at: null,
	};
}

/** The optimistic preview bump. */
function bump(
	existing: LocalConversation,
	compose: MediaCompose,
	localCreatedAt: number,
): LocalConversation {
	return {
		...existing,
		last_message_at: localCreatedAt,
		last_message_preview: compose.body ?? existing.last_message_preview,
		last_message_sender_id: compose.senderId,
	};
}
