<?php

declare(strict_types=1);

use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Tests\Support\Media;

/*
 * Lifecycle
 *
 * What is IN the corpus, what leaves it, and what was never in it.
 */

/** A term no other row in the database could carry. */
function searchLifeNonce(): string
{
    return 'zqv'.Str::lower(Str::random(12));
}

it('never returns a system message, even though the index holds one', function () {
    ['token' => $ravi] = signIn('ravi@example.com', 'ravi_k');
    signIn('asha@example.com', 'asha');

    $cid = (int) createGroup($ravi, ['asha'])->assertCreated()->json('conversation.id');

    $term = searchLifeNonce();

    test()->withToken($ravi)
        ->putJson("/api/v1/conversations/{$cid}/title", ['title' => "Sunday {$term}"])
        ->assertNoContent();

    $system = DB::table('messages')
        ->where('conversation_id', $cid)
        ->where('type', 'system')
        ->where('body', 'like', "%{$term}%")
        ->first();

    /*
     * The row EXISTS and its body carries the term -- so this is not a test that would pass on
     * an empty table. The exclusion is `m.type <> 'system'` at QUERY time, deliberately, and
     * the GIN index is deliberately non-partial: which rows are *searchable* is a product
     * decision that will change ("when did Alice join" is a plausible next quarter), and a
     * product decision baked into an index on the hot table is a CONCURRENTLY migration to
     * reverse.
     */
    expect($system)->not->toBeNull();
    expect(searchIds($ravi, $term))->toBe([]);

    // And it really is in the index -- the expression the endpoint's query uses matches it.
    // Only the type predicate is keeping it out.
    $matched = DB::selectOne(
        "SELECT count(*) AS n FROM messages WHERE id = ? AND to_tsvector('simple', body) @@ to_tsquery('simple', ?)",
        [$system->id, "'{$term}':*"],
    );

    expect((int) $matched->n)->toBe(1);
});

it('drops a message out of the identical query the moment it is deleted', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $term = searchLifeNonce();

    $kept = (int) send($ravi, $cid, "kept {$term}")->assertCreated()->json('d.message_id');
    $doomed = (int) send($ravi, $cid, "doomed {$term}")->assertCreated()->json('d.message_id');

    expect(searchIds($ravi, $term))->toBe([$doomed, $kept]);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$doomed}")->assertOk();

    // Same query, same caller, one row fewer -- and the tombstone's own row is still there,
    // carrying its seq.
    expect(searchIds($ravi, $term))->toBe([$kept]);
    expect(DB::table('messages')->where('id', $doomed)->exists())->toBeTrue();
});

it('makes the destroyed body unfindable by the word only it carried', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $secret = searchLifeNonce();

    $id = (int) send($ravi, $cid, "the secret is {$secret}")->assertCreated()->json('d.message_id');

    expect(searchIds($ravi, $secret))->toBe([$id]);

    test()->withToken($ravi)->deleteJson("/api/v1/messages/{$id}")->assertOk();

    /*
     * A privacy assertion, not a cosmetic one. `messages_deleted_has_no_body` nulls the body
     * inside the delete's own transaction, and `to_tsvector('simple', NULL)` contributes no
     * GIN entries -- so the tombstone leaves the index by construction rather than by a sweep
     * anybody has to remember to run.
     */
    expect(searchIds($ravi, $secret))->toBe([]);
    expect(DB::table('messages')->where('id', $id)->value('body'))->toBeNull();
});

it('makes an edited message searchable in its new form only', function () {
    ['ravi' => $ravi, 'cid' => $cid] = pair();

    $nonce = searchLifeNonce();
    $before = "alpha{$nonce}";
    $after = "beta{$nonce}";

    $id = (int) send($ravi, $cid, "we said {$before}")->assertCreated()->json('d.message_id');

    expect(searchIds($ravi, $before))->toBe([$id]);

    test()->withToken($ravi)
        ->patchJson("/api/v1/messages/{$id}", [
            'v' => 1,
            't' => 'msg.edit',
            'd' => ['body' => "we said {$after}"],
        ])->assertOk();

    /*
     * The index is on the EXPRESSION over `body`, so Postgres recomputed it on the edit's own
     * UPDATE.
     */
    expect(searchIds($ravi, $before))->toBe([]);
    expect(searchIds($ravi, $after))->toBe([$id]);
});

it('matches a media caption exactly as it matches a text body', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = searchLifeNonce();

    $attachment = Media::attachment($raviId, 'image');

    $media = (int) Media::send($ravi, $cid, $attachment->id, 'media', ['body' => "the cake {$term}"])
        ->assertCreated()->json('d.message_id');

    $text = (int) send($ravi, $cid, "the cake {$term}")->assertCreated()->json('d.message_id');

    // One column, one validator, one corpus. A caption IS a body.
    expect(searchIds($ravi, $term))->toBe([$text, $media]);
    expect(DB::table('messages')->where('id', $media)->value('type'))->toBe('media');
});

it('never matches a voice note, because it carries no body', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $term = searchLifeNonce();

    $voice = Media::attachment($raviId, 'voice');

    $voiceId = (int) Media::send($ravi, $cid, $voice->id, 'voice')
        ->assertCreated()->json('d.message_id');

    $text = (int) send($ravi, $cid, "a note about {$term}")->assertCreated()->json('d.message_id');

    expect(DB::table('messages')->where('id', $voiceId)->value('body'))->toBeNull();

    // No transcription, no image text extraction, no attachment-metadata search -- recorded
    // accepted gaps, asserted here rather than assumed.
    expect(searchIds($ravi, $term))->toBe([$text]);

    // ...and no term whatsoever reaches it.
    foreach (['voice', 'note', 'audio', 'ogg'] as $word) {
        expect(searchIds($ravi, $word))->not->toContain($voiceId);
    }
});

it('finds an uncaptioned media message by no term at all', function () {
    ['ravi' => $ravi, 'ravi_id' => $raviId, 'cid' => $cid] = pair();

    $attachment = Media::attachment($raviId, 'image');

    $id = (int) Media::send($ravi, $cid, $attachment->id, 'media')
        ->assertCreated()->json('d.message_id');

    expect(DB::table('messages')->where('id', $id)->value('body'))->toBeNull();

    foreach (['image', 'photo', 'jpeg', 'attachment'] as $word) {
        expect(searchIds($ravi, $word))->not->toContain($id);
    }
});
