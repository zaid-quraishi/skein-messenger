import * as client from "../protocol/client";
import type { SocketEvent } from "../protocol/frames";
import * as session from "../store/session";
import {
	type BannerAction,
	type BannerState,
	currentCallId,
	RELAY_UNAVAILABLE,
	reduceBanner,
} from "./banner";
import { RelayUnavailableError } from "./relay";
import { openSession, type RtcSession } from "./rtc";

/**
 * The stateful glue between the reducer, the media session and the verbs. Module-scoped like
 * the typing store: one call surface per tab, subscribed by the app shell.
 */
let state: BannerState = { kind: "hidden" };
let rtc: RtcSession | null = null;
let remoteStream: MediaStream | null = null;
// Bumped whenever a stream appears or dies: the reducer state is unchanged at those moments, so
// useSyncExternalStore needs a second snapshot that did change to re-render the <video>
// elements.
let mediaVersionCounter = 0;
const pendingIce: string[] = [];
const listeners = new Set<() => void>();

function set(next: BannerState): void {
	if (next === state) return;
	state = next;
	for (const listener of listeners) listener();
}

function dispatch(action: BannerAction): void {
	set(reduceBanner(state, action));
}

export function bannerState(): BannerState {
	return state;
}

/** The peer's stream, once the first track arrives. */
export function remoteMedia(): MediaStream | null {
	return remoteStream;
}

export function mediaVersion(): number {
	return mediaVersionCounter;
}

/**
 * This tab's captured stream (camera + mic for video calls); the local preview renders it.
 */
export function localMedia(): MediaStream | null {
	return rtc?.localStream ?? null;
}

export function subscribe(listener: () => void): () => void {
	listeners.add(listener);
	return () => listeners.delete(listener);
}

/** Routed from the session runtime for every call.* frame. */
export function onCallFrame(event: SocketEvent): void {
	const me = session.peek()?.userId ?? "";
	if (event.t === "call.ice" && currentCallId(state) === event.callId) {
		if (rtc) void rtc.addRemoteIce(event.candidate);
		else pendingIce.push(event.candidate);
		return;
	}
	const before = state;
	dispatch({ a: "frame", event, me, nowMs: Date.now() });
	// Leaving a live surface by frame (call.end) tears the media down.
	if (
		rtc &&
		(before.kind === "active" || before.kind === "connecting") &&
		(state.kind === "hidden" || state.kind === "ended")
	) {
		teardown();
	}
}

export function answer(): void {
	const ringing = state.kind === "ringing" ? state : null;
	if (!ringing) return;
	dispatch({ a: "answering" });
	void (async () => {
		try {
			const rtcSession = await openSession(
				ringing.callId,
				ringing.video,
				(stream) => {
					remoteStream = stream;
					mediaVersionCounter += 1;
					for (const listener of listeners) listener();
				},
				() => {
					void client.endCall(ringing.callId, true).catch(() => {});
					dispatch({ a: "left" });
					teardown();
				},
			);
			rtc = rtcSession;
			mediaVersionCounter += 1; // the local stream now exists
			const answerSdp = await rtcSession.answer(ringing.offerSdp);
			for (const candidate of pendingIce.splice(0)) {
				void rtcSession.addRemoteIce(candidate);
			}
			await client.answerCall(ringing.callId, answerSdp);
			dispatch({ a: "answered", nowMs: Date.now() });
		} catch (error) {
			// Refused microphone, raced 409, anything — the truth is the server's; leave the
			// surface rather than wedging it.
			teardown();
			/*
			 * Except for the one failure this browser decided, which is the only setup failure
			 * that leaves a card behind.
			 *
			 * "Protect my IP in calls" is on and no relay could be reached, so no peer
			 * connection was built and no candidate of any kind was offered.
			 */
			if (error instanceof RelayUnavailableError) {
				dispatch({ a: "failed", reason: RELAY_UNAVAILABLE });
				return;
			}
			dispatch({ a: "left" });
		}
	})();
}

export function decline(): void {
	if (state.kind !== "ringing") return;
	void client.declineCall(state.callId).catch(() => {});
	dispatch({ a: "left" });
}

export function hangUp(): void {
	const id = currentCallId(state);
	if (id === null) return;
	void client.endCall(id).catch(() => {});
	teardown();
	dispatch({ a: "left" });
}

export function dismissEnded(): void {
	if (state.kind === "ended") dispatch({ a: "dismissed" });
}

function teardown(): void {
	rtc?.close();
	rtc = null;
	remoteStream = null;
	mediaVersionCounter += 1;
	pendingIce.length = 0;
}
