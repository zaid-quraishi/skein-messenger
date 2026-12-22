// @vitest-environment happy-dom

import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { answer, bannerState, dismissEnded, onCallFrame } from "../src/call";
import { RELAY_UNAVAILABLE } from "../src/call/banner";
import {
	forceRelay,
	iceConfiguration,
	RelayUnavailableError,
	setForceRelay,
} from "../src/call/relay";
import type { TurnCredentials } from "../src/protocol/client";
import type { SocketEvent } from "../src/protocol/frames";
import { endSession } from "../src/session/runtime";

/**
 * "Protect my IP in calls", as arithmetic.
 *
 * The whole of this feature's decision is `iceConfiguration`, and it is a pure function of two
 * values for exactly this reason: the property that matters — a call with the setting on either
 * goes through the relay or does not happen — is otherwise only observable by placing a real
 * call against a real coturn, from a browser, with a camera.
 */

const CREDENTIALS: TurnCredentials = {
	username: "u",
	credential: "c",
	ttl: 600,
	uris: [
		"stun:stun.skein.test:3478",
		"turn:relay.skein.test:3478?transport=udp",
	],
};

/**
 * What `rtc.ts` holds when the credential fetch failed — its `.catch(() => null)`, which is a
 * 503 while coturn is undeployed and is the acceptance rig's ordinary state.
 */
const NO_CREDENTIALS = null;

// `setForceRelay(false)` and not a `forgetRelayPreference()`: there is no such function any
// more, because nothing in this client forgets this preference on purpose (see the sign-out
// case below). Off clears both halves — the key and the in-memory mirror — which is all a test
// needs between cases.
afterEach(() => {
	setForceRelay(false);
});

describe("the ICE configuration one call is built with", () => {
	it("asks for relay-only transport when the setting is on", () => {
		const config = iceConfiguration(CREDENTIALS, true);
		expect(config.iceTransportPolicy).toBe("relay");
		// The relay carries the credential and the STUN server does not — a `urls` entry with
		// a username the server never issued is a server the browser will not use.
		expect(config.iceServers).toEqual([
			{ urls: "stun:stun.skein.test:3478" },
			{
				urls: "turn:relay.skein.test:3478?transport=udp",
				username: "u",
				credential: "c",
			},
		]);
	});

	it("passes no transport policy at all when the setting is off", () => {
		const config = iceConfiguration(CREDENTIALS, false);
		expect("iceTransportPolicy" in config).toBe(false);
	});

	it("credentials a turns: relay too, which the inline check it replaces did not", () => {
		const tls = { ...CREDENTIALS, uris: ["turns:relay.skein.test:5349"] };
		expect(iceConfiguration(tls, true).iceServers).toEqual([
			{ urls: "turns:relay.skein.test:5349", username: "u", credential: "c" },
		]);
	});
});

describe("the setting fails the call rather than falling back", () => {
	it("refuses to build a configuration when the credential fetch failed", () => {
		expect(() => iceConfiguration(NO_CREDENTIALS, true)).toThrow(
			RelayUnavailableError,
		);
	});

	it("refuses a credential that carries no relay at all", () => {
		/*
		 * The subtler half, and the one a fetch-failure test would miss: the request answered
		 * 200 and the client holds a perfectly valid `TurnCredentials` — with nothing but a
		 * STUN server in it. A configuration built from that offers host and server-reflexive
		 * candidates and publishes the address the setting exists to hide, while every
		 * observable signal says the credential call succeeded.
		 */
		const stunOnly = { ...CREDENTIALS, uris: ["stun:stun.skein.test:3478"] };
		expect(() => iceConfiguration(stunOnly, true)).toThrow(
			RelayUnavailableError,
		);
	});

	it("refuses a 200 that is missing the fields the type promises, rather than throwing past the guard", () => {
		const noUsername = {
			ttl: 3600,
			uris: ["turn:turn.skein.test:3478"],
		} as unknown as TurnCredentials;
		expect(() => iceConfiguration(noUsername, true)).toThrow(
			RelayUnavailableError,
		);

		const noUris = {
			ttl: 3600,
			username: "u",
			credential: "c",
		} as unknown as TurnCredentials;
		expect(() => iceConfiguration(noUris, true)).toThrow(RelayUnavailableError);

		expect(iceConfiguration(noUris, false)).toEqual({ iceServers: [] });
	});

	it("still connects host-only with the setting off, which is the shipped behaviour", () => {
		expect(iceConfiguration(NO_CREDENTIALS, false)).toEqual({ iceServers: [] });
	});
});

const FIXTURE = "../../tests/fixtures/relay.json";

/** What counts as an available relay, decided once for both clients. */
describe("the shared rule for what an available relay is", () => {
	interface FixtureCase {
		username: string;
		credential: string;
		uris: string[];
		usable: boolean;
		why: string;
	}

	/* The file at the repo root and not a copy: one contract, two clients. */
	const cases: FixtureCase[] = JSON.parse(
		readFileSync(
			resolve(dirname(fileURLToPath(import.meta.url)), FIXTURE),
			"utf8",
		),
	).cases;

	const CASES = 13;

	it("holds exactly the cases both clients have agreed to", () => {
		expect(cases).toHaveLength(CASES);
	});

	it.each(cases)("$why", ({ username, credential, uris, usable }) => {
		const ice: TurnCredentials = { username, credential, ttl: 600, uris };

		if (usable) {
			expect(iceConfiguration(ice, true).iceTransportPolicy).toBe("relay");
		} else {
			expect(() => iceConfiguration(ice, true)).toThrow(RelayUnavailableError);
		}

		// The other arm over the same table: with the setting off nothing is ever refused,
		// whatever the credentials look like.
		expect("iceTransportPolicy" in iceConfiguration(ice, false)).toBe(false);
	});
});

