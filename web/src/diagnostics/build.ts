/**
 * What build this is.
 *
 * `__SKEIN_BUILD__` is replaced at compile time by `vite.config.ts` with `git rev-parse --short
 * HEAD`, or with `"dev"` when there is no git to ask.
 */
declare const __SKEIN_BUILD__: string;

export const BUILD: string =
	typeof __SKEIN_BUILD__ === "string" ? __SKEIN_BUILD__ : "dev";

/**
 * `platform` and `os_version` for a problem report — best effort, and capped at the server's
 * own limits.
 */
export function platformHints(): { platform: string; os_version: string } {
	const agent = globalThis.navigator?.userAgent ?? "";
	return { platform: "web", os_version: agent.slice(0, 32) };
}
