<?php

declare(strict_types=1);

namespace Tests\Support;

use App\Models\Attachment;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;

/** The two things every media test needs, in one autoloaded place. */
final class Media
{
    /**
     * The row an accepted upload leaves behind: unbound, live, owned by `$uploaderId`, of
     * `$kind`.
     *
     * It is built by the factory rather than by driving `POST /attachments` because the
     * binding is what is under test here and the upload pipeline is a separate group -- and
     * because every state a binding test needs (aged past the TTL, already bound, evicted) is
     * a state no upload can produce on demand.
     *
     * @param  array<string, mixed>  $overrides
     */
    public static function attachment(int $uploaderId, string $kind = 'image', array $overrides = []): Attachment
    {
        return Attachment::factory()
            ->{$kind}()
            ->create(['uploader_id' => $uploaderId] + $overrides);
    }

    /**
     * A media or voice send, in the envelope shape the endpoint reads.
     *
     * `$caption` is passed through untouched, including `null`, so a test can distinguish
     * "omitted the key" from "sent an empty string" -- which are two different assertions in
     * the caption rules and must not be collapsed here.
     *
     * @param  array<string, mixed>  $d  extra `d` keys, e.g. an explicit body
     */
    public static function send(
        string $token,
        int $conversationId,
        int|string|array|null $attachmentId,
        string $type = 'media',
        array $d = [],
        ?string $clientId = null,
    ): TestResponse {
        return test()->withToken($token)->postJson("/api/v1/conversations/{$conversationId}/messages", [
            'v' => 1,
            't' => 'msg.send',
            'client_id' => $clientId ?? (string) Str::uuid(),
            'cid' => (string) $conversationId,
            'd' => ['type' => $type, 'attachment_id' => $attachmentId] + $d,
        ]);
    }

    /**
     * `POST /attachments/{id}/derive` -- forwarding's only server-side seam.
     *
     * The id is passed through untouched, including a non-numeric one, because "an identifier
     * matching nothing" and "an identifier that is not a number" must be the same
     * indistinguishable refusal and a test has to be able to send both.
     */
    public static function derive(string $token, int|string $sourceId): TestResponse
    {
        return test()->withToken($token)->postJson("/api/v1/attachments/{$sourceId}/derive");
    }

    /**
     * The raw attachment row, storage keys included -- which the model hides from every
     * array/JSON cast and the wire object never carries, so a test asserting that two rows
     * name ONE file has to read the table directly.
     *
     * Null when the row is gone, because "the orphan sweep hard-deleted it" is an assertion
     * this has to be able to express.
     */
    public static function row(int $attachmentId): ?object
    {
        return DB::table('attachments')->find($attachmentId);
    }

    /**
     * Everything a refused send must leave exactly as it found it, in one value.
     *
     * "A refused send changes nothing" is asserted mechanically -- snapshot, refuse, snapshot,
     * compare -- rather than by remembering which of the four denormalised columns each
     * refusal might have touched. `last_seq` catches a consumed allocation and the message
     * count catches a row that committed behind a rolled-back binding.
     *
     * @return array<string, mixed>
     */
    public static function conversationState(int $conversationId): array
    {
        $row = DB::table('conversations')->find($conversationId);

        return [
            'last_seq' => (int) $row->last_seq,
            'last_rev' => (int) $row->last_rev,
            'last_message_at' => $row->last_message_at,
            'last_message_preview' => $row->last_message_preview,
            'last_message_sender_id' => $row->last_message_sender_id,
            'messages' => DB::table('messages')->where('conversation_id', $conversationId)->count(),
        ];
    }
}
