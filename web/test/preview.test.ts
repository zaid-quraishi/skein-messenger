import { describe, expect, it } from "vitest";
import { previewLabel } from "../src/ui/preview";

const MARKER = "\u0001";

const CENSUS: Array<[kind: string, label: string]> = [
	["deleted", "This message was deleted"],
	["voice", "🎤 Voice message"],
	["image", "📷 Photo"],
	["video", "🎞 Video"],
	["document", "📄 Document"],
	["contact", "👤 Contact"],
	["location", "📍 Location"],
	["sticker", "🩵 Sticker"],
	["gif", "GIF"],
	["group_created", "Group created"],
	["member_added", "Member added"],
	["member_removed", "Member removed"],
	["member_left", "Member left"],
	["member_promoted", "New admin"],
	["member_demoted", "Admin removed"],
	["title_changed", "Group name changed"],
	["avatar_changed", "Group photo changed"],
	["timer_changed", "Disappearing messages changed"],
	["member_joined", "Member joined"],
	["description_changed", "Group description changed"],
	["permissions_changed", "Group settings changed"],
];

describe("the chat-list preview's marker namespace", () => {
	it("names every marker this build knows", () => {
		// Compared as `kind → label` pairs rather than bare labels so a failure names the
		// marker that moved instead of pointing at an index in a list of twenty strings.
		expect(
			CENSUS.map(([kind]) => `${kind} → ${previewLabel(MARKER + kind)}`),
		).toEqual(CENSUS.map(([kind, label]) => `${kind} → ${label}`));
	});

	it("degrades a marker this build has never heard of to the placeholder", () => {
		expect(previewLabel(`${MARKER}apologies_sent`)).toBe(
			"Conversation updated",
		);
	});

	it("leaves ordinary text alone", () => {
		expect(previewLabel("meet at 6?")).toBe("meet at 6?");
		expect(previewLabel(null)).toBe("");
	});

	it("keeps a media caption behind its label", () => {
		expect(previewLabel(`${MARKER}image dinner`)).toBe("📷 Photo dinner");
	});

	it("renders the gif marker alone and with a caption", () => {
		expect(previewLabel(`${MARKER}gif`)).toBe("GIF");
		expect(previewLabel(`${MARKER}gif look at this`)).toBe("GIF look at this");
	});
});
