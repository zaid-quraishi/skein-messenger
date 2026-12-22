import { execFile as execFileCb } from "node:child_process";
import { randomUUID } from "node:crypto";
import path from "node:path";
import { promisify } from "node:util";

/** Server-side seeding for the Playwright gate. */

const execFileAsync = promisify(execFileCb);

const ROOT = path.resolve(import.meta.dirname, "../..");

/**
 * The API the fixture drives. `playwright.config.ts` reads the same variable for the browser.
 */
const API_ORIGIN = process.env.SKEIN_API_ORIGIN ?? "http://localhost:8053";
const API = `${API_ORIGIN}/api/v1`;

const MAIL_API = process.env.SKEIN_MAIL_ORIGIN ?? "http://localhost:8093";

/**
 * How long {@link provisionOverHttp} waits for the mail job to land the code in the log.
 * Generous because the dev stack's `mail` worker serves every checkout on the machine and may
 * be mid-job, and stingy would turn a slow machine into a mysterious "no code" failure.
 */
const CODE_TIMEOUT_MS = 20_000;

export interface Identity {
	userId: string;
	deviceId: string;
	token: string;
	displayName: string;
	/**
	 * The handle, which `POST /conversations/groups` names members by — it takes usernames
	 * rather than ids, so a fixture that only kept ids could not seed a group.
	 */
	username: string;
}

export interface Seeded {
	/** The account the browser pairs INTO, and the credential that acts as the phone. */
	phone: Identity;
	/** The other end of the DM. Its sends are what the browser must render and receive. */
	peer: Identity;
	/** The DM's conversation id. */
	cid: string;
	/** The message bodies seeded before pairing, in `seq` order. */
	seeded: string[];
}

async function artisan(args: string[]): Promise<string> {
	try {
		const { stdout } = await execFileAsync(
			"docker",
			["compose", "exec", "-T", "app", "artisan.sh", ...args],
			{ cwd: ROOT },
		);
		return stdout;
	} catch (error) {
		const { stdout, stderr } = error as { stdout?: string; stderr?: string };
		throw new Error(
			`artisan ${args.join(" ")} failed: ${`${stderr ?? ""}${stdout ?? ""}`.trim()}` +
				"\nIs the stack up? `docker compose up -d --build` starts it.",
		);
	}
}

interface RequestOptions {
	token?: string;
	body?: unknown;
	headers?: Record<string, string>;
}

/**
 * The un-decoded sibling, for the calls whose STATUS is the assertion — a confirm answers 204
 * with no body, and a helper that insisted on JSON could not express that.
 */
export async function apiRaw(
	method: string,
	urlPath: string,
	{ token, body, headers }: RequestOptions = {},
): Promise<{ status: number; text: string }> {
	const response = await fetch(`${API}${urlPath}`, {
		method,
		headers: {
			Accept: "application/json",
			...(body !== undefined ? { "Content-Type": "application/json" } : {}),
			...(token ? { Authorization: `Bearer ${token}` } : {}),
			...headers,
		},
		body: body !== undefined ? JSON.stringify(body) : undefined,
	});
	return { status: response.status, text: await response.text() };
}

async function api<T>(
	method: string,
	urlPath: string,
	options: RequestOptions = {},
): Promise<T> {
	const { status, text } = await apiRaw(method, urlPath, options);
	if (status < 200 || status >= 300) {
		throw new Error(`${method} ${urlPath} -> ${status} ${text}`);
	}
	return (text ? JSON.parse(text) : null) as T;
}

