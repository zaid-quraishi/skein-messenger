import { useSyncExternalStore } from "react";
import {
	answer,
	bannerState,
	decline,
	dismissEnded,
	hangUp,
	localMedia,
	mediaVersion,
	remoteMedia,
	subscribe,
} from "../call";
import { RELAY_UNAVAILABLE } from "../call/banner";
import { t } from "../i18n";

/**
 * The incoming-call surface: a banner over the app shell — ringing (answer/decline),
 * connecting, active (elapsed handled by CSS-free text — the server's row is the referee, a
 * ticking timer adds no truth), and the terminal reason. The web client places no calls; this
 * is the whole of its call UI, deliberately.
 */
export function CallBanner() {
	const state = useSyncExternalStore(subscribe, bannerState, bannerState);
	// Streams arrive without a reducer transition; this second snapshot re-renders the <video>
	// elements when they do.
	useSyncExternalStore(subscribe, mediaVersion, mediaVersion);

	if (state.kind === "hidden") return null;

	const videoLive =
		(state.kind === "active" || state.kind === "connecting") && state.video;

	return (
		<div className="call-banner" role="alert">
			{state.kind === "ringing" && (
				<>
					<span className="call-text">
						{state.video
							? t("call_incoming_video", { name: state.callerName || "Skein" })
							: t("call_incoming", { name: state.callerName || "Skein" })}
					</span>
					<span className="call-actions">
						<button type="button" className="call-accept" onClick={answer}>
							{t("call_answer")}
						</button>
						<button type="button" className="call-reject" onClick={decline}>
							{t("call_decline")}
						</button>
					</span>
				</>
			)}
			{state.kind === "connecting" && (
				<span className="call-text">{t("call_connecting")}</span>
			)}
			{state.kind === "active" && (
				<>
					<span className="call-text">
						{t("call_active_with", { name: state.callerName || "Skein" })}
					</span>
					<span className="call-actions">
						<button type="button" className="call-reject" onClick={hangUp}>
							{t("call_hang_up")}
						</button>
					</span>
				</>
			)}
			{state.kind === "ended" && (
				<>
					<span className="call-text">{endedLabel(state.reason)}</span>
					<span className="call-actions">
						<button type="button" onClick={dismissEnded}>
							{t("call_dismiss")}
						</button>
					</span>
				</>
			)}
			{videoLive && (
				<div className="call-video-stage">
					{/* biome-ignore lint/a11y/useMediaCaption: a live WebRTC stream has no caption track to offer */}
					<video
						className="call-video-remote"
						autoPlay
						playsInline
						ref={(el) => {
							if (el && el.srcObject !== remoteMedia())
								el.srcObject = remoteMedia();
						}}
					/>
					<video
						className="call-video-local"
						autoPlay
						playsInline
						muted
						ref={(el) => {
							if (el && el.srcObject !== localMedia())
								el.srcObject = localMedia();
						}}
					/>
				</div>
			)}
		</div>
	);
}

function endedLabel(reason: string): string {
	switch (reason) {
		case RELAY_UNAVAILABLE:
			return t("call_relay_unavailable");
		case "declined":
			return t("call_ended_declined");
		case "missed":
			return t("call_ended_missed");
		case "cancelled":
			return t("call_ended_cancelled");
		case "busy":
			return t("call_ended_busy");
		case "failed":
			return t("call_ended_failed");
		default:
			return t("call_ended_completed");
	}
}
