import { isMarkerPair } from "../../format/parse";
import { type Key, t } from "../../i18n";

/** The four marker characters, as the grammar names them. */
export type FormatMarker = "*" | "_" | "~" | "`";

interface FormatAction {
	marker: FormatMarker;
	/** The button's accessible name, and its tooltip. */
	label: Key;
	/**
	 * The glyph, drawn in the style it applies — the control previews itself, which is why
	 * there is no icon here and no icon font in this client.
	 */
	glyph: React.ReactNode;
	/** The letter pressed with Ctrl (⌘ on an Apple platform). Compared lower-cased. */
	key: string;
	/** Whether Shift is part of the chord. */
	shift: boolean;
}

/**
 * The four styles, once — the bar's buttons and the keyboard's chords out of one table.
 *
 * A closed set grown by hand, and the reason it is one table rather than two is the failure it
 * prevents: a fifth style added to the bar and forgotten in the key handler, or the reverse, is
 * a control that exists in one half of the composer and not the other. `shortcutMarker`
 * searches this list, `FormatBar` maps over it, and `test/formatting.test.tsx` asserts its
 * exact contents and that every label is translated in both dictionaries.
 */
export const FORMAT_ACTIONS: FormatAction[] = [
	{
		marker: "*",
		label: "format_bold",
		glyph: <strong>B</strong>,
		key: "b",
		shift: false,
	},
	{
		marker: "_",
		label: "format_italic",
		glyph: <em>I</em>,
		key: "i",
		shift: false,
	},
	{
		marker: "~",
		label: "format_strike",
		glyph: <s>S</s>,
		key: "x",
		shift: true,
	},
	{
		marker: "`",
		label: "format_mono",
		glyph: <code>M</code>,
		key: "e",
		shift: false,
	},
];

/**
 * The fields of a `KeyboardEvent` this decision needs, and no more — so a test can state a
 * chord as an object literal instead of constructing a synthetic event.
 */
export interface Chord {
	key: string;
	ctrlKey: boolean;
	metaKey: boolean;
	shiftKey: boolean;
	altKey: boolean;
}

/**
 * Whether this is an Apple platform, where the chord modifier is ⌘ and Ctrl belongs to the
 * text system.
 */
export function applePlatform(): boolean {
	const agent = globalThis.navigator as
		| (Navigator & { userAgentData?: { platform?: string } })
		| undefined;
	const platform = agent?.userAgentData?.platform ?? agent?.platform ?? "";
	return /mac|iphone|ipad|ipod/i.test(platform);
}

/**
 * Which style, if any, a key press asks for.
 *
 * `altKey` disqualifies the chord, and that is not defensive noise. On a Windows or Linux
 * keyboard AltGr reports itself as Ctrl+Alt, so `Ctrl+Alt+B` is how a Polish layout types `ą`
 * and how several others reach a character that has no key of its own. A handler that read
 * `ctrlKey` alone would swallow those keystrokes and bold the message instead of typing the
 * letter — in exactly the locales least likely to be tested.
 */
export function shortcutMarker(
	event: Chord,
	apple: boolean = applePlatform(),
): FormatMarker | null {
	if (event.altKey) return null;
	if (apple ? !event.metaKey : !event.ctrlKey) return null;
	const pressed = event.key.toLowerCase();
	const action = FORMAT_ACTIONS.find(
		(candidate) =>
			candidate.key === pressed && candidate.shift === event.shiftKey,
	);
	return action?.marker ?? null;
}

/**
 * A composer's text and where the caret or selection sits in it, after a format action.
 */
export interface Formatted {
	text: string;
	start: number;
	end: number;
}

/**
 * Wrap the selection in a marker pair — or unwrap it, if it is already wrapped.
 *
 * It never rewrites the text, it only inserts or removes the two characters it owns.
 */
export function toggleMarker(
	text: string,
	start: number,
	end: number,
	marker: FormatMarker,
): Formatted {
	const selected = text.slice(start, end);

	if (isMarkerPair(text, start - 1, end, marker)) {
		return {
			text: text.slice(0, start - 1) + selected + text.slice(end + 1),
			start: start - 1,
			end: end - 1,
		};
	}

	if (isMarkerPair(text, start, end - 1, marker)) {
		return {
			text: text.slice(0, start) + selected.slice(1, -1) + text.slice(end),
			start,
			end: end - 2,
		};
	}

	return {
		text: `${text.slice(0, start)}${marker}${selected}${marker}${text.slice(end)}`,
		start: start + 1,
		end: end + 1,
	};
}

export function FormatBar({
	disabled,
	onApply,
}: {
	disabled: boolean;
	onApply: (marker: FormatMarker) => void;
}) {
	return (
		<div className="format-bar" role="toolbar" aria-label={t("format_bar")}>
			{FORMAT_ACTIONS.map((action) => (
				<button
					key={action.marker}
					type="button"
					className="format-button"
					disabled={disabled}
					aria-label={t(action.label)}
					title={t(action.label)}
					onMouseDown={(event) => event.preventDefault()}
					onClick={() => onApply(action.marker)}
				>
					{action.glyph}
				</button>
			))}
		</div>
	);
}
