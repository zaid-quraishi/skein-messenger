import { useEffect, useRef, useState } from "react";
import { clearBootPath, pendingBootPath } from "./boot/capture";
import { t } from "./i18n";
import * as notify from "./notify";
import { startSession } from "./session/runtime";
import { CallBanner } from "./ui/CallBanner";
import { ChatList } from "./ui/ChatList";
import { Conversation } from "./ui/Conversation";
import { ChatInfo } from "./ui/chat/Info";
import { Join } from "./ui/chat/Join";
import { Requests } from "./ui/chat/Requests";
import { useSession } from "./ui/hooks";
import { Pairing } from "./ui/Pairing";
import { Preview } from "./ui/people/Preview";
import { Settings } from "./ui/settings/Settings";

/**
 * Two states, and the boundary between them is the credential.
 *
 * There is no router. This client has a pairing screen and a paired screen, and what is open in
 * the right pane is component state rather than a URL — so a route table, a history integration
 * and a link-parsing surface all stay absent. The last of those is not incidental: a pairing
 * code must NOT be actionable from a link, and a client with no URL parsing has no path by
 * which one could become actionable.
 */
type Pane =
	| {
			kind: "conversation";
			cid: string;
			/**
			 * A message to scroll to on open. Carried on the PANE rather than held beside it,
			 * because it is part of what "which conversation is open" means for one mount: the
			 * transcript is keyed on `cid`, so a pane with a focus is a fresh mount that jumps
			 * once and then behaves exactly like any other.
			 */
			focus?: string;
	  }
	| {
			kind: "settings";
			/**
			 * Opens straight to a sub-page rather than the hub: the sticker picker's credit
			 * line, whose whole point is landing on Acknowledgements rather than making the
			 * reader find it. Absent means the ordinary hub, every existing caller's behaviour
			 * unchanged.
			 */
			page?: "help";
			/**
			 * The conversation this pane was opened FROM, when it was: Back from a `page`
			 * opened this way returns here rather than to the settings hub — `Settings.tsx`'s
			 * own `returnTo` is what reads it. Absent for the ordinary hub and for a `page`
			 * reached by pressing its row in the hub, both of which pop as they always have.
			 */
			returnTo?: string;
	  }
	/**
	 * A conversation's own information and settings.
	 *
	 * It carries the `cid` rather than replacing the conversation pane's, because the two are
	 * different panes about the same conversation and Back has to be able to name the one it
	 * returns to. Below the breakpoint it fills the screen exactly as a conversation does.
	 */
	| { kind: "info"; cid: string }
	/**
	 * Joining a group by its link. A fourth kind on the same terms: state, no URL, no dialog
	 * machinery.
	 *
	 * `code` is the one this boot's URL carried, or null when the reader came through the chat
	 * list's `+` menu with nothing pasted yet.
	 */
	| { kind: "join"; code: string | null; opened: number }
	/**
	 * Somebody else's profile. A fifth kind on the join pane's terms, and deliberately its
	 * twin: `username` is the handle this boot's URL carried, or null when the reader came
	 * through the chat list's `+` menu and will type one.
	 *
	 * Two entries in the allowlist means two panes that a URL can open, and they behave
	 * identically — preview, then one explicit press — because that identity is what makes
	 * reading a URL at all defensible.
	 */
	| { kind: "user"; username: string | null; opened: number }
	/** The message requests, held apart from the chat list. */
	| { kind: "requests" };

export type { Pane };

/**
 * Which conversation the chat list should mark as selected — the one the right-hand pane is
 * ABOUT, which the info pane is as much as the transcript is.
 *
 * A named function rather than an inline ternary because the rule is easy to state, easy to
 * get wrong and invisible when wrong: narrowed to `conversation` alone, opening a chat's info
 * cleared every highlight on the wide layout, so nothing on screen said which chat the pane in
 * front of the reader was describing. Settings, join and the profile preview are about no
 * conversation, so they select none.
 */
export function selectedCid(pane: Pane | null): string | null {
	if (!pane) return null;
	return pane.kind === "conversation" || pane.kind === "info" ? pane.cid : null;
}

