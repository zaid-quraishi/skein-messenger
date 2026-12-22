import { useEffect, useRef, useSyncExternalStore } from "react";
import { privacyHref, t } from "../i18n";
import { subscribe } from "../store/notify";
import {
	dismissPolicyNotice,
	getPolicyVersion,
	policyUsed,
} from "../sync/engine";

/**
 * What counts as using the page. `click` as well as `pointerdown` because a screen reader's
 * activation arrives as a click alone; `wheel` and `keydown` because scrolling and typing are
 * use as much as tapping is.
 */
const USE_EVENTS = ["pointerdown", "keydown", "wheel", "click"] as const;

/**
 * Is this box actually on screen? `display: none` anywhere above it says no — the chat list is
 * hidden that way at 760px and below while a conversation is open. `checkVisibility` arrived
 * in Safari 17.4; before it, a box that renders has client rects.
 */
function onScreen(node: HTMLElement): boolean {
	return typeof node.checkVisibility === "function"
		? node.checkVisibility()
		: node.getClientRects().length > 0;
}

/** The one-time policy-change notice. */
export function PolicyNotice() {
	const version = useSyncExternalStore(
		subscribe,
		getPolicyVersion,
		getPolicyVersion,
	);
	const box = useRef<HTMLDivElement>(null);

	useEffect(() => {
		if (version === null) return;
		const onUse = () => {
			const node = box.current;
			if (document.visibilityState !== "visible" || !node || !onScreen(node))
				return;
			policyUsed();
		};
		for (const type of USE_EVENTS)
			document.addEventListener(type, onUse, { capture: true, passive: true });
		return () => {
			for (const type of USE_EVENTS)
				document.removeEventListener(type, onUse, { capture: true });
		};
	}, [version]);

	if (version === null) return null;

	// `%1$s` written as `{policy}`, split so the link sits inline in the sentence rather than
	// after it — the web's rendering of what Android draws as one AnnotatedString.
	const [before, after] = t("policy_updated").split("{policy}");

	return (
		<div ref={box} className="policy-notice" role="status">
			<span className="policy-notice-text">
				{before}
				<a
					className="policy-link"
					href={privacyHref}
					target="_blank"
					rel="noreferrer noopener"
				>
					{t("privacy_policy")}
				</a>
				{after}
			</span>
			<button
				type="button"
				className="policy-notice-dismiss"
				onClick={dismissPolicyNotice}
			>
				{t("policy_notice_dismiss")}
			</button>
		</div>
	);
}
