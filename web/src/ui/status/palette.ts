/**
 * The curated text-story palette — twelve colours, addressed by index.
 *
 * `PostStory::MAX_PALETTE` is 11 and the server stores the integer, validating only "small
 * non-negative int". It never sees a hex and must not: that is the wallpaper rule this product
 * applies everywhere — ids on the wire, colours owned by the client — and it is why a status
 * posted from a phone on palette 7 renders as the same violet in a browser without either end
 * describing a colour to the other.
 */

/**
 * Near-black rather than `#000`: the same ink the light theme's `--text` uses, so a text story
 * on the sand looks like the rest of the product rather than like a terminal.
 */
const INK = "#23262e";

const PAPER = "#ffffff";

/** One palette entry: what the story is painted on, and what its words are painted in. */
export interface StoryPalette {
	background: string;
	ink: string;
}

/**
 * The twelve, in Android's order. Index 0 is the default the composer opens on and the one
 * {@link storyPalette} falls back to, matching `storyPalette(id)`'s `getOrElse` on the phone —
 * an unknown index renders as a story rather than as a crash, because the server's bound could
 * outlive this list by one deploy.
 */
export const STORY_PALETTES: readonly StoryPalette[] = [
	{ background: "#264653", ink: PAPER }, // deep teal-slate
	{ background: "#2A9D8F", ink: INK }, // teal
	{ background: "#E9C46A", ink: INK }, // sand
	{ background: "#F4A261", ink: INK }, // apricot
	{ background: "#E76F51", ink: INK }, // coral
	{ background: "#606C38", ink: PAPER }, // olive
	{ background: "#283618", ink: PAPER }, // forest
	{ background: "#7209B7", ink: PAPER }, // violet
	{ background: "#3A0CA3", ink: PAPER }, // indigo
	{ background: "#4361EE", ink: PAPER }, // cobalt
	{ background: "#B5179E", ink: PAPER }, // magenta
	{ background: "#495057", ink: PAPER }, // graphite
];

/**
 * The palette an index names, defaulting to the first — the phone's `getOrElse` exactly, for
 * the phone's reason: a story is rendered, never refused, on an index this client does not
 * know yet.
 */
export function storyPalette(index: number | null | undefined): StoryPalette {
	return STORY_PALETTES[index ?? 0] ?? (STORY_PALETTES[0] as StoryPalette);
}
