import { useEffect, useRef, useState } from "react";
import { privacyHref, t } from "../../i18n";
import {
	ApiErrorException,
	deleteAccount,
	devices,
	revokeDevice,
} from "../../protocol/client";
import { endSession } from "../../session/runtime";
import * as store from "../../store/db";
import type { LocalUser } from "../../store/map";
import { useLiveQuery, useSession } from "../hooks";
import { Avatar } from "../Media";
import { Blocked } from "./Blocked";
import { SettingsPage, SettingsRow } from "./Chrome";
import { Devices } from "./Devices";
import { Help } from "./Help";
import { Notifications } from "./Notifications";
import { Pin } from "./Pin";
import { Privacy } from "./Privacy";
import { Profile } from "./Profile";
import { Starred } from "./Starred";

/** The settings hub, and the pane's whole navigation. */
type Page =
	| "profile"
	| "starred"
	| "notifications"
	| "privacy"
	| "pin"
	| "blocked"
	| "devices"
	| "help";

/**
 * The bound on sign-out's revoke, in milliseconds — `DeviceRepository.REVOKE_TIMEOUT_MS` to
 * the millisecond, because the two clients are making the same promise: *try to tell the
 * server, but never let that stop the user leaving*.
 */
const REVOKE_TIMEOUT_MS = 3_000;

/**
 * The bound on a deletion whose connection never answers: thirty seconds, matching the ceiling
 * the shared Android HTTP client installs on every request (`SkeinHttp.kt`'s `HttpTimeout`) —
 * this call was the one place the web had none of its own.
 */
const DELETE_ACCOUNT_TIMEOUT_MS = 30_000;

export interface SettingsProps {
	me: string;
	/**
	 * Closes the pane. On the hub this is the back control; every sub-page's back pops to the
	 * hub instead.
	 */
	onBack: () => void;
	/**
	 * Opens a conversation in place of this pane, scrolled to a message.
	 *
	 * The Starred page's one action. The second argument reaches `ui/Conversation.tsx`'s
	 * `focus`, which jumps with the very mechanism the pin bar jumps with — so a starred row
	 * and a pin bar row scroll the transcript through one implementation rather than two that
	 * have to be kept in step.
	 */
	onOpen?: (cid: string, messageId?: string) => void;
	/**
	 * Opens straight to a sub-page rather than the hub: the sticker picker's credit line lands
	 * on Acknowledgements directly, exactly as if the reader had pressed Help themselves. Back
	 * from it pops to the hub UNLESS `returnTo` is also given — it is a seed for the stack's
	 * first frame and not a different kind of page either way.
	 */
	initialPage?: Page;
	returnTo?: string;
}

export function Settings({
	me,
	onBack,
	onOpen,
	initialPage,
	returnTo,
}: SettingsProps) {
	const [stack, setStack] = useState<Page[]>(initialPage ? [initialPage] : []);
	const page = stack.at(-1) ?? null;
	const push = (next: Page) => setStack((current) => [...current, next]);
	const pop = () => setStack((current) => current.slice(0, -1));

	if (page === "profile") return <Profile me={me} onBack={pop} />;
	if (page === "starred")
		return <Starred me={me} onBack={pop} {...(onOpen ? { onOpen } : {})} />;
	if (page === "notifications") return <Notifications onBack={pop} />;
	if (page === "privacy")
		return (
			<Privacy
				onBack={pop}
				onOpenPin={() => push("pin")}
				onOpenBlocked={() => push("blocked")}
			/>
		);
	if (page === "pin") return <Pin onBack={pop} />;
	if (page === "blocked") return <Blocked onBack={pop} />;
	if (page === "devices") return <Devices onBack={pop} />;
	if (page === "help")
		return (
			<Help
				// Back returns to the conversation this pane was opened from, when it was — the
				// sticker picker's credit line, never the hub's own Help row: that one carries
				// no `returnTo` and pops exactly as it always has. `initialPage === "help"`
				// (rather than checking `returnTo` alone) is what confirms this is the SEEDED
				// first frame and not, hypothetically, a deeper page a future addition might
				// push under the name "help".
				onBack={
					initialPage === "help" && returnTo && onOpen
						? () => onOpen(returnTo)
						: pop
				}
				// Scrolled straight to Acknowledgements only when this is how the pane was
				// opened — the sticker picker's credit line, not an ordinary press of the hub's
				// Help row, which wants the report form on screen instead.
				scrollToAcknowledgements={initialPage === "help"}
			/>
		);
	// No "disclosure" page any more: its row opens `/privacy` directly.
	return <Hub me={me} onBack={onBack} onOpenPage={push} />;
}

