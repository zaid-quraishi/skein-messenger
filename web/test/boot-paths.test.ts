import { describe, expect, it } from "vitest";
import {
	bootPath,
	inviteCodeFrom,
	inviteLinkFor,
	joinCodeFromLocation,
	profileLinkFor,
	usernameFrom,
	usernameFromLocation,
} from "../src/boot/paths";

/**
 * The two URLs this client reads, and every shape it must refuse.
 *
 * `App.tsx` states the rule the whole client is built on — a pairing code must NOT be
 * actionable from a link — and the allowlist opens exactly two doors in it.
 */

/** The server mints twenty-two characters of base64url; eight is the parser's floor. */
const CODE = "abcd1234";

describe("joinCodeFromLocation — the first boot path", () => {
	it("accepts the one path and nothing else", () => {
		expect(joinCodeFromLocation(`/app/join/${CODE}`)).toBe(CODE);
		// Twenty-two characters, which is what the server actually emits.
		expect(joinCodeFromLocation("/app/join/9wG-xQ2b_TlNsA4KpZrE7Q")).toBe(
			"9wG-xQ2b_TlNsA4KpZrE7Q",
		);
	});

	it("refuses every other shape, the pairing path first", () => {
		const refused = [
			// THE one that matters: a device-pairing code in a query string. The path is
			// `/app/link`, and a query is never read at all.
			"/app/link?code=123456",
			"/app/link",
			"/app",
			"/",
			"",
			// A code too short to be one.
			"/app/join/short",
			// Nothing after the path.
			"/app/join/",
			// A trailing segment, and a trailing slash — a URL that merely SITS under the join
			// path is not a join link.
			`/app/join/${CODE}/extra`,
			`/app/join/${CODE}/`,
			// The alphabet is base64url; a dot, a slash or a percent-escape is not in it.
			"/app/join/abcd.1234",
			"/app/join/abcd%2F1234",
			// Case-sensitive, because a path is.
			`/APP/JOIN/${CODE}`,
			// A prefix that only looks like the path.
			`/app/joins/${CODE}`,
			`/app/join${CODE}`,
			// The OTHER boot path. Neither parser may answer for the other's URL, which is
			// what keeps `bootPath`'s two arms from being one loose rule.
			"/app/u/asha",
		];
		for (const path of refused)
			expect([path, joinCodeFromLocation(path)]).toEqual([path, null]);
	});
});

describe("usernameFromLocation — the second and last boot path", () => {
	it("accepts a handle the users table would accept", () => {
		expect(usernameFromLocation("/app/u/asha")).toBe("asha");
		// The extremes of the expression: three characters, and thirty.
		expect(usernameFromLocation("/app/u/a_b")).toBe("a_b");
		expect(usernameFromLocation(`/app/u/a${"b".repeat(28)}c`)).toBe(
			`a${"b".repeat(28)}c`,
		);
		// A single interior underscore and a digit, which the column allows.
		expect(usernameFromLocation("/app/u/asha_7")).toBe("asha_7");
	});

	it("refuses every handle the users table would refuse", () => {
		const refused = [
			// The double underscore, which the constraint forbids anywhere in the name.
			"/app/u/a__b",
			// Must begin with a letter.
			"/app/u/7asha",
			"/app/u/_asha",
			// Must end with a letter or a digit.
			"/app/u/asha_",
			// Too short (the constraint's floor is three characters) and too long (thirty).
			"/app/u/ab",
			`/app/u/a${"b".repeat(29)}c`,
			// Characters the column does not hold.
			"/app/u/as-ha",
			"/app/u/as.ha",
			"/app/u/as ha",
			"/app/u/as%2Fha",
			"/app/u/@asha",
			// A trailing segment and a trailing slash, which need no rule of their own: the
			// expression forbids `/`.
			"/app/u/asha/extra",
			"/app/u/asha/",
			"/app/u/",
			// The prefix that only looks like the path, and the pairing path again.
			"/app/user/asha",
			"/app/uasha",
			"/APP/U/asha",
			"/app/link?code=123456",
			`/app/join/${CODE}`,
			"/app",
			"",
		];
		for (const path of refused)
			expect([path, usernameFromLocation(path)]).toEqual([path, null]);
	});
});

