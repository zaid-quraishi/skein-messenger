import * as client from "../protocol/client";
import { forceRelay, iceConfiguration } from "./relay";

/**
 * The browser's media half: getUserMedia + RTCPeerConnection, answer side only. Candidates
 * travel as `sdpMid sdpMLineIndex candidate` — the same split-bounded-at-three shape the phone
 * emits, because the candidate line itself contains spaces; the server relays them opaquely.
 *
 * {@link forceRelay} is called once per session, on the line that builds the peer connection —
 * never captured when the switch is flipped and never held in a module variable.
 */
export interface RtcSession {
	answer(offerSdp: string): Promise<string>;
	addRemoteIce(candidate: string): Promise<void>;
	/** The camera+mic stream this session captured; the local preview renders it. */
	localStream: MediaStream;
	close(): void;
}

export async function openSession(
	callId: number,
	video: boolean,
	onRemoteStream: (stream: MediaStream) => void,
	onFailed: () => void,
): Promise<RtcSession> {
	// 503 while coturn is undeployed = host/STUN-less config, which still connects on one
	// network — the acceptance rig's reality. That tolerance is exactly what `iceConfiguration`
	// refuses to extend to a session whose preference says relay-only: the same null then means
	// the relay is unavailable, and it throws rather than returning a configuration that would
	// publish this browser's address. Thrown before `getUserMedia`, so a call that cannot be
	// protected never lights the camera.
	const relayOnly = forceRelay();
	const ice = await client.turnCredentials().catch(() => null);
	// Decided on its own line and not inline in the `new`, because the order is the point: the
	// refusal has to happen before a peer connection exists at all, and `new X(f())` resolves
	// X before it evaluates f().
	const config = iceConfiguration(ice, relayOnly);
	const peer = new RTCPeerConnection(config);
	const stream = await navigator.mediaDevices.getUserMedia({
		audio: { echoCancellation: true },
		video,
	});
	for (const track of stream.getTracks()) peer.addTrack(track, stream);

	// Voice: one hidden element plays the peer. Video: the surface's own <video autoplay>
	// carries both tracks — a hidden audio element beside it would double the sound, so the
	// element exists only for voice sessions.
	const audio = video ? null : new Audio();
	if (audio) audio.autoplay = true;
	peer.ontrack = (event) => {
		const remote = event.streams[0] ?? new MediaStream([event.track]);
		if (audio) audio.srcObject = remote;
		onRemoteStream(remote);
	};

	peer.onicecandidate = (event) => {
		const c = event.candidate;
		if (!c || c.sdpMid === null || c.sdpMLineIndex === null) return;
		void client
			.relayCallIce(callId, `${c.sdpMid} ${c.sdpMLineIndex} ${c.candidate}`)
			.catch(() => {});
	};

	peer.onconnectionstatechange = () => {
		if (peer.connectionState === "failed") onFailed();
	};

	return {
		localStream: stream,

		async answer(offerSdp: string): Promise<string> {
			await peer.setRemoteDescription({ type: "offer", sdp: offerSdp });
			const answer = await peer.createAnswer();
			await peer.setLocalDescription(answer);
			return answer.sdp ?? "";
		},

		async addRemoteIce(candidate: string): Promise<void> {
			const parts = candidate.split(" ");
			if (parts.length < 3) return;
			const sdpMid = parts[0] ?? null;
			const sdpMLineIndex = Number(parts[1] ?? "0");
			const line = parts.slice(2).join(" ");
			await peer
				.addIceCandidate({ candidate: line, sdpMid, sdpMLineIndex })
				.catch(() => {});
		},

		close(): void {
			for (const track of stream.getTracks()) track.stop();
			peer.close();
			if (audio) audio.srcObject = null;
		},
	};
}