/** The six-digit code from the newest mail to `email`, polling until the worker delivers it. */
async function readAuthCode(email: string): Promise<string> {
	const deadline = Date.now() + CODE_TIMEOUT_MS;
	const query = `${MAIL_API}/api/v1/search?query=${encodeURIComponent(`to:"${email}"`)}`;
	for (;;) {
		const { messages } = (await (await fetch(query)).json()) as {
			messages: { ID: string }[];
		};
		if (messages[0]) {
			const mail = (await (
				await fetch(`${MAIL_API}/api/v1/message/${messages[0].ID}`)
			).json()) as { Text: string };
			const code = /\b(\d{6})\b/.exec(mail.Text)?.[1];
			if (code) return code;
		}
		if (Date.now() >= deadline) {
			throw new Error(
				`No sign-in code for ${email} reached ${MAIL_API} within ${CODE_TIMEOUT_MS}ms. ` +
					"Is the `worker` container running?",
			);
		}
		await new Promise((resolve) => setTimeout(resolve, 250));
	}
}

/** One account's role in the seeded world. */
interface Role {
	email: string;
	username: string;
	displayName: string;
	deviceName: string;
}

/**
 * `POST /auth/verify` and, if the account is new, `POST /auth/profile` — the half of signing
 * in that is identical however the code was obtained.
 *
 * Every authenticated route in this product is behind `profile.complete`, so an account
 * without a profile is an account that can do nothing.
 */
async function completeSignIn(role: Role, code: string): Promise<Identity> {
	const verify = await api<{
		token: string;
		user: { id: number | string };
		device: { id: number | string };
		needs_profile?: boolean;
	}>("POST", "/auth/verify", {
		body: {
			email: role.email,
			code,
			// `platform: "android"` because this credential IS the phone.
			device: { name: role.deviceName, platform: "android" },
		},
	});

	let user = verify.user;
	if (verify.needs_profile) {
		const profile = await api<{ user: { id: number | string } }>(
			"POST",
			"/auth/profile",
			{
				token: verify.token,
				body: { username: role.username, display_name: role.displayName },
			},
		);
		user = profile.user;
	}

	return {
		userId: String(user.id),
		deviceId: String(verify.device.id),
		token: verify.token,
		displayName: role.displayName,
		username: role.username,
	};
}

/**
 * One account, signed in with a code taken straight from the action that mints one.
 *
 * This is the default, and it is what makes the suite deterministic from any checkout. The code
 * comes back on stdout from `skein:issue-auth-code`, so nothing is queued, nothing is drained
 * and no file is read — the three things that made the old path depend on which checkout won a
 * race for a Redis job.
 */
async function provision(role: Role): Promise<Identity> {
	const code = (await artisan(["skein:issue-auth-code", role.email])).trim();
	if (!/^\d{6}$/.test(code)) {
		throw new Error(
			`skein:issue-auth-code ${role.email} printed ${JSON.stringify(code)}, not six digits`,
		);
	}
	return completeSignIn(role, code);
}

/**
 * One account through the whole sign-in path: `POST /auth/start`, the `mail` queue, the
 * `SendAuthCodeEmail` job, the log mailer, and the code read back out of the log.
 */
async function provisionOverHttp(role: Role): Promise<Identity> {
	await api("POST", "/auth/start", { body: { email: role.email } });
	return completeSignIn(role, await readAuthCode(role.email));
}

export interface SeedOptions {
	/**
	 * How the phone's credential is minted. `"artisan"` (the default) takes {@link provision}'s
	 * in-process door; `"http"` takes {@link provisionOverHttp}, the whole `/auth/start` →
	 * `mail` worker → log path.
	 */
	phoneVia?: "artisan" | "http";
}

/**
 * Seed the world this gate runs against: two accounts, a DM between them, and three messages
 * the browser has never seen. Identities are fresh per run — a gate that reuses an account
 * accumulates conversations, and property 2's "the seeded conversation appears" would slowly
 * become "one of many appears".
 */
