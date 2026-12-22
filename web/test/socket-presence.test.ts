import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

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

describe("channel subscription: device presence-capable, user unchanged", () => {
	it("subscribes the device channel as presence- with channel_data, and the user channel as private- with none", async () => {
		const { authoriseChannel } = await import("../src/protocol/client");
		vi.mocked(authoriseChannel).mockImplementation(
			async (_socketId, channel) => {
				if (channel.startsWith("presence-")) {
					return {
						auth: "k:presence-auth",
						channelData: '{"user_id":"u7:d1"}',
					};
				}
				return { auth: "k:private-auth" };
			},
		);
		const { SkeinSocket } = await import("../src/protocol/socket");

		const socket = new SkeinSocket(
			{ userId: "7", deviceId: "d1" },
			{ onEvent: () => {} },
		);
		socket.connect();
		await Promise.resolve();
		await Promise.resolve();
		const ws = (socket as unknown as { ws: FakeWebSocket }).ws;
		expect(ws).toBeInstanceOf(FakeWebSocket);
		ws.readyState = FakeWebSocket.OPEN;

		ws.onmessage?.({ data: establishedFrame() });
		await vi.waitFor(() => expect(ws.sent.length).toBe(2));

		const calledChannels = vi
			.mocked(authoriseChannel)
			.mock.calls.map(([, channel]) => channel)
			.sort();
		expect(calledChannels).toEqual(["presence-device.d1", "private-user.7"]);

		const frames = ws.sent.map((raw) => JSON.parse(raw));
		const deviceFrame = frames.find(
			(f) => f.data.channel === "presence-device.d1",
		);
		const userFrame = frames.find((f) => f.data.channel === "private-user.7");

		expect(deviceFrame.event).toBe("pusher:subscribe");
		expect(deviceFrame.data.auth).toBe("k:presence-auth");
		expect(deviceFrame.data.channel_data).toBe('{"user_id":"u7:d1"}');

		expect(userFrame.event).toBe("pusher:subscribe");
		expect(userFrame.data.auth).toBe("k:private-auth");
		expect(userFrame.data.channel_data).toBeUndefined();
	});
});