describe("the preference itself", () => {
	it("is off until somebody turns it on, and survives a reload", () => {
		expect(forceRelay()).toBe(false);
		setForceRelay(true);
		expect(forceRelay()).toBe(true);
		// One key, read back through `localStorage` rather than from a module variable, so
		// this is the value the next page load would see.
		expect(localStorage.getItem("skein.calls.relay")).toBe("on");
		setForceRelay(false);
		expect(forceRelay()).toBe(false);
	});

	it("reads as off when storage refuses to answer", () => {
		/*
		 * Storage can be blocked outright — a browser configured to refuse site data throws on
		 * `getItem` rather than returning null — and the page must still render. Off is the
		 * honest answer for a setting that cannot be read: the call proceeds as it did before
		 * the setting existed, rather than failing for a preference nobody can see.
		 */
		const real = globalThis.localStorage;
		Object.defineProperty(globalThis, "localStorage", {
			configurable: true,
			get() {
				throw new Error("site data blocked");
			},
		});
		try {
			expect(forceRelay()).toBe(false);
			// And the write is survivable too: a switch that threw would be a switch that
			// refuses to move.
			expect(() => setForceRelay(true)).not.toThrow();
			/*
			 * And it is APPLIED, which is the half a "does not throw" test cannot see.
			 *
			 * Not throwing was the whole assertion here, and it passed over the defect: the
			 * write was swallowed, nothing remembered the `true`, and `forceRelay()` — the
			 * call `rtc.ts` makes at setup — went on answering `false` while the switch on
			 * screen said "Protect my IP in calls". A browser that cannot persist a preference
			 * must still HONOUR it for this page's life; the alternative is the exact lie the
			 * setting exists to prevent, told by the setting itself.
			 */
			expect(forceRelay()).toBe(true);
			setForceRelay(false);
			expect(forceRelay()).toBe(false);
		} finally {
			Object.defineProperty(globalThis, "localStorage", {
				configurable: true,
				value: real,
			});
		}
	});

	it("SURVIVES a sign-out, because it is a statement about this browser", async () => {
		setForceRelay(true);

		await endSession();

		// The key outlives it, for the next page load — and `forceRelay()`, which is the value
		// `rtc.ts` asks for at call setup, still answers with the protection the user chose.
		expect(forceRelay()).toBe(true);
		expect(localStorage.getItem("skein.calls.relay")).toBe("on");
	});
});

/**
 * The wiring, on the one path this client has for it.
 *
 * The web answers calls and never places them, so the answer path is where a peer connection is
 * built here and therefore the only place the rule can apply. `iceConfiguration` throws before
 * `RTCPeerConnection` and before `getUserMedia`, so this whole case runs against a route table
 * and no browser media stack at all — which is also the property being asserted: a call that
 * cannot be protected never lights the camera.
 */
describe("answering with the relay required and unavailable", () => {
	const realFetch = globalThis.fetch;
	let sent: { key: string; body: unknown }[];

	const offer: SocketEvent = {
		t: "call.offer",
		cid: "7",
		callId: 41,
		callerUserId: "u9",
		callerName: "Asha",
		sdp: "sdp-offer",
		callKind: "voice",
	};

	beforeEach(() => {
		sent = [];
		globalThis.fetch = ((input: string, init?: RequestInit) => {
			const key = `${init?.method ?? "GET"} ${String(input)}`;
			sent.push({
				key,
				body: typeof init?.body === "string" ? JSON.parse(init.body) : null,
			});
			if (key.endsWith("/calls/turn-credentials"))
				return Promise.resolve(new Response(null, { status: 503 }));
			return Promise.resolve(new Response(null, { status: 204 }));
		}) as typeof fetch;
	});

	afterEach(() => {
		globalThis.fetch = realFetch;
		dismissEnded();
	});

	/**
	 * The answer runs as a detached async task off a synchronous `answer()`; poll rather than
	 * await a promise nothing hands back.
	 */
	async function settled(): Promise<void> {
		for (let tick = 0; tick < 50 && bannerState().kind !== "ended"; tick += 1)
			await new Promise((resolve) => setTimeout(resolve, 0));
	}

	it("ends the call as failed with the relay line, and sends no answer", async () => {
		setForceRelay(true);
		onCallFrame(offer);
		expect(bannerState().kind).toBe("ringing");

		answer();
		await settled();

		/*
		 * The card stays up and says why. Without the setting this same 503 produces a call
		 * that connects host-only — which is correct, and is what still happens with the
		 * switch off — but with it on that fallback is the lie the setting exists to prevent.
		 */
		expect(bannerState()).toEqual({
			kind: "ended",
			callId: 41,
			reason: RELAY_UNAVAILABLE,
		});
		/*
		 * Nothing but the credential fetch left this browser. No SDP, because the refusal
		 * happens before a peer connection exists — there is nothing to describe and nothing to
		 * offer — and no lifecycle verb either, which is the phone's answer too
		 * (`CallController.relayUnavailable` sends none).
		 */
		expect(sent.map((call) => call.key)).toEqual([
			"GET /api/v1/calls/turn-credentials",
		]);
	});
});
