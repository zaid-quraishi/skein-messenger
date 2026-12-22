<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Facades\DB;

/**
 * Mention extraction and resolution.
 *
 * `SendMessage` resolves at send and `EditMessage` re-resolves at edit, and both call this —
 * two regexes drifting apart would make an edit change who a message mentions without the body
 * changing meaningfully, which is the exact class of bug "the server resolves once" exists to
 * prevent.
 */
final class Mentions
{
    private const RUN = '/(?<![A-Za-z0-9_@])@([A-Za-z][A-Za-z0-9_]{1,28}[A-Za-z0-9])(?![A-Za-z0-9_])/';

    /**
     * The candidate handles in a body, lowercased and de-duplicated. Case folds here because
     * usernames are citext — `@Asha` and `@asha` are one person — and the resolver compares
     * lowercase to lowercase.
     *
     * @return list<string>
     */
    public static function candidates(?string $body): array
    {
        if ($body === null || ! str_contains($body, '@')) {
            return [];
        }

        preg_match_all(self::RUN, $body, $matches);

        $handles = [];

        foreach ($matches[1] as $handle) {
            if (! str_contains($handle, '__')) {
                $handles[strtolower($handle)] = true;
            }
        }

        return array_keys($handles);
    }

    /**
     * Resolve candidates against the conversation's CURRENT participants — never against all
     * users, which is the security property: `@someone_not_here` resolves to nothing, so a
     * mention cannot probe whether a username exists. A non-resolving run stays literal text
     * and no row records it.
     *
     * @param  list<string>  $handles
     * @return list<int> user ids, ascending, for deterministic writes
     */
    public static function resolve(int $conversationId, array $handles): array
    {
        if ($handles === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT u.id
              FROM users u
              JOIN participants p ON p.user_id = u.id
                                 AND p.conversation_id = :cid
                                 AND p.left_at IS NULL
             WHERE lower(u.username::text) = ANY(CAST(:handles AS text[]))
               AND u.deleted_at IS NULL
             ORDER BY u.id
        SQL, [
            'cid' => $conversationId,
            'handles' => '{'.implode(',', $handles).'}',
        ]);

        return array_map(static fn (object $row) => (int) $row->id, $rows);
    }
}
