import { MediaBytesLostError, uploadStaged } from "../media/upload";
import {
	ApiErrorException,
	clearReaction,
	deleteMessage,
	editMessage,
	pinMessage,
	sendMessage,
	setReaction,
	starMessage,
	unpinMessage,
	unstarMessage,
	votePoll,
} from "../protocol/client";
import type { SendPayload } from "../protocol/wire";
import { db } from "../store/db";
import { classify, transientReason } from "./policy";
import type {
	AckSummary,
	EditOpPayload,
	OutboxEvent,
	PinOpPayload,
	QueuedRow,
	ReactOpPayload,
	StarOpPayload,
	VoteOpPayload,
} from "./types";
import { OP } from "./types";

/**
 * One attempt: one request, one outcome event.
 *
 * It retries unconditionally and relies on the server returning the original acknowledgement
 * for a repeated identifier. That is the whole of exactly-once from here: `201` create and
 * `200` deduplication-hit answer byte-identical bodies and are both an acknowledgement: the row
 * is settled either way. Which of the two it was travels on the ack as `deduped`, for the one
 * thing it changes — whether the server holds this attempt's body or an earlier one.
 */
export async function attempt(row: QueuedRow): Promise<OutboxEvent> {
	try {
		switch (row.op) {
			case OP.SEND: {
				const payload = JSON.parse(row.payload) as SendPayload;
				const ack = await deadline(
					sendMessage(row.conversation_id, row.client_id, payload),
				);
				return {
					type: "AttemptSucceeded",
					row,
					ack: {
						client_id: row.client_id,
						message_id: String(ack.message_id),
						seq: ack.seq,
						rev: ack.rev,
						created_at: instant(ack.created_at),
						deduped: ack.deduped,
						...(ack.attachment ? { attachment: ack.attachment } : {}),
					},
				};
			}

			case OP.EDIT: {
				const { body } = JSON.parse(row.payload) as EditOpPayload;
				/*
				 * No server id yet is a "not yet", never a "never".
				 *
				 * An edit can be queued for a message whose send has not been acknowledged.
				 * Strict per-conversation FIFO drains the `msg.send` row first, so the id
				 * appears on the next pass — which makes this a transient failure that backs
				 * off, and never a terminal one that parks a message the user did in fact edit.
				 */
				const messageId = await serverIdFor(row.client_id);
				if (!messageId) return failed(row, "awaiting_ack");
				const result = await deadline(editMessage(messageId, body));
				return {
					type: "AttemptSucceeded",
					row,
					ack: {
						client_id: row.client_id,
						message_id: String(result.message_id),
						seq: result.seq,
						rev: result.rev,
						created_at: instant(result.edited_at),
					},
				};
			}

			case OP.DELETE: {
				const messageId = await serverIdFor(row.client_id);
				if (!messageId) return failed(row, "awaiting_ack");
				const result = await deadline(deleteMessage(messageId));
				return {
					type: "AttemptSucceeded",
					row,
					ack: {
						client_id: row.client_id,
						message_id: String(result.message_id),
						seq: result.seq,
						rev: result.rev,
						created_at: instant(result.deleted_at),
					},
				};
			}

			case OP.REACT: {
				const { emoji } = JSON.parse(row.payload) as ReactOpPayload;
				const messageId = await serverIdFor(row.client_id);
				if (!messageId) return failed(row, "awaiting_ack");
				/*
				 * The verb IS the operation, which is why the payload carries a desired end
				 * state and this line carries no toggle: "a toggle replayed twice self-cancels
				 * and the user's reaction silently vanishes". A replayed clear cannot become a
				 * set and a replayed set cannot become a clear, so a lost response costs
				 * nothing.
				 */
				const result = await deadline(
					emoji ? setReaction(messageId, emoji) : clearReaction(messageId),
				);
				return {
					type: "AttemptSucceeded",
					row,
					ack: {
						client_id: row.client_id,
						message_id: String(result.message_id),
						rev: result.rev,
						reactions: result.reactions ?? [],
					},
				};
			}

			case OP.VOTE: {
				const { options } = JSON.parse(row.payload) as VoteOpPayload;
				const messageId = await serverIdFor(row.client_id);
				if (!messageId) return failed(row, "awaiting_ack");
				/*
				 * The response body is deliberately dropped: a vote's ack carries only the
				 * correlation handle, so `applyAck` falls through to `consume` and the tally
				 * converges through `poll.update` and sync — one path by which it becomes
				 * local truth, which is Android's `applyCoalesced` rule for this op.
				 */
				await deadline(votePoll(messageId, options ?? []));
				return {
					type: "AttemptSucceeded",
					row,
					ack: { client_id: row.client_id },
				};
			}

			case OP.PIN: {
				const { pinned } = JSON.parse(row.payload) as PinOpPayload;
				const messageId = await serverIdFor(row.client_id);
				if (!messageId) return failed(row, "awaiting_ack");
				await deadline(
					pinned ? pinMessage(messageId) : unpinMessage(messageId),
				);
				return {
					type: "AttemptSucceeded",
					row,
					ack: { client_id: row.client_id },
				};
			}

			case OP.STAR: {
				const { starred } = JSON.parse(row.payload) as StarOpPayload;
				const messageId = await serverIdFor(row.client_id);
				if (!messageId) return failed(row, "awaiting_ack");
				/*
				 * The verb IS the operation, `OP.PIN`'s arm one route along: `PUT` stars and
				 * `DELETE` clears, so a replayed star cannot become an unstar however many
				 * times it is retried.
				 */
				await deadline(
					starred ? starMessage(messageId) : unstarMessage(messageId),
				);
				return {
					type: "AttemptSucceeded",
					row,
					ack: { client_id: row.client_id },
				};
			}

			case OP.UPLOAD: {
				/*
				 * The one attempt whose request is not JSON and whose bytes come off the queue
				 * row rather than the payload — so it is also the one NOT wrapped in
				 * `deadline()`. A 30 s ceiling is right for a JSON call and wrong for a 10 MiB
				 * upload on a slow uplink; the upload's own 600 s deadline lives at its call
				 * site in `client.ts`, which is the only place that knows it is a body rather
				 * than a document.
				 */
				const attachment = await uploadStaged(row);
				return {
					type: "AttemptSucceeded",
					row,
					ack: { client_id: row.client_id, attachment },
				};
			}

			default:
				return { type: "AttemptRejected", row, reason: `unknown_op_${row.op}` };
		}
	} catch (error) {
		/* Terminal, deliberately, and it is the one throw that must not be transient. */
		if (error instanceof MediaBytesLostError)
			return { type: "AttemptRejected", row, reason: "media_bytes_lost" };
		if (error instanceof ApiErrorException) {
			const outcome = classify(error.status, error.error.code);
			switch (outcome.kind) {
				case "terminal":
					return { type: "AttemptRejected", row, reason: outcome.reason };
				case "unauthenticated":
					return { type: "Unauthenticated", row };
				case "transient":
					return failed(row, outcome.reason, error.error.retry_after);
				case "success":
					// Unreachable: `raw()` only throws on `!response.ok`. Treated as transient
					// rather than asserted away, because a row must never be parked by a
					// classification the client got wrong about itself.
					return failed(row, "unexpected_success_without_body");
			}
		}
		// Everything else — a `TypeError` from `fetch` (offline, DNS, TLS, CORS) or an
		// `AbortError`/`TimeoutError` from the deadline below — is transient. Never terminal.
		return failed(row, transientReason(error));
	}
}

