/** The transcript's system-message renderer. */

import { describe, expect, it } from "vitest";
import type { LocalUser } from "../src/store/map";
import { systemLine } from "../src/ui/systemLine";

const users = new Map<string, LocalUser>([
	[
		"7",
		{
			id: "7",
			username: "ravi_k",
			display_name: "Ravi",
			avatar_url: null,
			about: null,
			deleted: false,
		},
	],
	[
		"42",
		{
			id: "42",
			username: "asha",
			display_name: "Asha",
			avatar_url: null,
			about: null,
			deleted: false,
		},
	],
	[
		"99",
		// The tombstone: the server nulls `username` and `display_name` on deletion, and
		// `deleted` is the flag that tells a name helper apart from a live row that simply has
		// neither field.
		{
			id: "99",
			username: null,
			display_name: null,
			avatar_url: null,
			about: null,
			deleted: true,
		},
	],
]);

const body = (o: Record<string, unknown>) => JSON.stringify(o);

/** Every kind `SystemEvent::KINDS` can mint, server-side. Grown BY HAND, on purpose. */
const KINDS = [
	"group_created",
	"member_added",
	"member_removed",
	"member_left",
	"member_promoted",
	"member_demoted",
	"title_changed",
	"avatar_changed",
	"timer_changed",
	"member_joined",
	"description_changed",
	"permissions_changed",
];

describe("systemLine", () => {
	it("words every server-mintable kind, and never prints the wire body", () => {
		for (const k of KINDS) {
			const line = systemLine(body({ k, a: 7, t: [42], v: "x" }), users);

			expect(line, k).not.toContain("{");
			expect(line, k).not.toContain('"k"');
			expect(line, k).not.toContain(k);
			expect(line.length, k).toBeGreaterThan(0);
		}
	});

	it("names the actor and the target the way the Android client does", () => {
		expect(systemLine(body({ k: "member_added", a: 7, t: [42] }), users)).toBe(
			"Ravi added Asha",
		);
		expect(systemLine(body({ k: "member_left", a: 42 }), users)).toBe(
			"Asha left",
		);
		expect(systemLine(body({ k: "member_left", a: 99 }), users)).toBe(
			"Deleted account left",
		);
		expect(systemLine(body({ k: "member_joined", a: 42 }), users)).toBe(
			"Asha joined via invite link",
		);
		expect(systemLine(body({ k: "description_changed", a: 7 }), users)).toBe(
			"Ravi changed the group description",
		);
	});

	it("words all four permission sentences from v, and degrades an unknown setting", () => {
		const line = (v: string) =>
			systemLine(body({ k: "permissions_changed", a: 7, v }), users);

		expect(line("members_can_send=off")).toBe(
			"Ravi allowed only admins to send messages",
		);
		expect(line("members_can_send=on")).toBe(
			"Ravi allowed all members to send messages",
		);
		expect(line("members_can_edit_info=on")).toBe(
			"Ravi allowed all members to edit group info",
		);
		expect(line("members_can_edit_info=off")).toBe(
			"Ravi allowed only admins to edit group info",
		);
		expect(line("members_can_pin=on")).toBe("Ravi changed the group settings");
		expect(line("nonsense")).toBe("Ravi changed the group settings");
	});

	it("reads a null actor as the server acting, never as a promoter it invents", () => {
		expect(
			systemLine(body({ k: "member_promoted", a: null, t: [42] }), users),
		).toBe("Asha is now an admin");
	});

	it("degrades everything it cannot read, and throws on nothing", () => {
		const neutral = "Conversation updated";

		expect(systemLine(null, users)).toBe(neutral);
		expect(systemLine("", users)).toBe(neutral);
		expect(systemLine("not json at all", users)).toBe(neutral);
		expect(systemLine("[]", users)).toBe(neutral);
		expect(systemLine(body({ a: 7 }), users)).toBe(neutral);
		expect(systemLine(body({ k: 12 }), users)).toBe(neutral);
		expect(systemLine(body({ k: "channel_created", a: 7 }), users)).toBe(
			neutral,
		);
	});

	it("falls back to a neutral name rather than an id when the user is unknown", () => {
		const line = systemLine(
			body({ k: "member_added", a: 999, t: [998] }),
			users,
		);

		expect(line).toBe("Someone added Someone");
		expect(line).not.toContain("999");
	});

	it("words the timer from seconds, and keeps the fact when it cannot word the duration", () => {
		const timer = (v: string | null) =>
			systemLine(
				body(
					v === null
						? { k: "timer_changed", a: 7 }
						: { k: "timer_changed", a: 7, v },
				),
				users,
			);

		expect(timer("")).toBe("Ravi turned off disappearing messages");
		expect(timer(null)).toBe("Ravi turned off disappearing messages");
		expect(timer("86400")).toBe(
			"Ravi set messages to disappear after 24 hours",
		);
		expect(timer("604800")).toBe("Ravi set messages to disappear after 7 days");
		expect(timer("90")).toBe("Ravi turned on disappearing messages");
		expect(timer("garbage")).toBe("Ravi turned on disappearing messages");
	});
});
