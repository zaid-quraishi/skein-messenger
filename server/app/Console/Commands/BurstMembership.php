<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Actions\Conversations\AddMember;
use App\Actions\Conversations\GroupInviteCode;
use App\Actions\Conversations\LeaveGroup;
use App\Actions\Conversations\RemoveMember;
use App\Actions\Conversations\SetParticipantRole;
use App\Exceptions\ApiException;
use App\Models\User;
use Illuminate\Console\Command;
use Throwable;

class BurstMembership extends Command
{
    protected $signature = 'skein:burst-membership
        {--conversation= : Conversation id to operate on}
        {--actor= : User id performing the operations}
        {--usernames= : Comma-separated usernames to act on; ignored by --op=leave and --op=revoke-invite}
        {--op=add : add | remove | role | leave | revoke-invite}
        {--role=admin : The role to set when --op=role}';

    protected $description = 'Run membership operations through the group actions (concurrency suite)';

    public function handle(): int
    {
        $conversationId = (int) $this->option('conversation');
        $actorId = (int) $this->option('actor');
        $op = (string) $this->option('op');
        $role = (string) $this->option('role');

        if ($conversationId <= 0 || $actorId <= 0 || ! in_array($op, ['add', 'remove', 'role', 'leave', 'revoke-invite'], true)) {
            $this->error('--conversation, --actor and --op=add|remove|role|leave|revoke-invite are required.');

            return self::INVALID;
        }

        $targets = array_values(array_filter(array_map(
            'trim',
            explode(',', (string) $this->option('usernames')),
        ), fn (string $name) => $name !== ''));

        if ($op === 'leave' || $op === 'revoke-invite') {
            // These act on the requester or on the group itself, so there is no
            // username to give.
            $targets = [''];
        }

        $crashes = 0;

        foreach ($targets as $target) {
            try {
                $this->apply($conversationId, $actorId, $op, $target, $role);
                $this->line(implode("\t", ['OK', $op, $target]));
            } catch (ApiException $e) {
                $this->line(implode("\t", ['ERR', $op, $target, $e->errorCode->value, self::rules($e)]));
            } catch (Throwable $e) {
                $crashes++;
                $this->line(implode("\t", [
                    'ERR', $op, $target, 'server_error',
                    str_replace(["\n", "\t"], ' ', $e->getMessage()),
                ]));
            }
        }

        return $crashes > 0 ? self::FAILURE : self::SUCCESS;
    }

    private function apply(int $conversationId, int $actorId, string $op, string $target, string $role): void
    {
        match ($op) {
            'add' => app(AddMember::class)->handle($conversationId, $actorId, $target),
            'remove' => app(RemoveMember::class)->handle($conversationId, $actorId, $this->userId($target)),
            'role' => app(SetParticipantRole::class)->handle($conversationId, $actorId, $this->userId($target), $role),
            'leave' => app(LeaveGroup::class)->handle($conversationId, $actorId),
            'revoke-invite' => app(GroupInviteCode::class)->revoke($conversationId, $actorId),
        };
    }

    /**
     * Remove and set-role take a user id; the option carries usernames so all four operations
     * share one flag. A name that resolves to nobody is a 404, the same answer the endpoints
     * give.
     */
    private function userId(string $username): int
    {
        $id = User::query()->where('username', $username)->whereNotNull('username')->value('id');

        if ($id === null) {
            throw ApiException::notFound();
        }

        return (int) $id;
    }

    private static function rules(ApiException $e): string
    {
        $parts = [];

        foreach ($e->fields as $field => $rules) {
            foreach ($rules as $rule) {
                $parts[] = "{$field}:{$rule}";
            }
        }

        return implode(',', $parts);
    }
}
