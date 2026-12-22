import { QRCodeSVG } from "qrcode.react";
import { useCallback, useEffect, useRef, useState } from "react";
import { privacyHref, t } from "../i18n";
import {
	ApiErrorException,
	isTerminal,
	linkCollect,
	linkEstablish,
} from "../protocol/client";
import { startSession } from "../session/runtime";
import { putUsers, wipe } from "../store/db";
import { id } from "../store/map";
import * as session from "../store/session";
import { Intro } from "./Intro";

/**
 * The unpaired state.
 *
 * A pairing code, rendered twice from one value — as a QR and as the typed string beside it —
 * and an expiry. There is no field that accepts an email address or a login code, because a web
 * session comes into existence only through pairing: there is no email-code path to a browser
 * session and the verification route still refuses a `web` platform. The phone is the root of
 * trust and this screen cannot become a second one.
 */

const POLL_MS = 2_000;

/**
 * A transient failure — a 5xx, a dropped connection — backs off instead of hammering. A 4xx
 * never reaches here: it stops the poll dead.
 */
const BACKOFF_CAP_MS = 16_000;

type Phase = "establishing" | "waiting" | "expired" | "failed";

/**
 * The name this browser proposes for its device.
 *
 * The browser proposes and the server disposes: the value is bounded and sanitised server-side
 * exactly as `devices.name` already is (64 characters), and the phone's confirmation renders
 * it as text. It is deliberately coarse — a browser and a platform, no version, no build —
 * because it is read by a person deciding whether to trust a device, and a string full of
 * version numbers is one nobody reads.
 */
function proposedName(): string {
	const ua = globalThis.navigator?.userAgent ?? "";
	const browser = /Firefox\//.test(ua)
		? "Firefox"
		: /Edg\//.test(ua)
			? "Edge"
			: /OPR\//.test(ua)
				? "Opera"
				: /Chrome\//.test(ua)
					? "Chrome"
					: /Safari\//.test(ua)
						? "Safari"
						: "Browser";
	const platform = /Windows/.test(ua)
		? "Windows"
		: /Macintosh|Mac OS/.test(ua)
			? "Mac"
			: /Android/.test(ua)
				? "Android"
				: /Linux/.test(ua)
					? "Linux"
					: /iPhone|iPad/.test(ua)
						? "iOS"
						: null;
	return platform ? `${browser} on ${platform}` : browser;
}