function Hub({
	me,
	onBack,
	onOpenPage,
}: {
	me: string;
	onBack: () => void;
	onOpenPage: (page: Page) => void;
}) {
	const session = useSession();
	const self = useLiveQuery<LocalUser | undefined>(
		`user:${me}`,
		() => store.user(me),
		undefined,
	);
	const [deviceCount, setDeviceCount] = useState<number | null>(null);
	const [confirming, setConfirming] = useState(false);
	const [busy, setBusy] = useState(false);
	const [deleteConfirming, setDeleteConfirming] = useState(false);
	const [deleteField, setDeleteField] = useState("");
	const [deleting, setDeleting] = useState(false);
	const [deleteFailed, setDeleteFailed] = useState(false);
	/** The typed-confirmation field. */
	const deleteFieldRef = useRef<HTMLInputElement>(null);

	/*
	 * The count on the Devices row, and the reason it is fetched HERE rather than kept
	 * somewhere shared: the row is a promise about what the page behind it holds, and the only
	 * honest source for that is the list itself. A cached count would be wrong exactly when it
	 * matters — the moment after another device was revoked from the phone.
	 *
	 * A failed read leaves the row with no count rather than with a zero: "Linked devices"
	 * says nothing untrue, and "Linked devices (0)" would be a lie about an account that
	 * always has at least this browser in it.
	 */
	useEffect(() => {
		const controller = new AbortController();
		void devices(controller.signal)
			.then((response) => setDeviceCount(response.devices?.length ?? 0))
			.catch(() => {
				// Terminal for this fetch, like every other read on this client. A count is
				// not worth a retry loop, and the page behind the row still works.
			});
		return () => controller.abort();
	}, []);

	// The field gets focus the moment the confirmation opens: the row button that was focused
	// a moment ago is gone, and a keyboard or screen-reader user must land somewhere rather
	// than on `<body>`.
	useEffect(() => {
		if (deleteConfirming) deleteFieldRef.current?.focus();
	}, [deleteConfirming]);

	const signOut = () => {
		const deviceId = session?.deviceId;
		if (!deviceId || busy) return;
		setBusy(true);
		void (async () => {
			/*
			 * SIGN OUT IS REVOKING YOURSELF — and the local clear happens either way.
			 *
			 * Not a local clear beside the revocation path but the revocation path itself, so
			 * this browser leaves every other device's list at the moment the user signs out
			 * rather than lingering there as a session they did not start and cannot account
			 * for.
			 *
			 * But the revoke is a REQUEST, and a request can refuse, hang or never answer at
			 * all.
			 */
			const controller = new AbortController();
			const bound = setTimeout(() => controller.abort(), REVOKE_TIMEOUT_MS);
			try {
				await revokeDevice(deviceId, controller.signal);
			} catch {
			} finally {
				clearTimeout(bound);
			}
			await endSession();
		})();
	};

	const selfUsername = self?.username ?? null;
	const confirmed = Boolean(
		selfUsername &&
			deleteField.trim().replace(/^@/, "").toLowerCase() ===
				selfUsername.toLowerCase(),
	);

	const confirmDelete = () => {
		if (deleting || !confirmed) return;
		setDeleting(true);
		setDeleteFailed(false);
		void (async () => {
			let departed = false;
			try {
				/*
				 * Direct, never through the outbox: this is not a request that can wait for
				 * connectivity, and the one honest state while it is in flight is "waiting",
				 * not a local guess about whether the account is gone.
				 */
				const deadline = new AbortController();
				const bound = setTimeout(
					() => deadline.abort(),
					DELETE_ACCOUNT_TIMEOUT_MS,
				);
				try {
					await deleteAccount(deleteField.trim(), deadline.signal);
				} finally {
					clearTimeout(bound);
				}
				departed = true;
			} catch (error) {
				/*
				 * 401 means the account or this device is already gone — the ordinary repeat
				 * after a lost first response — and is treated exactly as 204: the departure
				 * path runs regardless.
				 */
				if (error instanceof ApiErrorException && error.isUnauthenticated) {
					departed = true;
				} else {
					setDeleteFailed(true);
					setDeleting(false);
				}
			}
			if (departed) {
				// 204, or the 401 above: run the SAME departure Sign out runs — OUTSIDE the
				// block above, so a throw from HERE is never reported as a refusal (see the
				// comment at the top of this function).
				try {
					await endSession();
				} catch {
					// Best-effort past this point: the credential clears before the wipe
					// inside `endSession()`, so the reader is signed out even when the
					// IndexedDB half fails, and there is nothing more useful to tell them —
					// the account is gone either way.
				}
			}
		})();
	};

	// No `refused` on this page: the one write it makes — the sign-out — cannot refuse any
	// more, because it clears locally whatever the server said.
	return (
		<SettingsPage title={t("settings")} onBack={onBack}>
			{/*
			 * The profile card: the reader, rendered from the row pairing wrote, and the one
			 * row on this page that shows rather than tells. It opens the same page the
			 * phone's card opens.
			 */}
			<button
				type="button"
				className="settings-card"
				onClick={() => onOpenPage("profile")}
			>
				<Avatar
					url={self?.avatar_url}
					name={self?.display_name ?? self?.username ?? "?"}
				/>
				<span className="settings-card-text">
					<strong>{self?.display_name ?? t("settings_profile")}</strong>
					{self?.username && (
						<span className="muted">{`@${self.username}`}</span>
					)}
					{/*
					 * One line, ellipsised by CSS: the card names the about text, it does not
					 * quote it.
					 */}
					{self?.about && <span className="muted">{self.about}</span>}
				</span>
			</button>

			<SettingsRow
				title={t("settings_starred")}
				onClick={() => onOpenPage("starred")}
			/>
			<SettingsRow
				title={t("settings_notifications")}
				onClick={() => onOpenPage("notifications")}
			/>
			<SettingsRow
				title={t("settings_privacy")}
				onClick={() => onOpenPage("privacy")}
			/>
			<SettingsRow
				title={
					deviceCount === null
						? t("settings_devices")
						: t("settings_devices_count", { count: deviceCount })
				}
				onClick={() => onOpenPage("devices")}
			/>
			<SettingsRow
				title={t("settings_help")}
				onClick={() => onOpenPage("help")}
			/>
			<SettingsRow title={t("privacy_policy")} href={privacyHref} />

			{/*
			 * Sign out is last, and it confirms. The confirmation is on the page rather than
			 * in a `window.confirm`: this client draws no browser dialogs, and the sentence
			 * the user needs to read — that the browser's copy of their conversations goes
			 * with the session — does not fit in one.
			 */}
			{confirming ? (
				<div className="settings-confirm">
					<p>{t("devices_sign_out_confirm")}</p>
					<div className="settings-actions">
						<button
							type="button"
							onClick={() => setConfirming(false)}
							disabled={busy}
						>
							{t("cancel")}
						</button>
						<button
							type="button"
							className="settings-danger"
							onClick={signOut}
							disabled={busy}
						>
							{t("settings_sign_out")}
						</button>
					</div>
				</div>
			) : (
				<button
					type="button"
					className="settings-row settings-danger"
					onClick={() => setConfirming(true)}
				>
					<span className="settings-row-title">{t("settings_sign_out")}</span>
				</button>
			)}

			{/* Delete account: the last row, below Sign out. */}
			{deleteConfirming ? (
				<div className="settings-confirm">
					<p>
						<strong>{t("delete_account_confirm_title")}</strong>
					</p>
					<p>{t("delete_account_confirm_gone")}</p>
					<p>{t("delete_account_confirm_stays")}</p>
					<p>{t("delete_account_confirm_export")}</p>
					<label className="settings-field">
						<span>
							{t("delete_account_confirm_prompt", {
								username: selfUsername ?? "",
							})}
						</span>
						<input
							ref={deleteFieldRef}
							type="text"
							value={deleteField}
							autoCorrect="off"
							autoCapitalize="off"
							spellCheck={false}
							disabled={deleting}
							onChange={(event) => setDeleteField(event.target.value)}
							onKeyDown={(event) => {
								if (event.key !== "Enter") return;
								event.preventDefault();
								confirmDelete();
							}}
						/>
					</label>
					{/*
					 * `role="alert"` on the page's own rule (`SettingsPage`'s `refused`): a
					 * refusal that only changed a colour is one a screen-reader user never
					 * hears.
					 */}
					{deleteFailed && (
						<p className="settings-error" role="alert">
							{t("delete_account_failed")}
						</p>
					)}
					<div className="settings-actions">
						<button
							type="button"
							onClick={() => {
								setDeleteConfirming(false);
								setDeleteField("");
								setDeleteFailed(false);
							}}
							disabled={deleting}
						>
							{t("cancel")}
						</button>
						<button
							type="button"
							className="settings-danger"
							onClick={confirmDelete}
							disabled={deleting || !confirmed}
						>
							{t("settings_delete_account")}
						</button>
					</div>
				</div>
			) : (
				<button
					type="button"
					className="settings-row settings-danger"
					onClick={() => setDeleteConfirming(true)}
				>
					<span className="settings-row-title">
						{t("settings_delete_account")}
					</span>
				</button>
			)}
		</SettingsPage>
	);
}
