import { type Key, t } from "../../i18n";
import { setDisappearTimer } from "../../protocol/client";
import * as store from "../../store/db";
import type { LocalConversation } from "../../store/map";
import { bump } from "../../store/notify";

const DISAPPEAR_OPTIONS: readonly (readonly [number | null, Key])[] = [
	[null, "disappear_off"],
	[86_400, "disappear_24h"],
	[604_800, "disappear_7d"],
	[7_776_000, "disappear_90d"],
];

/** The disappearing-timer picker, one implementation used from two places. */
export function Disappearing({
	conversation,
	onPick,
	onKeyDown,
}: {
	conversation: LocalConversation;
	/**
	 * Called before the write, so a menu can close on the gesture rather than on the response
	 * — the answer is a network round trip away and the reader has finished.
	 */
	onPick?: () => void;
	/**
	 * The host's Escape handler, hung on the controls because those are the elements that hold
	 * focus. See `HeaderMenu` for why it is not on the panel.
	 */
	onKeyDown?: (event: React.KeyboardEvent) => void;
}) {
	const pick = (seconds: number | null) => {
		onPick?.();
		void (async () => {
			// The value to put back if the call is refused. Captured BEFORE the optimistic
			// write, because after it the store holds the guess rather than the truth.
			const previous = conversation.disappear_seconds ?? null;

			await store.setDisappearSeconds(conversation.id, seconds);
			bump();
			try {
				await setDisappearTimer(conversation.id, seconds);
			} catch {
				// Silent to the reader, and the state on screen is once again the state the
				// server holds. The pane's own refusal line covers the case where a reader is
				// looking at a page rather than at a menu that has already closed.
				await store.setDisappearSeconds(conversation.id, previous);
				bump();
			}
		})();
	};

	return (
		<>
			<strong>{t("action_disappearing")}</strong>
			<p className="muted">{t("disappear_note")}</p>
			{DISAPPEAR_OPTIONS.map(([seconds, label]) => (
				<label className="menu-option" key={String(seconds)}>
					{/*
					 * Real radios rather than hand-rolled ARIA: one exclusive choice is
					 * exactly what the element means, and `name` scopes the group to this
					 * conversation. No <form> — this client has none, and the build's
					 * `form-action 'none'` is the standing guard on that.
					 */}
					<input
						type="radio"
						name={`disappear-${conversation.id}`}
						checked={conversation.disappear_seconds === seconds}
						onChange={() => pick(seconds)}
						{...(onKeyDown ? { onKeyDown } : {})}
					/>
					{t(label)}
				</label>
			))}
		</>
	);
}
