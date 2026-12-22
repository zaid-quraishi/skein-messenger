<?php

declare(strict_types=1);

namespace Database\Factories;

use App\Actions\Messaging\CreateSystemMessage;
use App\Models\Conversation;
use App\Models\Message;
use App\Models\Participant;
use App\Models\User;
use App\Support\SystemEvent;
use Illuminate\Database\Eloquent\Factories\Factory;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

class ConversationFactory extends Factory
{
    /**
     * The default is the creator's own Saved Messages: lo = hi = self. Not an arbitrary choice
     * -- conversations_dm_has_pair rejects a 'dm' row with a null pair, so a factory whose
     * default state left the pair unset could not insert at all. Saved Messages is the one DM
     * that needs exactly one user, which makes it the only valid zero-argument default.
     */
    public function definition(): array
    {
        return [
            'type' => 'dm',
            'title' => null,
            'avatar_url' => null,
            'created_by' => User::factory(),
            // Resolved after created_by: Laravel passes the already-resolved attributes into
            // dependent closures, so this is one user, not three.
            'dm_lo_user_id' => fn (array $attributes) => $attributes['created_by'],
            'dm_hi_user_id' => fn (array $attributes) => $attributes['created_by'],
            'last_message_at' => now(),
            'last_message_preview' => null,
            'last_message_sender_id' => null,
        ];
    }

    /**
     * The participant row for the default (Saved Messages) state. `direct()` replaces this
     * wholesale, and afterCreating callbacks are additive, so the firstOrCreate in both is
     * what keeps them from fighting.
     */
    public function configure(): static
    {
        return $this->afterCreating(function (Conversation $conversation) {
            if ($conversation->dm_lo_user_id === null) {
                return;
            }

            foreach (array_unique([(int) $conversation->dm_lo_user_id, (int) $conversation->dm_hi_user_id]) as $userId) {
                Participant::query()->firstOrCreate(
                    ['conversation_id' => $conversation->id, 'user_id' => $userId],
                    ['role' => 'member', 'joined_at' => now()]
                );
            }
        });
    }

    /**
     * A DM between two users, with both participant rows created.
     *
     * `lo`/`hi` are assigned by id rather than by argument order, because
     * conversations_dm_pair_ordered requires dm_lo_user_id <= dm_hi_user_id and
     * conversations_dm_pair_unique is declared on that ordered pair.
     */
    public function direct(User $a, ?User $b = null): static
    {
        $b ??= $a; // lo = hi = self is Saved Messages, not a special case.

        $lo = (int) min($a->id, $b->id);
        $hi = (int) max($a->id, $b->id);

        return $this->state(fn () => [
            'type' => 'dm',
            'title' => null,
            'created_by' => $a->id,
            'dm_lo_user_id' => $lo,
            'dm_hi_user_id' => $hi,
        ]);
        // The participant rows come from configure()'s afterCreating hook, which reads the
        // pair off the created row -- one implementation for both the default Saved Messages
        // state and this one.
    }

    /**
     * A group: the creator as `admin`, every named member as `member`, and the `group_created`
     * system message at seq 1.
     *
     * `dm_lo_user_id` / `dm_hi_user_id` are forced back to NULL, which the default state fills
     * in. That is not tidiness -- `conversations_dm_has_pair` binds both ways, so a `group` row
     * carrying a DM pair cannot insert at all, and a group that could carry one could collide
     * on `conversations_dm_pair_unique` with a real DM.
     */
    public function group(User $creator, User ...$members): static
    {
        return $this
            ->state(fn () => [
                'type' => 'group',
                'title' => 'Sunday football',
                'created_by' => $creator->id,
                'dm_lo_user_id' => null,
                'dm_hi_user_id' => null,
            ])
            ->afterCreating(function (Conversation $conversation) use ($creator, $members) {
                $ids = array_values(array_unique(array_map(
                    fn (User $u) => (int) $u->id,
                    [$creator, ...$members],
                )));

                self::seatAll($conversation, $ids, (int) $creator->id);

                app(CreateSystemMessage::class)->handle(
                    (int) $conversation->id,
                    SystemEvent::groupCreated((int) $creator->id, (string) $conversation->title),
                );

                $conversation->refresh();
            });
    }

    /**
     * n further members, for the 500-cap and succession cases.
     *
     * Chain after `group()`: `->group($creator)->withMembers(499)` is a group at the cap. The
     * n users are created here rather than asked for, because a caller that had to mint 499
     * users itself would write this loop instead.
     */
    public function withMembers(int $n): static
    {
        return $this->afterCreating(function (Conversation $conversation) use ($n) {
            if ($n < 1) {
                return;
            }

            $ids = User::factory()->count($n)->create()
                ->map(fn (User $u) => (int) $u->id)
                ->all();

            self::seatAll($conversation, $ids, admin: null);
        });
    }

    /**
     * Every participant row for one call written in one transaction sharing one timestamp,
     * identical to the microsecond.
     *
     * That tie is the point, not an artefact. Production writes a group's initial members in a
     * single multi-row insert whose `now()` is the transaction timestamp, so ten initial
     * members share a `joined_at` exactly
     *
     * @param  list<int>  $userIds
     */
    private static function seatAll(Conversation $conversation, array $userIds, ?int $admin): void
    {
        if ($userIds === []) {
            return;
        }

        $at = now()->format('Y-m-d H:i:s.uP');

        DB::transaction(fn () => DB::table('participants')->insert(array_map(fn (int $id) => [
            'conversation_id' => $conversation->id,
            'user_id' => $id,
            'role' => $id === $admin ? 'admin' : 'member',
            'joined_at' => $at,
            'updated_at' => $at,
        ], $userIds)));
    }

    /**
     * n text messages at seq 1..n from the conversation's participants, with the counters and
     * the denormalised chat-list columns advanced consistently.
     */
    public function withMessages(int $n, ?User $sender = null): static
    {
        return $this->afterCreating(function (Conversation $conversation) use ($n, $sender) {
            if ($n < 1) {
                return;
            }

            $senders = $sender !== null
                ? [(int) $sender->id]
                : Participant::query()
                    ->where('conversation_id', $conversation->id)
                    ->pluck('user_id')
                    ->map(fn ($id) => (int) $id)
                    ->all();

            if ($senders === []) {
                $senders = [(int) $conversation->created_by];
            }

            $base = (int) $conversation->last_seq;
            $rows = [];
            $lastBody = null;
            $lastSender = null;

            for ($i = 1; $i <= $n; $i++) {
                $lastBody = 'fixture message '.($base + $i);
                $lastSender = $senders[($i - 1) % count($senders)];

                $rows[] = [
                    'conversation_id' => $conversation->id,
                    'sender_id' => $lastSender,
                    'sender_device_id' => null,
                    'client_id' => (string) Str::uuid(),
                    'parent_message_id' => null,
                    'seq' => $base + $i,
                    'rev' => $base + $i,
                    'type' => 'text',
                    'body' => $lastBody,
                    'created_at' => now()->addMilliseconds($i),
                ];
            }

            foreach (array_chunk($rows, 500) as $chunk) {
                Message::query()->insert($chunk);
            }

            $last = $rows[count($rows) - 1];

            DB::table('conversations')->where('id', $conversation->id)->update([
                'last_seq' => $base + $n,
                'last_rev' => $base + $n,
                'last_message_at' => $last['created_at'],
                'last_message_preview' => mb_substr((string) $lastBody, 0, 120),
                'last_message_sender_id' => $lastSender,
                'updated_at' => now(),
            ]);

            $conversation->refresh();
        });
    }
}
