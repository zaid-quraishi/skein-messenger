import { parse } from "./parse";

/** The body with its markers stripped. */
export function plain(body: string): string {
	return parse(body)
		.map((run) => run.text)
		.join("");
}