export function App() {
	const session = useSession();
	const [pane, setPane] = useState<Pane | null>(null);
	/*
	 * What this boot's URL carried — an invite code or a handle — held until there is a
	 * session to act on it. The initialiser is a plain getter rather than a take-and-clear,
	 * because StrictMode invokes it twice and a getter that emptied itself would hand the
	 * value to one invocation and nothing to the other — see `boot/capture.ts`.
	 */
	const [boot, setBoot] = useState(pendingBootPath);
	/**
	 * A number that changes every time one of the two link panes is opened, and the `key` both
	 * of them are rendered with.
	 */
	const opens = useRef(0);

	useEffect(() => {
		// Idempotent, and re-run when the credential appears: this is the one place a paired
		// session starts, whether the credential came from a fresh pairing or from a reload
		// that found one already stored.
		if (session) startSession();
	}, [session]);

	/*
	 * The link's one effect, and it fires only once a session exists — which is the whole of
	 * "the pairing screen shows as usual and the pane opens after pairing". An unpaired
	 * browser opened at `/app/join/<code>` or `/app/u/<handle>` therefore shows pairing at a
	 * URL that already reads `/app`, and the pane opens the moment the credential lands.
	 *
	 * Nothing is joined and nobody is messaged here. Each pane previews and waits for the
	 * reader to press Join or Message, which is what keeps a value that arrived from a link
	 * non-actionable on its own — the property that lets this client read a URL at all.
	 */
	useEffect(() => {
		if (!session || !boot) return;
		opens.current += 1;
		setPane(
			boot.kind === "join"
				? { kind: "join", code: boot.code, opened: opens.current }
				: { kind: "user", username: boot.username, opened: opens.current },
		);
		setBoot(null);
		clearBootPath();
	}, [session, boot]);

	const open = (cid: string, focus?: string) =>
		setPane({ kind: "conversation", cid, ...(focus ? { focus } : {}) });

	/*
	 * The two things the notifier cannot know and this component cannot tell it any other way:
	 * which conversation is open — because a message arriving for the conversation on screen
	 * must not notify a reader who is looking at it — and how to open one when a notification
	 * is activated.
	 *
	 * Registered from an effect rather than imported both ways: a notifier holding React state
	 * and a component importing a notifier is a cycle in two directions for two values. The
	 * effect runs whenever the pane changes, which is exactly when the answer changes.
	 */
	useEffect(() => {
		notify.configure({
			openCid: pane?.kind === "conversation" ? pane.cid : null,
			onOpen: (cid) => setPane({ kind: "conversation", cid }),
		});
	}, [pane]);

	if (!session) return <Pairing />;

	const close = () => setPane(null);

	return (
		// `.has-open` is the narrow layout's single-pane switch and it asks about the PANE
		// rather than about a conversation: settings fills the screen below the breakpoint for
		// the same reason a conversation does, and the CSS needs no second class to say so.
		<div className={pane ? "app has-open" : "app"}>
			<CallBanner />
			<ChatList
				me={session.userId}
				selected={selectedCid(pane)}
				onSelect={open}
				onOpenSettings={() => setPane({ kind: "settings" })}
				/*
				 * The `+` menu's two rows. Both open with nothing held: the reader is about to
				 * paste or type, and the same two parsers read what they produce as read what a
				 * URL carried.
				 */
				onJoin={() =>
					setPane({ kind: "join", code: null, opened: ++opens.current })
				}
				onFind={() =>
					setPane({ kind: "user", username: null, opened: ++opens.current })
				}
				/*
				 * The Requests row, which the list draws only while there is one to open. Not
				 * a `+` row and not bumped: it is a destination that exists only while
				 * something is waiting in it, so opening it twice is the same pane.
				 */
				onOpenRequests={() => setPane({ kind: "requests" })}
			/>
			<RightPane
				pane={pane}
				me={session.userId}
				onOpen={open}
				onClose={close}
				onOpenInfo={(cid) => setPane({ kind: "info", cid })}
				onOpenHelp={(cid) =>
					setPane({ kind: "settings", page: "help", returnTo: cid })
				}
			/>
		</div>
	);
}

