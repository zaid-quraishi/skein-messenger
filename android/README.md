# Skein — Android client

Kotlin Multiplatform. Two Gradle modules, not one and not eight.

```
android/
├── settings.gradle.kts
├── gradle/libs.versions.toml       single version catalog
├── shared/                          kotlin("multiplatform") + com.android.library
│   └── src/
│       ├── commonMain/kotlin/chat/skein/
│       │   ├── data/     repositories, mappers, TransactionRunner, SessionStore
│       │   ├── db/       SQLDelight generated + pragmas
│       │   ├── net/      SkeinApi (REST), SkeinSocket (Pusher-over-Ktor), Envelope
│       │   ├── outbox/   OutboxReducer (pure), Sender (shell), Backoff
│       │   ├── sync/     SyncEngine, EventApplier, TypingBus
│       │   ├── platform/ Platform + OutboxScheduler interfaces
│       │   └── ui/       Compose screens + ViewModels (Compose Multiplatform)
│       ├── commonMain/sqldelight/chat/skein/db/*.sq
│       ├── commonTest/               reducer + backoff, headless
│       ├── jvmMain/                  JvmPlatform (in-memory SQLite, virtual clock)
│       └── jvmTest/                  store convergence properties
└── androidApp/                       com.android.application — manifest, Application,
                                      Activity, AndroidPlatform, FCM, WorkManager, notifier
```

## Build

```
./gradlew assembleDebug          # APK
./gradlew :shared:jvmTest        # the spine, headless, ~2 s, no emulator
./gradlew spotlessApply detekt   # format + static analysis
```

`local.properties` needs `sdk.dir=<path to the Android SDK>` with forward slashes.
Copy `androidApp/google-services.json.example` to `google-services.json` for the build to pass;
push needs a real file from your own Firebase project.

