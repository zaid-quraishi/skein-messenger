import { ApiErrorException, authoriseChannel, config } from "./client";
import {
	decodeFrame,
	KNOWN,
	PROTOCOL_VERSION,
	type SocketEvent,
} from "./frames";

/**
 * The Pusher protocol, implemented directly over a browser `WebSocket`.
 *
 * `SkeinSocket.kt` made the same choice, and this client inherits both its reasoning and its
 * scar tissue.
 */

export type SocketState =
	| "disconnected"
	| "connecting"
	| "authenticating"
	| "subscribed";

/** Reverb's default when the handshake does not say otherwise. */
const DEFAULT_ACTIVITY_TIMEOUT_MS = 120_000;

/** The Pusher-client convention: a server still on the other end answers within 30 s. */
const PONG_TIMEOUT_MS = 30_000;

/**
 * How long a session may sit past `connection_established` without reaching `subscribed`
 * before it is closed and retried.
 */
const SUBSCRIBE_TIMEOUT_MS = 30_000;

/**
 * A connection has to survive this long before the backoff counter resets. Resetting on open
 * turns a server that accepts-then-immediately-drops into a hot reconnect loop that looks
 * successful every time.
 */
const STABLE_CONNECTION_MS = 60_000;

const BACKOFF_BASE_MS = 1_000;
const BACKOFF_CAP_MS = 30_000;

const FATAL_RANGE = [4000, 4099] as const;
const IMMEDIATE_RANGE = [4200, 4299] as const;

/**
 * How long inbound silence is tolerated before the connection is presumed half-dead.
 *
 * The keepalive pings every `activityTimeout / 2`, so a server still reachable has to put
 * *something* on the wire inside that window plus the pong grace. Reverb's default
 * `activity_timeout` of 120 s therefore buys a 90 s deadline.
 */
export function silenceLimitMs(activityTimeoutMs: number): number {
	return activityTimeoutMs / 2 + PONG_TIMEOUT_MS;
}

/**
 * `/config`'s `ws.scheme` mapped onto the two spellings a WebSocket URL accepts.
 *
 * This was a live bug and not a tidy-up. The line this replaced read `ws.scheme === "https" ?
 * "wss": "ws"`, and the value this repository's own `server/.env.example` documents for
 * production is `SKEIN_WS_SCHEME=wss` — which that expression maps to `ws`. A deployment
 * following the example file therefore had this client building `ws://ws.example.com:443`:
 * plaintext to a TLS port, and refused outright as mixed content from the https page it is
 * served on. The socket never opened, and the only clue was a console line about an insecure
 * WebSocket.
 */
export function wsSchemeFrom(scheme: string | null | undefined): "ws" | "wss" {
	switch (scheme?.trim().toLowerCase()) {
		case "ws":
		case "http":
			return "ws";
		case "wss":
		case "https":
			return "wss";
		default:
			return globalThis.location?.protocol === "https:" ? "wss" : "ws";
	}
}

/**
 * Full jitter over an exponential curve: a herd recovering from a deploy must not arrive in
 * lockstep, and the cap keeps the worst case inside a user's patience.
 */
export function backoffMs(attempt: number): number {
	const ceiling = Math.min(
		BACKOFF_CAP_MS,
		BACKOFF_BASE_MS * 2 ** Math.max(0, attempt - 1),
	);
	return Math.random() * ceiling;
}

export interface SocketHandlers {
	onEvent: (event: SocketEvent) => void;
	onState?: (state: SocketState) => void;
	/**
	 * The credential is dead, not the network: `authoriseChannel` came back 401 or 419. Every
	 * other authorise failure — offline, a 5xx, a slow deploy — is left to the ordinary retry
	 * loop, because reconnecting might genuinely fix it; retrying this one cannot, and Reverb's
	 * own pings keep the read deadline refreshed while it tries anyway, so a socket stuck here
	 * looks healthy by every other measure. `session/runtime.ts` hangs `endSession()` off this.
	 */
	onUnauthenticated?: () => void;
}

