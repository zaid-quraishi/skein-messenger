import { useEffect, useState } from "react";
import { usernameFrom } from "../../boot/paths";
import { t } from "../../i18n";
import { ApiErrorException, lookupUser, openDm } from "../../protocol/client";
import type { WireUser } from "../../protocol/wire";
import * as store from "../../store/db";
import { id, userName } from "../../store/map";
import { bump } from "../../store/notify";
import { Avatar } from "../Media";
import { SettingsPage } from "../settings/Chrome";

/**
 * Somebody else's profile, and the one thing you may do with it.
 *
 * A profile link this boot carried (`/app/u/<handle>`, held by `boot/capture.ts`) and the "Find
 * someone" row in the chat list's `+` menu land on the same component: with a handle, or with
 * null and a field. That is `ui/chat/Join.tsx`'s exact shape and it is the shape for its reason
 * — whatever route a handle arrived by, the reader sees the same profile and takes the same
 * deliberate press to start a chat, so a link can put a stranger in front of somebody but
 * cannot put a conversation in front of them.
 */
type Outcome = "missing" | "unreachable";

export function Preview({
	username,
	onOpen,
	onClose,
}: {
	/**
	 * A handle this boot's URL carried, or null when the reader came through the `+` menu and
	 * will type one.
	 */
	username: string | null;
	onOpen: (cid: string) => void;
	onClose: () => void;
}) {
	/*
	 * The lookup being asked for, or null while nothing has been asked. Seeded from the prop
	 * and then owned here, because "the URL carried a handle" and "the reader typed one" are
	 * the same state — one pane looking one person up — and modelling them separately is how a
	 * pane ends up showing a profile for a handle nobody asked about.
	 *
	 * It is an OBJECT rather than the bare string, and that is what makes Retry work: asking
	 * the same handle twice is two requests, and two equal strings are one state React will
	 * not re-run an effect for. A fresh object is a fresh question.
	 */
	const [request, setRequest] = useState<{ handle: string } | null>(
		username ? { handle: username } : null,
	);
	const [raw, setRaw] = useState("");
	const [user, setUser] = useState<WireUser | null>(null);
	const [outcome, setOutcome] = useState<Outcome | null>(null);
	const [busy, setBusy] = useState(false);
	const [failed, setFailed] = useState(false);

	/*
	 * The lookup. It carries an abort because StrictMode mounts every effect twice and this
	 * route is throttled server-side at 60/min: two lookups for one arrival would spend the
	 * reader's allowance on a duplicate.
	 */
	useEffect(() => {
		if (!request) return;
		const controller = new AbortController();
		setBusy(true);
		setUser(null);
		setOutcome(null);
		setFailed(false);
		void lookupUser(request.handle, controller.signal)
			.then((answer) => setUser(answer.user))
			.catch((failure: unknown) => {
				if (controller.signal.aborted) return;
				// The endpoint's own refusal, and only it. Everything else is "we never got an
				// answer" — see this module's header.
				setOutcome(
					failure instanceof ApiErrorException && failure.status === 404
						? "missing"
						: "unreachable",
				);
			})
			.finally(() => {
				if (!controller.signal.aborted) setBusy(false);
			});
		return () => controller.abort();
	}, [request]);

	/*
	 * What the field would resolve to — `@asha`, `asha` or a full link, through the boot path's
	 * own parser.
	 */
	const typed = usernameFrom(raw);

	const message = () => {
		if (!user) return;
		setBusy(true);
		setFailed(false);
		void (async () => {
			try {
				const answer = await openDm(String(user.id));
				const opened = answer.conversation ?? null;
				const cid = opened ? id(opened.id) : null;
				if (!opened || !cid) {
					setFailed(true);
					return;
				}
				await store.applyConversationDelta({
					conversations: [opened],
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
				setFailed(true);
			} finally {
				setBusy(false);
			}
		})();
	};

	return (
		<SettingsPage title={t("user_preview_title")} onBack={onClose}>
			{user ? (
				<>
					<div className="settings-avatar">
						<Avatar
							url={user.avatar_url}
							name={userName(user, "?")}
							deleted={user.deleted}
						/>
					</div>
					<div className="info-identity">
						<strong>{userName(user, "")}</strong>
						{user.username && <span className="muted">@{user.username}</span>}
						{/*
						 * Rendered as TEXT and never as anything interpreted — the rule this
						 * whole client is built on, and it matters most here, where the author
						 * is by definition somebody the reader has never met.
						 */}
						{user.about && <span className="muted">{user.about}</span>}
					</div>
				</>
			) : (
				/*
				 * No handle yet, or one that answered nothing: the field is what is on screen,
				 * seeded empty. A reader who followed a dead link can type a different handle
				 * without leaving the pane.
				 */
				<label className="settings-field">
					<span>{t("username_handle")}</span>
					<input
						type="text"
						value={raw}
						placeholder={t("username_handle")}
						disabled={busy}
						onChange={(event) => setRaw(event.target.value)}
					/>
				</label>
			)}

			{/*
			 * `role="alert"` for the settings pane's reason: a refusal that only changes a
			 * colour is a refusal a screen-reader user never hears.
			 */}
			{outcome && (
				<p className="settings-error" role="alert">
					{outcome === "missing"
						? t("user_preview_missing")
						: t("user_preview_unreachable")}
				</p>
			)}
			{failed && (
				<p className="settings-error" role="alert">
					{t("user_preview_failed")}
				</p>
			)}

			<div className="settings-actions">
				<button type="button" onClick={onClose} disabled={busy}>
					{t("cancel")}
				</button>
				{/*
				 * Retry belongs to `unreachable` alone, and that is the distinction being
				 * drawn: a 404 is an answer and asking again gives the same one, while a
				 * server we could not reach is a question that was never asked.
				 */}
				{outcome === "unreachable" && request && (
					<button
						type="button"
						disabled={busy}
						onClick={() => setRequest({ handle: request.handle })}
					>
						{t("retry")}
					</button>
				)}
				{!user && (
					<button
						type="button"
						disabled={busy || typed === null}
						onClick={() => typed && setRequest({ handle: typed })}
					>
						{t("find_someone")}
					</button>
				)}
				{user && (
					<button type="button" disabled={busy} onClick={message}>
						{t("message_action")}
					</button>
				)}
			</div>
		</SettingsPage>
	);
}
