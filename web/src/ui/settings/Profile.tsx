import { QRCodeSVG } from "qrcode.react";
import { useEffect, useRef, useState } from "react";
import { profileLinkFor } from "../../boot/paths";
import { t } from "../../i18n";
import {
	clearAvatar,
	config,
	updateProfile,
	uploadAvatar,
} from "../../protocol/client";
import type { UserResponse } from "../../protocol/wire";
import * as store from "../../store/db";
import type { LocalUser } from "../../store/map";
import { bump } from "../../store/notify";
import { useLiveQuery } from "../hooks";
import { Avatar } from "../Media";
import { SettingsPage } from "./Chrome";

/**
 * The reader's own profile.
 *
 * `PATCH /me/profile`, `POST /me/avatar` and `DELETE /me/avatar` all answer the presented user
 * row, so every one of them settles the same way: write the returned row to the `users` store
 * and bump. There is no re-fetch and no `GET /me` — the caller has just changed a field of its
 * own profile, and a second request for it would race the change it just made.
 */
const NAME_MAX = 50;
const ABOUT_MAX = 140;

/**
 * The drawn size of the QR, in CSS pixels. The pairing screen's is 220 and is the whole of
 * that screen; this one shares a page with a form, so it is smaller — and `level="M"` with a
 * two-module quiet zone is the pairing screen's exactly, because a camera that reads one must
 * read the other.
 */
const QR_SIZE = 180;

