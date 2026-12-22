import { useEffect, useState } from "react";
import { locale, t } from "../../i18n";
import { devices, revokeDevice } from "../../protocol/client";
import type { WireDevice } from "../../protocol/wire";
import { id, millis } from "../../store/map";
import { SettingsPage } from "./Chrome";

/**
 * The linked devices.
 *
 * Every row is something that can read this account's messages, and the two values that make
 * one recognisable are its name and when it was last seen. So the stamp is HUMANISED rather
 * than printed: a session used this afternoon reads as a time and a stale one reads as a date,
 * because "the date is wrong" is how a person notices a device they do not recognise — nobody
 * spots an intruder by parsing ISO 8601.
 */
export function Devices({ onBack }: { onBack: () => void }) {
	const [rows, setRows] = useState<WireDevice[] | null>(null);
	const [confirming, setConfirming] = useState<string | null>(null);
	const [refused, setRefused] = useState(false);
	/**
	 * A failed READ, as against a failed write. Without it a dead connection drew an empty
	 * list, which reads as "you have no other devices" — the most misleading thing this
	 * particular page could say.
	 */
	const [unreadable, setUnreadable] = useState(false);

	useEffect(() => {
		const controller = new AbortController();
		void devices(controller.signal)
			.then((response) => setRows(response.devices ?? []))
			.catch(() => {
				// Terminal for this fetch; reopening the page asks again.
				if (!controller.signal.aborted) setUnreadable(true);
			});
		return () => controller.abort();
	}, []);

	const revoke = (deviceId: string) => {
		const previous = rows;
		setRows((current) =>
			(current ?? []).filter((each) => id(each.id) !== deviceId),
		);
		setConfirming(null);
		setRefused(false);
		void revokeDevice(deviceId).catch(() => {
			setRows(previous);
			setRefused(true);
		});
	};

	return (
		<SettingsPage
			title={t("settings_devices")}
			onBack={onBack}
			nested
			refused={refused}
		>
			{unreadable && (
				<p className="muted settings-note" role="status">
					{t("settings_read_failed")}
				</p>
			)}
			<ul className="settings-list">
				{(rows ?? []).map((device) => {
					const deviceId = id(device.id) ?? "";
					return (
						<li key={deviceId} className="settings-line">
							<span className="settings-line-text">
								<span>
									{device.name ?? deviceId}
									{device.current && (
										<span className="settings-tag">
											{t("devices_this_browser")}
										</span>
									)}
								</span>
								{/*
								 * The question replaces the subtitle on the row being revoked,
								 * rather than appearing elsewhere on the page: a confirmation
								 * that names no device is a confirmation a user answers about
								 * the wrong one.
								 */}
								<span className="muted">
									{confirming === deviceId
										? t("devices_revoke_confirm")
										: [device.platform, lastSeenLabel(device.last_seen_at)]
												.filter(Boolean)
												.join(" · ")}
								</span>
							</span>
							{/*
							 * No revoke on the current row: signing out is that row's version
							 * of this action and it lives on the hub, where a user looking for
							 * the way out will look. Two controls for one request, in two
							 * places, would be two states to keep consistent.
							 */}
							{!device.current &&
								(confirming === deviceId ? (
									<span className="settings-actions">
										<button type="button" onClick={() => setConfirming(null)}>
											{t("cancel")}
										</button>
										<button
											type="button"
											className="settings-danger"
											onClick={() => revoke(deviceId)}
										>
											{t("settings_confirm")}
										</button>
									</span>
								) : (
									<button
										type="button"
										className="settings-danger"
										onClick={() => setConfirming(deviceId)}
									>
										{t("devices_revoke")}
									</button>
								))}
						</li>
					);
				})}
			</ul>
		</SettingsPage>
	);
}

/**
 * "last seen 14:32" today, "last seen 3 Feb" before that — the phone's `listStampText` rule,
 * which is the rule every chat list in the product uses for the same reason: a time is only
 * meaningful while the day is obvious.
 *
 * Exported because it is the one testable decision on this page, and because a device with no
 * `last_seen_at` must read as "unknown" rather than as the epoch. A server that has never
 * touched the column answers null, and a row saying "last seen 1 Jan 1970" would look like a
 * bug in the product rather than an absence in the data.
 */
export function lastSeenLabel(at: string | null | undefined): string {
	const stamp = millis(at);
	if (stamp === null) return t("devices_last_seen_unknown");
	const when = new Date(stamp);
	const now = new Date();
	const sameDay =
		when.getFullYear() === now.getFullYear() &&
		when.getMonth() === now.getMonth() &&
		when.getDate() === now.getDate();
	return t("devices_last_seen", {
		time: sameDay
			? when.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })
			: when.toLocaleDateString(locale === "hi" ? "hi-IN" : undefined, {
					day: "numeric",
					month: "short",
					year:
						when.getFullYear() === now.getFullYear() ? undefined : "numeric",
				}),
	});
}
