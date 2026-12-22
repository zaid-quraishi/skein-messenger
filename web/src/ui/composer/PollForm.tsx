import { useState } from "react";
import { t } from "../../i18n";

/**
 * The server's `polls_options_bounded` ceiling, mirrored so the form stops where it will.
 */
const POLL_MAX_OPTIONS = 12;

/**
 * The poll form: a question, a growing option list, the multi-select choice.
 *
 * Opens with two empty options because two is the minimum a poll can have — starting the user
 * in a legal state rather than one they must repair — and a new blank field appears when the
 * last one is filled, up to the server's own ceiling. Distinctness and the length bounds are
 * the server's rules and are deliberately not re-implemented here: a client-side copy is a
 * second specification of one fact, free to drift.
 */
export function PollForm({
	busy,
	onCancel,
	onCreate,
}: {
	busy: boolean;
	onCancel: () => void;
	onCreate: (question: string, options: string[], multi: boolean) => void;
}) {
	const [question, setQuestion] = useState("");
	const [options, setOptions] = useState(["", ""]);
	const [multi, setMulti] = useState(false);

	const filled = options.map((o) => o.trim()).filter((o) => o.length > 0);
	const sendable = !busy && question.trim().length > 0 && filled.length >= 2;

	return (
		<div className="poll-form">
			<input
				className="poll-form-field"
				value={question}
				onChange={(event) => setQuestion(event.target.value)}
				placeholder={t("poll_question")}
				aria-label={t("poll_question")}
			/>
			{options.map((option, index) => (
				<input
					className="poll-form-field"
					// Position IS an option's identity on this wire, so it is also the key.
					// biome-ignore lint/suspicious/noArrayIndexKey: see above
					key={index}
					value={option}
					onChange={(event) => {
						const next = [...options];
						next[index] = event.target.value;
						// Grow only from the last field, and only up to the server's ceiling:
						// a blank appended mid-list would move every field below it under the
						// user's cursor.
						if (
							index === next.length - 1 &&
							event.target.value.trim().length > 0 &&
							next.length < POLL_MAX_OPTIONS
						) {
							next.push("");
						}
						setOptions(next);
					}}
					placeholder={t("poll_option", { n: index + 1 })}
					aria-label={t("poll_option", { n: index + 1 })}
				/>
			))}
			<label className="poll-form-multi">
				<input
					type="checkbox"
					checked={multi}
					onChange={(event) => setMulti(event.target.checked)}
				/>
				{t("poll_allow_multiple")}
			</label>
			<span className="poll-form-actions">
				<button type="button" onClick={onCancel}>
					{t("cancel")}
				</button>
				<button
					type="button"
					disabled={!sendable}
					onClick={() => onCreate(question.trim(), filled, multi)}
				>
					{t("poll_create")}
				</button>
			</span>
		</div>
	);
}