function failed(
	row: QueuedRow,
	reason: string,
	retryAfterSeconds?: number | null,
): OutboxEvent {
	return {
		type: "AttemptFailed",
		row,
		reason,
		now: Date.now(),
		...(retryAfterSeconds ? { retryAfterMs: retryAfterSeconds * 1000 } : {}),
	};
}

/**
 * The message's server id, resolved from the local row at attempt time rather than carried in
 * the payload.
 *
 * That is Android's rule for `msg.edit`, `msg.delete` and `msg.react` alike, and it is what
 * lets all three be queued against a message the server has not yet named: the row is keyed on
 * the local identity, so a retry after a reload finds the same row and reads whatever the
 * server has since assigned, with nothing re-minted and nothing re-read from the wire.
 */
async function serverIdFor(localId: string): Promise<string | null> {
	const row = await (await db()).get("messages", localId);
	return row?.server_id ?? null;
}

function instant(value: string | null | undefined): number | null {
	if (!value) return null;
	const parsed = Date.parse(value);
	return Number.isNaN(parsed) ? null : parsed;
}

/**
 * Every non-upload attempt gets its own deadline.
 *
 * `fetch` imposes none, so without this a request that never answers — a connection held open
 * by a middlebox, a laptop resumed with a dead socket — would hold the head of its conversation
 * forever, and every message queued behind it with it. `AbortSignal.timeout()` is the browser's
 * own primitive for it, and the reason it fires as `TimeoutError` matters: that is a throw, not
 * an API refusal, so `classify` never sees it and the row is retried rather than parked.
 */
const ATTEMPT_TIMEOUT_MS = 30_000;

function deadline<T>(work: Promise<T>, ms = ATTEMPT_TIMEOUT_MS): Promise<T> {
	const signal = AbortSignal.timeout(ms);
	return Promise.race([
		work,
		new Promise<never>((_, reject) => {
			signal.addEventListener("abort", () => reject(signal.reason), {
				once: true,
			});
		}),
	]);
}

export type { AckSummary };
