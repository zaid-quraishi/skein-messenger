<?php

declare(strict_types=1);

use App\Models\AuthCode;
use App\Models\Conversation;
use App\Models\Device;
use App\Models\Message;
use App\Models\Participant;
use App\Models\User;
use Illuminate\Support\Facades\DB;

/*
 * Factories
 *
 * A fixture that violates a CHECK fails the test that uses it, in that test's own name, and
 * sends whoever reads the failure looking at the wrong code. These assert the fixtures satisfy
 * the schema before anything depends on them.
 */

it('creates every model from its factory', function () {
    expect(User::factory()->create()->exists)->toBeTrue();
    expect(User::factory()->provisional()->create()->username)->toBeNull();
    expect(Device::factory()->create()->exists)->toBeTrue();
    expect(Device::factory()->revoked()->create()->push_token)->toBeNull();
    expect(Device::factory()->connected()->create()->socket_connected_at)->not->toBeNull();
    expect(Conversation::factory()->create()->exists)->toBeTrue();
    expect(Participant::factory()->create()->exists)->toBeTrue();
    expect(Message::factory()->create()->exists)->toBeTrue();
    expect(Message::factory()->deleted()->create()->body)->toBeNull();
    expect(Message::factory()->system()->create()->sender_id)->toBeNull();
    expect(AuthCode::factory()->create()->exists)->toBeTrue();
    expect(AuthCode::factory()->lockedOut()->create()->code_hash)->toBeNull();
});

it('creates a direct conversation with both participant rows and an ordered pair', function () {
    $a = User::factory()->create();
    $b = User::factory()->create();

    $conversation = Conversation::factory()->direct($a, $b)->create();

    expect($conversation->dm_lo_user_id)->toBeLessThanOrEqual($conversation->dm_hi_user_id);

    $members = Participant::query()
        ->where('conversation_id', $conversation->id)
        ->pluck('user_id')
        ->map(fn ($id) => (int) $id)
        ->sort()
        ->values()
        ->all();

    expect($members)->toBe(collect([(int) $a->id, (int) $b->id])->sort()->values()->all());
});

it('collapses saved messages to exactly one participant row', function () {
    $me = User::factory()->create();

    $conversation = Conversation::factory()->direct($me)->create();

    expect($conversation->dm_lo_user_id)->toBe($conversation->dm_hi_user_id);
    expect(Participant::query()->where('conversation_id', $conversation->id)->count())->toBe(1);
});

it('creates a group with an admin creator, member roles and one group_created at seq 1', function () {
    $creator = User::factory()->create();
    $members = User::factory()->count(4)->create();

    $conversation = Conversation::factory()->group($creator, ...$members)->create();

    expect($conversation->type)->toBe('group')
        ->and($conversation->title)->not->toBeNull()
        ->and((int) $conversation->created_by)->toBe((int) $creator->id)
        // conversations_dm_has_pair binds both ways: a group carrying a DM pair could not
        // insert, and could collide on conversations_dm_pair_unique.
        ->and($conversation->dm_lo_user_id)->toBeNull()
        ->and($conversation->dm_hi_user_id)->toBeNull();

    $roles = Participant::query()
        ->where('conversation_id', $conversation->id)
        ->pluck('role', 'user_id')
        ->map(fn ($r) => (string) $r)
        ->all();

    expect($roles)->toHaveCount(5)
        ->and($roles[(int) $creator->id])->toBe('admin');

    foreach ($members as $member) {
        expect($roles[(int) $member->id])->toBe('member');
    }

    $system = Message::query()->where('conversation_id', $conversation->id)->get();

    expect($system)->toHaveCount(1)
        ->and($system[0]->type)->toBe('system')
        ->and((int) $system[0]->seq)->toBe(1)
        ->and(json_decode((string) $system[0]->body, true))
        ->toBe(['k' => 'group_created', 'a' => (int) $creator->id, 'v' => $conversation->title])
        ->and((int) $conversation->last_seq)->toBe(1)
        ->and((int) $conversation->last_rev)->toBe(1);
});

it('ties joined_at to the microsecond across every member written by one call', function () {
    $creator = User::factory()->create();
    $members = User::factory()->count(9)->create();

    // Ten rows in one transaction, exactly as CreateGroup writes them, so succession's
    // `joined_at ASC, user_id ASC` tie-break has something real to break. Without the second
    // key the successor would be whatever the planner returned first.
    $conversation = Conversation::factory()->group($creator, ...$members)->create();

    $stamps = DB::table('participants')
        ->where('conversation_id', $conversation->id)
        ->distinct()
        ->pluck('joined_at')
        ->all();

    expect($stamps)->toHaveCount(1);
});

it('adds withMembers on top of a group as strictly later members', function () {
    $creator = User::factory()->create();

    $conversation = Conversation::factory()->group($creator)->withMembers(6)->create();

    $rows = DB::table('participants')->where('conversation_id', $conversation->id)->get();

    expect($rows)->toHaveCount(7);

    $founders = $rows->where('user_id', (int) $creator->id)->pluck('joined_at')->all();
    $later = $rows->where('user_id', '!=', (int) $creator->id)->pluck('joined_at')->unique()->all();

    expect($later)->toHaveCount(1)
        ->and($later[array_key_first($later)])->toBeGreaterThan($founders[0])
        ->and($rows->where('role', 'admin')->count())->toBe(1);
});

it('advances last_seq, last_rev and the denormalised columns consistently in withMessages', function () {
    $a = User::factory()->create();
    $b = User::factory()->create();

    $conversation = Conversation::factory()->direct($a, $b)->withMessages(37)->create();
    $conversation->refresh();

    $stats = DB::selectOne(
        'select count(*) as rows, max(seq) as max_seq, min(seq) as min_seq,
                count(distinct seq) as distinct_seq,
                count(distinct (sender_id, client_id)) as distinct_sends
           from messages where conversation_id = ?',
        [$conversation->id]
    );

    expect((int) $stats->rows)->toBe(37)
        ->and((int) $stats->max_seq)->toBe(37)
        ->and((int) $stats->min_seq)->toBe(1)
        ->and((int) $stats->distinct_seq)->toBe(37)
        ->and((int) $stats->distinct_sends)->toBe(37)
        ->and((int) $conversation->last_seq)->toBe(37)
        ->and((int) $conversation->last_rev)->toBe(37);

    $newest = Message::query()
        ->where('conversation_id', $conversation->id)
        ->orderByDesc('seq')
        ->firstOrFail();

    expect((int) $conversation->last_message_sender_id)->toBe((int) $newest->sender_id);
    expect($conversation->getAttribute('last_message_preview'))->toBe(mb_substr((string) $newest->body, 0, 120));
});

it('keeps seq contiguous when withMessages is applied to an already-populated conversation', function () {
    $a = User::factory()->create();
    $b = User::factory()->create();

    // afterCreating callbacks are additive and run in order, so the second withMessages must
    // continue at 6 rather than restart at 1 -- otherwise the unique index on
    // (conversation_id, seq) rejects it.
    $conversation = Conversation::factory()->direct($a, $b)->withMessages(5)->withMessages(4)->create();
    $conversation->refresh();

    expect((int) $conversation->last_seq)->toBe(9);
    expect(Message::query()->where('conversation_id', $conversation->id)->count())->toBe(9);
});
