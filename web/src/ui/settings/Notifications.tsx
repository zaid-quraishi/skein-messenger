import { useState } from "react";
import { t } from "../../i18n";
import * as notify from "../../notify";
import { SettingsPage } from "./Chrome";

/**
 * Notifications.
 *
 * Enabling and pausing are statements about the device — "nothing may make this screen light up
 * right now" — exactly as the phone's pause is about the handset. They live in `localStorage`
 * under one key and are read with a `try`/`catch`, because storage can be blocked outright and
 * a browser that cannot persist a preference must still work for the life of the tab.
 */
export function Notifications({ onBack }: { onBack: () => void }) {
	const [prefs, setPrefs] = useState(notify.readPrefs);
	const [permission, setPermission] = useState(notify.permission);

	const apply = (next: notify.NotifyPrefs) => {
		notify.writePrefs(next);
		setPrefs(next);
	};

	const toggle = (wanted: boolean) => {
		if (!wanted) {
			apply({ ...prefs, enabled: false });
			return;
		}
		void notify.requestPermission().then((answer) => {
			setPermission(answer);
			// Enabled only on a real grant: a preference saying "on" behind a refused
			// permission would be a switch claiming something the browser will not do.
			if (answer === "granted") apply({ ...prefs, enabled: true });
		});
	};

	const paused =
		prefs.pausedUntil !== null && prefs.pausedUntil > Date.now()
			? prefs.pausedUntil
			: null;

	return (
		<SettingsPage title={t("settings_notifications")} onBack={onBack} nested>
			<label className="settings-toggle">
				<input
					type="checkbox"
					checked={prefs.enabled && permission === "granted"}
					disabled={permission === "denied" || permission === "unsupported"}
					onChange={(event) => toggle(event.target.checked)}
				/>
				<span>{t("notify_enable")}</span>
			</label>
			{permission === "denied" && (
				<p className="muted settings-note">{t("notify_blocked")}</p>
			)}
			{permission === "unsupported" && (
				<p className="muted settings-note">{t("notify_unsupported")}</p>
			)}

			{/*
			 * The pause is offered whatever the permission says, because it is a statement
			 * about this browser rather than a second switch on the first: a reader who turns
			 * notifications on tomorrow should find the pause they set today still standing.
			 */}
			{paused === null ? (
				<>
					<p className="settings-note">{t("notify_pause_all")}</p>
					<div className="settings-actions">
						{notify.PAUSE_DURATIONS.map((option) => (
							<button
								key={option.label}
								type="button"
								onClick={() =>
									apply({ ...prefs, pausedUntil: Date.now() + option.ms })
								}
							>
								{t(option.label)}
							</button>
						))}
					</div>
				</>
			) : (
				<>
					{/*
					 * The end is stated as a TIME rather than as a remaining duration: a
					 * countdown on a settings page is a value that is wrong the moment the
					 * page stops re-rendering, and "until 18:20" is what a reader can act on.
					 */}
					<p className="settings-note">
						{`${t("notify_paused")} ${t("notify_paused_until", {
							time: new Date(paused).toLocaleTimeString([], {
								hour: "2-digit",
								minute: "2-digit",
							}),
						})}`}
					</p>
					<div className="settings-actions">
						<button
							type="button"
							onClick={() => apply({ ...prefs, pausedUntil: null })}
						>
							{t("notify_resume")}
						</button>
					</div>
				</>
			)}
			{/*
			 * Android's own sentence, and it is the one thing a pause has to say: a pause is
			 * not a second mute. The message still arrives, is still stored, and still counts
			 * against the unread badge.
			 */}
			<p className="muted settings-note">{t("notify_still_arrive")}</p>
		</SettingsPage>
	);
}
