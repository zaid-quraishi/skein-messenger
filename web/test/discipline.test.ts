import { readdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { describe, expect, it } from "vitest";
import * as client from "../src/protocol/client";

const SRC = path.resolve(import.meta.dirname, "../src");

function sources(dir: string): string[] {
	return readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
		const full = path.join(dir, entry.name);
		if (entry.isDirectory()) return sources(full);
		return /\.tsx?$/.test(entry.name) ? [full] : [];
	});
}

/**
 * Block and line comments removed. Crude on purpose — it is deciding what to *scan*, not
 * parsing TypeScript, and the failure mode of being too crude is a false positive that a
 * reader resolves in seconds.
 */
function stripComments(text: string): string {
	return text
		.replace(/\/\*[\s\S]*?\*\//g, "")
		.replace(/(^|[^:])\/\/.*$/gm, "$1");
}

describe("a message body is text and is never markup", () => {
	it("uses dangerouslySetInnerHTML nowhere in the client", () => {
		// The lint rule `security/noDangerouslySetInnerHtml` is active from the repository's
		// root Biome configuration and catches this too — verified by probe. This test is what
		// makes the guarantee survive a change to that configuration: an XSS here is a FULL
		// SESSION COMPROMISE, because the credential and the account's plaintext history share
		// this origin, so the defence must not rest on a preset's contents.
		const offenders = sources(SRC).filter((file) =>
			// Comments stripped first: several docblocks name the API in order to explain why
			// it is banned, and a test that failed on its own reasoning would be deleted
			// rather than obeyed.
			stripComments(readFileSync(file, "utf8")).includes(
				"dangerouslySetInnerHTML",
			),
		);
		expect(offenders).toEqual([]);
	});
});

describe("everything the web client sends goes through its outbox", () => {
	it("exposes exactly the enumerated request surface and nothing else", () => {
		/* The complete request surface, still asserted with exact equality. */
		expect(Object.keys(client).sort()).toEqual([
			"ApiErrorException",
			"PAIRING_SECRET_HEADER",
			"acceptConversation",
			"addParticipant",
			"advanceDelivered",
			"advanceRead",
			"answerCall",
			"authoriseChannel",
			"block",
			"blocks",
			"bytes",
			"clearAvatar",
			"clearPin",
			"clearReaction",
			"config",
			"conversationDelta",
			"declineCall",
			"deleteAccount",
			"deleteMessage",
			"deleteStory",
			"devices",
			"editMessage",
			"endCall",
			"getStickers",
			"invite",
			"isTerminal",
			"joinInvite",
			"leaveGroup",
			"linkCollect",
			"linkEstablish",
			/*
			 * `lookupUser` is a plain read — `GET /users?username=`, exact match, behind the
			 * server's existing `user-lookup` limiter (60/min per user), which is the only
			 * thing standing between it and a username walk. It joins `previewInvite` and
			 * `getStickers` as a read this closed set grew for deliberately, and there is no
			 * new route on the server for a profile link, a scanned QR or the Find-someone
			 * field: all three resolve through this one.
			 */
			"lookupUser",
			"markUnread",
			"openDm",
			"participants",
			"pinArmed",
			"pinMessage",
			"postImageStory",
			"postTextStory",
			"presence",
			"presenceVisibility",
			"previewInvite",
			"problemReport",
			"readReceipts",
			"recordConsent",
			"relayCallIce",
			"removeParticipant",
			"report",
			"resetInvite",
			"revokeDevice",
			"revokeInvite",
			"sendMessage",
			"setArchived",
			"setDescription",
			"setDisappearTimer",
			"setDraft",
			"setFolder",
			"setGroupAvatar",
			"setMuted",
			"setPermission",
			"setPin",
			"setPinned",
			"setPresenceVisibility",
			"setReaction",
			"setReadReceipts",
			"setRole",
			"setTitle",
			"starMessage",
			"starred",
			"stories",
			"storyBytes",
			"storyViewers",
			"sync",
			"turnCredentials",
			"typing",
			"unblock",
			"unpinMessage",
			"unstarMessage",
			"updateProfile",
			"uploadAttachment",
			"uploadAvatar",
			"uploadGroupAvatar",
			"viewStory",
			"votePoll",
		]);
	});

	it("names every mutating route in the request builder and nowhere else", () => {
		/* The inversion, and it keeps the shape of the prohibition it replaces. */
		/*
		 * A call site can name a mutating route in exactly two forms, and both are scanned: as
		 * a whole literal (`"/attachments"`), or as the tail after an interpolation (``
		 * `/conversations/${cid}/read` `` — the substring `}/read`). The second form is the
		 * one a real call site takes, because every one of these routes carries an id, and it
		 * is the form the pre-change assertion could not see: it anchored on the opening quote
		 * alone, so a template literal beginning `/conversations/` slipped past every entry in
		 * its own ban list. The inversion fixes that as well as turning it round.
		 */
		const segments = [
			"/read",
			"/delivered",
			"/unread",
			"/typing",
			"/messages",
			"/reaction",
			"/star",
			"/vote",
			"/pin",
			"/disappear",
			"/problem-reports",
			"/muted",
			"/archived",
			"/folder",
			"/participants",
			"/title",
			"/description",
			"/permissions",
			"/avatar",
			"/invite",
			"/blocks",
			"/stories",
			"/reports",
			"/accept",

			"/draft",
			"/users/me",
		];
		const names = (text: string, route: string) =>
			text.includes(`"${route}`) ||
			text.includes(`\`${route}`) ||
			text.includes(`}${route}`);

		const offenders: string[] = [];
		for (const file of sources(SRC)) {
			// The request builder is the one module allowed to name them; every other file may
			// legitimately mention a word like "read" in prose, so comments are stripped
			// before the scan for the same reason the markup test strips them.
			if (file.endsWith("client.ts")) continue;
			const text = stripComments(readFileSync(file, "utf8"));
			for (const route of segments) {
				if (names(text, route))
					offenders.push(`${path.relative(SRC, file)}: ${route}`);
			}
			if (text.includes('"/attachments"') || text.includes("`/attachments`"))
				offenders.push(`${path.relative(SRC, file)}: /attachments`);
		}
		expect(offenders).toEqual([]);
	});

	it("reaches a queued mutation from the outbox and from nowhere else", () => {
		/*
		 * The second half of the inversion, and the stronger one.
		 *
		 * The pre-change rule was that `client.ts` could not name a mutating route, which made
		 * "the web client cannot send" structural: a request builder with no route to build
		 * could not issue one however hard a call site tried. That rule is gone, because the
		 * client sends. What replaces it is the same rule pointed the other way — there is
		 * exactly one path from this client to a durable mutation, and it is the outbox — and
		 * it is structural for the identical reason: a call site that cannot reach a mutating
		 * function cannot bypass the queue however hard it tries.
		 */
		const offenders: string[] = [];
		for (const file of sources(SRC)) {
			const relative = path.relative(SRC, file).split(path.sep).join("/");
			if (relative.startsWith("outbox/")) continue;
			const reached = clientNamesUsed(
				stripComments(readFileSync(file, "utf8")),
			);
			// `media/upload.ts` is the one call site outside `outbox/`, and it is named here
			// rather than pattern-matched so that it stays an exception a reader can see
			// instead of a hole a directory rule would leave open. It is the body of the
			// `att.upload` attempt: `outbox/attempt.ts` dispatches every other kind itself and
			// delegates this one, because it is the single operation whose request is multipart
			// rather than JSON, whose bytes come off the queue row rather than out of the
			// payload, and whose deadline is 600 s rather than 30. The allowance is scoped to
			// `uploadAttachment` alone — a second mutating function appearing in that file
			// fails this test exactly as it would anywhere else.
			const allowed =
				relative === "media/upload.ts" ? ["uploadAttachment"] : [];
			for (const name of QUEUED_MUTATIONS)
				if (reached.has(name) && !allowed.includes(name))
					offenders.push(`${relative}: ${name}`);
		}
		expect(offenders).toEqual([]);
	});

	it("keeps the status calls inside src/ui/status/ and out of the queue", () => {
		const offenders: string[] = [];
		for (const file of sources(SRC)) {
			const relative = path.relative(SRC, file).split(path.sep).join("/");
			if (relative.startsWith("ui/status/")) continue;
			const reached = clientNamesUsed(
				stripComments(readFileSync(file, "utf8")),
			);
			for (const name of STATUS_CALLS)
				if (reached.has(name)) offenders.push(`${relative}: ${name}`);
		}
		expect(offenders).toEqual([]);
	});

	it("keeps the safety calls inside src/ui/safety/ and out of the queue", () => {
		/*
		 * The status surface's permitted-caller list, one directory along.
		 *
		 * Both are requests with a visible answer, which is what exempts them from the queue
		 * and what obliges them to stay in one place. An accept answers by moving the
		 * conversation — out of Requests, into the badge — while the reader is looking at the
		 * banner it clears; one that drained tomorrow would leave a stranger's request sitting
		 * under a banner already dismissed, on every device. A report answers with an ID the
		 * panel shows and then offers Block, which is a two-step conversation with the reader
		 * that a queue cannot have.
		 */
		const offenders: string[] = [];
		for (const file of sources(SRC)) {
			const relative = path.relative(SRC, file).split(path.sep).join("/");
			if (relative.startsWith("ui/safety/")) continue;
			const reached = clientNamesUsed(
				stripComments(readFileSync(file, "utf8")),
			);
			for (const name of SAFETY_CALLS)
				if (reached.has(name)) offenders.push(`${relative}: ${name}`);
		}
		expect(offenders).toEqual([]);
	});

	it("keeps the draft PUT inside ui/drafts.ts and out of the queue", () => {
		/* The permitted-caller list, one file wide. */
		const offenders: string[] = [];
		for (const file of sources(SRC)) {
			const relative = path.relative(SRC, file).split(path.sep).join("/");
			if (relative === "ui/drafts.ts") continue;
			const reached = clientNamesUsed(
				stripComments(readFileSync(file, "utf8")),
			);
			if (reached.has("setDraft")) offenders.push(`${relative}: setDraft`);
		}
		expect(offenders).toEqual([]);
	});

	it("keeps the watermarks and the typing signal out of the queue", () => {
		const homes: Record<string, string> = {
			advanceRead: "receipts/watermarks.ts",
			advanceDelivered: "receipts/watermarks.ts",
			typing: "typing.ts",
		};
		const offenders: string[] = [];
		for (const file of sources(SRC)) {
			const relative = path.relative(SRC, file).split(path.sep).join("/");
			const reached = clientNamesUsed(
				stripComments(readFileSync(file, "utf8")),
			);
			for (const [name, home] of Object.entries(homes))
				if (reached.has(name) && relative !== home)
					offenders.push(`${relative}: ${name}`);
		}
		expect(offenders).toEqual([]);
	});
});

describe("the scanner the two rules above are built on", () => {
	it("sees a named import, a namespace dereference, and nothing else", () => {
		expect([
			...clientNamesUsed(
				'import { sendMessage, type ApiError as E } from "../protocol/client";',
			),
		]).toEqual(["sendMessage", "ApiError"]);

		expect(
			clientNamesUsed(
				'import * as api from "./protocol/client";\napi.advanceRead(cid);',
			).has("advanceRead"),
		).toBe(true);

		// A local function of the same name, imported from somewhere else entirely — the
		// `outbox/compose.ts` case, and the reason the scan reads imports rather than
		// identifiers.
		expect(
			clientNamesUsed(
				'import { deleteMessage } from "../outbox";\ndeleteMessage(id);',
			).size,
		).toBe(0);
	});
});

const QUEUED_MUTATIONS = [
	"sendMessage",
	"editMessage",
	"deleteMessage",
	"setReaction",
	"clearReaction",
	"uploadAttachment",
	"votePoll",
	"pinMessage",
	"unpinMessage",
	"starMessage",
	"unstarMessage",
];

/**
 * The status surface's seven, whose one permitted caller is `src/ui/status/`.
 *
 * The counterpart of {@link QUEUED_MUTATIONS} rather than a copy of it: that list names what
 * must ride the queue, this one names what must not — and, unusually, also where the callers
 * may live.
 */
const STATUS_CALLS = [
	"stories",
	"postTextStory",
	"postImageStory",
	"storyBytes",
	"viewStory",
	"storyViewers",
	"deleteStory",
];

/**
 * The safety pair, whose one permitted caller is `src/ui/safety/`.
 *
 * Two entries where the status surface has seven, and the shortness is the point: the message
 * request has exactly one write (accept — declining is blocking, which lives elsewhere and is
 * deliberately NOT in this list), and reporting has exactly one. Everything else these
 * surfaces do is a read of rows the delta already carries.
 */
const SAFETY_CALLS = ["acceptConversation", "report"];

/**
 * Which of `protocol/client.ts`'s exports this source text can call. Both import forms the tree
 * uses are read: a scan that knew only one would pass for ever and cover half the client.
 */
function clientNamesUsed(text: string): Set<string> {
	const used = new Set<string>();
	for (const statement of text.matchAll(
		/import\s+([^;]*?)\s+from\s+["'][^"']*protocol\/client["']/g,
	)) {
		const clause = (statement[1] ?? "").trim();
		const namespace = /^\*\s+as\s+([A-Za-z_$][\w$]*)$/.exec(clause);
		if (namespace) {
			const alias = namespace[1] as string;
			for (const use of text.matchAll(
				new RegExp(`\\b${alias}\\.([A-Za-z_$][\\w$]*)`, "g"),
			))
				used.add(use[1] as string);
			continue;
		}
		const braces = /\{([\s\S]*?)\}/.exec(clause);
		for (const entry of (braces?.[1] ?? "").split(",")) {
			const name = entry
				.trim()
				.replace(/^type\s+/, "")
				.split(/\s+as\s+/)[0]
				?.trim();
			if (name) used.add(name);
		}
	}
	return used;
}
