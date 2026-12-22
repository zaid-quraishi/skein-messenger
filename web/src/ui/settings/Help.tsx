import { useEffect, useRef, useState } from "react";
import { BUILD, platformHints } from "../../diagnostics/build";
import { report } from "../../diagnostics/ring";
import { t } from "../../i18n";
import { getStickers, problemReport } from "../../protocol/client";
import type { WireStickerPack } from "../../protocol/wire";
import { SettingsPage } from "./Chrome";

/**
 * Help.
 *
 * The version row names the build — `git rev-parse --short HEAD`, substituted at compile time —
 * because a report that cannot say which bundle produced it is a report support cannot act on.
 */

/** The flag font's own credit. */
const FLAG_FONT_CREDIT =
	"Twemoji Country Flags font, from country-flag-emoji-polyfill by TalkJS. Flag art from Twemoji © Twitter, Inc and other contributors, https://github.com/twitter/twemoji, licensed CC BY 4.0, provided as is with no warranties. Modified before it reached us: built into a colour font by Mozilla (Twemoji Mozilla) and cut down to flags by TalkJS. Not modified by Skein.";
const FLAG_FONT_LICENCE_URL = "https://creativecommons.org/licenses/by/4.0/";

/** The loader's own credit line. */
const POLYFILL_CREDIT =
	"country-flag-emoji-polyfill © 2022 TalkJS, MIT License";
/**
 * The full MIT notice, copied verbatim from the installed package's own `LICENSE.md` (the
 * "License for the Code" section — the visual-design half beneath it is Twemoji's CC BY
 * notice, already stated by {@link FLAG_FONT_CREDIT} above and not repeated here). MIT
 * requires the notice to travel with every copy, which is why `license_text` exists on the
 * wire's sticker packs at all and why this static entry carries its own.
 */
const POLYFILL_LICENCE_TEXT = `Copyright (c) 2022 TalkJS

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.`;

const NOTE_MAX = 500;

export function Help({
	onBack,
	scrollToAcknowledgements = false,
}: {
	onBack: () => void;
	scrollToAcknowledgements?: boolean;
}) {
	const [note, setNote] = useState("");
	const [sent, setSent] = useState<number | null>(null);
	const [busy, setBusy] = useState(false);
	const [refused, setRefused] = useState(false);
	const [packs, setPacks] = useState<WireStickerPack[] | null>(null);
	const acknowledgementsRef = useRef<HTMLHeadingElement>(null);

	useEffect(() => {
		const controller = new AbortController();
		void getStickers(controller.signal)
			.then((catalog) => setPacks(catalog.packs))
			.catch(() => {
				// Terminal for this fetch, like every other read on this client — the page
				// still renders the two static entries with nothing above them.
				if (!controller.signal.aborted) setPacks([]);
			});
		return () => controller.abort();
	}, []);

	// Deliberately once, on mount: a `scrollToAcknowledgements` or `packs` dependency would
	// re-scroll every render that changed either, including the one where the fetch above
	// resolves — this reads the PROP's value at mount, once, the way a ref would if the
	// prop itself did not need to be readable from JSX.
	// biome-ignore lint/correctness/useExhaustiveDependencies: run-once-on-mount, see above.
	useEffect(() => {
		if (scrollToAcknowledgements)
			acknowledgementsRef.current?.scrollIntoView({ block: "start" });
	}, []);

	const send = () => {
		setBusy(true);
		setRefused(false);
		const hints = platformHints();
		void problemReport({
			// Never `[]`: `entries` is `required`, and Laravel's `required` fails a countable
			// of length zero, so an empty array is a 422 exactly as an absent key is.
			// `report()` answers a single synthetic line when this browser logged nothing,
			// which is also the honest description of a clean session.
			entries: report(),
			note: note.trim() === "" ? null : note,
			app_version: BUILD,
			platform: hints.platform,
			os_version: hints.os_version,
		})
			.then((response) => setSent(response.report_id))
			.catch(() => setRefused(true))
			.finally(() => setBusy(false));
	};

	return (
		<SettingsPage
			title={t("settings_help")}
			onBack={onBack}
			nested
			refused={refused}
		>
			<div className="settings-line">
				<span className="settings-line-text">
					<span>{t("help_version")}</span>
					<span className="muted">{BUILD}</span>
				</span>
			</div>

			<p className="settings-note">{t("help_report_problem")}</p>
			{/*
			 * Android's `help_report_note` verbatim: it says what travels with the report, and
			 * it says what does not, which is the sentence a reader needs before typing.
			 */}
			<p className="muted settings-note">{t("help_report_note")}</p>

			{sent === null ? (
				<>
					<label className="settings-field">
						<span>{t("help_report_placeholder")}</span>
						{/*
						 * A textarea and no `<form>`: this client has no form element
						 * anywhere, because the build's `form-action 'none'` refuses a form's
						 * default submission — a control that would appear to work in
						 * development and do nothing in production.
						 */}
						<textarea
							rows={4}
							maxLength={NOTE_MAX}
							value={note}
							disabled={busy}
							onChange={(event) => setNote(event.target.value)}
						/>
					</label>
					<p className="muted settings-count">
						{t("char_count", { length: note.length, max: NOTE_MAX })}
					</p>
					<div className="settings-actions">
						<button type="button" disabled={busy} onClick={send}>
							{busy ? t("settings_saving") : t("help_send_report")}
						</button>
					</div>
				</>
			) : (
				<p className="settings-note" role="status">
					{t("help_report_sent", { id: sent })}
				</p>
			)}

			<h3 className="settings-section" ref={acknowledgementsRef}>
				{t("help_acknowledgements_title")}
			</h3>
			<div className="settings-prose">
				{(packs ?? [])
					// Every listed pack the catalog answers with, in the order it answers them
					// — the picker's own tab order, so the two surfaces agree. A pack seeded
					// before the credit columns existed carries no `attribution` and is left
					// out here rather than shown as a title with nothing under it.
					.filter((pack) => pack.attribution)
					.map((pack) => (
						<p key={pack.id} className="settings-note">
							<strong>{pack.title}</strong>
							<br />
							{pack.attribution}
							{pack.license_url && (
								<>
									{" "}
									<a
										href={pack.license_url}
										target="_blank"
										rel="noreferrer noopener"
									>
										{t("help_acknowledgements_licence_link")}
									</a>
								</>
							)}
							{pack.license_text && (
								<span className="muted licence-text">{pack.license_text}</span>
							)}
						</p>
					))}
				{packs !== null &&
					packs.filter((pack) => pack.attribution).length === 0 && (
						<p className="muted settings-note">
							{t("help_acknowledgements_empty")}
						</p>
					)}

				{/*
				 * The two static entries: what this bundle ships beyond the catalog, credited
				 * the same way regardless of what `GET /stickers` answered.
				 */}
				<p className="settings-note">
					{FLAG_FONT_CREDIT}{" "}
					<a
						href={FLAG_FONT_LICENCE_URL}
						target="_blank"
						rel="noreferrer noopener"
					>
						{t("help_acknowledgements_licence_link")}
					</a>
				</p>
				<p className="settings-note">
					{POLYFILL_CREDIT}
					<span className="muted licence-text">{POLYFILL_LICENCE_TEXT}</span>
				</p>
			</div>
		</SettingsPage>
	);
}