export async function seed({
	phoneVia = "artisan",
}: SeedOptions = {}): Promise<Seeded> {
	const tag = `${Date.now().toString(36)}${Math.floor(Math.random() * 1296)
		.toString(36)
		.padStart(2, "0")}`;

	await artisan(["cache:clear"]);

	const mintPhone = phoneVia === "http" ? provisionOverHttp : provision;
	const phone = await mintPhone({
		email: `gate-phone-${tag}@gate.skein.invalid`,
		username: `gate_phone_${tag}`,
		displayName: "Gate Phone",
		deviceName: "Gate Phone",
	});
	const peer = await provision({
		email: `gate-peer-${tag}@gate.skein.invalid`,
		username: `gate_peer_${tag}`,
		displayName: `Gate Peer ${tag}`,
		deviceName: "Gate Peer",
	});

	const dm = await api<{ conversation: { id: number | string } }>(
		"POST",
		"/conversations",
		{
			token: phone.token,
			body: { type: "dm", peer_user_id: Number(peer.userId) },
		},
	);
	const cid = String(dm.conversation.id);

	const seeded = ["seeded one", "seeded two", "seeded three"];
	for (const body of seeded) await sendAs(peer.token, cid, body);

	return { phone, peer, cid, seeded };
}

/**
 * A send through the real send path, so `seq` is allocated by `SendMessage` and the fan-out
 * that property 3 depends on is the product's own.
 *
 * One request builder, not two. This is {@link trySendAs} with the refusal turned into a
 * throw, because the two were the same POST written twice and the next change to the payload —
 * a field the server starts requiring, a header, a `client_id` rule — would have had to be
 * made in both. The one that silently kept the old shape would be the refusal assertion in
 * property 12, whose entire value is that a 4xx means what it says.
 */
export async function sendAs(
	token: string,
	cid: string,
	body: string,
): Promise<void> {
	const { status, text } = await trySendAs(token, cid, body);
	if (status !== 201) {
		throw new Error(`send "${body}" -> ${status} ${text} (expected 201)`);
	}
}

/**
 * A message REQUEST: a brand-new account with no tie to `recipient` opens a DM and sends into
 * it, and the recipient never answers.
 *
 * This exists because {@link seed} cannot produce one. Its DM is created BY the phone, so the
 * phone is the initiator and lands accepted, and the peer's three seeded sends accept the peer
 * in the send's own transaction — by the time any property runs, both sides are accepted.
 *
 * @returns the stranger's identity and the conversation id, from the RECIPIENT's point of view
 */
export async function openRequestFrom(
	recipient: Identity,
	body = "hello from a stranger",
): Promise<{ stranger: Identity; cid: string }> {
	const tag = `${Date.now().toString(36)}${Math.floor(Math.random() * 1296)
		.toString(36)
		.padStart(2, "0")}`;

	const stranger = await provision({
		email: `gate-stranger-${tag}@gate.skein.invalid`,
		username: `gate_stranger_${tag}`,
		displayName: `Gate Stranger ${tag}`,
		deviceName: "Gate Stranger",
	});

	const dm = await api<{ conversation: { id: number | string } }>(
		"POST",
		"/conversations",
		{
			token: stranger.token,
			body: { type: "dm", peer_user_id: Number(recipient.userId) },
		},
	);
	const cid = String(dm.conversation.id);

	await sendAs(stranger.token, cid, body);

	return { stranger, cid };
}

/**
 * A group through `POST /conversations/groups`, naming its other members by handle.
 *
 * Created here rather than in the browser for `seed()`'s reason, and for one of its own: group
 * creation is not a surface this client has, so a gate that needed the browser to make one
 * could not run at all.
 */
export async function createGroup(
	token: string,
	title: string,
	usernames: string[],
): Promise<string> {
	const { conversation } = await api<{
		conversation: { id: number | string };
	}>("POST", "/conversations/groups", {
		token,
		body: { title, usernames, creation_key: randomUUID() },
	});
	return String(conversation.id);
}

/**
 * `PUT /conversations/{id}/invite` — mint (or replace) the group's one invite code.
 *
 * The gate drives the code from the API rather than from the browser's own invite section on
 * purpose: property 13 is about what a link does, and reading the code off the page it was
 * rendered on would make the assertion depend on the rendering it is meant to be independent
 * of.
 */
