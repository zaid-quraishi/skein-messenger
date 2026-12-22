import { execFileSync } from "node:child_process";
import react from "@vitejs/plugin-react";
import type { Plugin } from "vite";
// `vitest/config`'s defineConfig rather than `vite`'s: it is the same function widened with
// the `test` key below, so one config file covers build and test instead of two.
import { defineConfig } from "vitest/config";

/* The SPA's Content-Security-Policy. */
const CSP = [
	"default-src 'none'",
	"script-src 'self'",
	"style-src 'self' 'unsafe-inline'",
	"img-src 'self' blob:",
	"connect-src 'self' ws: wss:",
	"font-src 'self'",
	"base-uri 'none'",
	"form-action 'none'",
	"object-src 'none'",
].join("; ");

/*
 * `base` is the ASSET prefix, and it is also where the dev server mounts the document — which
 * is what production does too: the client is mounted at `/app`, nginx serves `public/app/` for
 * `/app` and `/app/`, and the API's fallback route answers every deeper path under the mount
 * with the same document. The bare host is a REDIRECT in production (`Route::redirect('/',
 * '/app/')`), so this plugin gives development the same one rather than letting `/` be a 404
 * here and a 302 there. Anything driving this client — the Playwright gate above all — then
 * has one entry URL in both environments.
 */
const devRoot = (): Plugin => ({
	name: "skein-dev-root",
	apply: "serve",
	configureServer: (server) => {
		server.middlewares.use((req, res, next) => {
			if (req.url === "/" || req.url === "") {
				res.writeHead(302, { Location: "/app/" });
				res.end();
				return;
			}
			next();
		});
	},
});

const csp = (): Plugin => ({
	name: "skein-csp",
	apply: "build",
	transformIndexHtml: {
		order: "post",
		// `head-prepend`, not a `</head>` replacement, and the difference is the whole
		// control: a <meta> policy governs only what the parser reaches AFTER it, so a policy
		// appended at the end of <head> would sit below Vite's injected <script> and leave the
		// one element it most needs to govern ungoverned.
		handler: () => ({
			html: "",
			tags: [
				{
					tag: "meta",
					attrs: { "http-equiv": "Content-Security-Policy", content: CSP },
					injectTo: "head-prepend",
				},
			],
		}),
	},
});

/**
 * The build stamp. A problem report carries it as `app_version`, so that a report says which
 * bundle produced it.
 */
function buildStamp(): string {
	try {
		return execFileSync("git", ["rev-parse", "--short", "HEAD"], {
			encoding: "utf8",
			stdio: ["ignore", "pipe", "ignore"],
		}).trim();
	} catch {
		return "dev";
	}
}

export default defineConfig({
	plugins: [react(), csp(), devRoot()],
	// Replaced at compile time in the build AND in the test run, because this is one config
	// file for both — so `diagnostics/build.ts` never has to guard against the identifier
	// simply not existing under vitest.
	define: { __SKEIN_BUILD__: JSON.stringify(buildStamp()) },
	base: "/app/",
	build: {
		outDir: "../server/public/app",
		emptyOutDir: true,
		// Hashed filenames under a directory the server never routes through, so a stale
		// browser cache can never serve last deploy's chunk against this deploy's entry.
		assetsDir: "assets",
		sourcemap: false,
	},
	server: {
		/*
		 * In production the client and the API share an origin, so no proxy exists and no CORS
		 * question arises.
		 */
		proxy: {
			"/api": {
				target: process.env.SKEIN_API_ORIGIN ?? "http://127.0.0.1:8000",
				changeOrigin: false,
			},
			/*
			 * The privacy policy. It is a Blade view on the API origin rather than anything
			 * this bundle builds — `server/routes/web.php`'s `GET /privacy`, which resolves
			 * without a credential — and `ui/Disclosure.tsx` links to it root-relative because
			 * in production the two share an origin.
			 */
			"/privacy": {
				target: process.env.SKEIN_API_ORIGIN ?? "http://127.0.0.1:8000",
				changeOrigin: false,
			},
		},
	},
	test: {
		environment: "node",
		// `fake-indexeddb/auto` installs a real IndexedDB implementation on `globalThis`, so
		// the convergence suite drives the actual store rather than a stand-in for it — which
		// is the only version of that test worth having.
		setupFiles: ["./test/setup.ts"],
		include: ["test/**/*.test.ts", "test/**/*.test.tsx"],
	},
});
