<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Support\EventLog;
use Illuminate\Console\Command;
use Illuminate\Support\Facades\DB;

class CheckInvariants extends Command
{
    protected $signature = 'skein:check-invariants {--json : Emit the counts as JSON on stdout}';

    protected $description = 'Assert conversations.last_seq matches max(seq) and no conversation has a seq gap';

    public function handle(): int
    {
        // 1. The counter and the rows disagree. Means the allocation and the insert were not
        //    one transaction, or something wrote last_seq outside the send transaction.
        $mismatched = DB::select(<<<'SQL'
            SELECT c.id, c.last_seq, coalesce(m.max_seq, 0) AS max_seq
              FROM conversations c
              LEFT JOIN LATERAL (
                    SELECT max(seq) AS max_seq FROM messages WHERE conversation_id = c.id
                   ) m ON true
             WHERE c.last_seq <> coalesce(m.max_seq, 0)
             LIMIT 50
        SQL);

        // 2. A gap. A seq was allocated and no row occupies it, so every client syncing that
        //    conversation waits forever for a number that will never exist. count(*) !=
        //    max(seq) is the cheapest way to say it.
        $gapped = DB::select(<<<'SQL'
            SELECT conversation_id, count(*) AS rows, max(seq) AS max_seq, min(seq) AS min_seq
              FROM messages
             GROUP BY conversation_id
            HAVING count(*) <> max(seq) OR min(seq) <> 1
             LIMIT 50
        SQL);

        $context = [
            'last_seq_mismatch' => count($mismatched),
            'seq_gap' => count($gapped),
            'mismatched_conversations' => array_map(fn ($r) => (int) $r->id, $mismatched),
            'gapped_conversations' => array_map(fn ($r) => (int) $r->conversation_id, $gapped),
        ];

        if ($this->option('json')) {
            $this->line(json_encode($context, JSON_THROW_ON_ERROR));
        }

        if ($mismatched === [] && $gapped === []) {
            EventLog::write('invariant.ok', ['last_seq_mismatch' => 0, 'seq_gap' => 0]);

            $this->info('invariants ok: 0 last_seq mismatches, 0 seq gaps');

            return self::SUCCESS;
        }

        // critical, not warning: this is a page, and the log level is what the alert rule keys
        // on.
        EventLog::critical('invariant.violated', $context);

        foreach ($mismatched as $row) {
            $this->error("conversation {$row->id}: last_seq {$row->last_seq} != max(seq) {$row->max_seq}");
        }

        foreach ($gapped as $row) {
            $this->error(
                "conversation {$row->conversation_id}: {$row->rows} rows, ".
                "max(seq) {$row->max_seq}, min(seq) {$row->min_seq}"
            );
        }

        return self::FAILURE;
    }
}
