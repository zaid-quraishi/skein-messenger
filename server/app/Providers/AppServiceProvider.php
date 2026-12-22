<?php

declare(strict_types=1);

namespace App\Providers;

use App\Events\MessageCreated;
use App\Events\PinChanged;
use App\Events\PollChanged;
use App\Events\ReactionChanged;
use App\Jobs\FanOutMessage;
use App\Jobs\FanOutPin;
use App\Jobs\FanOutPoll;
use App\Jobs\FanOutReaction;
use App\Listeners\CheckHealth;
use App\Models\PersonalAccessToken;
use App\Support\ClientAddress;
use App\Support\LimiterRejection;
use App\Support\Normalise;
use App\Support\TestAccountsGuard;
use Illuminate\Cache\RateLimiting\Limit;
use Illuminate\Foundation\Events\DiagnosingHealth;
use Illuminate\Http\Request;
use Illuminate\Support\Facades\Broadcast;
use Illuminate\Support\Facades\Event;
use Illuminate\Support\Facades\RateLimiter;
use Illuminate\Support\ServiceProvider;
use Laravel\Sanctum\Sanctum;

class AppServiceProvider extends ServiceProvider
{
    public function register(): void {}

    public function boot(): void
    {
        TestAccountsGuard::assertSafeToBoot($this->app);

        // Carries the device link, so currentAccessToken()->device_id costs no extra query on
        // the send path.
        Sanctum::usePersonalAccessTokenModel(PersonalAccessToken::class);

        /*
         * Revocation, enforced at every point Sanctum authenticates -- the API route group,
         * /broadcasting/auth, and anything added later. Deleting the token row is the primary
         * mechanism; this makes a token that somehow survived a partially-failed revocation
         * authenticate nothing.
         */
        Sanctum::authenticateAccessTokensUsing(
            fn (PersonalAccessToken $token, bool $isValid) => $isValid
                && $token->device !== null
                && $token->device->revoked_at === null
                && $token->tokenable?->deleted_at === null
                // Sliding idle expiry: `config/skein.php` `auth.token_idle_days` has the
                // reasoning.
                && ($token->device->last_seen_at ?? $token->created_at)
                    ?->greaterThan(now()->subDays((int) config('skein.auth.token_idle_days'))) === true,
        );

        /*
         * Pusher user authentication signs each connection in under a COMPOSITE identity, so
         * POST /apps/{app}/users/u{u}:d{d}/terminate_connections targets exactly one device
         * rather than every connection the user holds.
         */
        Broadcast::resolveAuthenticatedUserUsing(function (Request $request): ?array {
            $user = $request->user();
            $deviceId = $user?->currentAccessToken()?->device_id;

            if ($user === null || $deviceId === null) {
                return null;
            }

            return ['id' => 'u'.$user->id.':d'.$deviceId];
        });

        /*
         * MessageCreated is a plain after-commit event; FanOutMessage is the queued work it
         * triggers. Registered explicitly rather than left to listener auto-discovery, because
         * the single most important ordering property in the system -- a rolled-back send fans
         * out nothing -- should not depend on a filesystem scan finding the right class.
         */
        Event::listen(
            MessageCreated::class,
            fn (MessageCreated $event) => FanOutMessage::dispatch($event->messageId, $event->conversationId),
        );

        Event::listen(
            ReactionChanged::class,
            fn (ReactionChanged $event) => FanOutReaction::dispatch(
                $event->messageId,
                $event->conversationId,
                $event->actorUserId,
                $event->isSet,
            ),
        );

        /*
         * PollChanged -> FanOutPoll, beside its two siblings and for their reason.
         *
         * Two arguments and not four: the job pushes nothing, so it needs neither the actor nor
         * a set/clear flag. Everything it does is answerable from the state at job time, which
         * is the condition the reaction listener's comment names as the one that forces a field
         * to be carried -- and it does not hold here.
         */
        Event::listen(
            PollChanged::class,
            fn (PollChanged $event) => FanOutPoll::dispatch($event->messageId, $event->conversationId),
        );

        Event::listen(
            PinChanged::class,
            fn (PinChanged $event) => FanOutPin::dispatch($event->messageId, $event->conversationId),
        );

        Event::listen(DiagnosingHealth::class, CheckHealth::class);

        $this->registerRateLimiters();
    }

