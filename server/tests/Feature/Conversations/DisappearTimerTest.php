<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

/*
 * The disappearing timer
 *
 * Two facts under test. The TIMER is a conversation fact with the pin's authorisation, whose
 * every change is a `timer_changed` system message — the transcript is the audit. The STAMP is
 * a message fact, written once at send from the timer then in force, immutable after, and
 * absent when the timer is off. The sweep that consumes the stamps is `SweepExpiredTest`'s.
 */

function disSet(string $token, int $cid, ?int $seconds): TestResponse
{
    return test()->withToken($token)->putJson("/api/v1/conversations/{$cid}/disappear", ['seconds' => $seconds]);
}

function disTimer(int $cid): ?int
{
    $v = DB::scalar('SELECT disappear_seconds FROM conversations WHERE id = ?', [$cid]);

    return $v === null ? null : (int) $v;
}

function disNewest(int $cid): ?object
{
    return DB::selectOne(
        'SELECT type, body, seq FROM messages WHERE conversation_id = ? ORDER BY seq DESC LIMIT 1',
        [$cid],
    );
}

function disExpiry(int $messageId): ?object
{
    return DB::selectOne('SELECT * FROM message_expiries WHERE message_id = ?', [$messageId]);
}

function disWire(string $token, int $cid, int $messageId): ?array
{
    $response = test()->withToken($token)->postJson('/api/v1/sync', [
        'cursors' => [['cid' => (string) $cid, 'since_rev' => 0]],
    ]);

    foreach ($response->json('d.batches') ?? [] as $batch) {
        foreach ($batch['messages'] ?? [] as $message) {
            if ((int) $message['id'] === $messageId) {
                return $message;
            }
        }
    }

    return null;
}

it('sets and clears from either side of a DM, minting the system message', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    disSet($asha, $cid, 86_400)->assertNoContent();

    expect(disTimer($cid))->toBe(86_400);

    $event = disNewest($cid);
    expect($event->type)->toBe('system')
        ->and($event->body)->toContain('timer_changed')
        ->and($event->body)->toContain('"v":"86400"');

    // The OTHER side clears it — a DM has no admin, both people are the conversation — and off
    // is v:'' rather than a missing key, so the reading client renders "turned off" instead of
    // guessing.
    disSet($ravi, $cid, null)->assertNoContent();

    expect(disTimer($cid))->toBeNull()
        ->and(disNewest($cid)->body)->toContain('"v":""');
});

it('gates a group on admin, folding the refusal into 404', function () {
    ['ravi' => $ravi, 'asha' => $asha] = pair();
    $gid = (int) createGroup($ravi, ['asha'])->assertCreated()->json('conversation.id');

    disSet($asha, $gid, 86_400)->assertNotFound();
    expect(disTimer($gid))->toBeNull();

    disSet($ravi, $gid, 604_800)->assertNoContent();
    expect(disTimer($gid))->toBe(604_800);
});

it('refuses a duration outside the offered three as permanently invalid', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    foreach ([1, 60, 3_600, 86_401, -86_400] as $bad) {
        disSet($ravi, $cid, $bad)->assertStatus(422);
    }

    expect(disTimer($cid))->toBeNull();
    // No refusal minted a system message: the fresh DM still holds nothing.
    expect(disNewest($cid))->toBeNull();
});

it('treats re-setting the held value as a no-op that consumes no seq', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    disSet($ravi, $cid, 86_400)->assertNoContent();
    $seq = (int) disNewest($cid)->seq;

    disSet($ravi, $cid, 86_400)->assertNoContent();

    expect((int) disNewest($cid)->seq)->toBe($seq)
        ->and(disTimer($cid))->toBe(86_400);
});

it('answers a stranger with the same 404 a bad id gets', function () {
    ['cid' => $cid] = pair();
    ['token' => $mallory] = signIn('dis-stranger@example.com', 'dis_stranger');

    disSet($mallory, $cid, 86_400)->assertNotFound();
    disSet($mallory, 999_999, 86_400)->assertNotFound();
});

