<?php

use App\Http\Controllers\Api\V1\AttachmentController;
use App\Http\Controllers\Api\V1\AuthController;
use App\Http\Controllers\Api\V1\AvatarController;
use App\Http\Controllers\Api\V1\BlockController;
use App\Http\Controllers\Api\V1\CallController;
use App\Http\Controllers\Api\V1\ConfigController;
use App\Http\Controllers\Api\V1\ConsentController;
use App\Http\Controllers\Api\V1\ConversationController;
use App\Http\Controllers\Api\V1\DeviceController;
use App\Http\Controllers\Api\V1\FolderController;
use App\Http\Controllers\Api\V1\GroupController;
use App\Http\Controllers\Api\V1\LinkImageController;
use App\Http\Controllers\Api\V1\MessageController;
use App\Http\Controllers\Api\V1\PairingController;
use App\Http\Controllers\Api\V1\PresenceController;
use App\Http\Controllers\Api\V1\PrivacyController;
use App\Http\Controllers\Api\V1\ProblemReportController;
use App\Http\Controllers\Api\V1\ReportController;
use App\Http\Controllers\Api\V1\ScheduledMessageController;
use App\Http\Controllers\Api\V1\SearchController;
use App\Http\Controllers\Api\V1\StarController;
use App\Http\Controllers\Api\V1\StickerController;
use App\Http\Controllers\Api\V1\StoryController;
use App\Http\Controllers\Api\V1\SyncController;
use App\Http\Controllers\Api\V1\TypingController;
use App\Http\Controllers\Api\V1\UserController;
use App\Http\Controllers\Api\V1\WatermarkController;
use Illuminate\Support\Facades\Route;

/*
 * API v1
 *
 * Registered in bootstrap/app.php under the /api/v1 prefix. Client -> server is always REST;
 * server -> client is always a Reverb broadcast.
 */

// Public: lets the socket endpoint move without a client release.
Route::get('/config', ConfigController::class)->name('config');

/*
 * Unauthenticated auth entry points. Both are throttled by name; the limiter keys on the
 * NORMALISED address, so case variants share one budget and the thresholds are identical for
 * registered and unregistered addresses.
 */
Route::post('/auth/start', [AuthController::class, 'start'])
    ->middleware('throttle:auth-start')
    ->name('auth.start');

Route::post('/auth/verify', [AuthController::class, 'verify'])
    ->middleware('throttle:auth-verify')
    ->name('auth.verify');

/* device pairing */

Route::post('/link', [PairingController::class, 'open'])
    ->middleware('throttle:link-establish')
    ->name('link.open');

Route::get('/link', [PairingController::class, 'collect'])
    ->middleware('throttle:link-collect')
    ->name('link.collect');

/* end device pairing */

/*
 * Everything authenticated. `device.active` is the second revocation gate (Sanctum's
 * authenticateAccessTokensUsing hook is the first), and `device.touch` refreshes the single
 * presence signal on every request.
 */