export async function mintInvite(token: string, cid: string): Promise<string> {
	const { code } = await api<{ code: string }>(
		"PUT",
		`/conversations/${cid}/invite`,
		{ token },
	);
	return code;
}

/**
 * One participant row as the roster serves it — the ground truth for "did the join land".
 */
export interface WireParticipant {
	user_id: number | string;
	role: string;
}

export async function participantsOf(
	token: string,
	cid: string,
): Promise<WireParticipant[]> {
	const { participants } = await api<{ participants: WireParticipant[] }>(
		"GET",
		`/conversations/${cid}/participants`,
		{ token },
	);
	return participants;
}

/**
 * A send whose REFUSAL is the assertion, so it must not throw the way {@link sendAs} does.
 *
 * `refusal` is the field token rather than the code, because the announcement-group refusal is
 * a `validation_failed` like every other one and the thing that distinguishes it is
 * `fields.conversation` — `admins_only`, raised by `SendMessage` on the one zero-rows cause it
 * does NOT fold into the indistinguishable 404. Asserting the status alone would pass against a
 * client-side validation failure, a bad payload or a missing field; asserting the token is what
 * says this member was refused for this reason.
 */
export async function trySendAs(
	token: string,
	cid: string,
	body: string,
): Promise<{ status: number; refusal: string | null; text: string }> {
	const { status, text } = await apiRaw(
		"POST",
		`/conversations/${cid}/messages`,
		{
			token,
			body: { cid, client_id: randomUUID(), d: { type: "text", body } },
		},
	);
	if (status >= 200 && status < 300) return { status, refusal: null, text };

	// Parsed defensively, because this is now the ONE send in the suite and a 500 answers an
	// HTML page: throwing inside the parse would replace "the server said this" with
	// "unexpected token <" for every caller, including {@link sendAs}'s failure message.
	let refusal: string | null = null;
	try {
		const envelope = JSON.parse(text) as {
			error?: { code?: string; fields?: Record<string, string[]> };
		};
		refusal =
			envelope.error?.fields?.conversation?.[0] ?? envelope.error?.code ?? null;
	} catch {
		refusal = null;
	}
	return { status, refusal, text };
}

export interface WireDevice {
	id: number | string;
	name: string;
	platform: string;
}

export async function listDevices(token: string): Promise<WireDevice[]> {
	const { devices } = await api<{ devices: WireDevice[] }>("GET", "/devices", {
		token,
	});
	return devices;
}

/** The phone confirming a code. */
export async function confirmPairing(
	phoneToken: string,
	code: string,
): Promise<void> {
	const { status, text } = await apiRaw("POST", "/devices/link", {
		token: phoneToken,
		body: { code },
	});
	if (status !== 204) {
		throw new Error(`confirm "${code}" -> ${status} ${text} (expected 204)`);
	}
}

export async function revokeDevice(
	phoneToken: string,
	deviceId: number | string,
): Promise<void> {
	const { status, text } = await apiRaw("DELETE", `/devices/${deviceId}`, {
		token: phoneToken,
	});
	if (status < 200 || status >= 300) {
		throw new Error(`revoke ${deviceId} -> ${status} ${text}`);
	}
}

/**
 * `GET /me/read-receipts` with a credential that is not the browser's.
 *
 * Property 11 flips the toggle in the browser and reads it back through here, and the
 * credential is deliberately the phone's: a browser reading its own write back would only
 * prove that a response was decoded, since the value it renders came from the same request
 * that claimed to store it.
 */
export async function readReceiptsOf(token: string): Promise<boolean> {
	const { enabled } = await api<{ enabled: boolean }>(
		"GET",
		"/me/read-receipts",
		{ token },
	);
	return enabled;
}

/**
 * `PUT /me/read-receipts` as the phone.
 *
 * The other device changing the setting before the browser has ever rendered it, so the value
 * property 11 then finds on screen is one that arrived over the wire rather than one the
 * account happened to default to. Without this the "reads on open" half would pass against a
 * page that rendered a hard-coded initial state.
 */