it('rides the conversation delta as disappear_seconds', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'cid' => $cid] = pair();

    disSet($ravi, $cid, 7_776_000)->assertNoContent();

    expect(conversationIn(delta($asha), $cid)['disappear_seconds'])->toBe(7_776_000);
});

it('stamps a send under the timer, and only under it', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $before = (int) send($ravi, $cid, 'no timer yet')->json('d.message_id');
    expect(disExpiry($before))->toBeNull();

    disSet($ravi, $cid, 86_400)->assertNoContent();

    $under = (int) send($ravi, $cid, 'under the timer')->json('d.message_id');
    $stamp = disExpiry($under);
    $created = DB::selectOne('SELECT created_at FROM messages WHERE id = ?', [$under]);

    expect($stamp)->not->toBeNull()
        // created_at + exactly the timer, computed over the stored milliseconds.
        ->and((float) DB::scalar(
            'SELECT EXTRACT(EPOCH FROM (?::timestamptz - ?::timestamptz))',
            [$stamp->expires_at, $created->created_at],
        ))->toBe(86_400.0)
        // The earlier message was not retro-stamped.
        ->and(disExpiry($before))->toBeNull();

    // The wire carries it, absent-when-none. `disWire` is `pollMessage`'s sync walk,
    // redeclared under this file's prefix for the namespace rule.
    expect(disWire($ravi, $cid, $under))->toHaveKey('expires_at')
        ->and(disWire($ravi, $cid, $before))->not->toHaveKey('expires_at');
});

it('keeps the stamp a message was born under when the timer later changes', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    disSet($ravi, $cid, 86_400)->assertNoContent();
    $day = (int) send($ravi, $cid, 'a day')->json('d.message_id');

    disSet($ravi, $cid, 604_800)->assertNoContent();
    $week = (int) send($ravi, $cid, 'a week')->json('d.message_id');

    disSet($ravi, $cid, null)->assertNoContent();
    $forever = (int) send($ravi, $cid, 'forever')->json('d.message_id');

    $secondsFor = fn (int $id): float => (float) DB::scalar(
        'SELECT EXTRACT(EPOCH FROM (e.expires_at - m.created_at))
           FROM message_expiries e JOIN messages m ON m.id = e.message_id
          WHERE e.message_id = ?',
        [$id],
    );

    expect($secondsFor($day))->toBe(86_400.0)
        ->and($secondsFor($week))->toBe(604_800.0)
        ->and(disExpiry($forever))->toBeNull();
});

it('folds a blocked DM into the same 404 a stranger gets, both directions', function () {
    ['ravi' => $ravi, 'asha' => $asha, 'ravi_id' => $raviId, 'asha_id' => $ashaId, 'cid' => $cid] = pair();

    // Asha blocks Ravi. The BLOCKED side cannot ring her chat list by toggling the timer —
    // this is the first DM-capable mutation that bumps `last_seq` and mints a transcript row,
    // so it takes `SendMessage`'s own conjunct.
    test()->withToken($asha)->putJson("/api/v1/blocks/{$raviId}")->assertNoContent();

    disSet($ravi, $cid, 86_400)->assertNotFound();

    // And the BLOCKER's side refuses symmetrically, exactly as a send does: a block suspends
    // the conversation as a shared surface, for both people.
    disSet($asha, $cid, 86_400)->assertNotFound();

    expect(disTimer($cid))->toBeNull()
        ->and(disNewest($cid))->toBeNull();

    // Unblocking restores the setting surface with nothing lost.
    test()->withToken($asha)->deleteJson("/api/v1/blocks/{$raviId}")->assertNoContent();
    disSet($ravi, $cid, 86_400)->assertNoContent();
    expect(disTimer($cid))->toBe(86_400);
});
