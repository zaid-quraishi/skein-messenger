import { useEffect, useState } from "react";
import { inviteCodeFrom } from "../../boot/paths";
import { t } from "../../i18n";
import { joinInvite, previewInvite } from "../../protocol/client";
import type { InvitePreviewResponse } from "../../protocol/wire";
import * as store from "../../store/db";
import { id } from "../../store/map";
import { bump } from "../../store/notify";
import { Avatar } from "../Media";
import { SettingsPage } from "../settings/Chrome";

/**
 * Joining a group by its link.
 *
 * The code is pasted or arrives in the URL, is previewed, and only then joined. A one-step join
 * would mean a link from anywhere puts a person into a room of up to five hundred strangers
 * before they have seen its name, and `GET /invites/{code}` exists precisely so that is not the
 * shape. It is also what makes acting on a code from a URL defensible at all: the reader is
 * told which group they are about to enter and presses Join themselves, so nothing a link can
 * do happens without them.
 */
export function Join({
	code,
	onOpen,
	onClose,
}: {
	/**
	 * A code this boot's URL carried, or null when the reader came through the chat list's `+`
	 * menu and will paste one.
	 */
	code: string | null;
	onOpen: (cid: string) => void;
	onClose: () => void;
}) {
	const [raw, setRaw] = useState(code ?? "");
	const [preview, setPreview] = useState<InvitePreviewResponse | null>(null);
	const [failure, setFailure] = useState<"invalid" | "failed" | null>(null);
	const [busy, setBusy] = useState(false);

	/*
	 * The link's own preview, issued on mount and only for a code that arrived in the URL. It
	 * carries an abort because StrictMode mounts every effect twice and this route is
	 * throttled server-side: two previews for one arrival would spend the reader's allowance
	 * on a duplicate. The pasted path below needs none — it is one gesture, one request.
	 */
	useEffect(() => {
		if (!code) return;
		const controller = new AbortController();
		setBusy(true);
		void previewInvite(code, controller.signal)
			.then((found) => {
				setPreview(found);
				setFailure(null);
			})
			.catch(() => {
				if (!controller.signal.aborted) setFailure("invalid");
			})
			.finally(() => {
				if (!controller.signal.aborted) setBusy(false);
			});
		return () => controller.abort();
	}, [code]);

	const submit = () => {
		// The code inside a pasted link, or the trimmed input when it is not one — the same
		// parser the boot path uses, so the field accepts exactly what a link can carry.
		const value = inviteCodeFrom(raw);
		if (!value) return;
		setBusy(true);
		setFailure(null);
		void (async () => {
			try {
				if (!preview) {
					setPreview(await previewInvite(value));
					return;
				}
				const answer = await joinInvite(value);
				const joined = answer.conversation ?? null;
				const cid = joined ? id(joined.id) : null;
				if (!joined || !cid) {
					setFailure("failed");
					return;
				}
				await store.applyConversationDelta({
					conversations: [joined],
					users: answer.users ?? [],
					removed: [],
					// No cursor: this is one row learned outside the delta, not a page of it,
					// and advancing `since` here would tell the next synchronisation it had
					// already seen everything up to now.
					nextSince: null,
				});
				bump();
				onOpen(cid);
			} catch {
				setFailure(preview ? "failed" : "invalid");
			} finally {
				setBusy(false);
			}
		})();
	};

	return (
		<SettingsPage title={t("join_link_title")} onBack={onClose}>
			{preview ? (
				<>
					<div className="settings-avatar">
						<Avatar
							url={preview.avatar_url}
							name={preview.title ?? t("group_fallback")}
						/>
					</div>
					<div className="info-identity">
						<strong>{preview.title ?? t("group_fallback")}</strong>
						<span className="muted">
							{t("members_count", { count: preview.member_count ?? 0 })}
						</span>
					</div>
				</>
			) : (
				<label className="settings-field">
					<span>{t("join_link_label")}</span>
					<input
						type="text"
						value={raw}
						placeholder={t("join_link_label")}
						disabled={busy}
						onChange={(event) => setRaw(event.target.value)}
					/>
				</label>
			)}

			{/*
			 * `role="alert"` for the settings pane's reason: a refusal that only changes a
			 * colour is a refusal a screen-reader user never hears.
			 */}
			{failure && (
				<p className="settings-error" role="alert">
					{failure === "invalid"
						? t("join_link_invalid")
						: t("join_link_failed")}
				</p>
			)}

			<div className="settings-actions">
				<button type="button" onClick={onClose} disabled={busy}>
					{t("cancel")}
				</button>
				<button
					type="button"
					disabled={busy || raw.trim() === ""}
					onClick={submit}
				>
					{preview ? t("join_group") : t("join_with_link")}
				</button>
			</div>
		</SettingsPage>
	);
}
