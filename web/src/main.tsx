import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { App } from "./App";
import "./app.css";
import { captureBootPath } from "./boot/capture";
import { install } from "./diagnostics/ring";
import { installFlagFontPolyfill } from "./emoji";

/*
 * The two URLs this client reads, read once and erased. It is the first statement here on
 * purpose: the value is lifted into memory and the address bar is replaced with `/app` before
 * the log installs, before a store opens and before React renders, so no later reader of
 * `location` can find it and a reload cannot re-trigger it. `App.tsx` carries the argument for
 * why an invite code and a handle may arrive this way and a pairing code may not.
 */
captureBootPath();

/*
 * The client's own log starts before the application renders. A ring buffer installed when the
 * Help page opens would have recorded nothing about the failure the reader came to report,
 * which is the one moment it exists for. It records a level, a time and a label and can hold no
 * message content — see `diagnostics/ring.ts`.
 */
install();

// Windows flag glyphs: a synchronous canvas test, and a `<style>` element only for a browser
// that fails it.
installFlagFontPolyfill();

const root = document.getElementById("root");
if (!root) throw new Error("no #root");

createRoot(root).render(
	<StrictMode>
		<App />
	</StrictMode>,
);
