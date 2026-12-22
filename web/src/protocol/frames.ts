import type { WireMessage, WirePin, WirePoll, WireReaction } from "./wire";

export const FrameType = {
	MSG_NEW: "msg.new",
	MSG_EDIT: "msg.edit",
	MSG_DELETE: "msg.delete",
	READ_UPDATE: "read.update",
	DELIVERED_UPDATE: "delivered.update",
	/** The group aggregate: one frame per advance instead of one per member per advance. */
	TICKS_UPDATE: "ticks.update",
	TYPING: "typing",
	REACTION_UPDATE: "reaction.update",
	POLL_UPDATE: "poll.update",
	PIN_UPDATE: "pin.update",
	CONV_CHANGED: "conv.changed",
	CONN_CLOSE: "conn.close",
	CALL_OFFER: "call.offer",
	CALL_ANSWER: "call.answer",
	CALL_ICE: "call.ice",
	CALL_END: "call.end",
} as const;

export const KNOWN: ReadonlySet<string> = new Set(Object.values(FrameType));

export const PROTOCOL_VERSION = 1;

export type SocketEvent =
	| { t: "msg.new"; cid: string; message: WireMessage }
	| {
			t: "msg.edit";
			cid: string;
			messageId: string;
			seq: number;
			rev: number;
			editedAt: string | null;
			body: string | null;
	  }
	| {
			t: "msg.delete";
			cid: string;
			messageId: string;
			seq: number;
			rev: number;
			deletedAt: string | null;
	  }
	| {
			t: "read.update";
			cid: string;
			userId: string;
			seq: number;
			at: string | null;
	  }
	| {
			t: "delivered.update";
			cid: string;
			userId: string;
			seq: number;
			at: string | null;
	  }
	| { t: "ticks.update"; cid: string; readSeq: number; deliveredSeq: number }
	| { t: "typing"; cid: string; userId: string; on: boolean }
	| {
			t: "reaction.update";
			cid: string;
			messageId: string;
			rev: number;
			reactions: WireReaction[];
	  }
	| {
			t: "poll.update";
			cid: string;
			messageId: string;
			rev: number;
			poll: WirePoll;
	  }
	| {
			t: "pin.update";
			cid: string;
			messageId: string;
			rev: number;
			/**
			 * The pin object while pinned, `null` on an unpin — not optional, because on this
			 * frame the absence of a pin is a thing the server says rather than a thing it
			 * omits. See {@link decodeFrame}'s arm.
			 */
			pinned: WirePin | null;
	  }
	| { t: "conv.changed"; cid: string }
	| { t: "conn.close"; reason: string | null }
	| {
			t: "call.offer";
			cid: string;
			callId: number;
			callerUserId: string;
			callerName: string;
			sdp: string;
			callKind: "voice" | "video";
	  }
	| {
			t: "call.answer";
			cid: string;
			callId: number;
			sdp: string;
			answeredBy: string;
	  }
	| {
			t: "call.ice";
			cid: string;
			callId: number;
			candidate: string;
			fromUserId: string;
	  }
	| { t: "call.end"; cid: string; callId: number; reason: string };

type Payload = Record<string, unknown>;

/** Ids arrive as strings or as bare JSON numbers; see `wire.ts`'s header. */
function str(payload: Payload, key: string): string | null {
	const value = payload[key];
	if (typeof value === "string") return value;
	if (typeof value === "number") return String(value);
	return null;
}

function num(payload: Payload, key: string): number | null {
	const value = payload[key];
	if (typeof value === "number") return value;
	if (
		typeof value === "string" &&
		value !== "" &&
		Number.isFinite(Number(value))
	) {
		return Number(value);
	}
	return null;
}

function bool(payload: Payload, key: string, fallback: boolean): boolean {
	const value = payload[key];
	if (typeof value === "boolean") return value;
	if (typeof value === "string")
		return value.toLowerCase() === "true" || value === "1";
	return fallback;
}