export function Profile({ me, onBack }: { me: string; onBack: () => void }) {
	const self = useLiveQuery<LocalUser | undefined>(
		`user:${me}`,
		() => store.user(me),
		undefined,
	);
	/*
	 * The draft is null until the reader types, and the fields render the STORED values while
	 * it is. That is what lets an edit made on the phone appear here while the page is open,
	 * and stop appearing the moment the reader starts typing over it — the alternative,
	 * seeding state once on mount, shows a stale name to anyone who left the page open.
	 */
	const [draft, setDraft] = useState<{
		display_name: string;
		about: string;
	} | null>(null);
	const [busy, setBusy] = useState(false);
	const [refused, setRefused] = useState(false);
	const fileInput = useRef<HTMLInputElement>(null);
	/*
	 * The public origin, for the reader's own link and its QR. It comes from `GET /config` and
	 * never from `location.origin`, for the invite link's reason exactly: the link is about to
	 * be handed to somebody else, and a browser reached through a second name — a staging
	 * host, a tunnel, an IP — would hand out a link only it can open. A server that does not
	 * send the field, or a read that failed, leaves the section absent: unlike an invite code,
	 * a bare handle is not something a reader can send by hand.
	 *
	 * Read once on mount with an abort, because StrictMode mounts every effect twice.
	 */
	const [origin, setOrigin] = useState<string | null>(null);
	/*
	 * What the last press of Copy did, and it is its own state rather than the page's write
	 * flag.
	 */
	const [copyResult, setCopyResult] = useState<"copied" | "failed" | null>(
		null,
	);

	useEffect(() => {
		const controller = new AbortController();
		void config(controller.signal)
			.then((runtime) => setOrigin(runtime.web_url ?? null))
			.catch(() => {
				// No link and no QR, which is the honest state. The page's own form is
				// unaffected: a reader who came to change their name must not lose it to an
				// unrelated read.
			});
		return () => controller.abort();
	}, []);

	const stored = {
		display_name: self?.display_name ?? "",
		about: self?.about ?? "",
	};
	const edited = draft ?? stored;
	const changed =
		edited.display_name !== stored.display_name ||
		edited.about !== stored.about;

	const edit = (fields: Partial<typeof stored>) =>
		setDraft({ ...edited, ...fields });

	/**
	 * Every write on this page: run it, write the row it answers, and say so if it was
	 * refused. The response IS the new profile, on all three routes.
	 */
	const apply = (request: () => Promise<UserResponse>) => {
		setBusy(true);
		setRefused(false);
		void (async () => {
			try {
				const response = await request();
				await store.putUsers([response.user]);
				// The draft is dropped only here, so a refused save keeps the reader's text.
				setDraft(null);
				bump();
			} catch {
				setRefused(true);
			} finally {
				setBusy(false);
			}
		})();
	};

	const save = () => {
		const fields: { display_name?: string; about?: string | null } = {};
		if (edited.display_name !== stored.display_name)
			fields.display_name = edited.display_name;
		if (edited.about !== stored.about)
			fields.about = edited.about.trim() === "" ? null : edited.about;
		apply(() => updateProfile(fields));
	};

	/** `{web_url}/app/u/{username}`, or null while either half is missing. */
	const link = self?.username ? profileLinkFor(origin, self.username) : null;

	const copy = () => {
		if (!link) return;
		// `navigator.clipboard` is absent on an insecure origin and in some embedded views,
		// and present-but-rejecting in more cases than that. The link is on screen and
		// selectable either way, so a refusal costs the reader a gesture rather than the
		// feature — which is exactly what `copy_failed` says, and why it is not the page's
		// write refusal.
		setCopyResult(null);
		void navigator.clipboard
			?.writeText(link)
			.then(() => setCopyResult("copied"))
			.catch(() => setCopyResult("failed"));
	};

	return (
		<SettingsPage
			title={t("settings_profile")}
			onBack={onBack}
			nested
			refused={refused}
		>
			<div className="settings-avatar">
				<Avatar
					url={self?.avatar_url}
					name={self?.display_name ?? self?.username ?? "?"}
				/>
				<div className="settings-actions">
					<button
						type="button"
						disabled={busy}
						onClick={() => fileInput.current?.click()}
					>
						{t("profile_change_photo")}
					</button>
					{self?.avatar_url && (
						<button
							type="button"
							disabled={busy}
							onClick={() => apply(() => clearAvatar())}
						>
							{t("profile_remove_photo")}
						</button>
					)}
				</div>
				{/*
				 * The composer's picker idiom, including the clear: without it, choosing the
				 * SAME file twice fires `change` once, and the second attempt would look like
				 * a photograph that silently refused to upload. `accept` narrows the dialog;
				 * the server decides what an image is, from the bytes.
				 */}
				<input
					ref={fileInput}
					type="file"
					accept="image/*"
					hidden
					onChange={(event) => {
						const file = event.target.files?.[0];
						event.target.value = "";
						if (file) apply(() => uploadAvatar(file));
					}}
				/>
			</div>

			<label className="settings-field">
				<span>{t("profile_display_name")}</span>
				<input
					type="text"
					value={edited.display_name}
					maxLength={NAME_MAX}
					disabled={busy}
					onChange={(event) => edit({ display_name: event.target.value })}
				/>
			</label>

			<label className="settings-field">
				<span>{t("profile_about")}</span>
				<input
					type="text"
					value={edited.about}
					maxLength={ABOUT_MAX}
					disabled={busy}
					onChange={(event) => edit({ about: event.target.value })}
				/>
			</label>
			{/*
			 * Outside the label, like the composer's own counter: text inside a `<label>`
			 * becomes part of the field's accessible NAME, so a counter there would rename the
			 * input on every keystroke and a screen reader would read the whole label again
			 * for each character typed.
			 */}
			<p className="muted settings-count">
				{t("char_count", { length: edited.about.length, max: ABOUT_MAX })}
			</p>

			<div className="settings-actions">
				{/*
				 * Disabled while unchanged: a Save that is always available invites a request
				 * that changes nothing, and the server treats "neither field named" as not an
				 * edit precisely because such a write would push an empty delta to every peer.
				 */}
				<button type="button" disabled={busy || !changed} onClick={save}>
					{busy ? t("settings_saving") : t("save")}
				</button>
			</div>

			{/*
			 * The reader's own link and its QR — `{web_url}/app/u/{username}`, the same string
			 * in both, because a QR that encoded anything but the text beside it would be two
			 * links for one person. It is built by the module that PARSES it, so the path
			 * constant has one definition: a builder and a reader that each spelled `/app/u/`
			 * for themselves would drift apart on the day it moved, and the link a reader
			 * hands out would stop being the link either client opens.
			 */}
			{self?.username && link && (
				<>
					<h3 className="settings-section">{t("my_link_and_qr")}</h3>
					{/*
					 * Its own class rather than `.settings-avatar`'s row, which is named for a
					 * face: a QR borrowing it would be a class that lies the next time
					 * somebody reads the stylesheet. `.qr` inside is the pairing screen's
					 * frame.
					 */}
					<div className="settings-qr">
						<div className="qr">
							<QRCodeSVG
								value={link}
								size={QR_SIZE}
								level="M"
								marginSize={2}
								title={t("cd_my_qr")}
							/>
						</div>
					</div>
					{/*
					 * The link is TEXT and never an anchor, the invite link's rule: it is this
					 * client's own address, the reader is already inside the client, and a
					 * link that navigated away in order to come back is a worse control than
					 * one that can be read and copied.
					 */}
					<p className="settings-note invite-link">{link}</p>
					<div className="settings-actions">
						<button type="button" onClick={copy}>
							{copyResult === "copied" ? t("copied") : t("copy")}
						</button>
					</div>
					{/*
					 * Beside the button and never at the top of the page: this is about the
					 * clipboard, and the alert `SettingsPage` draws is about the form.
					 */}
					{copyResult === "failed" && (
						<p className="settings-note">{t("copy_failed")}</p>
					)}
				</>
			)}
		</SettingsPage>
	);
}