export async function setReadReceiptsAs(
	token: string,
	enabled: boolean,
): Promise<void> {
	await api("PUT", "/me/read-receipts", { token, body: { enabled } });
}

/**
 * One page of the peer's view. The conversation this gate builds holds a handful of rows and
 * the ceiling is two hundred, so `has_more` is a defect signal rather than a paging cue — see
 * {@link peerMessages}, which refuses rather than truncating.
 */
const SYNC_LIMIT = 200;

/**
 * `throttle:sync` is 30 a minute per user (`AppServiceProvider.php:165-166`), and a gate that
 * polls the peer is the one caller that can spend that on itself. A `429` is therefore waited
 * out rather than raised: a limiter hit is this fixture's own doing, and letting it surface
 * would turn one slow assertion into a cascade of failures naming the wrong cause.
 */
const SYNC_RETRIES = 2;
const SYNC_RETRY_CAP_MS = 15_000;

/**
 * The attachment as the recipient sees it — the ordinary ten-key wire object. Every number on
 * it is the server's: it re-encodes every image, bounds the longest edge, and records the
 * dimensions of the file it stored, so this is what property 10 asserts against rather than
 * anything the browser believed it was uploading.
 */
export interface PeerAttachment {
	id: number | string;
	kind: string;
	mime: string;
	size: number;
	width?: number | null;
	height?: number | null;
	duration_ms?: number | null;
	blurhash?: string | null;
	filename?: string | null;
	evicted?: boolean;
	/** Whether the stored image plays — a GIF with two or more frames, or an animated WebP. */
	animated?: boolean;
	/**
	 * The frameless hint — absent or false for anything chosen through the file picker, which
	 * the picker and the document chip never set.
	 */
	borderless?: boolean;
}

/**
 * `{user_id, emoji}` and nothing else — the list is authoritative and full, never a delta, and
 * it is absent entirely when a message holds none. Property 9's *"the peer sees no reaction"*
 * is therefore an assertion about an empty list, not about a missing key.
 */
export interface PeerReaction {
	user_id: number | string;
	emoji: string;
}

/**
 * One row of the peer's view. Narrowed to the fields these six properties read; the wire
 * carries more, and adding a field here is how the next property reads it.
 */
export interface PeerMessage {
	id: number | string;
	/**
	 * The sender's compose-time identifier, echoed to every participant. The whole of
	 * exactly-once is a count over this field.
	 */
	client_id?: string | null;
	sender_id?: number | string | null;
	seq?: number | null;
	rev?: number | null;
	type?: string;
	body?: string | null;
	deleted_at?: string | null;
	attachment?: PeerAttachment | null;
	reactions?: PeerReaction[] | null;
}

interface SyncBatchShape {
	cid: number | string;
	messages?: PeerMessage[];
	has_more?: boolean;
}

/**
 * Every message of one conversation, as the peer's device would receive it on a cold start.
 */
export async function peerMessages(
	token: string,
	cid: string,
): Promise<PeerMessage[]> {
	for (let attempt = 0; ; attempt++) {
		const { status, text } = await apiRaw("POST", "/sync", {
			token,
			body: {
				v: 1,
				t: "sync.request",
				// `since_rev: 0` is exclusive of nothing: revisions start at 1, so a cursor of
				// zero asks for the conversation entire.
				d: { cursors: [{ cid, since_rev: 0 }], limit: SYNC_LIMIT },
			},
		});

		if (status === 429 && attempt < SYNC_RETRIES) {
			await new Promise((resolve) => setTimeout(resolve, retryAfterMs(text)));
			continue;
		}
		if (status !== 200) {
			throw new Error(`peer sync ${cid} -> ${status} ${text}`);
		}

		const envelope = JSON.parse(text) as { d?: { batches?: SyncBatchShape[] } };
		const batch = envelope.d?.batches?.find(
			(candidate) => String(candidate.cid) === String(cid),
		);
		/*
		 * A truncated page would silently make every "exactly one" assertion pass by omission,
		 * which is the one failure a ground-truth read must not have. Refusing is loud, and
		 * the remedy — page it — is a change somebody makes deliberately when this gate's
		 * conversations outgrow two hundred rows.
		 */
		if (batch?.has_more) {
			throw new Error(
				`peer sync ${cid} answered has_more at limit ${SYNC_LIMIT}; this read does not ` +
					"page, and truncating it would make an exactly-once assertion pass by omission.",
			);
		}
		return batch?.messages ?? [];
	}
}

