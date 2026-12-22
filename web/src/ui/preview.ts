/** The chat-list preview's marker namespace, decoded. */

import { isolateLinks } from "../format/isolate";
import { plain } from "../format/plain";
import { type Key, t } from "../i18n";
import {
	type LocalUser,
	PREVIEW_MARKER as MARKER,
	SYSTEM_KINDS,
} from "../store/map";
import { systemLine } from "./systemLine";

/**
 * Marker to i18n KEY, not to English.
 *
 * The words are looked up per render, which is the whole point of the server writing a
 * language-neutral marker rather than prose: localisation is the *reading* client's job, and a
 * table of pre-rendered English here made this the one surface in the client that answered a
 * Hindi reader in English.
 *
 * `deleted` reuses the tombstone key the bubble already draws with, so the chat list and the
 * transcript cannot drift into two sentences for one deletion.
 */
const LABELS: Record<string, Key> = {
	deleted: "message_deleted",
	voice: "preview_voice",
	image: "preview_image",
	video: "preview_video",
	document: "preview_document",
	contact: "preview_contact",
	location: "preview_location",
	sticker: "preview_sticker",
	gif: "preview_gif",
	group_created: "preview_group_created",
	member_added: "preview_member_added",
	member_removed: "preview_member_removed",
	member_left: "preview_member_left",
	member_promoted: "preview_member_promoted",
	member_demoted: "preview_member_demoted",
	title_changed: "preview_title_changed",
	avatar_changed: "preview_avatar_changed",
	timer_changed: "preview_timer_changed",
	member_joined: "preview_member_joined",
	description_changed: "preview_description_changed",
	permissions_changed: "preview_permissions_changed",
};

const PLACEHOLDER: Key = "preview_event_fallback";

/**
 * Ordinary text passes through with its formatting markers stripped; a marker becomes its word.
 *
 * `plain()` is applied here rather than at the call site because this function is the one place
 * that knows which half of a preview is the user's own text: the label is this client's word
 * for a wire marker and has no markers to strip, while the body and the media caption are typed
 * by a person. A chat-list row has no styling to explain an asterisk with, so `done` reads
 * `done` — and `2*3` still reads `2*3`, because `plain()` removes only the markers that formed
 * a span.
 */
export function previewLabel(
	preview: string | null | undefined,
	/**
	 * The users this client holds, to name the people in a live system line. Without them a
	 * system row reads as its generic label, never as its JSON body.
	 */
	users?: Map<string, LocalUser>,
): string {
	if (!preview) return "";
	// Each link inside a left-to-right isolate: a sender's U+202E before a link read
	// `https://bank.com/…` here while the link says evil.com.
	if (!preview.startsWith(MARKER)) return isolateLinks(plain(preview));

	const rest = preview.slice(1);
	const space = rest.indexOf(" ");
	const kind = space === -1 ? rest : rest.slice(0, space);
	const caption = space === -1 ? "" : rest.slice(space + 1);

	const label = t(LABELS[kind] ?? PLACEHOLDER);

	// A system kind carries no caption. What may follow it is the JSON body a live system
	// message left (`store/map.ts`'s `systemPreview`), worded here the way the transcript
	// words it.
	if (SYSTEM_KINDS.has(kind))
		return caption && users ? systemLine(caption, users) : label;

	// A media marker may carry the caption after the kind; the label leads and the user's own
	// words follow, Android's `previewText` shape.
	return caption ? `${label} ${isolateLinks(plain(caption))}` : label;
}
