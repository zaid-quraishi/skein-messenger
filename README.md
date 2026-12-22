# Skein

A one-to-one and group messenger: a Laravel API, a React web client and a Kotlin Multiplatform
Android app that keeps working offline.

This repository is a code sample taken from a larger product. It is complete enough to run and
test on one machine; it is not a deployment.

Its history starts at that extraction. The product was developed in a private repository, so the
few commits here show what was taken out and changed for publication, not how it was built.

## What is in it

| | |
|---|---|
| `server/` | Laravel 13, PHP 8.4, PostgreSQL 17, Redis 7, Reverb websockets |
| `web/` | React 19 and TypeScript, IndexedDB store, offline outbox, Playwright suite |
| `android/` | Kotlin Multiplatform and Compose, SQLDelight store, offline outbox |
| `infra/coturn.conf` | TURN relay for calls, closed to private networks |

Good places to start reading:

- **Sending a message:** `server/app/Actions/Messaging/SendMessage.php`. One transaction allocates
  a gapless per-conversation sequence, deduplicates retries by client id and refuses a blocked
  sender without telling them. `server/tests/Concurrency/` proves it with real processes on a
  committed database.
- **Sync:** `server/app/Actions/Sync/`, `web/src/sync/engine.ts` and
  `android/shared/src/commonMain/kotlin/chat/skein/sync/`. Clients pull by revision, so an edit or
  a delete reaches a device that was offline for a week.
- **Offline outbox:** `web/src/outbox/` and
  `android/shared/src/commonMain/kotlin/chat/skein/outbox/`. Both clients share one reducer design
  and one set of fixtures in `tests/fixtures/`.
- **Calls:** `server/app/Actions/Calls/`, `web/src/call/` and
  `android/shared/src/commonMain/kotlin/chat/skein/call/`. WebRTC, signalled over the API.
- **Untrusted links:** `server/app/Support/SafeUrlFetcher.php` fetches previews without becoming a
  way into the private network.

## Run it

Needs Docker with Compose.

```
docker compose up -d --build --wait
```

The first start generates local secrets, migrates and seeds three invented people. Then:

1. Open <http://localhost:8053>. The browser shows a pairing code, because a browser is only ever
   linked by a phone that is already signed in.
2. Play the phone:

   ```
   docker compose exec app artisan.sh demo:phone asha@example.com
   ```

   It asks for the sign-in code, which arrives at <http://localhost:8093>, and then for the code
   the browser is showing.
3. Do the same in a private window with `ravi@example.com`, and send a message.

An address gets one sign-in code a minute, so linking a second browser to the same person needs a
minute's wait.

`docker compose down -v` removes everything. To change a port, set `APP_PORT`, `WS_PORT`,
`DB_PORT`, `REDIS_PORT` or `MAIL_UI_PORT`. Calls between two browsers on one machine work without a
TURN server; push notifications and calls across networks need your own Firebase project and TURN
host.

## Test it

The server's tests run in the image the stack uses, against its Postgres and Redis, so they work
on any host with Docker:

```
docker compose run --rm server-tests
docker compose run --rm server-tests --filter=LinkPreviewSsrfTest
```

They can also run on Linux or macOS directly, with PHP 8.4 and `pdo_pgsql`, `intl`, `gd`, `exif`,
`pcntl`, `posix` and `uv`. PHP on Windows has no `pcntl`, `posix` or `uv`.

```
cd web     && npm ci && npm test
cd web     && npx playwright install chromium && npm run test:e2e    # needs the stack running
cd android && ./gradlew :shared:jvmTest                              # needs JDK 17+ and the Android SDK
```

`android/README.md` covers building the app.

## Licence

Copyright (c) 2026 Zaid Quraishi. All rights reserved. Published for review only; see `LICENSE`.
Third-party material is listed in `CREDITS.md`.
