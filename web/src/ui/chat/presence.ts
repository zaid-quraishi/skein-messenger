import { useEffect, useState } from "react";
import { t } from "../../i18n";
import { presence } from "../../protocol/client";

/**
 * The one line of presence a DM shows, fetched on open and never polled.
 *
 * @param peerId the other side of a DM, or null for a group — a group has no presence of any
 *  kind, because an aggregate over five hundred members states nothing a reader can act on
 *  while still disclosing every member's activity.
 */
export function usePresenceText(peerId: string | null): string {
	const [text, setText] = useState("");

	useEffect(() => {
		setText("");
		if (!peerId) return;
		const controller = new AbortController();
		void presence(peerId, controller.signal)
			.then((response) => {
				if (response.presence.state === "online") setText(t("online"));
				else if (
					response.presence.state === "last_seen" &&
					response.presence.last_seen_at
				) {
					// Rendered with no seconds: the value arrives floored to the minute, so
					// showing seconds would claim precision the answer does not carry.
					const at = new Date(response.presence.last_seen_at);
					setText(
						t("last_seen", {
							time: at.toLocaleTimeString([], {
								hour: "2-digit",
								minute: "2-digit",
							}),
						}),
					);
				}
				// Every other state answers 200 with nothing to show, and shows nothing.
			})
			.catch(() => {
				// Terminal for this fetch. A subtitle is not worth a retry loop.
			});
		return () => controller.abort();
	}, [peerId]);

	return text;
}
