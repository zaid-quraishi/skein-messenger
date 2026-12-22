import * as api from "./protocol/client";

/** The typing signal's sending half. */

/** How often a non-empty composer re-posts while it stays non-empty. */
export const TYPING_REFRESH_MS = 6_000;

/**
 * The typing gate: the tab is not backgrounded and the window is not behind another
 * application.
 *
 * Pure, and takes its two facts rather than reading them, so every combination is testable
 * where there is no document — and so that it reads as the one rule it is rather than as two
 * conditions that drifted together.
 */
export function canSignalTyping(visible: boolean, focused: boolean): boolean {
	return visible && focused;
}

/**
 * Signal typing for one conversation while its composer is non-empty — the wiring a composer
 * should use, from an effect keyed on the conversation and on whether the composer is
 * non-empty.
 */
export function watchTyping(cid: string, composing: boolean): () => void {
	if (!composing) return () => {};

	let signalled = false;
	const post = (on: boolean): void => {
		void api.typing(cid, on).catch(() => {
			// Absorbed, never retried. See this module's header for why a 429 in particular is
			// harmless: it is outside the client-error budget, and the receiver's timeout is
			// 2.5 × the refresh so two lost posts do not clear a live indicator.
		});
	};

	const refresh = (): void => {
		if (
			!canSignalTyping(
				document.visibilityState === "visible",
				document.hasFocus(),
			)
		)
			return;
		signalled = true;
		post(true);
	};

	refresh();
	const timer = setInterval(refresh, TYPING_REFRESH_MS);

	return () => {
		clearInterval(timer);
		if (signalled) post(false);
	};
}
