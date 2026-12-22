import { isolateLinks } from "../format/isolate";
import { t } from "../i18n";
import type { WireContact, WireLocation } from "../protocol/wire";
import { type LocalUser, userName } from "../store/map";
import { Avatar } from "./Media";

/**
 * The two bubble cards that name something the message points AT rather than something it
 * contains: a person, and a place.
 *
 * Nothing here composes either one and `SendPayload` grows no field for them: sending a contact
 * needs a person picker, sending a location needs a browser permission prompt, and each is a
 * surface with rules of its own.
 */

/**
 * A contact card: avatar, name, handle — and, when the caller has one to open, the conversation
 * with its subject.
 *
 * The wire object carries a name because the server resolved one at read time, but this device
 * may hold a newer one: identity here is username-based, so a person can rename between the
 * serialisation of a message and its rendering, and a `users` row that arrived on a later delta
 * is by construction the more recent answer. So a local row is preferred and the carried values
 * are the fallback for a user this device has never synced — which is what makes a renamed
 * contact render correctly in a three-month-old message.
 */
export function ContactCard({
	contact,
	users,
	onOpen,
}: {
	contact: WireContact;
	users: Map<string, LocalUser>;
	onOpen?: () => void;
}) {
	const profile = currentProfile(contact, users);
	const shown = userName(profile, t("contact_card_unknown"));

	return (
		<div className="contact-card">
			<Avatar url={profile.avatar_url} name={shown} deleted={profile.deleted} />
			<span className="contact-text">
				<strong>{shown}</strong>
				{profile.username && <span className="muted">@{profile.username}</span>}
			</span>
			{onOpen && (
				<button type="button" onClick={onOpen}>
					{t("contact_open_chat")}
				</button>
			)}
		</div>
	);
}

/**
 * What the card is rendered FROM: the local row when this device holds one, the carried copy
 * otherwise. Named and exported because it is the decision the card exists to make — see
 * {@link ContactCard} for why it is all-or-nothing.
 */
export function currentProfile(
	contact: WireContact,
	users: Map<string, LocalUser>,
): {
	display_name: string | null;
	username: string | null;
	avatar_url: string | null;
	deleted: boolean;
} {
	return (
		users.get(contact.user_id) ?? {
			display_name: contact.display_name ?? null,
			username: contact.username ?? null,
			avatar_url: contact.avatar_url ?? null,
			deleted: contact.deleted === true,
		}
	);
}

/**
 * A static location: a card that HANDS off to whatever the reader's platform does with a `geo:`
 * URI.
 *
 * Embedding one would put a request to a third-party tile server on the transcript — the same
 * off-platform leak the product refused for GIF search, and the one a browser is uniquely able
 * to commit by accident, which is why the build's CSP names no remote `img-src` origin at all.
 * The coordinate is printed because it is the content: a reader whose platform does nothing
 * with `geo:` still received a usable fact, which is exactly why the Android card prints it
 * too.
 */
export function LocationCard({ location }: { location: WireLocation }) {
	const label = location.label?.trim();
	return (
		<a className="location-card" href={geoUri(location)}>
			<span aria-hidden="true">📍</span>
			<span className="location-text">
				{label && <strong>{isolateLinks(label)}</strong>}
				<span className="muted">
					{formatCoordinate(location.lat, location.lng)}
				</span>
			</span>
		</a>
	);
}

/**
 * Android's URI verbatim (`AndroidMediaPlatform.openLocation`): the bare coordinate addresses
 * the point, and `q=` is what makes a maps app drop a *named* pin on it rather than an
 * anonymous one. The label is percent-encoded because it is user text arriving in a URI, and
 * it is the only part of this string that did not come from a number.
 */
export function geoUri(location: WireLocation): string {
	const point = `${location.lat},${location.lng}`;
	const label = location.label?.trim();
	const query = label ? `${point}(${encodeURIComponent(label)})` : point;
	return `geo:${point}?q=${query}`;
}

/**
 * Four decimal places — ~11 m, which is as precise as the sender's own coarse fix, and
 * Android's `formatCoordinate` exactly. Trailing zeros do not survive, because a number prints
 * itself minimally in both languages.
 */
export function formatCoordinate(lat: number, lng: number): string {
	const four = (value: number) => String(Math.round(value * 10_000) / 10_000);
	return `${four(lat)}, ${four(lng)}`;
}