Endpoints default to `http://10.0.2.2:8000` (the emulator's view of the host loopback) and
`ws://10.0.2.2:8080`. To reach the compose stack in this repository from an emulator:

```
./gradlew :androidApp:installDebug -Pskein.apiBaseUrl=http://10.0.2.2:8053 \
  -Pskein.wsHost=10.0.2.2 -Pskein.wsPort=8083 -Pskein.appKey=<REVERB_APP_KEY>
```

`docker compose exec app cat /run/skein/env` prints the generated `REVERB_APP_KEY`.

**A release build must be told where to point.** Those defaults are a loopback address on
whichever machine compiles the APK, and a release build carries no cleartext permit, so an
unconfigured release installs and then never connects. Five Gradle properties carry the real
endpoint, alongside the existing `skein.webHost`:

```
./gradlew :androidApp:assembleRelease \
  -Pskein.apiBaseUrl=https://api.example.com \
  -Pskein.wsScheme=wss -Pskein.wsHost=ws.example.com -Pskein.wsPort=443 \
  -Pskein.appKey=<the server's REVERB_APP_KEY>
```

Put them in `~/.gradle/gradle.properties` rather than retyping them. On a machine that holds
`keystore.properties` — that is, one that can actually sign an installable artefact — leaving
them unset fails the build rather than shipping the loopback default. `skein.appKey` must match
the server's `REVERB_APP_KEY`: a mismatch is rejected at the Pusher handshake and looks exactly
like an unreachable socket.

The socket endpoint can also move without a client release via `GET /api/v1/config`.

## The rule that keeps iOS possible without building it

The dev machine is Windows, so Kotlin/Native iOS targets cannot compile here at all.
Declaring `iosArm64()`/`iosSimulatorArm64()` would be a target that never builds —
decorative discipline. The module declares `androidTarget()` and `jvm()` instead.

`commonMain` in a multi-target KMP module resolves against `kotlin-stdlib-common`, so
**`java.util.UUID`, `java.time`, `java.io.File`, OkHttp-direct, Room, Retrofit and Gson are
compile errors in shared code.** That is the entire class of mistake that makes a codebase
un-portable, and the compiler enforces it on every build with no iOS toolchain present.

Adding iOS later means one `iosMain` with an `IosPlatform` (`NativeSqliteDriver` +
`Darwin` + `NWPathMonitor` + `BGTaskScheduler`) and an Xcode project. Bounded and
enumerable today.

**There are almost no `expect`/`actual` declarations.** The platform seam is one
hand-written interface, `platform/Platform.kt`; both `SqlDriver` and `HttpClientEngine` are
already multiplatform types.

The `jvm()` target's real payoff is not iOS at all: it is that the outbox and sync engine
run headless under JUnit with an in-memory SQLite and a virtual clock.

## Local↔server schema divergences — deliberate, do not "fix" them

| | local | server | why |
|---|---|---|---|
| `message.seq` | **nullable** | `NOT NULL` | a composed-but-unsent message has no server ordering. `seq IS NULL` *is* the definition of pending. |
| primary key | `local_id` (= `client_id`) | `id` | the pending row and the acked row are literally the same row: no delete-and-reinsert, no key change, no LazyColumn remount, no scroll jump. |
| `message.local_created_at` | exists | — | device-clock tie-break among *this device's own* pending messages. **Never compared against a server timestamp.** |
| `outbox` | exists | — | durable send is a client concern; the server sees only idempotent retries. |
| `conversation.last_synced_rev`, `sort_at`, `unread_count`, `local_read_seq`, `draft` | exist | — | per-client cursor and presentation state. |
| foreign keys | **off** | enforced | sync batches are not topologically ordered — a `msg.new` can name a conversation this device has never heard of. An FK turns that into a crash; every write path upserts a conversation stub instead. |
| `attachments`, `calls`, `folders`, `devices` | absent | present | mirrored in their own tables or fetched on demand. |
| `participant.*_seq` | mirrored copy | authority | read locally to render one/two ticks without a round trip. |

**The local sync cursor is `last_synced_rev`, never `last_synced_seq`.** A `seq`-keyed
cursor cannot carry an edit or a delete, so a client would converge on inserts and diverge
permanently on mutations. `seq` remains the sole ordering authority for display and is
never used as a cursor.

## Threading rules

1. No database call on `Dispatchers.Main`, ever. Reads go through
   `.asFlow().mapToList(Dispatchers.IO)`.
2. All writes go through `TransactionRunner`, which runs on
   `Dispatchers.IO.limitedParallelism(1)` — WAL permits one writer, and serialising in
   Kotlin deletes the entire retry-on-`SQLITE_BUSY` code path.
3. `db.transaction { }` bodies contain **no suspension points**: no network call, no
   `withContext`. `TransactionRunner.transaction` takes a plain lambda for this reason.
4. Batch inserts go into one transaction, so a 200-row sync batch produces one Flow
   emission, not 200.

## Things that look like omissions and are not

- **No foreground service for the outbox.** Android 14+ requires a declared
  `foregroundServiceType`, Android 15 caps `dataSync` at 6 hours per 24, Play reviews the
  declaration and "sending a queued chat message" does not survive review, and a persistent
  notification for an outbox is user-hostile. FCM plus WorkManager is the sanctioned path,
  and the only thing waiting on it is a message the user already sees marked pending.
- **No `BOOT_COMPLETED` receiver of ours.** WorkManager registers its own and persists its
  queue across reboot.
- **No periodic worker.** Its 15-minute minimum would run forever against an empty queue.
  Unique one-time work, enqueued on demand and cancelled on empty, is the actual requirement.
- **No `send_state` column.** Send state is derived from `seq IS NULL` plus the outbox
  join. Storing it would be two mechanisms for one truth.
- **No `sync_cursors` table.** There is already exactly one row per conversation; absence
  of a row simply means `since_rev: 0`.
- **No AndroidX Paging.** `PagingData` is not a list, which complicates the pending/acked
  merge and the stable-key story in exchange for windowing a bounded local table.
- **No destructive migration fallback.** Wiping the database loses queued outbox rows the
  user has already been shown as pending.
- **Bundled SQLite, not the OEM library.** At `minSdk 24` the framework SQLite predates
  UPSERT (needs ≥ 3.24 = API 30) and the entire merge model is UPSERT. The helper factory
  is one line in `AndroidPlatform`.

## Migrations

`verifyMigrations` is on from day one. `src/commonMain/sqldelight/databases/1.db` is the
committed schema snapshot; a schema change without a matching `.sqm` fails the build with
a diff rather than silently shipping. Verified: adding a column to a `.sq` file without a
migration makes `verifyCommonMainSkeinDbMigration` fail.
