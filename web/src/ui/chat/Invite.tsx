import { useState } from "react";
import { inviteLinkFor } from "../../boot/paths";
import { t } from "../../i18n";
import {
	config,
	invite,
	resetInvite,
	revokeInvite,
} from "../../protocol/client";

/**
 * The invite link, admin-only.
 *
 * It is a secret that admits anyone holding it, so a pane that loaded it with the roster would
 * put it on screen for every admin who came to do something else. `loaded` separates "this
 * group has no link" from "nobody has asked yet", so the section never claims the first when it
 * means the second — the phone's `inviteLoaded` for the phone's reason.
 */
export function Invite({
	cid,
	onRefused,
}: {
	cid: string;
	onRefused: () => void;
}) {
	const [loaded, setLoaded] = useState(false);
	const [code, setCode] = useState<string | null>(null);
	const [origin, setOrigin] = useState<string | null>(null);
	const [busy, setBusy] = useState(false);
	/* What the last press of Copy did. */
	const [copyResult, setCopyResult] = useState<"copied" | "failed" | null>(
		null,
	);

	const run = (call: () => Promise<string | null>) => {
		setBusy(true);
		setCopyResult(null);
		void (async () => {
			try {
				setCode(await call());
				setLoaded(true);
			} catch {
				onRefused();
			} finally {
				setBusy(false);
			}
		})();
	};

	const show = () => {
		run(async () => {
			/*
			 * Two reads, and the origin's failure must not lose the code: a client that could
			 * not reach `/config` still has something to show, and `link` falls back to the
			 * bare code when `origin` is null. So the config read is caught here rather than
			 * being allowed to reject the pair.
			 */
			const [answer, runtime] = await Promise.all([
				invite(cid),
				config().catch(() => null),
			]);
			setOrigin(runtime?.web_url ?? null);
			return answer.code ?? null;
		});
	};

	/*
	 * Built by the module that PARSES it, so the path constant has one definition: a builder
	 * and a reader that each spelled `/app/join/` for themselves would drift apart on the day
	 * it moved, and the link an admin hands out would stop being the link either client reads.
	 */
	const link = code === null ? null : inviteLinkFor(origin, code);

	const copy = () => {
		if (!link) return;
		// `navigator.clipboard` is absent on an insecure origin and in some embedded views,
		// and present-but-rejecting in more cases than that. The link is on screen and
		// selectable either way, so a refusal costs the reader a gesture rather than the
		// feature — which is what `copy_failed` says, beside the button, instead of the pane's
		// write refusal.
		setCopyResult(null);
		void navigator.clipboard
			?.writeText(link)
			.then(() => setCopyResult("copied"))
			.catch(() => setCopyResult("failed"));
	};

	return (
		<>
			<h3 className="settings-section">{t("invite_link")}</h3>
			<p className="muted settings-note">{t("invite_link_note")}</p>
			{!loaded ? (
				<div className="settings-actions">
					<button type="button" disabled={busy} onClick={show}>
						{t("invite_show")}
					</button>
				</div>
			) : (
				<>
					{/*
					 * The link is TEXT and never an anchor: it is this client's own address,
					 * the reader is already inside the client, and a link that navigated away
					 * from the app in order to come back to it is a worse control than one
					 * that can be read and copied.
					 */}
					<p className="settings-note invite-link">
						{link ?? t("invite_none")}
					</p>
					<div className="settings-actions">
						{link && (
							<button type="button" disabled={busy} onClick={copy}>
								{copyResult === "copied" ? t("copied") : t("copy")}
							</button>
						)}
						<button
							type="button"
							disabled={busy}
							onClick={() =>
								run(async () => (await resetInvite(cid)).code ?? null)
							}
						>
							{code === null ? t("invite_create") : t("invite_reset")}
						</button>
						{code !== null && (
							<button
								type="button"
								className="settings-danger"
								disabled={busy}
								onClick={() =>
									run(async () => {
										await revokeInvite(cid);
										return null;
									})
								}
							>
								{t("invite_revoke")}
							</button>
						)}
					</div>
					{/*
					 * Beside the button and never in the pane's error slot: this is about the
					 * clipboard, and that slot is about a request.
					 */}
					{copyResult === "failed" && (
						<p className="settings-note">{t("copy_failed")}</p>
					)}
				</>
			)}
		</>
	);
}
