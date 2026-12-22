import { Fragment } from "react";
import type { WireId } from "../protocol/wire";
import type { LocalUser } from "../store/map";
import { LRI, linkRuns, PDI } from "./isolate";
import { parse, parseWithLinks, type Run } from "./parse";

/**
 * A body on screen: formatting runs and mention highlighting, composed.
 *
 * `parse()` answers what is styled from the body alone — no mention list, no user map, no
 * locale (D-MENTION-NONE) — which is precisely what lets a fixture test it. The mention pass
 * answers who is named, from the list the server resolved.
 */

/**
 * A handle reaches the pattern below from a profile field, so it is escaped rather than
 * trusted to be regex-inert.
 */
function escapeRegExp(value: string): string {
	return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/**
 * `@handle` runs emboldened — from the resolved list the server sent, never from a pattern
 * guessing at what a mention looks like.
 */
export function highlightMentions(
	body: string,
	mentions: readonly WireId[],
	users: Map<string, LocalUser>,
): React.ReactNode {
	return emphasise(body, mentionRanges(body, mentions, users), 0);
}

/**
 * Where the handles sit, as `[start, end)` offsets into `body`.
 *
 * Split out of {@link highlightMentions} so the ranges can be computed ONCE over the joined
 * text and then cut at run boundaries — see this module's header. The regex work is the same;
 * only the return type changed, from nodes to positions.
 */
function mentionRanges(
	body: string,
	mentions: readonly WireId[],
	users: Map<string, LocalUser>,
): Array<[number, number]> {
	if (!body.includes("@") || mentions.length === 0) return [];
	const handles = mentions
		.map((mention) => users.get(String(mention))?.username)
		.filter((handle): handle is string => Boolean(handle))
		// Longest first: alternation is leftmost-FIRST rather than longest-first, so a handle
		// that is a prefix of another must be offered the position second.
		.sort((a, b) => b.length - a.length)
		.map(escapeRegExp);
	if (handles.length === 0) return [];
	// Case-insensitive because usernames are `citext` on the server: `@Asha` and `@asha` are
	// one person, and the resolver that produced this list already treated them as one.
	const run = new RegExp(
		`(?<![A-Za-z0-9_@])@(?:${handles.join("|")})(?![A-Za-z0-9_])`,
		"gi",
	);
	const ranges: Array<[number, number]> = [];
	for (const match of body.matchAll(run)) {
		const at = match.index ?? 0;
		ranges.push([at, at + match[0].length]);
	}
	return ranges;
}

/** One run's `text` with the parts of `ranges` that fall inside it emboldened. */
function emphasise(
	text: string,
	ranges: Array<[number, number]>,
	offset: number,
): React.ReactNode {
	if (ranges.length === 0) return text;
	const parts: React.ReactNode[] = [];
	let last = 0;
	for (const [start, end] of ranges) {
		const from = Math.max(start - offset, 0);
		const to = Math.min(end - offset, text.length);
		if (from >= to) continue;
		if (from > last) parts.push(text.slice(last, from));
		parts.push(<strong key={from}>{text.slice(from, to)}</strong>);
		last = to;
	}
	if (parts.length === 0) return text;
	if (last < text.length) parts.push(text.slice(last));
	return parts;
}

/**
 * One run, wrapped in its elements.
 *
 * The nesting order is fixed — `<s>` outside `<strong>` outside `<em>` — so the same run
 * always produces the same tree. Nothing depends on the order visually; a test reading the DOM
 * back does, and a renderer that emitted a different shape for the same styles depending on
 * how they arrived would be a renderer nobody could assert against.
 *
 * A `mono` run carries no other style (D-MONO-ISOLATED, held by the parser and by the
 * fixture's schema), so `<code>` is a whole branch rather than a fourth wrapper.
 */
function wrap(run: Run, children: React.ReactNode): React.ReactNode {
	if (run.mono) return <code>{children}</code>;
	let node = children;
	if (run.italic) node = <em>{node}</em>;
	if (run.bold) node = <strong>{node}</strong>;
	if (run.strike) node = <s>{node}</s>;
	return node;
}

/** A message body, styled, with its mentions emboldened. The bubble's renderer. */
export function renderBody(
	body: string,
	mentions: readonly WireId[],
	users: Map<string, LocalUser>,
	/**
	 * Whether web addresses become links. A message bubble's yes; a quote's and the pin bar's
	 * no — see {@link renderFormatted} and `ui/Conversation.tsx`. A no still draws every link
	 * run inside a left-to-right isolate (D-URL-BIDI).
	 */
	links = true,
): React.ReactNode {
	const parsed = links
		? parseWithLinks(body)
		: { runs: parse(body), links: NO_LINKS };
	const runs = parsed.runs;
	const first = runs[0];
	if (runs.length === 0) return null;
	const text = runs.map((run) => run.text).join("");
	// A surface that draws no link still isolates every link run: the reply bar and the pin bar
	// drew a sender's U+202E before a link as `https://bank.com/…`.
	const spans = links ? parsed.links : linkRuns(text);
	if (runs.length === 1 && first && !isStyled(first) && !spans.length) {
		return highlightMentions(first.text, mentions, users);
	}
	const ranges = mentionRanges(text, mentions, users);
	let offset = 0;
	return runs.map((run) => {
		const key = offset;
		offset += run.text.length;
		return (
			<Fragment key={key}>
				{wrap(run, linked(run.text, key, text, spans, ranges, links))}
			</Fragment>
		);
	});
}

/**
 * One run's text with the parts of `links` inside it drawn as links, and the mention pass
 * applied inside every piece — cut at run boundaries exactly as {@link emphasise} cuts the
 * mentions, so a link inside a bold run is a link inside `<strong>`.
 *
 * The address stays a child of the `<a>`, as text, so this file's rule that every character
 * reaches the DOM as text still holds. The `href` is the whole run from the joined text, so a
 * link cut in two by a run boundary still points at the whole address. It is only ever an
 * `http://` or `https://` address, because those are the only runs the grammar finds.
 */
function linked(
	text: string,
	offset: number,
	joined: string,
	links: ReadonlyArray<[number, number]>,
	mentions: Array<[number, number]>,
	anchor: boolean,
): React.ReactNode {
	const parts: React.ReactNode[] = [];
	let last = 0;
	for (const [start, end] of links) {
		const from = Math.max(start - offset, 0);
		const to = Math.min(end - offset, text.length);
		if (from >= to) continue;
		if (from > last)
			parts.push(
				<Fragment key={offset + last}>
					{emphasise(text.slice(last, from), mentions, offset + last)}
				</Fragment>,
			);
		if (!anchor) {
			parts.push(
				<Fragment key={offset + from}>
					{start >= offset && LRI}
					{emphasise(text.slice(from, to), mentions, offset + from)}
					{end <= offset + text.length && PDI}
				</Fragment>,
			);
			last = to;
			continue;
		}
		parts.push(
			<a
				key={offset + from}
				href={joined.slice(start, end)}
				target="_blank"
				rel="noopener noreferrer"
				// A left-to-right isolate: an override the sender put before the link cannot
				// reverse how it reads. `dir` on an inline element isolates it.
				dir="ltr"
			>
				{emphasise(text.slice(from, to), mentions, offset + from)}
			</a>,
		);
		last = to;
	}
	if (parts.length === 0) return emphasise(text, mentions, offset);
	if (last < text.length)
		parts.push(
			<Fragment key={offset + last}>
				{emphasise(text.slice(last), mentions, offset + last)}
			</Fragment>,
		);
	return parts;
}

/**
 * A body styled with no mention pass and no links, for the surfaces that hold text without
 * holding the message it came from — the composer's reply banner, whose `ReplyTarget` carries
 * a preview string and no mention list. A quote is not a place to open things.
 *
 * It is `renderBody` with an empty list rather than a second renderer, because
 * `highlightMentions` already returns the body untouched when nothing is mentioned. Two code
 * paths for "with" and "without" mentions would be two chances for the styling to differ
 * between them.
 */
export function renderFormatted(body: string): React.ReactNode {
	return renderBody(body, EMPTY_MENTIONS, EMPTY_USERS, false);
}

const NO_LINKS: ReadonlyArray<[number, number]> = [];

const EMPTY_MENTIONS: readonly WireId[] = [];
const EMPTY_USERS = new Map<string, LocalUser>();

function isStyled(run: Run): boolean {
	return Boolean(run.bold || run.italic || run.strike || run.mono);
}
