import { describe, expect, it } from "vitest";
import {
	type BannerState,
	currentCallId,
	RELAY_UNAVAILABLE,
	reduceBanner,
} from "../src/call/banner";
import type { SocketEvent } from "../src/protocol/frames";

const hidden: BannerState = { kind: "hidden" };

const offer: SocketEvent = {
	t: "call.offer",
	cid: "7",
	callId: 41,
	callerUserId: "u9",
	callerName: "Asha",
	sdp: "sdp-offer",
	callKind: "voice",
};

function frame(state: BannerState, event: SocketEvent, me = "me"): BannerState {
	return reduceBanner(state, { a: "frame", event, me, nowMs: 1_000 });
}

describe("the call banner reducer", () => {
	it("rings a hidden banner on an offer", () => {
		const state = frame(hidden, offer);
		expect(state).toEqual({
			kind: "ringing",
			callId: 41,
			cid: "7",
			callerName: "Asha",
			offerSdp: "sdp-offer",
			video: false,
		});
	});

	it("never rings for my own outgoing call echoed to this browser", () => {
		expect(frame(hidden, { ...offer, callerUserId: "me" })).toEqual(hidden);
	});

	it("ignores an offer over an existing surface as stale", () => {
		const ringing = frame(hidden, offer);
		const second = frame(ringing, { ...offer, callId: 99 });
		expect(second).toBe(ringing);
	});

	it("collapses quietly when another device answers the ring", () => {
		const ringing = frame(hidden, offer);
		const after = frame(ringing, {
			t: "call.answer",
			cid: "7",
			callId: 41,
			sdp: "a",
			answeredBy: "me",
		});
		expect(after).toEqual(hidden);
	});

	it("walks answering → answered into an active surface", () => {
		const ringing = frame(hidden, offer);
		const connecting = reduceBanner(ringing, { a: "answering" });
		expect(connecting.kind).toBe("connecting");
		const active = reduceBanner(connecting, { a: "answered", nowMs: 5_000 });
		expect(active).toEqual({
			kind: "active",
			callId: 41,
			callerName: "Asha",
			sinceMs: 5_000,
			video: false,
		});
	});

	it("shows the terminal reason only for a call this device was in", () => {
		const ringing = frame(hidden, offer);
		// A ring that ends (cancelled / missed) collapses to hidden — no card.
		expect(
			frame(ringing, {
				t: "call.end",
				cid: "7",
				callId: 41,
				reason: "cancelled",
			}),
		).toEqual(hidden);

		const active = reduceBanner(reduceBanner(ringing, { a: "answering" }), {
			a: "answered",
			nowMs: 0,
		});
		const ended = frame(active, {
			t: "call.end",
			cid: "7",
			callId: 41,
			reason: "completed",
		});
		expect(ended).toEqual({ kind: "ended", callId: 41, reason: "completed" });
	});

	it("ignores an end for some other call", () => {
		const ringing = frame(hidden, offer);
		expect(
			frame(ringing, { t: "call.end", cid: "7", callId: 99, reason: "missed" }),
		).toBe(ringing);
	});

	it("exposes the call id for every visible surface and none when hidden", () => {
		expect(currentCallId(hidden)).toBeNull();
		expect(currentCallId(frame(hidden, offer))).toBe(41);
	});

	it("ends a call this device refused, with the reason this device chose", () => {
		const connecting = reduceBanner(frame(hidden, offer), { a: "answering" });
		expect(
			reduceBanner(connecting, { a: "failed", reason: RELAY_UNAVAILABLE }),
		).toEqual({ kind: "ended", callId: 41, reason: RELAY_UNAVAILABLE });
	});

	it("has nothing to fail when there is no surface", () => {
		expect(
			reduceBanner(hidden, { a: "failed", reason: RELAY_UNAVAILABLE }),
		).toBe(hidden);
	});

	it("keeps the first terminal reason when the server's end arrives after it", () => {
		const connecting = reduceBanner(frame(hidden, offer), { a: "answering" });
		const refused = reduceBanner(connecting, {
			a: "failed",
			reason: RELAY_UNAVAILABLE,
		});
		for (const reason of ["cancelled", "missed"]) {
			expect(
				frame(refused, { t: "call.end", cid: "7", callId: 41, reason }),
			).toBe(refused);
		}
	});

	it("threads video-ness from the offer kind through answering into active", () => {
		const ringing = frame(hidden, { ...offer, callKind: "video" });
		expect(ringing.kind === "ringing" && ringing.video).toBe(true);
		const connecting = reduceBanner(ringing, { a: "answering" });
		expect(connecting.kind === "connecting" && connecting.video).toBe(true);
		const active = reduceBanner(connecting, { a: "answered", nowMs: 1 });
		expect(active.kind === "active" && active.video).toBe(true);
	});
});