/**
 * The right-hand pane: the `Pane` union's one renderer, and the only place a pane's identity
 * becomes a React `key`.
 *
 * `App` cannot be mounted in a unit test — it holds the credential, starts the session runtime
 * and renders the chat list over IndexedDB — and the rule this component enforces is exactly
 * the kind that a test has to hold, because it is invisible when broken: a missing `key` does
 * not throw, does not warn, and does not change the pane's props. It reads as "the menu row
 * does nothing" and only when a pane of that kind is already open.
 */
export function RightPane({
	pane,
	me,
	onOpen,
	onClose,
	onOpenInfo,
	onOpenHelp,
}: {
	pane: Pane | null;
	me: string;
	/** The chat list's own selection, so every hand-over lands on the state a row does. */
	onOpen: (cid: string, focus?: string) => void;
	onClose: () => void;
	onOpenInfo: (cid: string) => void;
	onOpenHelp: (cid: string) => void;
}) {
	const open = onOpen;
	const close = onClose;
	return (
		<>
			{pane?.kind === "settings" ? (
				<Settings
					me={me}
					onBack={close}
					onOpen={open}
					{...(pane.page ? { initialPage: pane.page } : {})}
					{...(pane.returnTo ? { returnTo: pane.returnTo } : {})}
				/>
			) : pane?.kind === "info" ? (
				/*
				 * Keyed on the conversation for `Conversation`'s reason: the roster fetch, the
				 * block state and every draft on this pane belong to the conversation it was
				 * opened for, so switching remounts rather than re-renders.
				 *
				 * Back returns to the conversation rather than to the list — `onBack` is the
				 * same `open` the list uses, so the reader lands exactly where they came from.
				 * `onLeft` is the other exit: leaving a group has no conversation to go back
				 * to, so it closes the pane entirely and the list loses the row on the next
				 * delta.
				 */
				<ChatInfo
					key={pane.cid}
					cid={pane.cid}
					me={me}
					onBack={() => open(pane.cid)}
					onLeft={close}
				/>
			) : pane?.kind === "requests" ? (
				/*
				 * Choosing a request opens the ordinary conversation pane over this one —
				 * `open` is the same selection the list makes, so it lands on the same state
				 * and the transcript renders as any other, with a banner on top. Back returns
				 * to the list, because Requests is a destination rather than a step.
				 */
				<Requests me={me} onSelect={open} onBack={close} />
			) : pane?.kind === "join" ? (
				/*
				 * Joining hands over to the conversation it just joined — `open` is the same
				 * selection the list makes, so the reader lands where a member lands. Cancel
				 * closes the pane to the empty state, which is where an unwanted link ends.
				 *
				 * 				   Keyed on the OPEN and not on the code: this component seeds its field and its
				 * 				   preview from the prop on mount, so re-opening it from the `+` menu over a
				 * 				   group it is already previewing must be a new instance.
				 */
				<Join
					key={pane.opened}
					code={pane.code}
					onOpen={open}
					onClose={close}
				/>
			) : pane?.kind === "user" ? (
				<Preview
					key={pane.opened}
					username={pane.username}
					onOpen={open}
					onClose={close}
				/>
			) : pane ? (
				/*
				 * Keyed on the conversation, which is how the compose surface's state is reset.
				 * Switching conversations remounts rather than re-renders, so the half-typed
				 * reply target, the edit in progress, the reaction field and the scroll
				 * position all start fresh — every one of them belongs to the screen the user
				 * just left. The alternative is an effect listing the state to clear, and such
				 * a list is only ever correct until the next `useState` forgets to join it.
				 */
				<Conversation
					key={pane.cid}
					cid={pane.cid}
					me={me}
					onBack={close}
					/*
					 * A starred row's jump. Undefined for every other way in, which is what
					 * leaves the ordinary open landing at the newest message.
					 */
					{...(pane.focus ? { focus: pane.focus } : {})}
					/*
					 * A contact card's "open chat". It is the same selection the list makes
					 * and it lands on the same state, so switching this way remounts exactly
					 * as switching from the list does — which is what discards the reply
					 * target and the edit in progress belonging to the screen the reader just
					 * left.
					 */
					onOpen={open}
					onOpenInfo={() => onOpenInfo(pane.cid)}
					onOpenHelp={() => onOpenHelp(pane.cid)}
				/>
			) : (
				<section className="conversation empty">
					<p className="muted">{t("choose_a_conversation")}</p>
				</section>
			)}
		</>
	);
}