    /** Named limiters, Redis-backed. */
    private function registerRateLimiters(): void
    {
        // Blanket ceiling on the whole API surface. Keys on the authenticated user when there
        // is one and the client address otherwise, so an unauthenticated flood cannot spend a
        // logged-in user's budget.
        RateLimiter::for('api', fn (Request $request) => Limit::perMinute(300)
            ->by('a:'.($request->user()?->id ?? ClientAddress::of($request))));

        // /api/v1/broadcasting/auth is the authentication event for a socket connection, so it
        // is hit once per connect and once per channel subscribe -- 60/min per user bounds a
        // reconnect loop without throttling a normal cold start.
        RateLimiter::for('broadcast-auth', fn (Request $request) => Limit::perMinute(60)
            ->by('b:'.($request->user()?->id ?? ClientAddress::of($request))));

        $this->registerAuthRateLimiters();
        $this->registerEndpointRateLimiters();
        $this->registerPairingRateLimiters();
    }

    /**
     * Per-endpoint limiters. Rejections render through the same envelope as every other
     * failure, so none of these has to remember the contract.
     */
    private function registerEndpointRateLimiters(): void
    {
        // A chat-list poll is a reconnect-and-foreground event, not a loop.
        RateLimiter::for('conv-delta', fn (Request $request) => Limit::perMinute(30)
            ->by('c:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * The binding constraint on the send limit is not a fast typist
         * (20/minute is generous) -- it is an offline outbox draining after an
         * airplane-mode window. A limit low enough to be a real abuse control
         * is also low enough to throttle convergence, which the product
         * measures. A 429 carrying Retry-After is a correct, non-lossy outcome
         * that the outbox honours as a floor under its own backoff.
         */
        RateLimiter::for('send', fn (Request $request) => Limit::perMinute(
            (int) config('skein.rate.send_per_minute'),
        )->by('s:'.($request->user()?->id ?? ClientAddress::of($request))));

        // A sync is a reconnect, a foreground, or a push wake. Thirty a minute covers a
        // pagination loop draining a long offline window.
        RateLimiter::for('sync', fn (Request $request) => Limit::perMinute(30)
            ->by('y:'.($request->user()?->id ?? ClientAddress::of($request))));

        // Limited per USER rather than per conversation: a debounced client sends at most one
        // frame every few seconds, and the server holds no timer -- expiry is entirely a
        // client-side local timeout.
        RateLimiter::for('typing', fn (Request $request) => Limit::perMinute(30)
            ->by('t:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * Username lookup is exact-match and returns an identical 404 for "no such user" and
         * "provisional account", so a single probe leaks nothing -- but a few hundred thousand
         * probes would still map the namespace. Sixty a minute is far above adding members by
         * hand and far below anything walking a dictionary.
         */
        RateLimiter::for('user-lookup', fn (Request $request) => Limit::perMinute(60)
            ->by('u:'.($request->user()?->id ?? ClientAddress::of($request))));

        RateLimiter::for('problem-report', fn (Request $request) => Limit::perHour(3)
            ->by('pr:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * Reporting a user or a message. Ten an HOUR, PER HOUR and not per minute, because the
         * gesture it prices is a deliberate human act with an end: you report somebody, you
         * block them, you are done.
         */
        RateLimiter::for('report', fn (Request $request) => Limit::perHour(10)
            ->by('rp:'.($request->user()?->id ?? ClientAddress::of($request))));

        RateLimiter::for('attachment-upload', fn (Request $request) => Limit::perMinute(30)
            ->by('m:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * Reactions. 120/minute for the send limiter's reason and in the same words: it is
         * sized for an offline outbox draining in one pass, not for a fast tapper.
         *
         * A separate bucket from `send` deliberately. Sharing one would let a drain of
         * reactions starve the sends queued behind it, and sends are the operation with a
         * latency budget a user can feel.
         */
        RateLimiter::for('react', fn (Request $request) => Limit::perMinute(120)
            ->by('r:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * Search. Its own bucket, in `react`'s shape and for a sharper version of `react`'s
         * reason: search is the one operation a user issues while impatient, and it must not be
         * able to consume the budget of the operation whose latency they can feel. The reverse
         * matters just as much -- an outbox draining a day of sends must not throttle the
         * search the user runs while waiting for it.
         */
        RateLimiter::for('search', fn (Request $request) => Limit::perMinute(60)
            ->by('q:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * Folder maintenance. THIRTY A MINUTE, and the number falls out of what the endpoint
         * actually is: a human operating a management sheet. The reorder is one request for the
         * whole strip rather than one per drag, so a person rearranging ten folders issues one
         * request, not ten.
         */
        RateLimiter::for('folders', fn (Request $request) => Limit::perMinute(30)
            ->by('f:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * Scheduled-message list and cancel. Its own bucket in `react`'s shape and for
         * `react`'s reason: the list is fetched when a conversation opens and cancels arrive
         * from an outbox, and neither must be able to consume the budget of a send whose
         * latency a user can feel -- nor the reverse, a send draining a backlog must not
         * throttle the cancel the user is waiting on.
         */
        RateLimiter::for('scheduling', fn (Request $request) => Limit::perMinute(60)
            ->by('k:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * The cross-device draft. SIXTY A MINUTE, and the number falls out of the client policy
         * rather than out of taste, in `search`'s words: the composer PUTs after 1.5 s of
         * QUIET, never on a keystroke, so a user typing steadily produces one request when they
         * stop and a user typing in bursts produces one per burst. Sixty absorbs somebody
         * drafting across several chats at once and refuses a script pushing the body cap at
         * the row on every character.
         */
        RateLimiter::for('draft', fn (Request $request) => Limit::perMinute(60)
            ->by('d:'.($request->user()?->id ?? ClientAddress::of($request))));

        /* Avatar upload, clear, and group avatar upload. */
        /*
         * Story posts, priced in the avatar's own bracket and for the avatar's own reason: an
         * image story is a full GD decode, a scale and a re-encode, and the blanket 300/min
         * would hand a hostile client thirty times that budget.
         */
        RateLimiter::for('story-post', function (Request $request) {
            return Limit::perMinute(10)->by('sp:'.($request->user()?->id ?? ClientAddress::of($request)));
        });

        RateLimiter::for('avatar', fn (Request $request) => Limit::perMinute(10)
            ->by('v:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * The invite door's two code-taking routes. A code is 128 bits, so guessing is not the
         * threat this prices -- the 404 probe is: an enumeration walk should exhaust a bucket,
         * not a database.
         */
        RateLimiter::for('invite', fn (Request $request) => Limit::perMinute(20)
            ->by('iv:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * Presence: the read AND the two visibility routes.
         *
         * One LIMITER FOR both, which is the decision rather than laziness. The read is the
         * only POLLED route in the product -- a foregrounded direct conversation asks again on
         * an interval -- so it needs a real ceiling of its own rather than the blanket bucket.
         * The visibility setting is a toggle a user flips a handful of times ever; it does not
         * earn a bucket, and giving it one would be a second prefix to keep unique for traffic
         * that rounds to zero.
         */
        RateLimiter::for('presence', fn (Request $request) => Limit::perMinute(60)
            ->by('ps:'.($request->user()?->id ?? ClientAddress::of($request))));

        /*
         * `DELETE /users/me`. Five an HOUR -- this is a deliberate, typed-confirmation act a
         * human performs at most once, ever, per account, so the limiter's job is not to price
         * a legitimate burst (there is none) but to bound a script guessing at the confirmation
         * body against a stolen token, which `assertConfirmed()` already refuses with `422` on
         * every wrong guess.
         */
        RateLimiter::for('account-delete', fn (Request $request) => Limit::perHour(5)
            ->by('ad:'.($request->user()?->id ?? ClientAddress::of($request))));
    }

    /**
     * The three pairing limiters.
     *
     * A FAMILY ON one PREFIX, in `registerAuthRateLimiters()`'s shape and for its reason: three
     * routes of one exchange, keyed three different ways because three different things need
     * bounding, sharing one prefix so there is one name to keep unique rather than three.
     */
    private function registerPairingRateLimiters(): void
    {
        /*
         * POST /link -- opening a pairing session.
         *
         * Ten A MINUTE, and the number is what a person does times headroom for a shared
         * address. One human opens one session, and on expiry occasionally a second -- call it
         * two per attempt.
         */
        RateLimiter::for('link-establish', fn (Request $request) => Limit::perMinute(10)
            ->by('l:e:'.ClientAddress::of($request)));

        RateLimiter::for('link-collect', function (Request $request) {
            $secret = (string) $request->header('X-Pairing-Secret');

            $key = $secret === ''
                ? 'l:i:'.ClientAddress::of($request)
                : 'l:s:'.substr(hash('sha256', $secret), 0, 32);

            return Limit::perMinute(90)->by($key);
        });

        RateLimiter::for('link-confirm', fn (Request $request) => Limit::perMinute(10)
            ->by('l:u:'.($request->user()?->id ?? ClientAddress::of($request))));
    }

    private function registerAuthRateLimiters(): void
    {
        // One code request per email per 60s and five per hour, FROM one client; fifteen per
        // email per hour from all of them; and twenty per client per hour. "Client" is
        // `ClientAddress`: an IPv4 address or an IPv6 /64.
        RateLimiter::for('auth-start', function (Request $request) {
            $email = Normalise::email($request->input('email', ''));
            $ip = ClientAddress::of($request);
            $pair = $email.'|'.$ip;

            return [
                Limit::perMinute(1)->by('as:e:'.$pair)->response(
                    fn (Request $r, array $h) => LimiterRejection::auth($r, $h, 'as:e:m:'.$pair, 60),
                ),
                Limit::perHour(5)->by('as:e:'.$pair)->response(
                    fn (Request $r, array $h) => LimiterRejection::auth($r, $h, 'as:e:h:'.$pair, 3600),
                ),
                Limit::perHour(15)->by('as:g:'.$email)->response(
                    fn (Request $r, array $h) => LimiterRejection::auth($r, $h, 'as:g:'.$email, 3600),
                ),
                Limit::perHour(20)->by('as:i:'.$ip)->response(
                    fn (Request $r, array $h) => LimiterRejection::auth($r, $h, 'as:i:'.$ip, 3600),
                ),
            ];
        });

        // Per-address abuse on /auth/verify is governed by the lockout, not by a limiter, so
        // this bounds only the client address.
        RateLimiter::for('auth-verify', function (Request $request) {
            $ip = ClientAddress::of($request);

            return Limit::perHour(30)->by('av:i:'.$ip)->response(
                fn (Request $r, array $h) => LimiterRejection::auth($r, $h, 'av:i:'.$ip, 3600),
            );
        });

        // Ten attempts per credential per hour bounds username probing.
        RateLimiter::for('auth-profile', function (Request $request) {
            $key = 'ap:u:'.($request->user()?->id ?? ClientAddress::of($request));

            return Limit::perHour(10)->by($key)->response(
                fn (Request $r, array $h) => LimiterRejection::auth($r, $h, $key, 3600),
            );
        });
    }
}
