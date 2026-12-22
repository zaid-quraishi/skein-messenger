/** The two paths this client reads, in both directions. */

/** The one path an invite link has, on either client. */
const JOIN_PATH = "/app/join/";

/**
 * The one path a profile link has, on either client. Android's `ProfileLinks.WEB_PATH`.
 */
const PROFILE_PATH = "/app/u/";

/**
 * The in-app fallback scheme a phone may put on the clipboard when App Link verification never
 * ran. Read here so a link pasted from a phone into "Find someone" resolves; this client never
 * builds one.
 */
const PROFILE_SCHEME = "skein://u/";

/**
 * The code's own alphabet: base64url of sixteen random bytes, which the server mints as
 * twenty-two characters.
 *
 * The `{8,}` floor is a shape check and not a length rule — the server is the authority on
 * whether a code exists — and it is what stops a URL that merely happens to sit under
 * `/app/join/` from passing a stray fragment off as a code. Android's `INVITE_CODE`, character
 * for character.
 */
const INVITE_CODE = /^[A-Za-z0-9_-]{8,}$/;

/**
 * The `users` table's CHECK constraint, on this side of the wire.
 *
 * Copied rather than derived, because there is nothing to derive it from in a browser — and the
 * duplication is safe in the direction that matters: this side only ever decides NOT to ASK. A
 * handle this expression rejects is one the server would refuse anyway, and a handle it wrongly
 * accepts costs one 404 from the lookup, which the preview already renders as "No one by that
 * name". `__` is refused separately because the constraint refuses it and a single regular
 * expression saying so is harder to read than a sentence.
 */
const USERNAME = /^[A-Za-z][A-Za-z0-9_]{1,28}[A-Za-z0-9]$/;

export function isUsername(candidate: string): boolean {
	return USERNAME.test(candidate) && !candidate.includes("__");
}

/**
 * What this boot's URL carried, or null for every other address.
 *
 * A discriminated union rather than two nullable values, because the answer is *one* of two
 * things and modelling it as two fields is how a caller ends up acting on both. The kinds are
 * the panes they open.
 */
export type BootPath =
	| { kind: "join"; code: string }
	| { kind: "user"; username: string };

/**
 * The allowlist itself: `location.pathname` in, one of two answers or null out.
 *
 * The order of the two arms is irrelevant — no path can match both — and it is written as two
 * calls to the two parsers rather than as one expression so that each path keeps its own rules
 * and its own reasons. Nothing else in this client reads a path.
 */
export function bootPath(pathname: string): BootPath | null {
	const code = joinCodeFromLocation(pathname);
	if (code !== null) return { kind: "join", code };
	const username = usernameFromLocation(pathname);
	if (username !== null) return { kind: "user", username };
	return null;
}

/** The invite code in `location.pathname`, or null. */
export function joinCodeFromLocation(pathname: string): string | null {
	if (!pathname.startsWith(JOIN_PATH)) return null;
	const code = pathname.slice(JOIN_PATH.length);
	return INVITE_CODE.test(code) ? code : null;
}

/**
 * The handle in `location.pathname`, or null — the second entry, on the first's rules exactly.
 *
 * A trailing segment (`/app/u/asha/extra`) and a trailing slash both fail without a rule of
 * their own, because {@link isUsername} forbids `/`.
 */
export function usernameFromLocation(pathname: string): string | null {
	if (!pathname.startsWith(PROFILE_PATH)) return null;
	const handle = pathname.slice(PROFILE_PATH.length);
	return isUsername(handle) ? handle : null;
}

/**
 * The code inside a pasted invite link, or the input trimmed when it is not one.
 *
 * Never null and never a throw: *"this is not a link I recognise"* and *"this is already a
 * bare code"* are the same answer to the caller, which is to send it and let the server say
 * whether it names a group. Inventing a refusal here would put a second authority on codes
 * beside the one that actually holds them.
 */
export function inviteCodeFrom(raw: string): string {
	const trimmed = raw.trim();
	const path = pathOf(trimmed);
	if (path === null) return trimmed;
	return joinCodeFromLocation(path) ?? trimmed;
}

