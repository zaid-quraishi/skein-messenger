/** A system message, rendered as a sentence rather than as its wire body. */

import { type Key, t } from "../i18n";
import { type LocalUser, userName } from "../store/map";

type SystemBody = {
	k?: unknown;
	a?: unknown;
	t?: unknown;
	v?: unknown;
};

/** The kinds whose sentence needs only the actor. */
const ACTOR_ONLY: Record<string, Key> = {
	member_left: "system_member_left",
	member_joined: "system_member_joined",
	avatar_changed: "system_avatar_changed",
	description_changed: "system_description_changed",
};

/** The kinds naming an actor and one target. */
const ACTOR_AND_TARGET: Record<string, Key> = {
	member_added: "system_member_added",
	member_removed: "system_member_removed",
	member_promoted: "system_member_promoted",
	member_demoted: "system_member_demoted",
};

/** `permissions_changed`'s four sentences, keyed by `"<setting>=<on|off>"`. */
const PERMISSIONS: Record<string, Key> = {
	"members_can_send=on": "system_send_all",
	"members_can_send=off": "system_send_admins",
	"members_can_edit_info=on": "system_edit_all",
	"members_can_edit_info=off": "system_edit_admins",
};

function nameOf(id: unknown, users: Map<string, LocalUser>): string {
	if (typeof id !== "number" && typeof id !== "string")
		return t("system_someone");
	const user = users.get(String(id));
	// The one name helper: a deleted account reads the tombstone sentence here exactly as it
	// does on every other surface, rather than the `display_name || username` chain this file
	// wrote for itself, which fell through to "Someone" for a user the server has nulled just
	// as it would for one this device has simply never synced.
	return userName(user, t("system_someone"));
}

/**
 * Seconds to the words the timer offers; anything unexpected loses the duration, not the fact.
 */
function duration(value: string): string | null {
	const seconds = Number(value);
	if (!Number.isFinite(seconds) || seconds <= 0) return null;
	if (seconds % 86_400 === 0) {
		const days = seconds / 86_400;
		return days === 1
			? t("system_24_hours")
			: t("system_days", { n: String(days) });
	}
	if (seconds % 3_600 === 0) {
		return t("system_hours", { n: String(seconds / 3_600) });
	}
	return null;
}

export function systemLine(
	body: string | null | undefined,
	users: Map<string, LocalUser>,
): string {
	if (!body) return t("system_event");

	let parsed: SystemBody;
	try {
		parsed = JSON.parse(body) as SystemBody;
	} catch {
		return t("system_event");
	}

	const kind = typeof parsed.k === "string" ? parsed.k : null;
	if (kind === null) return t("system_event");

	const by = nameOf(parsed.a, users);
	const targets = Array.isArray(parsed.t) ? parsed.t : [];
	const who =
		targets.length > 0 ? nameOf(targets[0], users) : t("system_someone");
	const value = typeof parsed.v === "string" ? parsed.v : null;

	// `member_left` and `member_joined` name the ACTOR and nothing else; a null actor would
	// describe an operation that does not exist, so it degrades rather than guesses.
	const actorOnly = ACTOR_ONLY[kind];
	if (actorOnly !== undefined) {
		if (parsed.a === null || parsed.a === undefined) return t("system_event");
		return t(actorOnly, { name: by });
	}

	const actorAndTarget = ACTOR_AND_TARGET[kind];
	if (actorAndTarget !== undefined) {
		// A null actor is the server acting — succession, when the last admin leaves — and the
		// wording changes with it rather than inventing a promoter.
		if (
			(parsed.a === null || parsed.a === undefined) &&
			(kind === "member_promoted" || kind === "member_demoted")
		) {
			return t(
				kind === "member_promoted"
					? "system_now_admin"
					: "system_no_longer_admin",
				{ name: who },
			);
		}
		return t(actorAndTarget, { name: by, target: who });
	}

	if (kind === "group_created") {
		return value
			? t("system_group_created_named", { name: by, title: value })
			: t("system_group_created", { name: by });
	}

	if (kind === "title_changed") {
		return value
			? t("system_title_changed_named", { name: by, title: value })
			: t("system_title_changed", { name: by });
	}

	if (kind === "timer_changed") {
		if (value === null || value === "")
			return t("system_timer_off", { name: by });
		const words = duration(value);
		return words
			? t("system_timer_on_for", { name: by, duration: words })
			: t("system_timer_on", { name: by });
	}

	if (kind === "permissions_changed") {
		const key = value !== null ? PERMISSIONS[value] : undefined;
		return key
			? t(key, { name: by })
			: t("system_permissions_changed", { name: by });
	}

	return t("system_event");
}
