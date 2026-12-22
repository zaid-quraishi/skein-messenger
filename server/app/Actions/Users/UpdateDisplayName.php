<?php

declare(strict_types=1);

namespace App\Actions\Users;

use App\Exceptions\ApiException;
use App\Models\User;
use App\Support\DisplayNames;
use App\Support\ErrorCode;
use App\Support\Text;
use Illuminate\Support\Facades\DB;

/**
 * The two mutable fields on a profile after completion -- `display_name` and `about` -- written
 * as one partial update.
 *
 * `username` stays immutable: it is the exact-match lookup key group creation resolves against
 * and the `@name` other users hold in their heads, and `CompleteProfile`'s `username IS NULL`
 * guard is the rule that keeps it so.
 */
final class UpdateDisplayName
{
    /**
     * @param  array{display_name?: string|null, about?: string|null}  $fields
     *
     * @throws ApiException 422 validation_failed -- the same refusal shape
     *                      CompleteProfile's request rules produce for the same field
     */
    public function handle(User $user, array $fields): User
    {
        // `array_key_exists` and never `isset`, which is the whole partial update in one line:
        // `isset` reports false for `about => null`, so it would read a CLEAR as an ABSENCE
        // and silently keep the old text.
        $setName = array_key_exists('display_name', $fields);
        $setAbout = array_key_exists('about', $fields);

        // Neither field named is not an edit.
        if (! $setName && ! $setAbout) {
            return $user;
        }

        $displayName = $setName ? $this->displayName($fields['display_name']) : null;
        $about = $setAbout ? $this->about($fields['about']) : null;

        /*
         * ONE statement, both fields, in the shape `VerifyAuthCode` already uses for a
         * conditional column write: the SET list is fixed SQL and the choice of which columns
         * move is a binding, so nothing assembles this text at runtime.
         *
         * The `'1'`/`'0'` strings are the house workaround `SearchMessages` states in its own
         * words -- Laravel binds a non-int as PDO::PARAM_STR, so a PHP `false` reaches
         * Postgres as '' and `CAST('' AS boolean)` raises 22P02.
         */
        // `AND deleted_at IS NULL` -- see `UploadAvatar::set()`'s identical guard for why a
        // zero-rows result here means the account was deleted mid-flight rather than "no such
        // user".
        $affected = DB::update(<<<'SQL'
            UPDATE users
               SET display_name = CASE WHEN CAST(:set_name AS boolean)
                                       THEN CAST(:display_name AS varchar) ELSE display_name END,
                   about        = CASE WHEN CAST(:set_about AS boolean)
                                       THEN CAST(:about AS varchar) ELSE about END,
                   updated_at   = now()
             WHERE id = :id AND deleted_at IS NULL
        SQL, [
            'set_name' => $setName ? '1' : '0',
            'display_name' => $displayName,
            'set_about' => $setAbout ? '1' : '0',
            'about' => $about,
            'id' => $user->id,
        ]);

        if ($affected === 0) {
            throw ApiException::of(ErrorCode::Unauthenticated);
        }

        return $user->refresh();
    }

    private function displayName(mixed $value): string
    {
        $trimmed = DisplayNames::normalise($value);

        if (! DisplayNames::isValid($trimmed)) {
            throw ApiException::validation(['display_name' => ['Between 1 and 50 characters, no control or zero-width characters.']]);
        }

        return $trimmed;
    }

    /**
     * `DisplayNames`' rule at a different bound, and deliberately not a call into
     * `DisplayNames`: an about text is not a display name, and reaching through that class for
     * one would be a name that lies about what the caller is doing ({@see Text}'s own argument
     * for why the set moved).
     */
    private function about(mixed $value): ?string
    {
        if ($value === null) {
            return null;
        }

        $trimmed = trim(is_string($value) ? $value : '');
        $max = (int) config('skein.profile.about_max');

        if ($trimmed === '' || mb_strlen($trimmed, 'UTF-8') > $max || preg_match(Text::FORBIDDEN, $trimmed) === 1) {
            throw ApiException::validation(['about' => ["Between 1 and {$max} characters, no line breaks, control or zero-width characters."]]);
        }

        return $trimmed;
    }
}
