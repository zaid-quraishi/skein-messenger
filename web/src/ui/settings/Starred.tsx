import { useEffect, useMemo, useState } from "react";
import { isolateLinks } from "../../format/isolate";
import { plain } from "../../format/plain";
import { t } from "../../i18n";
import { pendingStars } from "../../outbox";
import { starred } from "../../protocol/client";
import type { StarredEntry } from "../../protocol/wire";
import * as store from "../../store/db";
import {
	id,
	type LocalConversation,
	type LocalUser,
	userName,
} from "../../store/map";
import { bump } from "../../store/notify";
import { titleOf } from "../ChatList";
import { useLiveQuery } from "../hooks";
import { SettingsPage } from "./Chrome";

/**
 * Starred messages.
 *
 * A star is private — it is on no message the server serves, to anybody, including the author —
 * so there is no local table of starred messages to render from and building one would be
 * inventing a second source for a fact the server already holds. This page therefore reads `GET
 * /starred` on open and renders the server's own rows, which is also what makes a star made on
 * the phone appear here without a delta, a frame or a migration.
 */
export function Starred({
	me,
	onBack,
	onOpen,
}: {
	me: string;
	onBack: () => void;
	/**
	 * Opens a conversation and scrolls it to a message. Absent only in a test that renders
	 * this page without a shell; a row is still drawn, it simply does not navigate.
	 */
	onOpen?: (cid: string, messageId: string) => void;
}) {
	const [rows, setRows] = useState<StarredEntry[]>([]);
	const [cursor, setCursor] = useState<string | null>(null);
	const [more, setMore] = useState(false);
	const [busy, setBusy] = useState(true);
	const [settled, setSettled] = useState(false);
	const [failed, setFailed] = useState(false);

	const conversations = useLiveQuery<LocalConversation[]>(
		"conversations",
		store.allConversations,
		[],
	);
	const userList = useLiveQuery<LocalUser[]>("users", store.allUsers, []);
	const users = useMemo(
		() => new Map(userList.map((each) => [each.id, each])),
		[userList],
	);
	const titles = useMemo(
		() =>
			new Map(conversations.map((row) => [row.id, titleOf(row, me, users)])),
		[conversations, me, users],
	);

	/*
	 * One load per entry into this page, and the empty dependency list is the whole of it: the
	 * fetch IS the reconcile, so re-running it on every render would re-walk and re-prune the
	 * list several times a keystroke. `load` is redefined each render and deliberately not
	 * depended on; the "show more" control drives the later pages by calling the current one.
	 */
	// biome-ignore lint/correctness/useExhaustiveDependencies: mount-only; see above.
	useEffect(() => {
		const controller = new AbortController();
		void load(null, controller.signal);
		return () => controller.abort();
	}, []);

	async function load(
		from: string | null,
		signal?: AbortSignal,
	): Promise<void> {
		setBusy(true);
		setFailed(false);
		try {
			const response = await starred(from, signal);
			const page = response.results ?? [];
			const complete = response.has_more !== true;
			/*
			 * The reconcile is handed EVERY page walked so far, not just this one. The puts
			 * are idempotent, so re-sending the earlier pages costs a few writes — and it is
			 * what makes the prune sound: `reconcileStars` clears marks the entries it was
			 * given did not name, so passing one page of a walked list would clear everything
			 * above it.
			 */
			const walked = from === null ? page : [...rows, ...page];
			// After the response, never before — see the header.
			const keep = await pendingStars();
			await store.reconcileStars(
				walked.map((entry) => ({
					serverId: id(entry.message.id) ?? "",
					cid: id(entry.cid) ?? "",
				})),
				{ complete, keep },
			);
			bump();
			setRows(walked);
			setCursor(response.next_cursor ?? null);
			setMore(!complete && Boolean(response.next_cursor));
		} catch {
			/*
			 * Terminal for this fetch, like every read on this client. Reopening the page asks
			 * again; a page that retried on a timer is how the client-error budget is spent.
			 *
			 * Guarded on `aborted`, which is the sibling pages' idiom and was missing here. An
			 * abort is not a failure: it is this page's own cleanup discarding a fetch nobody
			 * is waiting for.
			 */
			if (!signal?.aborted) setFailed(true);
		} finally {
			/*
			 * Settled on the same condition, and for a sharper version of the same reason: an
			 * aborted fetch that set `settled` would let the empty state paint — "Nothing
			 * starred yet" — over a request that is still in flight, which is the page
			 * asserting something about the reader's account that it has no answer for.
			 *
			 * `signal` is undefined on the "show more" path, which is deliberate: that load is
			 * driven by a button rather than by an effect and there is nothing to abort it.
			 */
			if (!signal?.aborted) {
				setBusy(false);
				setSettled(true);
			}
		}
	}

	return (
		<SettingsPage title={t("starred_title")} onBack={onBack} nested>
			{failed && (
				<p className="muted settings-note" role="status">
					{t("settings_read_failed")}
				</p>
			)}
			{/*
			 * The empty state waits for the answer. A reader whose list is empty must not be
			 * told they have starred nothing in the frame before the request they have already
			 * issued comes back — the phone's own rule, and it gates one sentence rather than
			 * the content.
			 */}
			{settled && !failed && rows.length === 0 && (
				<p className="muted settings-note">{t("starred_empty")}</p>
			)}
			<ul className="settings-list">
				{rows.map((entry) => {
					const cid = id(entry.cid) ?? "";
					const messageId = id(entry.message.id) ?? "";
					const senderId = id(entry.message.sender_id);
					const sender = senderId ? users.get(senderId) : undefined;
					const stamp = entry.message.created_at
						? new Date(entry.message.created_at)
						: null;
					return (
						<li key={messageId}>
							<button
								type="button"
								className="settings-row"
								onClick={() => onOpen?.(cid, messageId)}
							>
								<span className="settings-line-text">
									<span>
										{titles.get(cid) ?? t("conversation_fallback")}
										<span className="muted">
											{" · "}
											{userName(sender, t("someone_fallback"))}
										</span>
									</span>
									<span className="muted">
										{entry.message.body
											? isolateLinks(plain(entry.message.body))
											: t("attachment_fallback")}
									</span>
								</span>
								{stamp && (
									<span className="settings-row-trailing muted">
										{stamp.toLocaleDateString(undefined, {
											day: "numeric",
											month: "short",
										})}
									</span>
								)}
							</button>
						</li>
					);
				})}
			</ul>
			{more && (
				<div className="settings-actions">
					<button
						type="button"
						disabled={busy}
						onClick={() => void load(cursor)}
					>
						{t("starred_more")}
					</button>
				</div>
			)}
		</SettingsPage>
	);
}