/**
 * Every row carrying one compose-time identifier — a list, deliberately, and never a `find`.
 *
 * The whole content of properties 5 and 6 is the count: a `find` would return the first of two
 * duplicates and report success for precisely the defect the properties exist to catch.
 */
export function withClientId(
	rows: readonly PeerMessage[],
	clientId: string,
): PeerMessage[] {
	return rows.filter((row) => row.client_id === clientId);
}

function retryAfterMs(text: string): number {
	try {
		const seconds = (JSON.parse(text) as { error?: { retry_after?: number } })
			.error?.retry_after;
		if (typeof seconds === "number" && seconds > 0) {
			return Math.min(seconds * 1000, SYNC_RETRY_CAP_MS);
		}
	} catch {
		// A limiter answer that is not the uniform envelope is still a limiter answer.
	}
	return 2_000;
}

/**
 * One story as `GET /stories` emits it. Narrowed to the fields property 12 reads; the wire
 * carries `width`, `height` and `expires_at` too, and adding a field here is how the next
 * property reads one.
 */
export interface SnapshotStory {
	id: number | string;
	kind: string;
	body?: string | null;
	palette?: number | null;
	viewed?: boolean;
	view_count?: number;
}

export interface StorySnapshot {
	mine?: SnapshotStory[];
	peers?: {
		user: { id: number | string; display_name?: string | null };
		stories: SnapshotStory[];
	}[];
}

/**
 * `GET /stories` with a credential that is not the browser's.
 *
 * The whole of property 12 is that a status posted in one browser is a row the other account
 * can see, and that viewing it there is a fact the POSTER can read back.
 */
export async function storiesOf(token: string): Promise<StorySnapshot> {
	return api<StorySnapshot>("GET", "/stories", { token });
}

/**
 * Every story the given account can see from ONE poster, flattened — the snapshot groups by
 * poster, and every assertion property 12 makes is about one poster's list.
 */
export function storiesFrom(
	snapshot: StorySnapshot,
	posterId: string,
): SnapshotStory[] {
	return (
		snapshot.peers?.find((peer) => String(peer.user.id) === posterId)
			?.stories ?? []
	);
}

/**
 * One conversation row as the delta serves it, narrowed to what property 17 reads. The draft
 * pair is optional because the server OMITS both keys when there is no draft — the absent
 * field IS the empty draft, which is the shape the property has to be able to see.
 */
export interface WireConversationRow {
	id: number | string;
	draft?: string | null;
	draft_updated_at?: string | null;
}

/**
 * The conversation delta, read as the OTHER device would read it.
 *
 * This is deliberately the same endpoint the phone polls rather than a peek into the database:
 * a draft that reached the `participants` row but not the serialiser is a draft no second
 * device can ever see, and that failure would be invisible to a fixture that queried the
 * table. The property's claim is "the other device is served it", so the fixture asks the way
 * the other device asks.
 */
export async function conversationsOf(
	token: string,
): Promise<WireConversationRow[]> {
	const { conversations } = await api<{
		conversations: WireConversationRow[];
	}>("GET", "/conversations", { token });
	return conversations;
}

/**
 * One row out of {@link conversationsOf}, by id. Returns `undefined` rather than throwing so a
 * property can assert on absence without a try/catch around the read.
 */
export function conversationRow(
	rows: WireConversationRow[],
	cid: string,
): WireConversationRow | undefined {
	return rows.find((row) => String(row.id) === cid);
}
