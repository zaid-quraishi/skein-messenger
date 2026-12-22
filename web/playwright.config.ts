import { defineConfig, devices } from "@playwright/test";

/**
 * The browser suite, against the running stack: `docker compose up -d --build`, then
 * `npm run test:e2e` in this directory.
 *
 * It drives the built client behind nginx, so the Content-Security-Policy, the deep-link
 * fallback and the real queue workers are all part of what is tested. One worker, because every
 * file shares one stack and one set of rate limits. No retries: a suite that reruns until it is
 * green hides the race it found.
 */
export default defineConfig({
	testDir: "./e2e",
	testMatch: /.*\.spec\.ts/,
	fullyParallel: false,
	workers: 1,
	retries: 0,
	forbidOnly: !!process.env.CI,
	reporter: [["list"]],
	timeout: 120_000,
	expect: { timeout: 20_000 },
	use: {
		baseURL: process.env.SKEIN_API_ORIGIN ?? "http://localhost:8053",
		trace: "retain-on-failure",
		video: "off",
	},
	projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
