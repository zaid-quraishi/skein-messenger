import { isolateLinks } from "../../format/isolate";
import { t } from "../../i18n";
import { vote } from "../../outbox";
import type { LocalMessage } from "../../store/db";

export function PollBubble({
	message,
	me,
}: {
	message: LocalMessage;
	me: string;
}) {
	const poll = message.poll;
	if (!poll) return null;
	const closed = poll.closed_at !== null;
	const votable = !closed && message.server_id !== null;
	const total = poll.options.reduce((n, o) => n + o.voters.length, 0);

	return (
		<div className="poll">
			{poll.options.map((option, index) => {
				const count = option.voters.length;
				const mine = option.voters.some((v) => String(v) === me);
				const fraction = total === 0 ? 0 : count / total;
				const held = poll.options
					.map((o, i) => ({ o, i }))
					.filter(({ o }) => o.voters.some((v) => String(v) === me))
					.map(({ i }) => i);
				// Single-choice replaces; multi-select toggles; tapping the held sole choice
				// retracts. The whole desired end state, computed at the tap.
				const next = poll.multi
					? mine
						? held.filter((i) => i !== index)
						: [...held, index]
					: mine && held.length === 1
						? []
						: [index];
				return (
					<button
						type="button"
						className={mine ? "poll-option mine" : "poll-option"}
						key={option.label}
						disabled={!votable}
						onClick={() => void vote(message.id, next)}
					>
						<span
							className="poll-fill"
							style={{ width: `${Math.round(fraction * 100)}%` }}
						/>
						<span className="poll-label">{isolateLinks(option.label)}</span>
						<span className="poll-count">{count}</span>
					</button>
				);
			})}
			<span className="poll-footer muted">
				{total === 1 ? t("poll_one_vote") : t("poll_votes", { n: total })}
				{closed && ` · ${t("poll_closed")}`}
				{!closed && poll.multi && ` · ${t("poll_multi")}`}
			</span>
		</div>
	);
}
