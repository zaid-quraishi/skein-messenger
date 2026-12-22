import type { SocketEvent } from "../protocol/frames";

/**
 * The banner's pure half: frames and user intents fold into one state the component renders.
 * The server row is the referee — this reducer only converges on what frames say, exactly like
 * the phone's CallMachine, minus placing.
 */
export type BannerState =
	| { kind: "hidden" }
	| {
			kind: "ringing";
			callId: number;
			cid: string;
			callerName: string;
			offerSdp: string;
			video: boolean;
	  }
	| { kind: "connecting"; callId: number; callerName: string; video: boolean }
	| {
			kind: "active";
			callId: number;
			callerName: string;
			sinceMs: number;
			video: boolean;
	  }
	| { kind: "ended"; callId: number; reason: string };

/**
 * The one terminal reason this client MAKES rather than reads off a frame.
 *
 * Every other `ended.reason` is the server's word, arriving on `call.end`. This one is decided
 * here, before any answer reaches the server, because the failure is local and specific: the
 * relay preference is on and no relay could be reached, so the call was refused by this browser
 * rather than by anything on the network. It is a constant and not a literal at two call sites,
 * because `call/index.ts` raises it and `ui/CallBanner.tsx` names the sentence for it, and a
 * string spelled twice is two things that stop agreeing.
 */
export const RELAY_UNAVAILABLE = "relay_unavailable";

export type BannerAction =
	| { a: "frame"; event: SocketEvent; me: string; nowMs: number }
	| { a: "answering" }
	| { a: "answered"; nowMs: number }
	| { a: "left" } // declined locally, hung up locally, or media failed
	/**
	 * Ended by this device with a reason of its own, before the server had one to give — today
	 * only {@link RELAY_UNAVAILABLE}. Unlike `left` it leaves a card on screen, because the
	 * sentence IS the feature: a call that did not happen must say why.
	 */
	| { a: "failed"; reason: string }
	| { a: "dismissed" };

export function reduceBanner(
	state: BannerState,
	action: BannerAction,
): BannerState {
	switch (action.a) {
		case "answering":
			return state.kind === "ringing"
				? {
						kind: "connecting",
						callId: state.callId,
						callerName: state.callerName,
						video: state.video,
					}
				: state;

		case "answered":
			return state.kind === "connecting"
				? {
						kind: "active",
						callId: state.callId,
						callerName: state.callerName,
						sinceMs: action.nowMs,
						video: state.video,
					}
				: state;

		case "left":
		case "dismissed":
			return { kind: "hidden" };

		case "failed": {
			// Only over a surface there is: a failure with nothing on screen has nothing to
			// say and no call id to say it about.
			const id = currentCallId(state);
			return id === null
				? state
				: { kind: "ended", callId: id, reason: action.reason };
		}

		case "frame":
			return onFrame(state, action.event, action.me, action.nowMs);
	}
}

function onFrame(
	state: BannerState,
	event: SocketEvent,
	me: string,
	_nowMs: number,
): BannerState {
	switch (event.t) {
		case "call.offer":
			// My own outgoing call, echoed to every device: the browser cannot hold it (it
			// places no calls), so it renders nothing. A second offer over an open surface is
			// stale by the server's busy rule — ignored.
			if (event.callerUserId === me) return state;
			return state.kind === "hidden"
				? {
						kind: "ringing",
						callId: event.callId,
						cid: event.cid,
						callerName: event.callerName,
						offerSdp: event.sdp,
						video: event.callKind === "video",
					}
				: state;

		case "call.answer":
			// Ringing here while ANOTHER device answered: stop quietly. The device that
			// answered is in "connecting" and leaves this reducer via `answered`.
			return state.kind === "ringing" && state.callId === event.callId
				? { kind: "hidden" }
				: state;

		case "call.end":
			if (currentCallId(state) !== event.callId) return state;
			/*
			 * The first terminal reason stands. This device can now end a call itself, with a
			 * reason of its own — {@link RELAY_UNAVAILABLE} — and it sends no verb when it
			 * does, so the call is still `ringing` on the server and a `call.end` for it is
			 * still to come: the caller giving up (`cancelled`), or the 45-second referee
			 * (`missed`).
			 */
			if (state.kind === "ended") return state;
			// A ring that ends (cancelled / missed / answered-elsewhere race) collapses to
			// hidden — an "ended" card for a call never picked up is noise. A call this device
			// was IN shows its terminal reason.
			return state.kind === "active" || state.kind === "connecting"
				? { kind: "ended", callId: event.callId, reason: event.reason }
				: { kind: "hidden" };

		default:
			return state;
	}
}

export function currentCallId(state: BannerState): number | null {
	return state.kind === "hidden" ? null : state.callId;
}