describe("bootPath — the allowlist, and it has exactly two entries", () => {
	it("answers one of two kinds, or nothing", () => {
		expect(bootPath(`/app/join/${CODE}`)).toEqual({ kind: "join", code: CODE });
		expect(bootPath("/app/u/asha")).toEqual({ kind: "user", username: "asha" });
	});

	it("reads no third path", () => {
		const refused = [
			"/app/link?code=123456",
			"/app/c/91",
			"/app/settings",
			"/app/m/1234",
			"/app/invite/abcd1234",
			"/app/u",
			"/app/join",
			"/app",
			"/",
			"",
		];
		for (const path of refused)
			expect([path, bootPath(path)]).toEqual([path, null]);
	});
});

describe("inviteCodeFrom — what a reader may paste into the join field", () => {
	it("lifts the code out of a link, whatever rides beside the path", () => {
		const accepted: [string, string][] = [
			[`https://skein.example/app/join/${CODE}`, CODE],
			[`http://localhost:5173/app/join/${CODE}`, CODE],
			// A query and a fragment are dropped, because `location.pathname` is what the boot
			// parser matches and the two must agree about where a path ends.
			[`https://skein.example/app/join/${CODE}?from=sms`, CODE],
			[`https://skein.example/app/join/${CODE}#x`, CODE],
			[`https://skein.example/app/join/${CODE}?a=1#x`, CODE],
			[`HTTPS://skein.example/app/join/${CODE}`, CODE],
			// A bare code is already the answer, padded or not.
			[CODE, CODE],
			[`   ${CODE}   `, CODE],
		];
		for (const [raw, code] of accepted)
			expect([raw, inviteCodeFrom(raw)]).toEqual([raw, code]);
	});

	it("hands back anything that is not a link for the server to refuse", () => {
		/*
		 * The contract is "never null, never a throw": *this is not a link I recognise* and
		 * *this is already a bare code* are the same answer to the caller, which is to send it
		 * and let the server say whether it names a group. What must never happen is a value
		 * being lifted OUT of a shape this parser does not understand.
		 */
		const refused = [
			// The pairing deep link, in the form the phone actually emits. The old rule this
			// replaced — "the last path segment of whatever was pasted" — would have lifted
			// `123456` out of it and posted an ACCOUNT credential to the join endpoint.
			"skein://link?code=123456",
			"https://skein.example/app/link?code=123456",
			`https://skein.example/app/join/short`,
			`https://skein.example/app/join/${CODE}/extra`,
			`https://skein.example/app/join/${CODE}/`,
			`https://skein.example/app/joins/${CODE}`,
			// An origin with no path at all.
			"https://skein.example",
			// A bare PATH with no scheme is not treated as a link either: both clients decide
			// on the presence of `://`, so a relative path is just text somebody typed.
			`/app/join/${CODE}`,
			"",
		];
		for (const raw of refused)
			expect([raw, inviteCodeFrom(raw)]).toEqual([raw, raw.trim()]);
	});
});

