import { useId, useState } from "react";
import { type Key, t } from "../../i18n";
import { block, report } from "../../protocol/client";
import type { ReportReason } from "../../protocol/wire";

/**
 * Reporting a person or a message.
 *
 * The DM info pane reports the peer, a group member row reports that member, and the message
 * menu reports a message — and the only thing that changes is what the payload names:
 * `{reported_user_id}`, plus `conversation_id` where there is one, plus `message_id` where the
 * gesture was about a message.
 */

/**
 * The picker's rows: the wire value, and the key the reader sees. Grown only when the server's
 * closed set grows — {@link ReportReason} makes that a compile error rather than a `422`.
 */
const REASONS: readonly { value: ReportReason; label: Key }[] = [
	{ value: "spam", label: "report_reason_spam" },
	{ value: "harassment", label: "report_reason_harassment" },
	{ value: "other", label: "report_reason_other" },
];

/**
 * The server's own bound (`FileReport::NOTE_MAX`), applied here so a reader is stopped by the
 * field rather than by a `422` after typing six hundred characters.
 */
const NOTE_MAX = 500;

export function ReportDialog({
	userId,
	name,
	cid,
	messageId,
	onClose,
	onBlocked,
}: {
	/**
	 * Who is being reported. A string here like every id on this client; the request builder
	 * makes it the number the server validates.
	 */
	userId: string;
	/**
	 * What to call them in the Block offer — a display name, a handle, or the "Someone"
	 * fallback. It is copy and never reaches the payload.
	 */
	name: string;
	/**
	 * The conversation the report is about, when the gesture had one. Required by the server
	 * whenever a message is named, which is why the two travel together.
	 */
	cid?: string | null;
	/**
	 * The server id of the message being reported, for the message-menu entry only. A message
	 * this device has not had acknowledged has no such id and cannot be reported — the caller
	 * withholds the control rather than sending null.
	 */
	messageId?: string | null;
	onClose: () => void;
	/**
	 * The block landed. Only the DM info pane passes one: it holds the block state it read on
	 * open, and without this its Block row would still offer to block somebody who now is.
	 */
	onBlocked?: () => void;
}) {
	const [reason, setReason] = useState<ReportReason | null>(null);
	const [note, setNote] = useState("");
	const [busy, setBusy] = useState(false);
	const [refused, setRefused] = useState(false);
	const [sent, setSent] = useState<number | null>(null);
	const [blocked, setBlocked] = useState(false);
	/**
	 * Radios are grouped by `name`, and two dialogs open at once — a member row's and the
	 * pane's — would otherwise share one group and clear each other's choice.
	 */
	const group = useId();

	const send = () => {
		if (!reason) return;
		setBusy(true);
		setRefused(false);
		void report({
			reported_user_id: userId,
			conversation_id: cid ?? null,
			message_id: messageId ?? null,
			reason,
			// Empty and absent are the same statement, and only one of them should reach the
			// row. `trim()` first, so a note of three spaces is absence rather than content.
			note: note.trim() === "" ? null : note.trim(),
		})
			.then((response) => setSent(response.report_id))
			.catch(() => setRefused(true))
			.finally(() => setBusy(false));
	};

	const blockThem = () => {
		setBusy(true);
		setRefused(false);
		void block(userId)
			.then(() => {
				setBlocked(true);
				onBlocked?.();
			})
			.catch(() => setRefused(true))
			.finally(() => setBusy(false));
	};

	return (
		<div className="report-panel">
			{sent === null ? (
				<>
					{/*
					 * A `<fieldset>` with a `<legend>`, which is the folder picker's own
					 * markup one pane along: three radios sharing a `name` are a group to the
					 * browser and an unlabelled run of controls to a screen reader, and the
					 * legend is the question rather than a heading floating above it.
					 */}
					<fieldset className="settings-group">
						<legend>{t("report_reason")}</legend>
						{REASONS.map((row) => (
							<label className="settings-option" key={row.value}>
								<input
									type="radio"
									name={group}
									checked={reason === row.value}
									disabled={busy}
									onChange={() => setReason(row.value)}
								/>
								{t(row.label)}
							</label>
						))}
					</fieldset>

					<label className="settings-field">
						<span>{t("report_note_label")}</span>
						{/*
						 * A textarea and no `<form>`, this client's standing rule: the build's
						 * `form-action 'none'` refuses a form's default submission, so a form
						 * would look like it worked in development and do nothing in
						 * production.
						 */}
						<textarea
							rows={3}
							maxLength={NOTE_MAX}
							value={note}
							disabled={busy}
							onChange={(event) => setNote(event.target.value)}
						/>
					</label>
					<p className="muted settings-count">
						{t("char_count", { length: note.length, max: NOTE_MAX })}
					</p>

					{refused && (
						/*
						 * `role="alert"` rather than a colour: a refusal only a sighted reader
						 * notices is a refusal, and this is the only evidence the report did
						 * not go. The pane's own `refused` line is not reachable from here —
						 * this dialog is rendered in three places, one of which is a
						 * transcript.
						 */
						<p className="settings-error" role="alert">
							{t("report_failed")}
						</p>
					)}

					<div className="settings-actions">
						<button type="button" disabled={busy} onClick={onClose}>
							{t("cancel")}
						</button>
						{/*
						 * Disabled until a reason is chosen: the server's set is closed and
						 * there is no default that would be honest for somebody who has not
						 * said.
						 */}
						<button
							type="button"
							className="settings-danger"
							disabled={busy || reason === null}
							onClick={send}
						>
							{busy ? t("settings_saving") : t("report_send")}
						</button>
					</div>
				</>
			) : (
				<>
					<p className="report-sent" role="status">
						{t("report_sent", { id: sent })}
					</p>
					{blocked ? (
						<>
							<p className="report-sent" role="status">
								{t("report_blocked", { name })}
							</p>
							<div className="settings-actions">
								<button type="button" onClick={onClose}>
									{t("report_done")}
								</button>
							</div>
						</>
					) : (
						<>
							<p className="muted">{t("report_block_offer", { name })}</p>
							{refused && (
								<p className="settings-error" role="alert">
									{t("settings_write_failed")}
								</p>
							)}
							<div className="settings-actions">
								<button type="button" disabled={busy} onClick={onClose}>
									{t("report_not_now")}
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
						</>
					)}
				</>
			)}
		</div>
	);
}