/** @returns null for anything to be discarded. Never a partially-populated event. */
export function decodeFrame(
	event: string,
	d: Payload,
	cid: string | null,
): SocketEvent | null {
	switch (event) {
		case FrameType.MSG_NEW: {
			const message = d as unknown as WireMessage;
			if (message.id === undefined || message.id === null) return null;
			const conversation =
				message.conversation_id !== undefined &&
				message.conversation_id !== null
					? String(message.conversation_id)
					: cid;
			if (!conversation) return null;
			return { t: "msg.new", cid: conversation, message };
		}

		case FrameType.MSG_EDIT: {
			const messageId = str(d, "message_id");
			const seq = num(d, "seq");
			const rev = num(d, "rev");
			if (!cid || messageId === null || seq === null || rev === null)
				return null;
			return {
				t: "msg.edit",
				cid,
				messageId,
				seq,
				rev,
				editedAt: str(d, "edited_at"),
				body: str(d, "body"),
			};
		}

		case FrameType.MSG_DELETE: {
			const messageId = str(d, "message_id");
			const seq = num(d, "seq");
			const rev = num(d, "rev");
			if (!cid || messageId === null || seq === null || rev === null)
				return null;
			return {
				t: "msg.delete",
				cid,
				messageId,
				seq,
				rev,
				deletedAt: str(d, "deleted_at"),
			};
		}

		case FrameType.READ_UPDATE:
		case FrameType.DELIVERED_UPDATE: {
			const userId = str(d, "user_id");
			const seq = num(d, "seq");
			if (!cid || userId === null || seq === null) return null;
			return {
				t: event === FrameType.READ_UPDATE ? "read.update" : "delivered.update",
				cid,
				userId,
				seq,
				at: str(d, "at"),
			};
		}

		case FrameType.TICKS_UPDATE: {
			// Both integers are always present; a frame missing either is discarded whole
			// rather than half-applied, like every other frame in this dispatcher.
			const readSeq = num(d, "read_seq");
			const deliveredSeq = num(d, "delivered_seq");
			if (!cid || readSeq === null || deliveredSeq === null) return null;
			return { t: "ticks.update", cid, readSeq, deliveredSeq };
		}

		case FrameType.TYPING: {
			const userId = str(d, "user_id");
			if (!cid || userId === null) return null;
			return { t: "typing", cid, userId, on: bool(d, "on", true) };
		}

		case FrameType.REACTION_UPDATE: {
			const messageId = str(d, "message_id");
			const rev = num(d, "rev");
			const reactions = d.reactions;
			// The payload carries an ARRAY, so it is checked as one: reading it with the
			// primitive accessors above would turn every populated frame into an empty list,
			// and every chip into a clear.
			if (
				!cid ||
				messageId === null ||
				rev === null ||
				!Array.isArray(reactions)
			)
				return null;
			return {
				t: "reaction.update",
				cid,
				messageId,
				rev,
				reactions: reactions as WireReaction[],
			};
		}

		case FrameType.POLL_UPDATE: {
			const messageId = str(d, "message_id");
			const rev = num(d, "rev");
			const poll = d.poll;
			// The payload carries an OBJECT holding an array, so both are checked as such: the
			// primitive accessors above would read either as null and turn every populated
			// frame into an empty tally — a vote arriving as a retraction.
			if (
				!cid ||
				messageId === null ||
				rev === null ||
				typeof poll !== "object" ||
				poll === null ||
				!Array.isArray((poll as WirePoll).options)
			)
				return null;
			return {
				t: "poll.update",
				cid,
				messageId,
				rev,
				poll: poll as WirePoll,
			};
		}

		case FrameType.PIN_UPDATE: {
			const messageId = str(d, "message_id");
			const rev = num(d, "rev");
			const pinned = d.pinned;
			/*
			 * `pinned` is an object or an explicit `null`, and the difference between those two
			 * and a MISSING key is what this check is for. `FanOutPin` states the convention it
			 * is enforcing: the frame always carries the key, because "a frame that omitted it
			 * on unpin would be indistinguishable from a frame about something else". So a
			 * payload with no `pinned` at all is not an unpin — it is a frame this client does
			 * not understand, and it is discarded whole like every other malformed frame here
			 * rather than applied as a clear.
			 */
			const stated =
				pinned === null ||
				(typeof pinned === "object" && !Array.isArray(pinned));
			if (!cid || messageId === null || rev === null || !stated) return null;
			return {
				t: "pin.update",
				cid,
				messageId,
				rev,
				pinned: pinned as WirePin | null,
			};
		}

		// Nothing is read from `d`: the frame's only content is WHICH conversation changed,
		// and even that is advisory — the delta it prompts is cursor-based and carries every
		// row that moved. A frame without a `cid` is discarded, the rule every scoped frame
		// here keeps.
		case FrameType.CONV_CHANGED:
			return cid ? { t: "conv.changed", cid } : null;

		case FrameType.CONN_CLOSE:
			return { t: "conn.close", reason: str(d, "reason") };

		case FrameType.CALL_OFFER: {
			const callId = num(d, "call_id");
			const sdp = str(d, "sdp");
			const caller = d.caller;
			if (
				!cid ||
				callId === null ||
				sdp === null ||
				typeof caller !== "object" ||
				caller === null ||
				Array.isArray(caller)
			)
				return null;
			const callerRecord = caller as Payload;
			const callerUserId = str(callerRecord, "user_id");
			if (callerUserId === null) return null;
			return {
				t: "call.offer",
				cid,
				callId,
				callerUserId,
				callerName: str(callerRecord, "display_name") ?? "",
				sdp,
				callKind: str(d, "kind") === "video" ? "video" : "voice",
			};
		}

		case FrameType.CALL_ANSWER: {
			const callId = num(d, "call_id");
			const sdp = str(d, "sdp");
			const answeredBy = str(d, "answered_by");
			if (!cid || callId === null || sdp === null || answeredBy === null)
				return null;
			return { t: "call.answer", cid, callId, sdp, answeredBy };
		}

		case FrameType.CALL_ICE: {
			const callId = num(d, "call_id");
			const candidate = str(d, "candidate");
			const fromUserId = str(d, "from");
			if (!cid || callId === null || candidate === null || fromUserId === null)
				return null;
			return { t: "call.ice", cid, callId, candidate, fromUserId };
		}

		case FrameType.CALL_END: {
			const callId = num(d, "call_id");
			const reason = str(d, "reason");
			if (!cid || callId === null || reason === null) return null;
			return { t: "call.end", cid, callId, reason };
		}

		default:
			return null;
	}
}
