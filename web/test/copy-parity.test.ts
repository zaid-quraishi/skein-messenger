import { readFileSync } from "node:fs";
import path from "node:path";
import { describe, expect, it } from "vitest";
import { dictionaries, type Key } from "../src/i18n";

/** The strings the browser copies from the phone are the phone's, character for character. */

const RESOURCES = path.resolve(
	import.meta.dirname,
	"../../android/shared/src/commonMain/composeResources",
);

const SHARED: Key[] = [
	"action_mark_unread",
	"action_mark_read",
	"cd_marked_unread",
	"mute_dialog_title",
	"mute_8_hours",
	"mute_1_week",
	"mute_always",
];

function androidStrings(folder: string): Map<string, string> {
	const xml = readFileSync(path.join(RESOURCES, folder, "strings.xml"), "utf8");
	const strings = new Map<string, string>();
	for (const match of xml.matchAll(
		/<string name="([^"]+)"[^>]*>([\s\S]*?)<\/string>/g,
	)) {
		const [, name, text] = match;
		if (name !== undefined && text !== undefined)
			strings.set(name, text.replaceAll("\\'", "'"));
	}
	return strings;
}

describe("the shared strings match the phone's", () => {
	it.each([
		["en", "values"],
		["hi", "values-hi"],
	] as const)("in %s", (locale, folder) => {
		const phone = androidStrings(folder);
		const differing = SHARED.filter(
			(key) => dictionaries[locale][key] !== phone.get(key),
		).map(
			(key) =>
				`${key}: web "${dictionaries[locale][key]}", phone "${phone.get(key)}"`,
		);
		expect(differing).toEqual([]);
	});
});
