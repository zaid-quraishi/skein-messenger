import { afterEach, describe, expect, it } from "vitest";
import { t } from "../src/i18n";
import * as store from "../src/store/db";
import type { LocalUser } from "../src/store/map";
import { userName } from "../src/store/map";
import { titleOf } from "../src/ui/ChatList";

/**
 * The tombstone's one name helper and the pure function that consumes it first, `titleOf`.
 */

afterEach(async () => {
	await store.wipe();
});

function user(over: Partial<LocalUser> = {}): LocalUser {
	return {
		id: "9",
		username: "asha_k",
		display_name: "Asha K",
		avatar_url: null,
		about: null,
		deleted: false,
		...over,
	};
}

describe("userName", () => {
	it("names a deleted account with the fixed tombstone sentence, before either field", () => {
		expect(
			userName(
				user({ deleted: true, display_name: "Asha K", username: "asha_k" }),
				"?",
			),
		).toBe(t("deleted_account"));
	});

	it("prefers the display name for a live account", () => {
		expect(userName(user(), "?")).toBe("Asha K");
	});

	it("falls back to the username when there is no display name", () => {
		expect(userName(user({ display_name: null }), "?")).toBe("asha_k");
	});

	it("falls back to the caller's own fallback for a row this device has never synced", () => {
		expect(userName(undefined, t("someone_fallback"))).toBe(
			t("someone_fallback"),
		);
		expect(userName(user({ display_name: null, username: null }), "?")).toBe(
			"?",
		);
	});
});

describe("titleOf", () => {
	const CID = "91";
	const ME = "7";
	const PEER = "9";

	it("titles a DM by the tombstone once the peer has deleted their account", async () => {
		await store.applyConversationDelta({
			conversations: [
				{
					id: Number(CID),
					type: "dm",
					participants: [
						{ user_id: Number(ME), role: "member" },
						{ user_id: Number(PEER), role: "member" },
					],
				},
			],
			users: [],
			removed: [],
			nextSince: null,
		});
		const row = await store.conversation(CID);
		if (!row) throw new Error("conversation did not merge");

		const users = new Map([[PEER, user({ id: PEER, deleted: true })]]);
		expect(titleOf(row, ME, users)).toBe(t("deleted_account"));

		// The control: the SAME row, a live peer, titled by name rather than the tombstone —
		// so the case above is proven to exercise the flag and not merely the fallback.
		const live = new Map([[PEER, user({ id: PEER })]]);
		expect(titleOf(row, ME, live)).toBe("Asha K");
	});
});
