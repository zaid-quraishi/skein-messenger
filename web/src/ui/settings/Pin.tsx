import { useEffect, useState } from "react";
import { t } from "../../i18n";
import { clearPin, pinArmed, setPin } from "../../protocol/client";
import { SettingsPage } from "./Chrome";

/**
 * The two-step PIN.
 *
 * `GET /me/pin` answers `{enabled}` and nothing else, because the server holds a hash and there
 * is no route on this API that reads a PIN back. So this page has exactly two states to render
 * — armed, not armed — and "change" is the same request as "set".
 */
const SIX_DIGITS = /^[0-9]{6}$/;

export function Pin({ onBack }: { onBack: () => void }) {
	const [armed, setArmed] = useState<boolean | null>(null);
	const [entered, setEntered] = useState("");
	const [again, setAgain] = useState("");
	const [problem, setProblem] = useState<"invalid" | "mismatch" | null>(null);
	const [confirming, setConfirming] = useState(false);
	const [busy, setBusy] = useState(false);
	const [refused, setRefused] = useState(false);

	useEffect(() => {
		const controller = new AbortController();
		void pinArmed(controller.signal)
			.then((response) => setArmed(response.enabled))
			.catch(() => {});
		return () => controller.abort();
	}, []);

	const arm = () => {
		if (!SIX_DIGITS.test(entered)) {
			setProblem("invalid");
			return;
		}
		if (entered !== again) {
			setProblem("mismatch");
			return;
		}
		setProblem(null);
		setRefused(false);
		setBusy(true);
		void setPin(entered)
			.then(() => {
				setArmed(true);
				setEntered("");
				setAgain("");
			})
			.catch(() => setRefused(true))
			.finally(() => setBusy(false));
	};

	const disarm = () => {
		setRefused(false);
		setBusy(true);
		void clearPin()
			.then(() => {
				setArmed(false);
				setConfirming(false);
			})
			.catch(() => setRefused(true))
			.finally(() => setBusy(false));
	};

	return (
		<SettingsPage
			title={t("privacy_two_step_pin")}
			onBack={onBack}
			nested
			refused={refused}
		>
			<p className="settings-note">{t("pin_title")}</p>
			{/*
			 * The note names the absence of recovery, which is the one warning a user gets and
			 * the reason it sits above the fields rather than beside the button. Android's
			 * `two_step_pin_note`, verbatim in both languages.
			 */}
			<p className="muted settings-note">{t("pin_note")}</p>

			<label className="settings-field">
				<span>{t("pin_label")}</span>
				{/*
				 * Masked, and `inputMode` numeric so a handset offers digits: this is a
				 * credential being typed on a screen somebody may be standing behind.
				 * `autoComplete="off"` because a browser offering to remember it would put the
				 * one value with no recovery path into a store this page does not own.
				 */}
				<input
					type="password"
					inputMode="numeric"
					autoComplete="off"
					maxLength={6}
					value={entered}
					disabled={busy}
					onChange={(event) => setEntered(event.target.value)}
				/>
			</label>
			<label className="settings-field">
				<span>{t("pin_confirm_label")}</span>
				<input
					type="password"
					inputMode="numeric"
					autoComplete="off"
					maxLength={6}
					value={again}
					disabled={busy}
					onChange={(event) => setAgain(event.target.value)}
				/>
			</label>
			{problem && (
				<p className="settings-error" role="alert">
					{problem === "invalid" ? t("pin_invalid") : t("pin_mismatch")}
				</p>
			)}

			<div className="settings-actions">
				<button type="button" disabled={busy} onClick={arm}>
					{/*
					 * "Change" once one is armed: it is the same request, and a button
					 * offering to SET a PIN that already exists would describe the wrong thing
					 * happening.
					 */}
					{armed ? t("pin_change") : t("pin_set")}
				</button>
			</div>

			{armed &&
				(confirming ? (
					<div className="settings-confirm">
						<p>{t("pin_turn_off_confirm")}</p>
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
								onClick={disarm}
							>
								{t("settings_confirm")}
							</button>
						</div>
					</div>
				) : (
					<div className="settings-actions">
						<button
							type="button"
							className="settings-danger"
							disabled={busy}
							onClick={() => setConfirming(true)}
						>
							{t("pin_turn_off")}
						</button>
					</div>
				))}
		</SettingsPage>
	);
}
