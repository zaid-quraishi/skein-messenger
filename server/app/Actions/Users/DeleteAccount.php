<?php

declare(strict_types=1);

namespace App\Actions\Users;

use App\Actions\Conversations\LeaveGroup;
use App\Actions\Devices\RevokeDevice;
use App\Exceptions\ApiException;
use App\Jobs\EraseSavedMessages;
use App\Models\Device;
use App\Models\User;
use App\Support\ErrorCode;
use App\Support\EventLog;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;

final class DeleteAccount
{
    public function __construct(
        private readonly RevokeDevice $revoke,
        private readonly LeaveGroup $leaveGroup,
    ) {}

    /**
     * @throws ApiException 422 validation_failed, fields.confirm of
     *                      ["required"] or ["mismatch"] -- checked BEFORE the
     *                      row is locked, so a refusal changes nothing, as
     *                      every other refusal on this route already
     *                      guarantees by never reaching a write.
     */
    public function handle(User $user, mixed $confirm): void
    {
        $this->assertConfirmed($user, $confirm);

        DB::transaction(function () use ($user): void {
            $row = DB::selectOne(
                'SELECT deleted_at, avatar_url FROM users WHERE id = :id FOR NO KEY UPDATE',
                ['id' => $user->id],
            );

            // The row-lock no-op: a racing second device, or a retry of a call whose 204 was
            // lost.
            if ($row === null || $row->deleted_at !== null) {
                return;
            }

            $this->deleteScheduledMessages((int) $user->id);
            $this->revokeDevices((int) $user->id);
            $this->leaveGroups((int) $user->id);
            $this->touchConversations((int) $user->id);
            $this->clearDrafts((int) $user->id);
            $storageKeys = $this->deleteStories((int) $user->id);
            $this->deletePersonalArtifacts((int) $user->id);
            $this->nullIdentity((int) $user->id);

            $previousAvatarUrl = $row->avatar_url;

            DB::afterCommit(function () use ($user, $previousAvatarUrl, $storageKeys): void {
                UploadAvatar::unlink($previousAvatarUrl);

                $disk = Storage::disk((string) config('skein.media.disk'));

                foreach ($storageKeys as $key) {
                    $disk->delete($key);
                }

                EraseSavedMessages::dispatch((int) $user->id);

                EventLog::write('account.deleted', ['user_id' => (int) $user->id]);
            });
        }, attempts: 1);
    }

    /**
     * Trimmed, one leading `@` removed (at most one -- `ltrim` would strip every one a user
     * mashed in), compared case-insensitively against the CURRENT username.
     * `hasCompleteProfile()` guarantees `username` is not null on every account that can reach
     * this route (`profile.complete` sits in front of it), so the comparison is against a real
     * string.
     */
    private function assertConfirmed(User $user, mixed $confirm): void
    {
        if (! is_string($confirm) || trim($confirm) === '') {
            throw ApiException::validation(['confirm' => ['required']]);
        }

        $trimmed = trim($confirm);

        if (str_starts_with($trimmed, '@')) {
            $trimmed = substr($trimmed, 1);
        }

        $normalised = mb_strtolower($trimmed, 'UTF-8');
        $username = mb_strtolower((string) $user->username, 'UTF-8');

        if ($normalised === '' || $normalised !== $username) {
            throw ApiException::validation(['confirm' => ['mismatch']]);
        }
    }

    /** Step 1 of the row-by-row table: every live device, through the existing revoker. */
    private function revokeDevices(int $userId): void
    {
        $devices = Device::query()
            ->where('user_id', $userId)
            ->whereNull('revoked_at')
            ->get();

        foreach ($devices as $device) {
            $this->revoke->handle($device);
        }
    }

    private function leaveGroups(int $userId): void
    {
        $groupIds = DB::select(<<<'SQL'
            SELECT p.conversation_id
              FROM participants p
              JOIN conversations c ON c.id = p.conversation_id
             WHERE p.user_id = :me AND p.left_at IS NULL AND c.type = 'group'
             ORDER BY p.conversation_id ASC
        SQL, ['me' => $userId]);

        foreach ($groupIds as $row) {
            try {
                $this->leaveGroup->handle((int) $row->conversation_id, $userId);
            } catch (ApiException $e) {
                if ($e->errorCode !== ErrorCode::NotFound) {
                    throw $e;
                }
            }
        }
    }

    /** Every scheduled message the account owns, unconditionally. */
    private function deleteScheduledMessages(int $userId): void
    {
        DB::delete('DELETE FROM scheduled_messages WHERE sender_id = :me', ['me' => $userId]);
    }

    /**
     * Hard delete, `StoryController::destroy()`'s own shape: `story_views` cascades, and the
     * file goes after commit.
     *
     * @return list<string> storage keys to unlink after commit
     */
    private function deleteStories(int $userId): array
    {
        $keys = array_values(array_filter(array_map(
            fn (object $row) => $row->storage_key === null ? null : (string) $row->storage_key,
            DB::select('SELECT storage_key FROM stories WHERE user_id = :me', ['me' => $userId]),
        )));

        DB::delete('DELETE FROM stories WHERE user_id = :me', ['me' => $userId]);

        return $keys;
    }

    private function clearDrafts(int $userId): void
    {
        DB::update(
            'UPDATE participants SET draft = NULL, draft_updated_at = NULL WHERE user_id = :me',
            ['me' => $userId],
        );
    }

    private function deletePersonalArtifacts(int $userId): void
    {
        DB::delete('DELETE FROM folders WHERE user_id = :me', ['me' => $userId]);
        DB::delete('DELETE FROM message_stars WHERE user_id = :me', ['me' => $userId]);
        DB::delete('DELETE FROM blocks WHERE blocker_id = :me', ['me' => $userId]);
    }

    private function nullIdentity(int $userId): void
    {
        DB::update(<<<'SQL'
            UPDATE users
               SET display_name = NULL,
                   avatar_url   = NULL,
                   about        = NULL,
                   email        = NULL,
                   phone        = NULL,
                   pin_hash     = NULL,
                   deleted_at   = clock_timestamp(),
                   updated_at   = clock_timestamp()
             WHERE id = :me
        SQL, ['me' => $userId]);
    }

    /** `clock_timestamp()`, not `now()` -- see `nullIdentity()`'s docblock. */
    private function touchConversations(int $userId): void
    {
        DB::update(<<<'SQL'
            UPDATE conversations
               SET updated_at = clock_timestamp()
             WHERE id IN (SELECT conversation_id FROM participants WHERE user_id = :me)
        SQL, ['me' => $userId]);
    }
}
