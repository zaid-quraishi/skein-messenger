import { afterEach, describe, expect, it } from "vitest";
import { wsSchemeFrom } from "../src/protocol/socket";

/**
 * `/config`'s `ws.scheme`, and the one mapping in this client that was measurably wrong.
 *
 * The expression this fences replaced `ws.scheme === "https" ? "wss": "ws"`, which maps the
 * value `server/.env.example` documents for production — `SKEIN_WS_SCHEME=wss` — to plaintext
 * `ws`. A deployment configured exactly as this repository tells operators to configure it
 * built `ws://ws.example.com:443` here: cleartext aimed at a TLS port, and blocked as mixed
 * content before it ever left the page. The Android resolver accepted all four spellings; this
 * side did not, so "the two clients agree" was false in precisely the case that motivated
 * writing the normaliser at all.
 */
describe("wsSchemeFrom", () => {
	afterEach(() => {
		Reflect.deleteProperty(globalThis, "location");
	});

	it("maps both vocabularies onto the two spellings a WebSocket URL accepts", () => {
		expect(wsSchemeFrom("wss")).toBe("wss");
		expect(wsSchemeFrom("https")).toBe("wss");
		expect(wsSchemeFrom("ws")).toBe("ws");
		expect(wsSchemeFrom("http")).toBe("ws");
	});

	it("is not fooled by the casing or whitespace an env file can carry", () => {
		expect(wsSchemeFrom(" WSS ")).toBe("wss");
		expect(wsSchemeFrom("Https")).toBe("wss");
	});

	/**
	 * The fall-back is the PAGE's protocol and not `ws`. A client served over https cannot
	 * open a plaintext socket at all — the browser refuses it as mixed content — so `ws` is
	 * never the safer answer there, only the quieter one, and unlike the phone this client has
	 * no compiled-in endpoint to fall back to instead.
	 */
	it("falls back to the page's own protocol for anything it does not recognise", () => {
		Object.defineProperty(globalThis, "location", {
			value: { protocol: "https:" },
			configurable: true,
		});
		expect(wsSchemeFrom("gopher")).toBe("wss");
		expect(wsSchemeFrom(null)).toBe("wss");
		expect(wsSchemeFrom(undefined)).toBe("wss");

		Object.defineProperty(globalThis, "location", {
			value: { protocol: "http:" },
			configurable: true,
		});
		expect(wsSchemeFrom("gopher")).toBe("ws");
	});

	/**
	 * This suite runs in a node environment with no `location` at all, which is also the shape
	 * of a non-browser consumer importing this module; the optional chain has to survive it.
	 */
	it("survives an environment with no location", () => {
		expect(wsSchemeFrom("nonsense")).toBe("ws");
	});
});
