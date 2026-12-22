import { useState } from "react";
import { t } from "../../i18n";
import { acceptConversation, block } from "../../protocol/client";
import { bump } from "../../store/notify";
import { conversationDelta } from "../../sync/engine";
import { Avatar } from "../Media";

/**
 * The banner on an open message request.
 *
 * Who is asking — their photograph, their name, their `@handle` — the sentence "wants to send
 * you messages", and two buttons: Accept and Block. There is no third, because there is no
 * decline verb on this API: declining IS blocking, which already exists and already has its own
 * copy.
 *
 * Accept calls the endpoint and then pulls the conversation delta; nothing here patches the
 * stored row.
 */
export function RequestBanner({
	cid,
	peerId,
	name,
	handle,
	avatarUrl,
	deleted,
	onBlocked,
}: {
	cid: string;
	/**
	 * The requester — `null` only for a conversation whose participant rows have not arrived,
	 * which is what withholds Block rather than offering one that names nobody.
	 */
	peerId: string | null;
	name: string;
	handle: string | null;
	avatarUrl: string | null;
	/**
	 * The tombstone: a request is always a DM, so this is the peer's own `deleted`, passed
	 * through rather than re-derived — the caller already resolved `peer` to build `name` and
	 * `handle`.
	 */
	deleted?: boolean;
	/**
	 * Called after the block lands. The conversation pane closes; see the header for why that
	 * is all this can honestly do.
	 */
	onBlocked?: () => void;
}) {
	const [busy, setBusy] = useState(false);
	const [refused, setRefused] = useState(false);
	const [confirming, setConfirming] = useState(false);

	const accept = () => {
		setBusy(true);
		setRefused(false);
		void acceptConversation(cid)
			// One delta, after the 204. It is cursor-driven and idempotent, so an extra pass
			// costs one request and can duplicate nothing — and the row it brings back is what
			// unmounts this banner.
			.then(() => conversationDelta().then(bump, () => undefined))
			.catch(() => setRefused(true))
			.finally(() => setBusy(false));
	};

	const blockThem = () => {
		if (!peerId) return;
		setBusy(true);
		setRefused(false);
		void block(peerId)
			.then(() => {
				setConfirming(false);
				onBlocked?.();
			})
			.catch(() => setRefused(true))
			.finally(() => setBusy(false));
	};

	return (
		<div className="request-banner">
			<div className="request-who">
				<Avatar url={avatarUrl} name={name} deleted={deleted === true} />
				<span className="settings-card-text">
					<strong>{name}</strong>
					{handle && <span className="muted">{`@${handle}`}</span>}
					<span className="muted">{t("request_wants_to_message")}</span>
				</span>
			</div>

			{refused && (
				<p className="settings-error" role="alert">
					{t("settings_write_failed")}
				</p>
			)}

			{confirming ? (
				/*
				 * The pane's own confirm block, borrowed whole: same frame, same two buttons,
				 * same sentence — this is the same decision in a different place.
				 */
				<div className="settings-confirm">
					<p>{t("block_confirm_title", { name })}</p>
					<p>{t("block_confirm_body")}</p>
					<div className="settings-actions">
						<button
							type="button"
							disabled={busy}
							onClick={() => setConfirming(false)}
						>
							{t("cancel")}
						</button>
						<button
							type="button"
							className="settings-danger"
							disabled={busy}
							onClick={blockThem}
						>
							{t("block")}
						</button>
					</div>
				</div>
			) : (
				<div className="settings-actions">
					<button type="button" disabled={busy} onClick={accept}>
						{busy ? t("settings_saving") : t("request_accept")}
					</button>
					{/*
					 * Absent rather than disabled when there is nobody to name: a conversation
					 * whose participants have not arrived yet cannot be blocked, and a control
					 * that can only fail is this tree's standing prohibition.
					 */}
					{peerId && (
						<button
							type="button"
							className="settings-danger"
							disabled={busy}
							onClick={() => setConfirming(true)}
						>
							{t("block")}
						</button>
					)}
				</div>
			)}
		</div>
	);
}