/**
 * The handle behind whatever was typed into "Find someone" — `@asha`, `asha`, or a link — or
 * null when it is none of those.
 *
 * Null rather than "hand it to the server" is deliberate, and it is the one place the two paste
 * parsers differ.
 */
export function usernameFrom(raw: string): string | null {
	const trimmed = raw.trim();
	const lower = trimmed.toLowerCase();
	/*
	 * The app scheme first, because its authority IS the path (`skein://u/asha` has no host),
	 * so reading it as a URL would look for `/app/u/` under `/asha` and find nothing.
	 */
	if (lower.startsWith(PROFILE_SCHEME))
		return handleOf(withoutQuery(trimmed.slice(PROFILE_SCHEME.length)));
	/*
	 * Then the web link, and only on the two schemes this client itself builds. Android's
	 * `usernameFromLink` names them the same way, and the alternative — "any scheme, then look
	 * at the path" — would lift a handle out of `ftp://…/app/u/asha`: a string this client has
	 * no business reading, and the sort of leniency that ends with a pairing URL being read
	 * for its path.
	 */
	if (lower.startsWith("https://") || lower.startsWith("http://"))
		return usernameFromLocation(pathOf(trimmed) ?? "");
	// A scheme this client does not know is a link it must not guess at — never a handle.
	if (trimmed.includes("://")) return null;
	return handleOf(trimmed.startsWith("@") ? trimmed.slice(1) : trimmed);
}

/**
 * A candidate handle, or null. One line, named so the three arms above read as one rule.
 */
function handleOf(candidate: string): string | null {
	return isUsername(candidate) ? candidate : null;
}

/**
 * Everything before the first `?` or `#`. The one rule about where a path ends, so the
 * app-scheme arm and {@link pathOf} cut in the same place rather than in two.
 */
function withoutQuery(value: string): string {
	return value.split(/[?#]/)[0] ?? "";
}

/**
 * `location.pathname`'s half of a URL — everything after the authority, without the query or
 * the fragment — or null when the string is not an absolute URL at all.
 *
 * One helper for both paste parsers, because a path is exactly what the two boot-time parsers
 * match and two parsers that disagree about where a path ends disagree about links. A bare
 * PATH with no scheme is deliberately not a link either: both clients decide on the presence
 * of `://`, so a relative path is just text somebody typed.
 */
function pathOf(url: string): string | null {
	const scheme = url.indexOf("://");
	if (scheme < 0) return null;
	const afterAuthority = url.slice(scheme + 3);
	const slash = afterAuthority.indexOf("/");
	if (slash < 0) return null;
	return withoutQuery(afterAuthority.slice(slash));
}

/**
 * What to show, copy and share for `code` — or the bare code when `webUrl` is unknown.
 *
 * A null `webUrl` is `GET /config` having failed, or a server too old to send the field. The
 * code on its own is a worse link and a perfectly good fallback: it still joins, because the
 * paste field on both clients takes a bare code as readily as a URL. Failing the section
 * instead would cost an admin the one thing they came for.
 */
export function inviteLinkFor(
	webUrl: string | null | undefined,
	code: string,
): string {
	const origin = originOf(webUrl);
	return origin ? `${origin}${JOIN_PATH}${code}` : code;
}

/**
 * `{web_url}/app/u/{username}` — the profile link, and the exact string a profile QR encodes —
 * or null when `web_url` is unknown.
 *
 * Null where {@link inviteLinkFor} falls back to the bare code, and the asymmetry is the
 * difference between the two things: a bare invite code is still usable, because every paste
 * field on both clients accepts one, while a bare handle is not a link and no field anywhere
 * would open a stranger's profile from it on its own. So the section showing this hides itself
 * rather than putting half an answer on screen — which is what the phone's sheet does with the
 * same missing value.
 */
export function profileLinkFor(
	webUrl: string | null | undefined,
	username: string,
): string | null {
	const origin = originOf(webUrl);
	return origin ? `${origin}${PROFILE_PATH}${username}` : null;
}

/**
 * `/config`'s `web_url`, trimmed of the trailing slash a hand-edited `APP_URL` may carry, or
 * the empty string when there is none. Shared by the two builders, so one value is cleaned one
 * way.
 */
function originOf(webUrl: string | null | undefined): string {
	return (webUrl ?? "").trim().replace(/\/+$/, "");
}