export function Pairing(): React.JSX.Element {
	const [phase, setPhase] = useState<Phase>("establishing");
	const [code, setCode] = useState<string | null>(null);
	const [expiresAt, setExpiresAt] = useState<number | null>(null);
	const [attempt, setAttempt] = useState(0);
	const secret = useRef<string | null>(null);

	/**
	 * A restart establishes a new session rather than reusing the expired one: an expired code
	 * is unusable by construction, and re-presenting one would be an interface that asks the
	 * user to try something that cannot work.
	 */
	const restart = useCallback(() => {
		secret.current = null;
		setCode(null);
		setExpiresAt(null);
		setPhase("establishing");
		setAttempt((n) => n + 1);
	}, []);

	/*
	 * `attempt` is a RE-TRIGGER and not a value this body reads. A restart must tear the whole
	 * attempt down — abort the establish, cancel the poll, forget the secret — and begin a
	 * genuinely NEW pairing session rather than re-presenting an expired code, and
	 * incrementing it through the dependency array is what does that. Removing it would make
	 * "show a new code" a button that does nothing.
	 */
	// biome-ignore lint/correctness/useExhaustiveDependencies: re-trigger dep; see above.
	useEffect(() => {
		const controller = new AbortController();
		let timer: ReturnType<typeof setTimeout> | null = null;
		let failures = 0;
		let live = true;
		let deadline = Number.POSITIVE_INFINITY;

		const stop = (next: Phase) => {
			if (!live) return;
			// The secret dies with the attempt. A secret that outlived its pairing would be a
			// credential at rest in a variable, which is the shape the whole exchange avoids.
			secret.current = null;
			setPhase(next);
		};

		const poll = async (): Promise<void> => {
			const held = secret.current;
			if (!live || !held) return;
			/*
			 * The poll stops at expiry, client-side, without being told to.
			 *
			 * Not left to the server's refusal, deliberately. A poll that runs until the
			 * server says no is a poll that keeps running if the server keeps saying "pending"
			 * — and sixty client errors in a minute REVOKES THE DEVICE, whose only recovery is
			 * walking back to the phone to re-pair. A pairing session cannot outlive its own
			 * expiry, so the client already knows the answer and asking is spending somebody's
			 * budget to be told what it could work out.
			 */
			if (Date.now() >= deadline) {
				stop("expired");
				return;
			}
			try {
				const response = await linkCollect(held, controller.signal);
				if (!live) return;
				if (response.token && response.user && response.device) {
					const userId = id(response.user.id);
					const deviceId = id(response.device.id);
					if (!userId || !deviceId) {
						// A collection that cannot name its own device or user cannot open a
						// socket, so it is not a session. Refusing it here is better than
						// entering a paired state that can never subscribe.
						stop("failed");
						return;
					}
					/* The reader's own profile row, written before the paired screen renders. */
					// Whatever an earlier session left behind goes first. A tab closed halfway
					// through a sign-out never finished deleting its store.
					await wipe().catch(() => {});
					await putUsers([response.user]).catch(() => {});

					secret.current = null;
					session.put({
						token: response.token,
						userId,
						deviceId,
						deviceName: response.device.name ?? null,
					});
					startSession();
					return;
				}
				// Pending. Back at the designed cadence, not a backed-off one: the limiter's
				// allowance was computed for it.
				failures = 0;
				timer = setTimeout(() => void poll(), POLL_MS);
			} catch (error) {
				if (!live) return;
				if (error instanceof ApiErrorException && isTerminal(error.status)) {
					// Expired, consumed, unknown, pruned — one indistinguishable refusal, and
					// this client does not try to tell them apart. Terminal, and never retried
					// on a timer: sixty client errors in a minute revokes a device, and a poll
					// is precisely the shape that reaches sixty.
					stop("expired");
					return;
				}
				failures += 1;
				const delay = Math.min(BACKOFF_CAP_MS, POLL_MS * 2 ** failures);
				timer = setTimeout(() => void poll(), delay);
			}
		};

		void linkEstablish(proposedName(), controller.signal)
			.then((response) => {
				if (!live) return;
				secret.current = response.secret;
				deadline = Date.parse(response.expires_at);
				setCode(response.code);
				setExpiresAt(deadline);
				setPhase("waiting");
				timer = setTimeout(() => void poll(), POLL_MS);
			})
			.catch(() => stop("failed"));

		return () => {
			live = false;
			controller.abort();
			if (timer) clearTimeout(timer);
			secret.current = null;
		};
	}, [attempt]);

	return (
		/* Two children, and the order of them is the responsive rule. */
		<main className="pairing">
			<div className="pairing-panel">
				<h1>Skein</h1>
				<p className="lede">{t("pairing_lede")}</p>

				{phase === "establishing" && (
					<p className="muted">{t("pairing_preparing")}</p>
				)}

				{phase === "waiting" && code && (
					<>
						<div className="qr">
							{/* The code, and only the code. See this module's header. */}
							<QRCodeSVG value={code} size={220} level="M" marginSize={2} />
						</div>
						{/*
						 * The typed path, first-class and beside the QR rather than behind a
						 * failure. `<output>` rather than a labelled paragraph: it is a live
						 * result region, so the code is announced when it appears, and it
						 * takes an accessible name without inventing a role for a <p>.
						 */}
						<output className="code">{code}</output>
						<Countdown
							until={expiresAt}
							onElapsed={() => setPhase("expired")}
						/>
						<p className="muted">{t("pairing_waiting")}</p>
					</>
				)}

				{phase === "expired" && (
					<>
						<p>{t("pairing_expired")}</p>
						<button type="button" onClick={restart}>
							{t("pairing_new_code")}
						</button>
					</>
				)}

				{phase === "failed" && (
					<>
						<p>{t("pairing_failed")}</p>
						<button type="button" onClick={restart}>
							{t("pairing_try_again")}
						</button>
					</>
				)}

				{/* The privacy policy link, standing where the disclosure panel stood. */}
				<p className="pairing-policy">
					<a
						className="policy-link"
						href={privacyHref}
						target="_blank"
						rel="noreferrer noopener"
					>
						{t("privacy_policy")}
					</a>
				</p>
			</div>

			<Intro />
		</main>
	);
}

/**
 * The expiry, visible rather than implied: a code that has silently stopped working is a user
 * standing at their phone wondering why nothing happens.
 */
function Countdown({
	until,
	onElapsed,
}: {
	until: number | null;
	onElapsed: () => void;
}): React.JSX.Element | null {
	const [now, setNow] = useState(() => Date.now());

	useEffect(() => {
		const timer = setInterval(() => setNow(Date.now()), 1_000);
		return () => clearInterval(timer);
	}, []);

	const remaining = until === null ? null : Math.max(0, until - now);

	useEffect(() => {
		if (remaining === 0) onElapsed();
	}, [remaining, onElapsed]);

	if (remaining === null) return null;
	const seconds = Math.ceil(remaining / 1000);
	const time = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`;
	return <p className="muted">{t("pairing_expires_in", { time })}</p>;
}
