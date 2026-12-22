import type { ReactNode } from "react";
import { t } from "../../i18n";

/** The two pieces every settings page is built from. */
export function SettingsPage({
	title,
	onBack,
	nested = false,
	backLabel,
	refused = false,
	children,
}: {
	title: string;
	onBack: () => void;
	/**
	 * True for a page reached FROM the hub: its back returns to the hub and is shown at every
	 * width. False for the hub itself, whose back closes the pane.
	 */
	nested?: boolean;
	/**
	 * What the back control is called, when "Back" is not what it does. The chat-info pane
	 * returns to the conversation rather than to a settings hub, and a screen reader announcing
	 * the wrong destination is worse than a long label.
	 */
	backLabel?: string;
	/**
	 * A write on this page was refused. One message, in one place, on every page: the server's
	 * own text is validator prose and the page is asserting something simpler — what is on
	 * screen is once again what the server holds.
	 */
	refused?: boolean;
	children: ReactNode;
}) {
	return (
		<section className="conversation settings">
			<header className="conversation-head">
				<button
					type="button"
					className={nested ? "back settings-back" : "back"}
					aria-label={
						backLabel ?? (nested ? t("settings_back") : t("back_to_chats"))
					}
					onClick={onBack}
				>
					&#8249;
				</button>
				<span className="head-text">
					<strong>{title}</strong>
				</span>
			</header>
			{/*
			 * `role="alert"` and not a styled paragraph: a refusal that only changes a colour
			 * is a refusal a screen-reader user never hears, and this message is the only
			 * evidence that a switch went back by itself.
			 */}
			{refused && (
				<p className="settings-error" role="alert">
					{t("settings_write_failed")}
				</p>
			)}
			<div className="settings-body">{children}</div>
		</section>
	);
}

/**
 * One row of a settings list: a title, an optional trailing value, and a tap that opens
 * something.
 *
 * One composable, so spacing and tap targets cannot drift between rows. A row is a `<button>`
 * rather than a `<div>` with a click handler because it is a control: it takes focus, it
 * answers Enter and Space, and a screen reader announces it as the thing it is.
 */
export function SettingsRow({
	title,
	trailing,
	onClick,
	href,
}: {
	title: string;
	trailing?: string;
} & (
	| { onClick: () => void; href?: undefined }
	| { onClick?: undefined; href: string }
)) {
	const content = (
		<>
			<span className="settings-row-title">{title}</span>
			{trailing !== undefined && (
				<span className="settings-row-trailing muted">{trailing}</span>
			)}
		</>
	);
	if (href !== undefined)
		return (
			<a
				className="settings-row"
				href={href}
				target="_blank"
				rel="noreferrer noopener"
			>
				{content}
			</a>
		);
	return (
		<button type="button" className="settings-row" onClick={onClick}>
			{content}
		</button>
	);
}