interface Identity {
	userId: string;
	deviceId: string;
}

export class SkeinSocket {
	private ws: WebSocket | null = null;
	private wanted = false;
	private attempt = 0;
	private state: SocketState = "disconnected";

	private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
	private readDeadline: ReturnType<typeof setTimeout> | null = null;
	private subscribeDeadline: ReturnType<typeof setTimeout> | null = null;
	private keepalive: ReturnType<typeof setInterval> | null = null;
	private stableTimer: ReturnType<typeof setTimeout> | null = null;

	private activityTimeoutMs = DEFAULT_ACTIVITY_TIMEOUT_MS;
	private subscriptions = 0;

	constructor(
		private readonly identity: Identity,
		private readonly handlers: SocketHandlers,
	) {}

	connect(): void {
		this.wanted = true;
		if (this.ws) return;
		void this.open();
	}

	/**
	 * Deliberate teardown. `wanted` false is what stops {@link reconnectNow} resurrecting a
	 * connection the client dropped on purpose — or one the loop abandoned as fatal.
	 */
	disconnect(): void {
		this.wanted = false;
		this.clearTimers();
		const ws = this.ws;
		this.ws = null;
		ws?.close();
		this.setState("disconnected");
	}

	/** The browser's version of the validated-network trigger. */
	reconnectNow(): void {
		if (!this.wanted || this.state === "subscribed") return;
		this.clearTimers();
		const ws = this.ws;
		this.ws = null;
		ws?.close();
		this.attempt = 0;
		void this.open();
	}

	/**
	 * Wire the browser's connectivity signals. Returns its own teardown, so a caller cannot
	 * leak a listener that resurrects a disconnected socket.
	 */
	listen(): () => void {
		const trigger = () => this.reconnectNow();
		globalThis.addEventListener?.("online", trigger);
		globalThis.document?.addEventListener?.("visibilitychange", trigger);
		return () => {
			globalThis.removeEventListener?.("online", trigger);
			globalThis.document?.removeEventListener?.("visibilitychange", trigger);
		};
	}

	private setState(state: SocketState): void {
		if (this.state === state) return;
		this.state = state;
		this.handlers.onState?.(state);
	}

	private async open(): Promise<void> {
		this.setState("connecting");
		let endpoint: { key: string; host: string; port: number; scheme: string };
		try {
			const runtime = await config();
			const ws = runtime.ws ?? {};
			// Key and host are refused as a pair rather than defaulted, which is the same
			// all-or-nothing rule `SkeinEndpoints.withSocketFrom` applies on the phone — a key
			// that does not belong to the host it is dialled against is answered with a fatal
			// close code, not a retryable one.
			if (!ws.key || !ws.host)
				throw new Error("config carries no socket endpoint");
			const scheme = wsSchemeFrom(ws.scheme);
			endpoint = {
				key: ws.key,
				host: ws.host,
				port: ws.port ?? (scheme === "wss" ? 443 : 80),
				scheme,
			};
		} catch {
			// The bootstrap failing is ordinary (the server is restarting, the tab woke on a
			// dead network) and is retried on the same curve as a dropped socket. It is NOT
			// retried tightly: `/config` answering 4xx would otherwise be a way for this
			// client to spend its ThrottleClientErrors budget on a route it cannot fix.
			this.scheduleReconnect();
			return;
		}
		if (!this.wanted) return;

		// An IPv6 literal is re-bracketed on its way into the URL: a deployment that
		// advertises `2001:db8::1` bare would otherwise produce `wss://2001:db8::1:443`, an
		// authority no `WebSocket` constructor can parse. `SkeinEndpoints.socketOrigin` does
		// the same thing for the same reason, and idempotently, since either spelling may be
		// advertised.
		const authority =
			endpoint.host.includes(":") && !endpoint.host.startsWith("[")
				? `[${endpoint.host}]`
				: endpoint.host;
		const url = `${endpoint.scheme}://${authority}:${endpoint.port}/app/${endpoint.key}?protocol=7&client=skein-web&version=1`;
		const ws = new WebSocket(url);
		this.ws = ws;
		this.subscriptions = 0;
		this.activityTimeoutMs = DEFAULT_ACTIVITY_TIMEOUT_MS;
		// Armed BEFORE the handshake, because the case this guards is a socket that opens at
		// TCP level and then never says anything at all.
		this.armReadDeadline();

		ws.onmessage = (event) => this.onMessage(ws, event);
		ws.onerror = () => ws.close();
		ws.onclose = () => {
			if (this.ws !== ws) return;
			this.ws = null;
			this.clearTimers();
			this.setState("disconnected");
			this.scheduleReconnect();
		};
	}

