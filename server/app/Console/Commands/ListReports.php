<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Support\Present;
use Carbon\CarbonImmutable;
use Illuminate\Console\Command;
use Illuminate\Support\Facades\DB;
use Throwable;

/**
 * `skein:reports` -- the operator's whole interface to the report table.
 *
 * There IS NO ADMIN PANEL IN this CODEBASE, and `ContentLeakTest` has a test whose job is to
 * keep it that way: Filament is asserted absent, because an admin surface is a surface that can
 * render `messages.body`. So the operator tool for reports is a command, which is greppable,
 * scriptable, needs no UI to be right, and reads nothing this file did not name.
 *
 *     id  created_at  reporter_id  reporter  reported_id  reported  reason
 *     conversation_id  message_id  note
 */
class ListReports extends Command
{
    protected $signature = 'skein:reports
        {--since= : Only reports at or after this instant -- anything Carbon parses ("2026-09-01", "-7 days", "yesterday")}
        {--user= : Only reports ABOUT this user -- a numeric id, or a username with or without the @}';

    protected $description = 'List reports newest first: reporter, reported user, reason, note and the ids';

    public function handle(): int
    {
        $where = [];
        $bindings = [];

        $since = (string) ($this->option('since') ?? '');

        if ($since !== '') {
            try {
                $at = CarbonImmutable::parse($since);
            } catch (Throwable) {
                $this->error("--since is not a time this can parse: {$since}");

                return self::FAILURE;
            }

            $where[] = 'r.created_at >= CAST(:since AS timestamptz)';
            $bindings['since'] = $at->toIso8601String();
        }

        $user = (string) ($this->option('user') ?? '');

        if ($user !== '') {
            $id = $this->resolveUser($user);

            if ($id === null) {
                $this->error("--user names nobody: {$user}");

                return self::FAILURE;
            }

            $where[] = 'r.reported_user_id = :uid';
            $bindings['uid'] = $id;
        }

        $rows = DB::select($this->query($where), $bindings);

        if ($rows === []) {
            $this->info('no reports');

            return self::SUCCESS;
        }

        $this->line(implode("\t", [
            'id', 'created_at', 'reporter_id', 'reporter',
            'reported_id', 'reported', 'reason', 'conversation_id',
            'message_id', 'note',
        ]));

        foreach ($rows as $row) {
            $this->line(implode("\t", [
                (string) $row->id,
                (string) Present::stamp($row->created_at),
                (string) $row->reporter_id,
                self::handleOf($row->reporter_username),
                (string) $row->reported_user_id,
                self::handleOf($row->reported_username),
                (string) $row->reason,
                self::orDash($row->conversation_id),
                self::orDash($row->message_id),
                self::oneLine($row->note),
            ]));
        }

        return self::SUCCESS;
    }

    /**
     * `LEFT JOIN users`, not an inner join, and the two nullable ids stay nullable in the
     * output. Both are true to the schema: the user keys CASCADE (so a joined row is always
     * there while the report is) but the conversation and message keys SET NULL, because a
     * report survives the disappearance of the context it happened in. A listing that dropped
     * those rows would hide exactly the reports whose context is gone.
     *
     * @param  list<string>  $where
     */
    private function query(array $where): string
    {
        $filter = $where === [] ? '' : 'WHERE '.implode(' AND ', $where);

        return <<<SQL
            SELECT r.id, r.created_at, r.reason, r.note,
                   r.reporter_id, r.reported_user_id, r.conversation_id, r.message_id,
                   reporter.username AS reporter_username,
                   reported.username AS reported_username
              FROM reports r
              LEFT JOIN users reporter ON reporter.id = r.reporter_id
              LEFT JOIN users reported ON reported.id = r.reported_user_id
              {$filter}
             ORDER BY r.created_at DESC, r.id DESC
        SQL;
    }

    /**
     * An id or a handle. `users.username` is `citext`, so the lookup is case-insensitive
     * without a `lower()` that would defeat its index.
     *
     * A NUMERIC ID IS TAKEN AS WRITTEN AND never PROBED, so `--user 999999` lists nothing
     * rather than failing -- the id is the filter value itself, and a report can outlive
     * nothing (the user keys CASCADE) but an operator may well be handed an id from somewhere
     * else. A HANDLE that resolves to nobody is an error instead, because the alternative is
     * filtering on a silence: "no reports" for a typo'd username reads as "this account is
     * clean", which is the wrong answer to the only question being asked.
     */
    private function resolveUser(string $value): ?int
    {
        $trimmed = ltrim(trim($value), '@');

        if ($trimmed === '') {
            return null;
        }

        if (ctype_digit($trimmed)) {
            return (int) $trimmed;
        }

        $row = DB::selectOne('SELECT id FROM users WHERE username = :name', ['name' => $trimmed]);

        return $row === null ? null : (int) $row->id;
    }

    private static function handleOf(mixed $username): string
    {
        return $username === null ? '-' : '@'.$username;
    }

    private static function orDash(mixed $value): string
    {
        return $value === null ? '-' : (string) $value;
    }

    /**
     * The reporter's own words, flattened onto one line. `BurstSend`'s treatment of an error
     * message, for its reason: a column that can contain a newline turns one record into two,
     * and every consumer of this output is line-oriented.
     */
    private static function oneLine(mixed $note): string
    {
        return $note === null ? '-' : str_replace(["\r\n", "\n", "\r", "\t"], ' ', (string) $note);
    }
}
