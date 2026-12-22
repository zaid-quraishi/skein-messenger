<?php

declare(strict_types=1);
use App\Support\BuildNumber;
use App\Support\CertDigests;

/*
 * Skein protocol and product constants
 *
 * Environment variables carry only (a) values that differ between environments and (b)
 * credentials.
 */

$mediaBudget = (int) env('SKEIN_MEDIA_BUDGET_BYTES', 30 * 1024 ** 3);

return [

    'protocol_version' => 1,

    'turn_secret' => env('TURN_SECRET', ''),
    'turn_host' => env('TURN_HOST', ''),

    /*
     * The version of the privacy policy a user is being asked to agree to. Raising it by one
     * re-asks every account exactly once: a one-time notice on the chat list, recorded on the
     * first use of the app after it is on screen, or the policy line at the next sign-in,
     * whichever comes first.
     *
     * HARDCODED, and deliberately not in the argued env list at the top of this file. The
     * number names a specific document -- `GET /privacy` -- which ships in the image, in both
     * its texts: English and Hindi. A change to either text is a change to the document and
     * moves this number.
     */
    'consent_version' => 2,

    // Message body ceiling, counted in Unicode code points after NFC.
    'body_max_codepoints' => 4096,

    'preview_max_chars' => 120,

    // Seconds after creation during which a sender may edit their message.
    'edit_window' => 15 * 60,

    'auth' => [
        'code_length' => 6,
        'code_ttl' => 600,
        'max_attempts' => 5,
        'lockout' => 900,
        'provisional_ttl_days' => 30,
        'audit_retention_days' => 180,

        /*
         * A bearer token stops working once its device has not been seen for this many days.
         * SLIDING, keyed on `devices.last_seen_at`, which every authenticated request
         * refreshes: a phone in use is never signed out, and a token leaked off a device dies
         * with that device's inactivity instead of living for ever. Long on purpose -- an
         * absolute expiry would sign every user out on the same day, and this one only reaches
         * devices nobody has opened in months.
         */
        'token_idle_days' => (int) env('SKEIN_TOKEN_IDLE_DAYS', 180),

        'test_accounts' => env('SKEIN_AUTH_TEST_ACCOUNTS', ''),
        'test_accounts_allow_production' => (bool) env('SKEIN_AUTH_TEST_ACCOUNTS_ALLOW_PRODUCTION', false),
    ],

    /*
     * Device pairing. Beside `auth` rather than inside it because a pairing code is not a login
     * code: it authenticates nobody, it is confirmed by an already-authenticated device, and
     * its two numbers are set by different arguments than `auth`'s.
     */
    'pairing' => [
        'code_ttl' => 120,
        // `auth.max_attempts`' number, for `auth.max_attempts`' reason: it is the bound on
        // what may be done to ONE session, and five is generous for a person typing and mean
        // for anything that is not.
        'max_attempts' => 5,
    ],

    'sync' => [
        'limit_default' => 100,
        'limit_max' => 200,
        'max_cursors' => 500,
        'response_row_budget' => 2000,
    ],

    /*
     * Search. These sit beside `sync.limit_default`/`limit_max` because they are the same
     * category: a protocol bound the client enforces identically (its parser applies
     * `max_terms` and `term_max_chars` to the same tokens), so a server rejection is
     * unreachable from a correct client rather than merely unlikely.
     *
     * Never read from env.
     */
    'search' => [
        // One screen plus a scroll of headroom, and small enough that the `has:link` recheck
        // and the sort over the GIN bitmap stay cheap.
        'page_size' => 30,
        // A larger request is CLAMPED to this, never refused.
        'limit_max' => 50,
        // A term list longer than this is a paste, not a query. Terms are AND-ed, so each
        // additional one only narrows -- the cap costs precision only on inputs that were
        // never going to match anything.
        'max_terms' => 8,
        // Per token. Long enough for any real word in any script; short enough that a 4 KB
        // body pasted into the box cannot become one 4 KB lexeme.
        'term_max_chars' => 64,
    ],

    'conv_delta' => [
        'limit_default' => 100,
        'limit_max' => 200,
        // Seconds subtracted from the response transaction's now() when minting next_since, so
        // rows straddling the snapshot boundary are re-delivered rather than lost.
        'cursor_skew' => 1,
    ],

    /*
     * Folders and scheduling sit here beside `sync`, `search` and `conv_delta` because they
     * are the same category: protocol bounds the CLIENT enforces identically, so a server 422
     * is unreachable from a correct client rather than merely unlikely.
     *
     * NEVER read from env, for the reason those three carry. Only `rate.send_per_minute` does,
     * because it is the one limit that might need relief in an incident -- and none of these
     * is that limit.
     */
    'folders' => [
        'max' => 20,
    ],

    'scheduling' => [
        // The promoter's resolution. `schedule:work` fires on the minute, so a row due sooner
        // than this sits past its own stated time in the pending strip, which every user reads
        // as failure. The client renders to the minute too, so the promotion window is inside
        // the granularity the user was shown.
        'min_lead_seconds' => 60,
        // A birthday, an anniversary, a renewal. Longer horizons remove no failure mode (every
        // staleness case is handled at promotion) -- they remove use cases. The bound exists
        // so a row scheduled for 9999 cannot sit in the pending index for ever, and so the
        // value stays inside the range the client's epoch-millisecond Long handles.
        'max_horizon_days' => 365,
        // `sync.limit_max`, for its reason: the largest batch this system already treats as
        // one unit of work.
        'promote_batch' => 200,
    ],

    'push' => [
        'ttl' => 86400,
        /*
         * One shared collapse key for every message push — deliberately NOT per-conversation.
         * FCM keeps at most four distinct pending collapse keys per offline device and
         * silently drops the rest, so a per-conversation key loses a fifth conversation's
         * wakes outright. A single key cannot hit that ceiling, and loses nothing: the push is
         * content-free, so one wake triggers a delta sync that returns every change across
         * every conversation.
         */
        'collapse_key' => 'sync',
        /*
         * The read wake's own key, so a read wake never replaces a pending message wake. One
         * key for every read wake: the handler's delta clears every conversation it returns,
         * so the last of several collapsed read wakes is enough.
         */
        'read_collapse_key' => env('SKEIN_PUSH_READ_COLLAPSE_KEY', 'skein-read'),
        'retry_window' => 600,
    ],

    'presence' => [
        'heartbeat_interval' => 60,
        'liveness_multiplier' => 3,
    ],

    'broadcast' => [
        /*
         * Channels per publish to the Pusher-compatible HTTP API. A protocol constant, not a
         * tuning dial: `pusher/pusher-php-server` throws on the 101st channel in one
         * `trigger()`. A 500-member group is five calls to a service on the same box. See
         * Jobs\FanOutMessage for why the chunk is kept even though Laravel's PusherBroadcaster
         * already applies the same bound internally.
         */
        'channels_per_publish' => 100,
    ],

    'rate' => [
        'send_per_minute' => (int) env('SKEIN_SEND_RATE', 120),
    ],

    'media' => [
        // The hard budget. Not a retention calendar: nothing is ever evicted on account of its
        // age alone, and nothing is evicted at all below the high water however old it is.
        'budget_bytes' => $mediaBudget,
        // DERIVED, never configured -- see the note above the return.
        'low_water_bytes' => intdiv($mediaBudget * 9, 10),

        // Whether to hand bytes to nginx with X-Accel-Redirect instead of streaming them
        // through PHP. `pm = static` with `pm.max_children = 12` means twelve concurrent 25 MB
        // downloads would occupy every child for the length of each transfer -- with /up still
        // green, because /up is one of the twelve. False locally, where there is no nginx.
        'accel' => (bool) env('SKEIN_MEDIA_ACCEL', true),
        'accel_path' => '/__media/',

        'disk' => 'local',

        'caps' => [
            'image' => 10_000_000,
            'video' => 25_000_000,
            'document' => 25_000_000,
            'voice' => 3_000_000,
        ],

        // The decompression-bomb guard. GD decompresses to width x height x 4 regardless of
        // file size, so a 3 MB 8000x6000 JPEG needs ~192 MB and dies as a FATAL ERROR, not an
        // exception: no envelope, no log line the triage tree knows, a bare 500.
        // `getimagesize()` reads the header only and refuses above this before anything
        // decodes.
        'max_pixels' => 50_000_000,

        'image_max_edge' => 2048,
        'image_quality' => 82,

        'animated_max_edge' => 2048,

        'borderless_max_edge' => 1024,

        'thumb_max_bytes' => 64 * 1024,
        // The byte bound alone permits a thumbnail that is not a thumbnail.
        'thumb_max_edge' => 512,

        'blurhash_max' => 64,

        // The unbound-attachment TTL, and the outbox's own `expireOlderThan` window. A queued
        // send is failed at 24 hours, so an attachment whose send has not landed by then has
        // no send left to land. One number, one reason, already tested.
        'orphan_ttl' => '24 hours',

        'voice_max_ms' => 300_000,

        // The stored bound on a document's filename, in code points. EQUALS
        // `attachments.filename`'s varchar(255) -- changing one without the other is the bug,
        // because a validator admitting more than the column stores turns a 422 into a 500 at
        // INSERT. The same rule `blurhash_max = 64` already follows against its own column.
        'filename_max' => 255,
    ],

    /*
     * Profile fields. Beside `media` rather than inside it because a profile is not media; here
     * rather than in `auth` because it is a product bound and not a credential rule.
     *
     * Never read from env, for the reason `folders`, `scheduling` and `avatar` already carry --
     * a protocol bound the client validates against identically, so a server 422 is unreachable
     * from a correct client rather than merely unlikely. The two env-reading `media` keys are
     * the exceptions that prove it.
     */
    'profile' => [
        // Code points after trimming. EQUALS `users.about`'s varchar(140) -- changing one
        // without the other is the bug, exactly as with `display_name varchar(50)` against
        // `DisplayNames::MAX_LENGTH`. The column width is the backstop for a path the validator
        // did not cover, which is why the two are pinned rather than merely consistent.
        'about_max' => 140,
    ],

    /*
     * Avatars. Beside `media` because they share its processor, and separate from it because an
     * avatar is NOT an attachment: no `attachments` row, no `message_id`, no binding, no
     * `upload_key`, no orphan expiry, and NOT in `media.budget_bytes`.
     *
     * Never read from env, for the reason `folders` and `scheduling` already carry: these are
     * protocol bounds the client renders against, so a server value that differed from the
     * client's would break the pair.
     */
    'stories' => [
        'max_bytes' => (int) env('SKEIN_STORY_MAX_BYTES', 10_485_760),
    ],

    'avatar' => [
        // One aspect ratio and one size class for every avatar in the system, so every
        // renderer may assume both. Raising this multiplies the paragraph above by roughly
        // (new/512)^2.
        'edge' => 512,
        'max_bytes' => 5 * 1024 * 1024,
    ],

    'preview' => [
        // Code points, truncated on ingest.
        'title_max' => 200,
        'description_max' => 500,
        // Total, not per-socket.
        'timeout_seconds' => 5,
        'max_bytes' => 1048576,
        'max_redirects' => 3,
    ],

    /*
     * The Android app this deployment's https links open, and every certificate that may sign
     * an installed copy of it. Served as `/.well-known/assetlinks.json` by
     * `AssetLinksController`, which is the whole of what makes `https://{host}/app/u/{handle}`
     * open the app instead of the browser.
     */
    'android' => [
        'package' => env('SKEIN_ANDROID_PACKAGE', 'chat.skein.app'),
        'cert_sha256' => CertDigests::parse(env('SKEIN_ANDROID_CERT_SHA256')),
    ],

    /*
     * What this deployment will tell an Android client about its own updates, served on `GET
     * /config` and decided entirely by the client.
     */
    'update' => [
        'android' => [
            'min_build' => BuildNumber::parse(env('SKEIN_ANDROID_MIN_BUILD')),
            'latest_build' => BuildNumber::parse(env('SKEIN_ANDROID_LATEST_BUILD')),
            'download_url' => env('SKEIN_ANDROID_DOWNLOAD_URL') ?: null,
        ],
    ],

    // Channel used for the application's own structured event lines (msg.*, fanout.*). See
    // config/logging.php.
    'log_channel' => 'skein',

];