	private onMessage(ws: WebSocket, event: MessageEvent): void {
		// EVERY inbound frame resets the deadline — pong, ping, an unrecognised type alike.
		// The point is proof of life, not content.
		this.armReadDeadline();
		if (typeof event.data !== "string") return;

		let frame: Record<string, unknown>;
		try {
			frame = JSON.parse(event.data) as Record<string, unknown>;
		} catch {
			return;
		}
		const name = typeof frame.event === "string" ? frame.event : null;
		if (!name) return;

		switch (name) {
			case "pusher:connection_established": {
				const data = inner(frame.data);
				const socketId =
					data && typeof data.socket_id === "string" ? data.socket_id : null;
				const timeout = data ? Number(data.activity_timeout) : Number.NaN;
				if (Number.isFinite(timeout) && timeout > 0)
					this.activityTimeoutMs = timeout * 1000;
				// Only now is the server's own cadence known; until the handshake the default
				// deadline above is what guards the socket.
				this.armReadDeadline();
				if (!socketId) {
					// A `connection_established` with no socket id cannot authorise anything.
					// End the session so the retry loop re-runs the whole handshake.
					ws.close();
					return;
				}
				this.setState("authenticating");
				this.armSubscribeDeadline(ws);
				this.startKeepalive(ws);
				void this.authorise(ws, socketId);
				return;
			}

			case "pusher_internal:subscription_succeeded": {
				this.subscriptions += 1;
				if (this.subscriptions >= 2) {
					this.setState("subscribed");
					this.armStableTimer();
				}
				return;
			}

			case "pusher:ping":
				send(ws, { event: "pusher:pong" });
				return;

			case "pusher:pong":
				return;

			case "pusher:error": {
				const data = inner(frame.data);
				const code = data ? Number(data.code) : Number.NaN;
				if (code >= FATAL_RANGE[0] && code <= FATAL_RANGE[1]) {
					this.wanted = false;
				} else if (code >= IMMEDIATE_RANGE[0] && code <= IMMEDIATE_RANGE[1]) {
					this.attempt = 0;
				}
				ws.close();
				return;
			}

			default:
				this.dispatch(name, frame);
		}
	}

	/** Subscribe to both channels, treating any shortfall as session-fatal. */
	private async authorise(ws: WebSocket, socketId: string): Promise<void> {
		const channels = [
			`private-user.${this.identity.userId}`,
			`presence-device.${this.identity.deviceId}`,
		];
		for (const channel of channels) {
			let auth: string;
			let channelData: string | undefined;
			try {
				({ auth, channelData } = await authoriseChannel(socketId, channel));
			} catch (error) {
				if (error instanceof ApiErrorException && error.isUnauthenticated) {
					// The credential is gone, not the network: retrying would only repeat
					// this. `wanted = false` is what stops the `close()` below's own `onclose`
					// → `scheduleReconnect()` from resurrecting a session that is already
					// over.
					this.wanted = false;
					this.handlers.onUnauthenticated?.();
				}
				ws.close();
				return;
			}
			if (this.ws !== ws || ws.readyState !== WebSocket.OPEN) return;
			send(ws, {
				event: "pusher:subscribe",
				data:
					channelData === undefined
						? { channel, auth }
						: { channel, auth, channel_data: channelData },
			});
		}
	}

