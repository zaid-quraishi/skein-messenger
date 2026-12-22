import type { LocalConversation } from "../../store/db";

/**
 * Whether this user may pin and set the disappearing timer here — the server's gate mirrored,
 * never invented.
 *
 * One predicate for both, because the server has one. `PinMessage` and `SetDisappearTimer`
 * carry the identical authorisation — either side of a DM, admins only in a group — and both
 * fold every refusal into the same 404 a stranger gets, so two copies of the mirror here would
 * be two things to keep in step with a single server rule. That is exactly the drift a mirrored
 * gate is most likely to suffer, and Android avoids it the same way: its timer affordance reads
 * the `canPin` flow rather than a flow of its own.
 */
export function canAdminister(
	conversation: LocalConversation | undefined,
	me: string,
): boolean {
	if (!conversation) return false;
	return (
		conversation.type === "dm" ||
		conversation.participants.some(
			(participant) =>
				participant.user_id === me && participant.role === "admin",
		)
	);
}

/**
 * May this user send into this conversation?
 *
 * Android's predicate term for term (`ConversationViewModel.canSend`): the room is open unless
 * its admins closed it, and an admin is never closed out of their own room. A DM is served
 * `members_can_send: true` on every delta, so it is never gated by this and needs no type test
 * here.
 */
export function canSend(conversation: LocalConversation, me: string): boolean {
	if (conversation.members_can_send !== false) return true;
	return conversation.participants.some(
		(participant) => participant.user_id === me && participant.role === "admin",
	);
}
