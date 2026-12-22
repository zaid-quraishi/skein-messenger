import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ApiErrorException } from "../src/protocol/client";
import type { SocketEvent } from "../src/protocol/frames";

vi.mock("../src/protocol/client", async (importOriginal) => {
	const actual =
		await importOriginal<typeof import("../src/protocol/client")>();
	return {
		...actual,
		config: vi.fn(async () => ({
			ws: { key: "k", host: "reverb.example", port: 6001, scheme: "wss" },
		})),
		authoriseChannel: vi.fn(),
	};
});

class FakeWebSocket {
	static readonly CONNECTING = 0;
	static readonly OPEN = 1;
	static readonly CLOSING = 2;
	static readonly CLOSED = 3;
	readyState = FakeWebSocket.CONNECTING;
	onopen: (() => void) | null = null;
	onclose: (() => void) | null = null;
	onerror: (() => void) | null = null;
	onmessage: ((event: { data: string }) => void) | null = null;
	sent: string[] = [];
	constructor(public url: string) {}
	send(data: string): void {
		this.sent.push(data);
	}
	close(): void {
		if (this.readyState === FakeWebSocket.CLOSED) return;
		this.readyState = FakeWebSocket.CLOSED;
		this.onclose?.();
	}
}

function establishedFrame(): string {
	return JSON.stringify({
		event: "pusher:connection_established",
		data: JSON.stringify({ socket_id: "sid-1", activity_timeout: 120 }),
	});
}

beforeEach(() => {
	vi.stubGlobal("WebSocket", FakeWebSocket);
});

afterEach(() => {
	vi.unstubAllGlobals();
	vi.restoreAllMocks();
});

describe("authorising a channel with a dead credential", () => {
	it("fires onUnauthenticated, and does not keep retrying", async () => {
		const { authoriseChannel } = await import("../src/protocol/client");
		vi.mocked(authoriseChannel).mockRejectedValue(
			new ApiErrorException(401, { code: "unauthenticated" }),
		);
		const { SkeinSocket } = await import("../src/protocol/socket");

		const events: SocketEvent[] = [];
		const onUnauthenticated = vi.fn();
		const socket = new SkeinSocket(
			{ userId: "7", deviceId: "d1" },
			{ onEvent: (e) => events.push(e), onUnauthenticated },
		);
		socket.connect();
		// `config()` resolves on a microtask; let it land before the fake WebSocket exists.
		await Promise.resolve();
		await Promise.resolve();
		const ws = (socket as unknown as { ws: FakeWebSocket }).ws;
		expect(ws).toBeInstanceOf(FakeWebSocket);
		ws.readyState = FakeWebSocket.OPEN;

		ws.onmessage?.({ data: establishedFrame() });
		// `authorise()` awaits the (rejecting) mock before calling the handler.
		await vi.waitFor(() => expect(onUnauthenticated).toHaveBeenCalledOnce());

		expect(authoriseChannel).toHaveBeenCalledTimes(1);
		expect(ws.readyState).toBe(FakeWebSocket.CLOSED);
	});

	it("does not fire onUnauthenticated for an ordinary authorise failure", async () => {
		const { authoriseChannel } = await import("../src/protocol/client");
		vi.mocked(authoriseChannel).mockRejectedValue(new Error("offline"));
		const { SkeinSocket } = await import("../src/protocol/socket");

		const onUnauthenticated = vi.fn();
		const socket = new SkeinSocket(
			{ userId: "7", deviceId: "d1" },
			{ onEvent: () => {}, onUnauthenticated },
		);
		socket.connect();
		await Promise.resolve();
		await Promise.resolve();
		const ws = (socket as unknown as { ws: FakeWebSocket }).ws;
		ws.readyState = FakeWebSocket.OPEN;

		ws.onmessage?.({ data: establishedFrame() });
		await vi.waitFor(() => expect(ws.readyState).toBe(FakeWebSocket.CLOSED));

		expect(onUnauthenticated).not.toHaveBeenCalled();
	});
});