describe("usernameFrom — the Find-someone field", () => {
	it("takes a sigil, a bare handle or a link, through one parser", () => {
		const accepted: [string, string][] = [
			["@asha", "asha"],
			["asha", "asha"],
			["  @asha  ", "asha"],
			["https://skein.example/app/u/asha", "asha"],
			["http://localhost:5173/app/u/asha", "asha"],
			// A query and a fragment are dropped, for the join parser's reason: a messaging
			// app that appends tracking parameters to a pasted URL is ordinary.
			["https://skein.example/app/u/asha?from=sms", "asha"],
			["https://skein.example/app/u/asha#x", "asha"],
			["HTTPS://skein.example/app/u/asha", "asha"],
			// The in-app fallback scheme a phone may put on the clipboard when App Link
			// verification never ran. This client never builds one and must still read one.
			["skein://u/asha", "asha"],
			["SKEIN://u/asha", "asha"],
			/*
			 * The app scheme cuts a query and a fragment too, and it used not to. The phone's
			 * `usernameFromLink` cut both before it looked at anything, so this exact string
			 * was a handle there and a permanently disabled button here — with no sentence
			 * rendered anywhere, because the field deliberately shows one only for a server
			 * refusal. `ProfileLinksTest` carries the same two rows.
			 */
			["skein://u/asha?utm=x", "asha"],
			["skein://u/asha#top", "asha"],
		];
		for (const [raw, handle] of accepted)
			expect([raw, usernameFrom(raw)]).toEqual([raw, handle]);
	});

	it("refuses anything that cannot name a person, the pairing link first", () => {
		/* Null, not passed through, and this is the one place the two paste parsers differ. */
		const refused = [
			"skein://link?code=123456",
			"https://skein.example/app/link?code=123456",
			"123456",
			// A group's invite link is a link to a GROUP; the two doors do not answer for each
			// other.
			`https://skein.example/app/join/${CODE}`,
			`skein://join/${CODE}`,
			// The username expression, through the field this time.
			"a__b",
			"@a__b",
			"ab",
			"7asha",
			"asha_",
			"as-ha",
			"as ha",
			`a${"b".repeat(29)}c`,
			// A link whose path is not the profile path, and one with a trailing segment.
			"https://skein.example/app/user/asha",
			"https://skein.example/app/u/asha/extra",
			"https://skein.example/app/u/a__b",
			"https://skein.example",
			/*
			 * `ProfileLinksTest.the path is anchored and a trailing slash is not a handle` is
			 * the same table in Kotlin, and the third row is the one that matters: finding the
			 * path with `lastIndexOf` lifts a handle out of ANY https URL that merely contains
			 * `/app/u/` at some depth, which is a parser reading a path off somebody else's
			 * site.
			 */
			"https://skein.example/app/u/asha/",
			"skein://u/asha/",
			"https://skein.example/help/app/u/mallory",
			// A path is case-sensitive, and `usernameFromLocation` refuses this one too.
			"https://skein.example/APP/U/asha",
			// A scheme this client does not know is a link it must not guess at.
			"mailto:asha@skein.example",
			"ftp://skein.example/app/u/asha",
			"@",
			"",
			"   ",
		];
		for (const raw of refused)
			expect([raw, usernameFrom(raw)]).toEqual([raw, null]);
	});
});

describe("the builders that must agree with the parsers", () => {
	it("round-trips an invite link through both readers", () => {
		const link = inviteLinkFor("https://skein.example", CODE);
		expect(link).toBe(`https://skein.example/app/join/${CODE}`);
		expect(inviteCodeFrom(link)).toBe(CODE);
		expect(joinCodeFromLocation(new URL(link).pathname)).toBe(CODE);
	});

	it("round-trips a profile link through both readers", () => {
		/*
		 * The QR encodes exactly this string, so the loop closed here is the whole of the
		 * feature: what one client draws, either client reads — as a scanned string, as a
		 * pasted one, and as a `location.pathname` at boot.
		 */
		const link = profileLinkFor("https://skein.example", "asha");
		expect(link).toBe("https://skein.example/app/u/asha");
		expect(usernameFrom(link as string)).toBe("asha");
		expect(usernameFromLocation(new URL(link as string).pathname)).toBe("asha");
		expect(bootPath(new URL(link as string).pathname)).toEqual({
			kind: "user",
			username: "asha",
		});
	});

	it("trims a trailing slash, and answers differently when the origin is unknown", () => {
		// `APP_URL` is one hand-edited deployment away from ending in `/`, and the server's
		// own `rtrim` is not the only thing standing between an admin and a link nobody can
		// open.
		expect(inviteLinkFor("https://skein.example/", CODE)).toBe(
			`https://skein.example/app/join/${CODE}`,
		);
		expect(profileLinkFor("https://skein.example/", "asha")).toBe(
			"https://skein.example/app/u/asha",
		);
		/*
		 * A server too old to send `web_url`, or a `/config` read that failed — and the two
		 * builders answer DIFFERENTLY on purpose. A bare invite code is a worse link and a
		 * perfectly good fallback, because every paste field on both clients takes one; a bare
		 * handle is not a link at all, so the profile section hides itself rather than putting
		 * half an answer on screen.
		 */
		expect(inviteLinkFor(null, CODE)).toBe(CODE);
		expect(inviteLinkFor("", CODE)).toBe(CODE);
		expect(inviteLinkFor("   ", CODE)).toBe(CODE);
		expect(profileLinkFor(null, "asha")).toBeNull();
		expect(profileLinkFor("", "asha")).toBeNull();
		expect(profileLinkFor("   ", "asha")).toBeNull();
	});
});