	private dispatch(name: string, frame: Record<string, unknown>): void {
		if (!KNOWN.has(name)) return;
		const payload = inner(frame.data);
		if (!payload) return;
		if (payload.v !== undefined && payload.v !== PROTOCOL_VERSION) return;
		const d = payload.d;
		if (typeof d !== "object" || d === null || Array.isArray(d)) return;
		const record = d as Record<string, unknown>;
		const cid =
			payload.cid !== undefined && payload.cid !== null
				? String(payload.cid)
				: record.conversation_id !== undefined &&
						record.conversation_id !== null
					? String(record.conversation_id)
					: null;
		const decoded = decodeFrame(name, record, cid);
		if (decoded) this.handlers.onEvent(decoded);
	}

	/**
	 * The read deadline — the whole half-dead-connection guard.
	 *
	 * Losing the network can tear a TCP connection down with neither FIN nor RST, so the socket
	 * is half-dead rather than closed: no close frame ever arrives, and the keepalive's writes
	 * keep succeeding because they only reach the kernel send buffer.
	 */
	private armReadDeadline(): void {
		if (this.readDeadline) clearTimeout(this.readDeadline);
		this.readDeadline = setTimeout(() => {
			this.ws?.close();
		}, silenceLimitMs(this.activityTimeoutMs));
	}

	/**
	 * Belt over {@link authorise}'s braces: any OTHER way of wedging before `subscribed` — a
	 * subscribe frame Reverb never answers, an authorise that hangs rather than fails — closes
	 * the session after the deadline instead of idling forever.
	 */
	private armSubscribeDeadline(ws: WebSocket): void {
		if (this.subscribeDeadline) clearTimeout(this.subscribeDeadline);
		this.subscribeDeadline = setTimeout(() => {
			if (this.state !== "subscribed") ws.close();
		}, SUBSCRIBE_TIMEOUT_MS);
	}

	private armStableTimer(): void {
		if (this.stableTimer) clearTimeout(this.stableTimer);
		this.stableTimer = setTimeout(() => {
			if (this.state === "subscribed") this.attempt = 0;
		}, STABLE_CONNECTION_MS);
	}

	private startKeepalive(ws: WebSocket): void {
		if (this.keepalive) clearInterval(this.keepalive);
		this.keepalive = setInterval(() => {
			if (ws.readyState === WebSocket.OPEN) send(ws, { event: "pusher:ping" });
		}, this.activityTimeoutMs / 2);
	}

	private scheduleReconnect(): void {
		if (!this.wanted || this.reconnectTimer) return;
		this.attempt += 1;
		this.reconnectTimer = setTimeout(() => {
			this.reconnectTimer = null;
			if (this.wanted) void this.open();
		}, backoffMs(this.attempt));
	}

	private clearTimers(): void {
		for (const timer of [
			this.readDeadline,
			this.subscribeDeadline,
			this.stableTimer,
		]) {
			if (timer) clearTimeout(timer);
		}
		if (this.keepalive) clearInterval(this.keepalive);
		if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
		this.readDeadline = null;
		this.subscribeDeadline = null;
		this.stableTimer = null;
		this.keepalive = null;
		this.reconnectTimer = null;
	}
}

function send(ws: WebSocket, frame: unknown): void {
	try {
		ws.send(JSON.stringify(frame));
	} catch {
		// A write on a socket the OS has already given up on. The read deadline is what
		// notices; throwing here would take down the message loop with it.
	}
}

/**
 * Pusher double-encodes `data` as a JSON string. Tolerate both forms, exactly as the Kotlin
 * client does — a server or proxy that hands over the object directly must not break every
 * frame in the product.
 */
function inner(raw: unknown): Record<string, unknown> | null {
	if (raw && typeof raw === "object" && !Array.isArray(raw))
		return raw as Record<string, unknown>;
	if (typeof raw !== "string") return null;
	try {
		const parsed = JSON.parse(raw) as unknown;
		if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
			return parsed as Record<string, unknown>;
		}
	} catch {
		return null;
	}
	return null;
}
