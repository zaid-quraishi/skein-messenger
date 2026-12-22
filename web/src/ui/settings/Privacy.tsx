import { useEffect, useState } from "react";
import { forceRelay, setForceRelay } from "../../call/relay";
import { t } from "../../i18n";
import {
	blocks,
	pinArmed,
	presenceVisibility,
	readReceipts,
	setPresenceVisibility,
	setReadReceipts,
} from "../../protocol/client";
import type { PresenceVisibility } from "../../protocol/wire";
import { SettingsPage, SettingsRow } from "./Chrome";

/**
 * Privacy.
 *
 * The phone may have changed any of it since this tab was loaded, and there is no frame that
 * says so — these are account settings, not conversation state, and nothing pushes them. So
 * opening this page issues the reads and renders from the answers, and closing it forgets them.
 */
export function Privacy({
	onBack,
	onOpenPin,
	onOpenBlocked,
}: {
	onBack: () => void;
	onOpenPin: () => void;
	onOpenBlocked: () => void;
}) {
	const [receipts, setReceipts] = useState<boolean | null>(null);
	const [visibility, setVisibility] = useState<PresenceVisibility | null>(null);
	const [armed, setArmed] = useState<boolean | null>(null);
	const [blockedCount, setBlockedCount] = useState<number | null>(null);
	const [refused, setRefused] = useState(false);
	const [relay, setRelay] = useState(forceRelay);
	/*
	 * A read that failed, said out loud.
	 *
	 * Every control here is disabled until its read answers, which is right — a switch drawn
	 * before its value is known is a switch showing a guess. What was wrong is that a read
	 * which never answers left the control disabled for ever with nothing beside it, so the
	 * page looked broken rather than uninformed. `settings_write_failed` could not cover it:
	 * that sentence is about a change that did not take, and nothing here had been changed.
	 */
	const [unreadable, setUnreadable] = useState(false);

	useEffect(() => {
		const controller = new AbortController();
		const signal = controller.signal;
		/*
		 * Four reads, issued together and settled independently: one that fails leaves its own
		 * control unavailable rather than blanking the page. None is retried — a 4xx is
		 * terminal for the fetch that caused it on this client, and a settings page that
		 * retried on a timer is precisely the shape that spends the client-error budget and
		 * revokes the device.
		 */
		// One notice for any of the four, because one sentence is what the reader can act on:
		// which of four requests failed is not a distinction a person can do anything with,
		// and four notices for one dead connection would be four ways of saying "offline".
		const unavailable = () => {
			if (!signal.aborted) setUnreadable(true);
		};
		void readReceipts(signal)
			.then((response) => setReceipts(response.enabled))
			.catch(unavailable);
		void presenceVisibility(signal)
			.then((response) => setVisibility(response.visibility))
			.catch(unavailable);
		void pinArmed(signal)
			.then((response) => setArmed(response.enabled))
			.catch(unavailable);
		void blocks(signal)
			.then((response) => setBlockedCount(response.blocks?.length ?? 0))
			.catch(unavailable);
		return () => controller.abort();
	}, []);

	const flipReceipts = (next: boolean) => {
		const previous = receipts;
		setReceipts(next);
		setRefused(false);
		void setReadReceipts(next)
			// Settled on the server's own answer rather than on the guess: the route returns
			// what it stored, so the switch ends up showing a fact instead of an intention.
			.then((response) => setReceipts(response.enabled))
			.catch(() => {
				setReceipts(previous);
				setRefused(true);
			});
	};

	const pickVisibility = (next: PresenceVisibility) => {
		const previous = visibility;
		setVisibility(next);
		setRefused(false);
		void setPresenceVisibility(next)
			.then((response) => setVisibility(response.visibility))
			.catch(() => {
				setVisibility(previous);
				setRefused(true);
			});
	};

	return (
		<SettingsPage
			title={t("settings_privacy")}
			onBack={onBack}
			nested
			refused={refused}
		>
			{unreadable && (
				<p className="muted settings-note" role="status">
					{t("settings_read_failed")}
				</p>
			)}
			<label className="settings-toggle">
				<input
					type="checkbox"
					checked={receipts ?? false}
					disabled={receipts === null}
					onChange={(event) => flipReceipts(event.target.checked)}
				/>
				<span>{t("privacy_read_receipts")}</span>
			</label>
			{/*
			 * The note states the RECIPROCITY, because the setting is reciprocal: a user who
			 * read only "others won't see" would be told half of what turning it off costs
			 * them. Android's `read_receipts_note`, verbatim.
			 */}
			<p className="muted settings-note">{t("privacy_read_receipts_note")}</p>

			<fieldset className="settings-group">
				{/*
				 * Real radios rather than hand-rolled ARIA — one exclusive choice is exactly
				 * what the element means — inside a fieldset, so the legend names the group
				 * for a screen reader rather than floating above it as decoration.
				 */}
				<legend>{t("privacy_last_seen")}</legend>
				{(
					[
						["everyone", "privacy_everyone"],
						["nobody", "privacy_nobody"],
					] as const
				).map(([value, label]) => (
					<label className="settings-option" key={value}>
						<input
							type="radio"
							name="presence-visibility"
							checked={visibility === value}
							disabled={visibility === null}
							onChange={() => pickVisibility(value)}
						/>
						{t(label)}
					</label>
				))}
			</fieldset>
			<p className="muted settings-note">{t("privacy_last_seen_note")}</p>

			<SettingsRow
				title={t("privacy_two_step_pin")}
				trailing={
					armed === null
						? undefined
						: armed
							? t("privacy_on")
							: t("privacy_off")
				}
				onClick={onOpenPin}
			/>
			<SettingsRow
				title={
					blockedCount === null
						? t("privacy_blocked")
						: t("privacy_blocked_count", { count: blockedCount })
				}
				onClick={onOpenBlocked}
			/>

			{/*
			 * An `<h3>` rather than a bold line, on `ui/chat/Info.tsx`'s rule: the pane then
			 * has a real outline a screen reader can jump through — and here the heading is
			 * load-bearing rather than decorative, because it is the only thing on screen
			 * saying that the subject has changed from the account to this browser.
			 */}
			<h3 className="settings-section">{t("privacy_calls")}</h3>
			<label className="settings-toggle">
				<input
					type="checkbox"
					checked={relay}
					onChange={(event) => {
						// Written first, then reflected FROM the store rather than from the
						// event: there is no server to disagree with this one, but there is a
						// browser that can refuse to hold it, and the switch must show what the
						// call path will actually read. `forceRelay()` is that value — it is
						// what `rtc.ts` asks at setup — so a state this browser could not take
						// would leave the switch where it was instead of drawing a protection
						// nothing is going to apply.
						setForceRelay(event.target.checked);
						setRelay(forceRelay());
					}}
				/>
				<span>{t("privacy_force_relay")}</span>
			</label>
			{/*
			 * Android's `force_relay_note`, verbatim, on this page's standing rule: the note
			 * states the trade-off rather than only the benefit, because a privacy control
			 * whose cost is unstated is one people turn on and then blame for slow calls. The
			 * other cost — a call that cannot reach the relay ends rather than connecting
			 * directly — is stated where it happens, by the banner's own line, and not
			 * rehearsed here as a warning about something that usually never occurs.
			 */}
			<p className="muted settings-note">{t("privacy_force_relay_note")}</p>
		</SettingsPage>
	);
}