Route::middleware(['auth:sanctum', 'device.active', 'device.touch', 'client.errors'])->group(function (): void {

    // The one authenticated route a provisional credential may reach.
    Route::post('/auth/profile', [AuthController::class, 'profile'])
        ->middleware('throttle:auth-profile')
        ->name('auth.profile');

    Route::middleware('profile.complete')->group(function (): void {

        Route::get('/calls/turn-credentials', [CallController::class, 'turnCredentials'])->name('calls.turn');
        Route::post('/calls', [CallController::class, 'place'])->name('calls.place');
        Route::post('/calls/{id}/answer', [CallController::class, 'answer'])->name('calls.answer');
        Route::post('/calls/{id}/decline', [CallController::class, 'decline'])->name('calls.decline');
        Route::post('/calls/{id}/end', [CallController::class, 'end'])->name('calls.end');
        Route::post('/calls/{id}/ice', [CallController::class, 'ice'])->name('calls.ice');

        Route::get('/devices', [DeviceController::class, 'index'])->name('devices.index');
        Route::delete('/devices/{id}', [DeviceController::class, 'destroy'])->name('devices.destroy');
        Route::put('/devices/me/push-token', [DeviceController::class, 'pushToken'])->name('devices.push-token');

        Route::post('/devices/link', [PairingController::class, 'confirm'])
            ->middleware('throttle:link-confirm')
            ->name('devices.link');

        Route::post('/heartbeat', [DeviceController::class, 'heartbeat'])->name('heartbeat');

        /*
         * The metadata delta. `/sync` returns messages; conversation rows, participant rows
         * and user profiles come from here and nowhere else, so there is exactly one durable
         * source per fact.
         */
        Route::get('/conversations', [ConversationController::class, 'index'])
            ->middleware('throttle:conv-delta')
            ->name('conversations.index');

        Route::post('/conversations', [ConversationController::class, 'store'])
            ->name('conversations.store');

        /*
         * The roster. The delta carries a group's own participant row and three scalars; the
         * member list itself comes from here, on first sight and on member-list open.
         * Conversation-generic on purpose, and declared before the group routes because it is
         * not one of them.
         */
        Route::get('/conversations/{id}/participants', [ConversationController::class, 'participants'])
            ->name('conversations.participants');

        /*
         * The message-request gate's explicit half. POST rather than PUT because it is not a
         * field with two values: there is no `accepted: false`, since un-accepting is blocking,
         * which has its own route and its own copy. Idempotent all the same -- a second call is
         * a zero-row update and the same 204 -- so an outbox may drain it twice.
         */
        Route::post('/conversations/{id}/accept', [ConversationController::class, 'accept'])
            ->name('conversations.accept');

        Route::put('/conversations/{id}/pinned', [ConversationController::class, 'setPinned'])
            ->name('conversations.pinned');

        Route::put('/conversations/{id}/muted', [ConversationController::class, 'setMuted'])
            ->name('conversations.muted');

        Route::put('/conversations/{id}/disappear', [ConversationController::class, 'setDisappearTimer'])
            ->name('conversations.disappear');

        /*
         * The two per-field organisation setters, declared here because they are `/pinned` and
         * `/muted`'s class twice: one route, one field, the same
         * `ConversationGate::participation()`, set and clear through the same idempotent verb,
         * and a write that lands on the acting user's own participant row.
         */
        Route::put('/conversations/{id}/folder', [ConversationController::class, 'setFolder'])
            ->name('conversations.folder');

        Route::put('/conversations/{id}/archived', [ConversationController::class, 'setArchived'])
            ->name('conversations.archived');

        Route::put('/conversations/{id}/draft', [ConversationController::class, 'setDraft'])
            ->middleware('throttle:draft')
            ->name('conversations.draft');

        Route::post('/folders', [FolderController::class, 'store'])
            ->middleware('throttle:folders')
            ->name('folders.store');

        Route::patch('/folders', [FolderController::class, 'reorder'])
            ->middleware('throttle:folders')
            ->name('folders.reorder');

        Route::patch('/folders/{id}', [FolderController::class, 'update'])
            ->middleware('throttle:folders')
            ->name('folders.update');

        Route::delete('/folders/{id}', [FolderController::class, 'destroy'])
            ->middleware('throttle:folders')
            ->name('folders.destroy');

        /*
         * Groups. Creation is its own path rather than a body field on `POST /conversations`,
         * which is find-or-create and always 200 so that a caller cannot learn whether the
         * conversation already existed.
         *
         * `/participants/me` is declared BEFORE `/participants/{userId}` because Laravel
         * matches in declaration order and `{userId}` would otherwise swallow the literal `me`
         * -- leaving leave and remove on one handler, which is precisely the confusion the two
         * routes exist to prevent.
         */
        Route::post('/conversations/groups', [GroupController::class, 'store'])
            ->name('groups.store');

        Route::post('/conversations/{id}/participants', [GroupController::class, 'addParticipant'])
            ->name('groups.participants.add');

        Route::delete('/conversations/{id}/participants/me', [GroupController::class, 'leave'])
            ->name('groups.participants.leave');

        Route::delete('/conversations/{id}/participants/{userId}', [GroupController::class, 'removeParticipant'])
            ->name('groups.participants.remove');

        Route::put('/conversations/{id}/participants/{userId}/role', [GroupController::class, 'setRole'])
            ->name('groups.participants.role');

        Route::put('/conversations/{id}/title', [GroupController::class, 'setTitle'])
            ->name('groups.title');

        Route::put('/conversations/{id}/avatar', [GroupController::class, 'setAvatar'])
            ->name('groups.avatar');

        Route::put('/conversations/{id}/description', [GroupController::class, 'setDescription'])
            ->name('groups.description');

        Route::put('/conversations/{id}/permissions', [GroupController::class, 'setPermission'])
            ->name('groups.permissions');

        /*
         * The invite door. The three admin verbs on the conversation-scoped route mint, read
         * and revoke the one code; the two code-scoped routes are where a code holder previews
         * and joins, priced by their own bucket -- 128-bit codes are unguessable, the limiter
         * prices the 404 probe.
         */
        Route::get('/conversations/{id}/invite', [GroupController::class, 'invite'])
            ->name('groups.invite');

        Route::put('/conversations/{id}/invite', [GroupController::class, 'resetInvite'])
            ->name('groups.invite.reset');

        Route::delete('/conversations/{id}/invite', [GroupController::class, 'revokeInvite'])
            ->name('groups.invite.revoke');

        Route::get('/invites/{code}', [GroupController::class, 'previewInvite'])
            ->middleware('throttle:invite')
            ->name('invites.preview');

        Route::post('/invites/{code}', [GroupController::class, 'joinInvite'])
            ->middleware('throttle:invite')
            ->name('invites.join');

        Route::get('/users', [UserController::class, 'index'])
            ->middleware('throttle:user-lookup')
            ->name('users.index');

        /*
         * The one profile edit (display name and about; username is immutable — see
         * UpdateDisplayName). Inside `profile.complete` because there is no display name to
         * edit before CompleteProfile has run, and under the blanket `throttle:api` bucket
         * like every other settings write.
         */
        Route::patch('/me/profile', [UserController::class, 'updateProfile'])
            ->name('me.profile');

        Route::delete('/users/me', [UserController::class, 'destroy'])
            ->middleware('throttle:account-delete')
            ->name('users.destroy');

        Route::post('/me/consent', [ConsentController::class, 'store'])
            ->name('me.consent');

        /* blocking */

        Route::get('/blocks', [BlockController::class, 'index'])->name('blocks.index');
        Route::put('/blocks/{userId}', [BlockController::class, 'store'])->name('blocks.store');
        Route::delete('/blocks/{userId}', [BlockController::class, 'destroy'])->name('blocks.destroy');

        /* end blocking */

        /* presence */

        Route::get('/users/{id}/presence', [PresenceController::class, 'show'])
            ->middleware('throttle:presence')
            ->name('users.presence');

        Route::get('/me/presence-visibility', [PresenceController::class, 'visibility'])
            ->middleware('throttle:presence')
            ->name('me.presence-visibility');

        Route::put('/me/presence-visibility', [PresenceController::class, 'setVisibility'])
            ->middleware('throttle:presence')
            ->name('me.presence-visibility.set');

        /* end presence */

        Route::get('/me/read-receipts', [PrivacyController::class, 'readReceipts'])
            ->name('me.read-receipts');

        Route::put('/me/read-receipts', [PrivacyController::class, 'setReadReceipts'])
            ->name('me.read-receipts.set');

        Route::get('/me/pin', [PrivacyController::class, 'pin'])
            ->name('me.pin');

        Route::put('/me/pin', [PrivacyController::class, 'setPin'])
            ->name('me.pin.set');

        Route::delete('/me/pin', [PrivacyController::class, 'deletePin'])
            ->name('me.pin.delete');

        /* avatars */

        Route::post('/me/avatar', [AvatarController::class, 'store'])
            ->middleware('throttle:avatar')
            ->name('me.avatar.store');

        Route::delete('/me/avatar', [AvatarController::class, 'destroy'])
            ->middleware('throttle:avatar')
            ->name('me.avatar.destroy');

        Route::get('/avatars/{key}', [AvatarController::class, 'show'])
            ->where('key', AvatarController::KEY_PATTERN)
            ->name('avatars.show');

        /*
         * The group's avatar BY UPLOAD. `PUT` beside it takes a reference and is untouched;
         * this one takes the bytes and produces a reference of the same shape, so the two are
         * indistinguishable in every observable effect other than where the image came from.
         *
         * Declared here rather than beside the other group routes because it is an avatar
         * upload before it is a group operation: it shares this block's limiter and this
         * block's processor, and nothing about it is a membership change.
         */
        Route::post('/conversations/{id}/avatar', [GroupController::class, 'uploadAvatar'])
            ->middleware('throttle:avatar')
            ->name('groups.avatar.upload');

        /* end avatars */

        Route::get('/search', SearchController::class)
            ->middleware('throttle:search')
            ->name('search');

        /* starred */

        Route::get('/starred', [StarController::class, 'index'])->name('starred.index');

        Route::put('/messages/{id}/star', [StarController::class, 'store'])
            ->name('messages.star.store');

        Route::delete('/messages/{id}/star', [StarController::class, 'destroy'])
            ->name('messages.star.destroy');

        /* end starred */

        /*
         * Messaging. The send limiter is sized for an offline outbox draining in one pass, not
         * for a fast typist: a limit low enough to be a real abuse control is also low enough
         * to throttle convergence.
         */
        Route::post('/conversations/{id}/messages', [MessageController::class, 'store'])
            ->middleware('throttle:send')
            ->name('messages.store');

        Route::patch('/messages/{id}', [MessageController::class, 'update'])->name('messages.update');
        Route::delete('/messages/{id}', [MessageController::class, 'destroy'])->name('messages.destroy');

        /* message info */

        Route::get('/messages/{id}/receipts', [MessageController::class, 'receipts'])
            ->name('messages.receipts');

        /* end message info */

        Route::get('/conversations/{id}/scheduled', [ScheduledMessageController::class, 'index'])
            ->middleware('throttle:scheduling')
            ->name('scheduled.index');

        Route::delete('/conversations/{id}/scheduled/{clientId}', [ScheduledMessageController::class, 'destroy'])
            ->middleware('throttle:scheduling')
            ->name('scheduled.destroy');

        /*
         * Reactions. Two VERBS AND NOT one `POST {"emoji": … | null}`: `SkeinJson` sets
         * `explicitNulls = false`, so a null field is OMITTED on the way out -- which would
         * make "clear" and "a payload that lost its emoji key" the same request, and a
         * destructive operation must not be the failure mode of a malformed one.
         */
        Route::put('/messages/{id}/reaction', [MessageController::class, 'react'])
            ->middleware('throttle:react')
            ->name('messages.react');

        Route::delete('/messages/{id}/reaction', [MessageController::class, 'clearReaction'])
            ->middleware('throttle:react')
            ->name('messages.reaction.clear');

        /*
         * Polls. A vote rides the `react` limiter rather than its own: it is the same shape of
         * operation -- a cheap, replayable mutation on an existing message that an offline
         * outbox will resubmit -- and a second bucket would let a client spend one budget
         * while the other refills. Closing is rarer than voting and shares it for the same
         * reason a delete shares a send's.
         *
         * PUT and not POST: a vote is the voter's whole option set, submitted idempotently, so
         * replaying it converges rather than accumulating.
         */
        Route::put('/messages/{id}/vote', [MessageController::class, 'vote'])
            ->middleware('throttle:react')
            ->name('messages.vote');

        Route::post('/messages/{id}/poll/close', [MessageController::class, 'closePoll'])
            ->middleware('throttle:react')
            ->name('messages.poll.close');

        Route::put('/messages/{id}/pin', [MessageController::class, 'pin'])
            ->middleware('throttle:react')
            ->name('messages.pin');

        Route::delete('/messages/{id}/pin', [MessageController::class, 'unpin'])
            ->middleware('throttle:react')
            ->name('messages.unpin');

        /*
         * Media. An upload is a request of its own, completed before the send that references
         * it: there is no route that carries a file and a message together, and no route that
         * accepts bytes on the send path.
         */
        Route::post('/attachments', [AttachmentController::class, 'store'])
            ->middleware('throttle:attachment-upload')
            ->name('attachments.store');

        Route::get('/attachments/{id}', [AttachmentController::class, 'show'])
            ->name('attachments.show');

        Route::get('/attachments/{id}/thumb', [AttachmentController::class, 'thumb'])
            ->name('attachments.thumb');

        Route::get('/stickers', [StickerController::class, 'index'])
            ->name('stickers.index');

        Route::get('/stickers/{id}/file', [StickerController::class, 'file'])
            ->name('stickers.file');

        Route::get('/stickers/{id}/thumb', [StickerController::class, 'thumb'])
            ->name('stickers.thumb');

        /*
         * The status surface. One snapshot, one bytes route, one idempotent view write, viewers
         * and delete poster-only — every read behind `StoryAudience`'s one predicate, every
         * refusal a 404.
         */
        Route::post('/stories', [StoryController::class, 'store'])
            ->middleware('throttle:story-post')
            ->name('stories.store');

        Route::get('/stories', [StoryController::class, 'index'])
            ->name('stories.index');

        Route::get('/stories/{id}/file', [StoryController::class, 'file'])
            ->name('stories.file');

        Route::post('/stories/{id}/view', [StoryController::class, 'view'])
            ->name('stories.view');

        Route::get('/stories/{id}/viewers', [StoryController::class, 'viewers'])
            ->name('stories.viewers');

        Route::delete('/stories/{id}', [StoryController::class, 'destroy'])
            ->name('stories.destroy');

        /* forwarding */

        Route::post('/attachments/{id}/derive', [AttachmentController::class, 'derive'])
            ->middleware('throttle:send')
            ->name('attachments.derive');

        /* link previews */

        Route::get('/link-images/{key}', [LinkImageController::class, 'show'])
            ->where('key', LinkImageController::KEY_PATTERN)
            ->name('link-images.show');

        /* end link previews */

        // Messages only. Everything else about a conversation comes from the metadata delta
        // above.
        Route::post('/sync', SyncController::class)
            ->middleware('throttle:sync')
            ->name('sync');

        Route::post('/conversations/{id}/read', [WatermarkController::class, 'read'])
            ->name('watermarks.read');
        Route::post('/conversations/{id}/delivered', [WatermarkController::class, 'delivered'])
            ->name('watermarks.delivered');
        Route::post('/conversations/{id}/unread', [WatermarkController::class, 'unread'])
            ->name('watermarks.unread');

        // Relayed to the other participants only, never echoed back, holding no server timer
        // and persisting nothing.
        Route::post('/conversations/{id}/typing', TypingController::class)
            ->middleware('throttle:typing')
            ->name('typing');

        Route::post('/problem-reports', [ProblemReportController::class, 'store'])
            ->middleware('throttle:problem-report')
            ->name('problem-reports.store');

        Route::post('/reports', [ReportController::class, 'store'])
            ->middleware('throttle:report')
            ->name('reports.store');
    });
});
