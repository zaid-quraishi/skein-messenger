import { t } from "../i18n";

/** What Skein is for — the three value panels beside the pairing code. */
export function Intro(): React.JSX.Element {
	return (
		/*
		 * `<aside>` rather than a `<div>`: the pairing panel is the screen's main business and
		 * this is the material beside it, which is exactly the element's meaning. It is
		 * labelled because an unlabelled complementary landmark is announced as
		 * "complementary" and nothing more.
		 */
		<aside className="intro" aria-label={t("intro_aria")}>
			<Panel
				title={t("welcome_search_title")}
				body={t("welcome_search_body")}
			/>
			<Panel
				title={t("welcome_threads_title")}
				body={t("welcome_threads_body")}
			/>
			<Panel
				title={t("welcome_organise_title")}
				body={t("welcome_organise_body")}
			/>
			<p className="muted">{t("intro_note")}</p>
		</aside>
	);
}

/**
 * One claim: a heading and the sentence or two under it. `<h2>` because the page's `<h1>` is
 * the product name on the pairing panel, and three panels that each opened a level-one heading
 * would give the document four of them.
 */
function Panel({ title, body }: { title: string; body: string }) {
	return (
		<section className="intro-panel">
			<h2>{title}</h2>
			<p className="muted">{body}</p>
		</section>
	);
}
