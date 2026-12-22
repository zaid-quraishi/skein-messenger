import type { SocketEvent } from "../protocol/frames";

/**
 * Whether an arriving message wakes this browser — one pure function, and it is where the rules
 * live.
 */
export interface NotifyState {
	/**
	 * Epoch millis until which this browser posts nothing, or null. Device-local, exactly as
	 * the phone's pause is handset-local.
	 */
	pausedUntil: number | null;
	/**
	 * Conversation id → its `muted_until`, or null.
	 *
	 * A map rather than the single value the caller happens to need, because the shape of the
	 * state is what the rule is written against and a table test wants to vary which
	 * conversation a frame names. `notify/index.ts` fills it with the one row the frame names
	 * — reading every conversation for each arriving message would be a table scan per message
	 * to answer a question about one of them.
	 */
	muted: ReadonlyMap<string, number | null>;
	/**
	 * The conversations that are still unaccepted REQUESTS.
	 *
	 * A set of ids rather than one boolean, on `muted`'s rule and for its reason: the shape of
	 * the state is what the rule is written against, and a table test wants to vary which
	 * conversation the frame names without the row's name becoming a lie. The shell fills it
	 * with the one row the frame names, exactly as it fills `muted`.
	 */
	requests: ReadonlySet<string>;
	/**
	 * The conversations the reader has archived. A set, on `requests`' rule and for its
	 * reason; the shell fills it with the one row the frame names.
	 */
	archived: ReadonlySet<string>;
	/**
	 * The conversation open in the right pane, or null when the pane shows settings, an empty
	 * state, or nothing.
	 */
	openCid: string | null;
	/** `document.visibilityState === "visible"`. */
	visible: boolean;
	/** This session's own user id. */
	me: string;
	now: number;
}

export function shouldNotify(
	frame: Extract<SocketEvent, { t: "msg.new" }>,
	state: NotifyState,
): boolean {
	if (state.pausedUntil !== null && state.pausedUntil > state.now) return false;

	const mutedUntil = state.muted.get(frame.cid) ?? null;
	if (mutedUntil !== null && mutedUntil > state.now) return false;

	// The request gate, beside the mute because it is the same kind of rule — server state
	// about the conversation the frame names — and above the sender tests because it is about
	// the CONVERSATION rather than about the message. It does not depend on who sent: while a
	// conversation is unaccepted, nothing in it wakes this browser.
	if (state.requests.has(frame.cid)) return false;

	// The archive, the same kind of rule as the two above — server state about the
	// conversation — with the one pierce the `organisation` delta gives it: a mention. Ids are
	// compared as strings, because the resolved list arrives as bare JSON numbers.
	if (
		state.archived.has(frame.cid) &&
		!(frame.message.mentions ?? []).some((each) => String(each) === state.me)
	)
		return false;

	/*
	 * A system row is refused, and it is the one rule here that is about the CONTENT rather
	 * than about the reader's intent.
	 *
	 * A system message's body is machine-readable JSON that the reading client words for itself
	 * (`ui/systemLine.tsx`), so posting one would put a wire descriptor on a user's desktop —
	 * `{"kind":"member_added",…}` in a notification bubble. It also has no sender to name. Both
	 * halves of a notification are therefore unavailable, which makes "do not post" the only
	 * coherent answer rather than a preference.
	 */
	const sender = frame.message.sender_id;
	if (sender === null || sender === undefined) return false;
	if (String(sender) === state.me) return false;

	if (state.openCid === frame.cid && state.visible) return false;

	return true;
}
