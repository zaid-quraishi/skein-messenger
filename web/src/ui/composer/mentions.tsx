import { useMemo } from "react";

/**
 * One @-autocomplete candidate: the handle that gets INSERTED, and the name the chip is read
 * by. Android's `username to displayName` pair with the two halves named, because both are
 * matched against — a reader reaching for a person types whichever of the two they were shown.
 */
export interface Mentionable {
	username: string;
	name: string;
}

/**
 * The chips are one non-scrolling line, and a one-letter prefix in a five-hundred-member group
 * matches most of it. Android's `MENTION_CHIP_LIMIT`, the same number for the same reason.
 */
const MENTION_CHIP_LIMIT = 4;

/**
 * The last whitespace-delimited run — what the user is typing *now*. Empty when the text ends
 * in whitespace, which is exactly the state in which no mention is being typed.
 */
function trailingToken(text: string): string {
	return /\S*$/.exec(text)?.[0] ?? "";
}

/**
 * The candidates for a composer's current text.
 *
 * Armed only while the TRAILING token is an @-run, which is Android's rule and position is the
 * whole of it: "email me @ home" mid-sentence is prose, while a trailing `@as` is somebody
 * mid-handle. A bare `@` matches everything, because that is the gesture that asks "who is
 * here?".
 */
export function matchMentions(
	text: string,
	candidates: readonly Mentionable[],
): Mentionable[] {
	const token = trailingToken(text);
	if (!token.startsWith("@")) return [];
	const prefix = token.slice(1).toLowerCase();
	return candidates
		.filter(
			(candidate) =>
				candidate.username.toLowerCase().startsWith(prefix) ||
				candidate.name.toLowerCase().startsWith(prefix),
		)
		.slice(0, MENTION_CHIP_LIMIT);
}

/**
 * Replace the trailing @-run with a chosen handle.
 *
 * The trailing space is load-bearing rather than cosmetic: it ends the run, so the row disarms
 * instead of immediately re-matching the handle it just wrote — which would leave a chip
 * standing under the user's cursor for a mention they have already made.
 */
export function insertMention(text: string, username: string): string {
	const head = text.slice(0, text.length - trailingToken(text).length);
	return `${head}@${username} `;
}

/**
 * The @-autocomplete row, which owns its matching as well as its chips — Android's
 * `MentionRow`, and its reason for the pairing: the empty match list and the absent row are
 * the same state, and splitting them would let a caller draw one without the other.
 *
 * Offered while editing as well as while composing, because an edit re-resolves: the server
 * rewrites `message_mentions` from the new body, so a handle added to an edit means the same
 * thing there as it does in a fresh send.
 */
export function MentionRow({
	text,
	mentionables,
	onPick,
}: {
	text: string;
	mentionables: Mentionable[];
	onPick: (username: string) => void;
}) {
	const matches = useMemo(
		() => matchMentions(text, mentionables),
		[text, mentionables],
	);
	if (matches.length === 0) return null;
	return (
		<div className="mention-row">
			{matches.map((candidate) => (
				<button
					type="button"
					className="mention-chip"
					key={candidate.username}
					onClick={() => onPick(candidate.username)}
				>
					{candidate.name}
				</button>
			))}
		</div>
	);
}
